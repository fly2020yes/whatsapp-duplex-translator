package com.trade.whatsapptranslator.core

import android.content.Context
import android.util.Log
import com.trade.whatsapptranslator.audio.AudioCodec
import com.trade.whatsapptranslator.audio.AudioDeviceManager
import com.trade.whatsapptranslator.audio.ChannelTelemetry
import com.trade.whatsapptranslator.audio.DualChannelAudioEngine
import com.trade.whatsapptranslator.audio.EchoGuard
import com.trade.whatsapptranslator.audio.SpeechSegment
import com.trade.whatsapptranslator.audio.TranslationForegroundService
import com.trade.whatsapptranslator.engines.AsrEngine
import com.trade.whatsapptranslator.engines.ChatTurn
import com.trade.whatsapptranslator.engines.TranslationEngine
import com.trade.whatsapptranslator.engines.TtsEngine
import com.trade.whatsapptranslator.engines.buildAsrEngine
import com.trade.whatsapptranslator.engines.buildTranslationEngine
import com.trade.whatsapptranslator.engines.buildTtsEngine
import com.trade.whatsapptranslator.knowledge.CallLogEntry
import com.trade.whatsapptranslator.knowledge.HotwordFix
import com.trade.whatsapptranslator.knowledge.TradeKnowledgeDb
import com.trade.whatsapptranslator.knowledge.TradeRetriever
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class StageTimings(
    val asrMs: Int,
    val llmMs: Int,
    val ttsMs: Int,
    val firstAudioMs: Int,
    val totalMs: Int,
)

data class LiveUtterance(
    val log: CallLogEntry,
    val appliedFixes: List<HotwordFix> = emptyList(),
    val exactMemoryHit: Boolean = false,
    val timings: StageTimings? = null,
)

data class AudioAnalysisResult(
    val audioPath: String,
    val durationSec: Double,
    val asrRaw: String,
    val asrCorrected: String,
    val predictedTranslation: String,
    val matchedTermsCount: Int,
    val hotwordSuggestions: List<HotwordFix>,
)

data class EngineTestItem(
    val ok: Boolean,
    val label: String,
    val latencyMs: Int,
    val detail: String,
    val previewPcm: ShortArray? = null,
)

class DuplexCallController(private val context: Context) {
    val settings = AppSettings(context)
    val db = TradeKnowledgeDb(context)
    val retriever = TradeRetriever(db)
    val deviceManager = AudioDeviceManager(context)
    val audioEngine = DualChannelAudioEngine(deviceManager)
    val clipsDir = File(context.filesDir, "clips").apply { mkdirs() }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val echoGuard = EchoGuard()
    private val abLock = Mutex()
    private val baLock = Mutex()
    private val historyLock = Any()
    private val sharedHistory = ArrayList<ChatTurn>()

    @Volatile private var asrEngine: AsrEngine = buildAsrEngine(context, settings.loadEngines())
    @Volatile private var llmEngine: TranslationEngine = buildTranslationEngine(settings.loadEngines())
    @Volatile private var ttsEngine: TtsEngine = buildTtsEngine(context, settings.loadEngines())

    val telemetry: StateFlow<ChannelTelemetry> = audioEngine.telemetry

    private val _utterances = MutableStateFlow<List<LiveUtterance>>(emptyList())
    val utterances: StateFlow<List<LiveUtterance>> = _utterances

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val notices: SharedFlow<String> = _notices

    init {
        loadRecentLogs()
    }

    fun loadRecentLogs() {
        val logs = db.listCallLogs(flaggedOnly = false, limit = 30)
        _utterances.value = logs.map { LiveUtterance(log = it) }
    }

    fun reloadEngines() {
        val cfg = settings.loadEngines()
        val oldTts = ttsEngine
        asrEngine = buildAsrEngine(context, cfg)
        llmEngine = buildTranslationEngine(cfg)
        ttsEngine = buildTtsEngine(context, cfg)
        runCatching { oldTts.release() }
    }

    fun clearHistory() {
        synchronized(historyLock) { sharedHistory.clear() }
        _notices.tryEmit("已清空对话上下文")
    }

    fun startTranslating() {
        reloadEngines()
        // Pre-warm on-device ASR ONNX model + persistent Edge-TTS WebSocket / System TTS binder immediately
        scope.launch {
            runCatching { asrEngine.warmup() }.onFailure { _notices.tryEmit(it.message ?: "ASR 预热失败") }
        }
        scope.launch { runCatching { ttsEngine.warmup() } }
        val audioCfg = settings.loadAudio()
        TranslationForegroundService.start(context, "全双工外贸翻译运行中")
        audioEngine.start(
            cfg = audioCfg,
            loopbackOnly = false,
            onUsbSpeech = { seg ->
                scope.launch { abLock.withLock { processSpeechSegment("A_to_B", seg) } }
            },
            onLocalSpeech = { seg ->
                scope.launch { baLock.withLock { processSpeechSegment("B_to_A", seg) } }
            },
            onEngineError = { msg -> _notices.tryEmit(msg) },
        )
    }

    fun startLoopbackTest() {
        val audioCfg = settings.loadAudio()
        TranslationForegroundService.start(context, "双声卡硬件原声直通测试中")
        audioEngine.start(
            cfg = audioCfg,
            loopbackOnly = true,
            onUsbSpeech = {},
            onLocalSpeech = {},
            onEngineError = { msg -> _notices.tryEmit(msg) },
        )
    }

    fun stopAll() {
        audioEngine.stop()
        TranslationForegroundService.stop(context)
    }

    fun toggleFlag(logId: Long) {
        val cur = _utterances.value.find { it.log.id == logId } ?: return
        val next = !cur.log.flagged
        db.setCallLogFlagged(logId, next)
        _utterances.value = _utterances.value.map {
            if (it.log.id == logId) it.copy(log = it.log.copy(flagged = next)) else it
        }
        _notices.tryEmit(if (next) "已标错，可在「语料复盘」页录入正确答案" else "已取消标错")
    }

    fun simulateText(channelId: String, text: String, playOut: Boolean) {
        scope.launch {
            val lock = if (channelId == "A_to_B") abLock else baLock
            lock.withLock {
                processTextPipeline(channelId, text, pcm = null, playOut = playOut)
            }
        }
    }

    private suspend fun processSpeechSegment(channelId: String, seg: SpeechSegment) {
        val chCfg = settings.loadChannels()
        val srcLang = if (channelId == "A_to_B") chCfg.clientLang else chCfg.myLang
        val t0 = System.currentTimeMillis()
        try {
            val hotwordPrompt = retriever.getAsrHotwordPrompt(chCfg.activeProfileId, srcLang)
            val raw = asrEngine.transcribe(seg.pcm, AudioCodec.SAMPLE_RATE, srcLang, hotwordPrompt).trim()
            val asrMs = (System.currentTimeMillis() - t0).toInt()
            Log.i("TradeDuplex", "ASR [$channelId] ${asrMs}ms dur=${seg.durationMs}ms raw='$raw'")
            if (raw.length < 2) return

            // Direction sanity guard: if B_to_A (configured as Chinese -> English) picks up pure
            // English room audio while testing on the same desk, ignore it so it doesn't steal
            // the utterance or block A_to_B via cross-channel duplicate suppression.
            if (channelId == "B_to_A" && srcLang.startsWith("zh")) {
                val cjk = raw.count { it.code in 0x4E00..0x9FFF }
                val latin = raw.count { it in 'a'..'z' || it in 'A'..'Z' }
                if (cjk == 0 && latin >= 4) {
                    Log.i("TradeDuplex", "Skip pure-English on B_to_A(zh): '$raw'")
                    return
                }
            }

            // Echo suppression & cross-channel acoustic bleed check
            val guardKey = if (channelId == "A_to_B") "usb" else "local"
            if (echoGuard.isEcho(guardKey, raw)) {
                Log.i("TradeDuplex", "EchoGuard blocked echo [$channelId]: '$raw'")
                _notices.tryEmit("已自动拦截回声 ($channelId)：${raw.take(24)}")
                return
            }
            if (echoGuard.isCrossChannelDuplicate(guardKey, raw)) {
                Log.i("TradeDuplex", "EchoGuard blocked cross-channel dup [$channelId]: '$raw'")
                _notices.tryEmit("已自动拦截串音重复 ($channelId)：${raw.take(24)}")
                return
            }
            echoGuard.recordRecognized(guardKey, raw)

            processTextPipeline(channelId, raw, pcm = seg.pcm, playOut = true, asrMsOverride = asrMs)
        } catch (e: Throwable) {
            Log.w("TradeDuplex", "ASR failed [$channelId]", e)
            _notices.tryEmit("[$channelId] 识别失败：${e.message}")
        }
    }

    private suspend fun processTextPipeline(
        channelId: String,
        asrRaw: String,
        pcm: ShortArray?,
        playOut: Boolean,
        asrMsOverride: Int = 0,
    ) {
        val chCfg = settings.loadChannels()
        val isAtoB = channelId == "A_to_B"
        val srcLang = if (isAtoB) chCfg.clientLang else chCfg.myLang
        val tgtLang = if (isAtoB) chCfg.myLang else chCfg.clientLang
        val speakerLabel = if (isAtoB) "外商(A)" else "我方(B)"

        val tStart = System.currentTimeMillis()
        try {
            val clipPath = if (pcm != null && chCfg.recordClips) {
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
                val f = File(clipsDir, "${channelId}_$ts.wav")
                AudioCodec.saveWavFile(pcm, f)
                f.absolutePath
            } else ""

            val ctx = retriever.buildTranslationContext(asrRaw, chCfg.activeProfileId, srcLang, tgtLang)
            val hist = synchronized(historyLock) { sharedHistory.toList() }

            val translatedParts = ArrayList<String>()
            var llmFirstClauseMs = -1
            var llmElapsed = 0
            var ttsFirstChunkMs = -1
            var firstAudioMs = -1
            val tLlmStart = System.currentTimeMillis()

            coroutineScope {
                val clauseChan = Channel<String>(Channel.UNLIMITED)

                // Consumer: streams TTS PCM chunks into AudioTrack immediately as each clause arrives,
                // running in parallel with LLM token streaming so clause #2 never stalls behind clause #1 TTS.
                val ttsJob = launch {
                    for (clean in clauseChan) {
                        if (!playOut) continue
                        val spoken = retriever.applyTtsPronunciation(clean, chCfg.activeProfileId, tgtLang)
                        // Register played text BEFORE and AFTER streaming so EchoGuard blocks
                        // acoustic or WhatsApp-loopback self-echo on BOTH channels for the full window.
                        val playTag = if (isAtoB) "local" else "usb"
                        echoGuard.recordPlayed(playTag, clean)

                        val tTtsClauseStart = System.currentTimeMillis()
                        ttsEngine.synthesizeStream(spoken, tgtLang) { pcmChunk ->
                            val now = System.currentTimeMillis()
                            if (ttsFirstChunkMs < 0) {
                                ttsFirstChunkMs = (now - tTtsClauseStart).toInt()
                            }
                            if (firstAudioMs < 0) {
                                firstAudioMs = asrMsOverride + (now - tStart).toInt()
                            }
                            if (isAtoB) audioEngine.enqueuePlaybackToLocal(pcmChunk)
                            else audioEngine.enqueuePlaybackToUsb(pcmChunk)
                        }
                        echoGuard.recordPlayed(playTag, clean)
                    }
                }

                try {
                    llmEngine.translateClauses(ctx.asrCorrected, srcLang, tgtLang, ctx, hist).collect { clause ->
                        val clean = clause.trim()
                        if (clean.isEmpty()) return@collect
                        translatedParts.add(clean)
                        val elapsed = (System.currentTimeMillis() - tLlmStart).toInt()
                        if (llmFirstClauseMs < 0) llmFirstClauseMs = elapsed
                        llmElapsed = elapsed
                        clauseChan.send(clean)
                    }
                } finally {
                    clauseChan.close()
                }
                ttsJob.join()
            }

            val finalTranslation = translatedParts.joinToString(if (tgtLang.startsWith("zh")) "" else " ").trim()
            if (finalTranslation.isEmpty()) {
                Log.w("TradeDuplex", "LLM empty translation [$channelId] raw='$asrRaw'")
                return
            }
            if (playOut) {
                echoGuard.recordPlayed(if (isAtoB) "local" else "usb", finalTranslation)
            }
            Log.i("TradeDuplex", "PIPE [$channelId] raw='$asrRaw' -> '$finalTranslation' (first=${firstAudioMs}ms)")

            val totalMs = asrMsOverride + (System.currentTimeMillis() - tStart).toInt()
            if (firstAudioMs < 0) firstAudioMs = totalMs
            val reportedLlmMs = if (llmFirstClauseMs >= 0) llmFirstClauseMs else llmElapsed
            val reportedTtsMs = if (ttsFirstChunkMs >= 0) ttsFirstChunkMs else 0

            synchronized(historyLock) {
                sharedHistory.add(ChatTurn(speakerLabel, ctx.asrCorrected, finalTranslation))
                while (sharedHistory.size > chCfg.contextTurns.coerceAtLeast(2) * 2) {
                    sharedHistory.removeAt(0)
                }
            }

            val termsSummary = ctx.matchedGlossary.joinToString(" · ") { "${it.sourceTerm}→${it.targetTerm}" }
            val logEntry = db.addCallLog(
                profileId = chCfg.activeProfileId,
                channel = channelId,
                sourceLang = srcLang,
                targetLang = tgtLang,
                asrRaw = asrRaw,
                asrCorrected = ctx.asrCorrected,
                translatedText = finalTranslation,
                audioPath = clipPath,
                matchedTermsSummary = termsSummary,
                latencyMs = totalMs,
            )

            val utt = LiveUtterance(
                log = logEntry,
                appliedFixes = ctx.appliedFixes,
                exactMemoryHit = ctx.exactMemoryHit != null,
                timings = StageTimings(asrMsOverride, reportedLlmMs, reportedTtsMs, firstAudioMs, totalMs),
            )
            _utterances.value = (listOf(utt) + _utterances.value).take(80)
        } catch (e: Throwable) {
            Log.w("TradeDuplex", "Pipeline failed [$channelId]", e)
            _notices.tryEmit("[$channelId] 翻译/合成失败：${e.message}")
        }
    }

    suspend fun analyzeAudioForTraining(
        pcm: ShortArray,
        profileId: Long,
        sourceLang: String,
        targetLang: String,
    ): AudioAnalysisResult {
        reloadEngines()
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val file = File(clipsDir, "train_$ts.wav")
        AudioCodec.saveWavFile(pcm, file)

        val hotword = retriever.getAsrHotwordPrompt(profileId, sourceLang)
        val raw = asrEngine.transcribe(pcm, AudioCodec.SAMPLE_RATE, sourceLang, hotword)
        val ctx = retriever.buildTranslationContext(raw, profileId, sourceLang, targetLang)

        val parts = ArrayList<String>()
        llmEngine.translateClauses(ctx.asrCorrected, sourceLang, targetLang, ctx, emptyList()).collect {
            parts.add(it.trim())
        }
        val predicted = parts.joinToString(if (targetLang.startsWith("zh")) "" else " ").trim()
        val suggestions = retriever.extractCorrectionSuggestions(raw, ctx.asrCorrected)

        return AudioAnalysisResult(
            audioPath = file.absolutePath,
            durationSec = pcm.size.toDouble() / AudioCodec.SAMPLE_RATE,
            asrRaw = raw,
            asrCorrected = ctx.asrCorrected,
            predictedTranslation = predicted,
            matchedTermsCount = ctx.matchedGlossary.size,
            hotwordSuggestions = suggestions,
        )
    }

    suspend fun testEngines(cfg: EngineSettings): List<EngineTestItem> {
        val results = ArrayList<EngineTestItem>()
        val testAsr = buildAsrEngine(context, cfg)
        val testLlm = buildTranslationEngine(cfg)
        val testTts = buildTtsEngine(context, cfg)
        val profileId = settings.loadChannels().activeProfileId
        var synthForAsr: ShortArray? = null

        try {
            // 1. TTS streaming test first (pre-warm connection + measure true time-to-first-chunk!)
            runCatching { testTts.warmup() }
            val tTts = System.currentTimeMillis()
            try {
                val sampleEn = "Hello, what is your F O B Shenzhen price and M O Q?"
                val chunks = ArrayList<ShortArray>()
                var totalSamples = 0
                var firstChunkMs = -1
                testTts.synthesizeStream(sampleEn, "en") { c ->
                    if (firstChunkMs < 0) firstChunkMs = (System.currentTimeMillis() - tTts).toInt()
                    chunks.add(c)
                    totalSamples += c.size
                }
                val pcm = ShortArray(totalSamples)
                var off = 0
                for (c in chunks) {
                    System.arraycopy(c, 0, pcm, off, c.size)
                    off += c.size
                }
                synthForAsr = pcm
                val ms = (System.currentTimeMillis() - tTts).toInt()
                val ttfb = if (firstChunkMs >= 0) firstChunkMs else ms
                val sec = String.format(Locale.US, "%.2f", pcm.size.toDouble() / AudioCodec.SAMPLE_RATE)
                results.add(EngineTestItem(true, "TTS (${cfg.ttsProvider})", ttfb, "流式首块 ${ttfb}ms / 总计 ${ms}ms · 时长 ${sec}s", pcm))
            } catch (e: Throwable) {
                val ms = (System.currentTimeMillis() - tTts).toInt()
                results.add(EngineTestItem(false, "TTS (${cfg.ttsProvider})", ms, e.message ?: "未知错误"))
            }

            // 2. ASR test (pre-warm local ONNX model once so latency reflects real steady-state call speed!)
            val tWarm = System.currentTimeMillis()
            val warmErr = runCatching { testAsr.warmup() }.exceptionOrNull()
            val warmMs = (System.currentTimeMillis() - tWarm).toInt()
            val tAsr = System.currentTimeMillis()
            try {
                if (warmErr != null) throw warmErr
                val pcm = synthForAsr?.takeIf { it.isNotEmpty() && cfg.ttsProvider != "demo" }
                    ?: AudioCodec.generateTonePcm16(660.0, 0.7)
                val hot = retriever.getAsrHotwordPrompt(profileId, "en")
                val text = testAsr.transcribe(pcm, AudioCodec.SAMPLE_RATE, "en", hot)
                val ms = (System.currentTimeMillis() - tAsr).toInt()
                val label = if (cfg.asrProvider == "local_sensevoice") "ASR (端侧离线 SenseVoice)" else "ASR (${cfg.asrProvider}/${cfg.asrModel})"
                val extra = if (cfg.asrProvider == "local_sensevoice" && warmMs > 100) "（首次加载 ${warmMs}ms）" else ""
                results.add(EngineTestItem(true, label, ms, "识别：「$text」$extra"))
            } catch (e: Throwable) {
                val ms = (System.currentTimeMillis() - tAsr).toInt()
                results.add(EngineTestItem(false, "ASR (${cfg.asrProvider})", ms, e.message ?: "未知错误"))
            }

            // 3. LLM test
            val tLlm = System.currentTimeMillis()
            try {
                val sampleZh = "你好，请问这款五金件的开模费和FOB深圳报价是多少？"
                val ctx = retriever.buildTranslationContext(sampleZh, profileId, "zh", "en").copy(exactMemoryHit = null)
                val parts = ArrayList<String>()
                testLlm.translateClauses(ctx.asrCorrected, "zh", "en", ctx, emptyList()).collect { parts.add(it.trim()) }
                val out = parts.joinToString(" ")
                val ms = (System.currentTimeMillis() - tLlm).toInt()
                results.add(EngineTestItem(true, "LLM (${cfg.llmProvider}/${cfg.llmModel})", ms, "译文：「$out」"))
            } catch (e: Throwable) {
                val ms = (System.currentTimeMillis() - tLlm).toInt()
                results.add(EngineTestItem(false, "LLM (${cfg.llmProvider})", ms, e.message ?: "未知错误"))
            }
        } finally {
            runCatching { testTts.release() }
        }
        return results
    }
}
