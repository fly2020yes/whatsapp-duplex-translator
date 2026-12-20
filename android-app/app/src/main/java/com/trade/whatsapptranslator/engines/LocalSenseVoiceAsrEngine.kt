package com.trade.whatsapptranslator.engines

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.trade.whatsapptranslator.audio.AudioCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

data class LocalModelStatus(
    val ready: Boolean,
    val modelDir: File,
    val modelSizeMb: Long,
    val summary: String,
)

/**
 * Manages the on-device SenseVoiceSmall INT8 ONNX model (zh / en / ja / ko / yue)
 * stored in app-private external files dir so it survives APK upgrades and needs zero permissions.
 */
object LocalSenseVoiceModelManager {
    private const val MODEL_FILE = "model.int8.onnx"
    private const val TOKENS_FILE = "tokens.txt"
    private const val MIN_MODEL_BYTES = 180_000_000L // ~226 MB expected

    private val MIRROR_BASES = listOf(
        "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09/resolve/main",
        "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09/resolve/main",
    )

    private val downloadClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun getPrimaryModelDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, "asr_models/sensevoice").apply { mkdirs() }
    }

    fun resolveModelDir(context: Context): File {
        val extDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "asr_models/sensevoice")
        if (isDirReady(extDir)) return extDir
        val intDir = File(context.filesDir, "asr_models/sensevoice")
        if (isDirReady(intDir)) return intDir
        return extDir.apply { mkdirs() }
    }

    private fun isDirReady(dir: File): Boolean {
        val m = File(dir, MODEL_FILE)
        val t = File(dir, TOKENS_FILE)
        return m.exists() && m.length() >= MIN_MODEL_BYTES && t.exists() && t.length() > 1024
    }

    fun getStatus(context: Context): LocalModelStatus {
        val dir = resolveModelDir(context)
        val m = File(dir, MODEL_FILE)
        val ready = isDirReady(dir)
        val mb = if (m.exists()) m.length() / (1024L * 1024L) else 0L
        val summary = if (ready) {
            "✅ 本地 SenseVoice INT8 模型已就绪（${mb}MB · 永久免费 · <150ms）"
        } else {
            val hint = if (m.exists() && m.length() < MIN_MODEL_BYTES) "模型未完整(${mb}MB)" else "尚未下载模型"
            "⚠️ $hint（约 226MB，点击下方按钮可一键下载，无需 API Key）"
        }
        return LocalModelStatus(ready, dir, mb, summary)
    }

    suspend fun downloadModel(
        context: Context,
        onProgress: (percent: Int, statusText: String) -> Unit,
    ): LocalModelStatus = withContext(Dispatchers.IO) {
        val dir = getPrimaryModelDir(context)
        var lastError: Throwable? = null

        for (base in MIRROR_BASES) {
            try {
                onProgress(1, "正在下载词表 tokens.txt ...")
                downloadFile("$base/$TOKENS_FILE", File(dir, TOKENS_FILE)) { _, _ -> }

                onProgress(3, "正在下载 SenseVoiceSmall INT8 模型（约 226MB）...")
                downloadFile("$base/$MODEL_FILE", File(dir, MODEL_FILE)) { done, total ->
                    val pct = if (total > 0) ((done * 95L) / total).toInt().coerceIn(3, 98) else 10
                    val doneMb = done / (1024L * 1024L)
                    val totalMb = if (total > 0) total / (1024L * 1024L) else 226L
                    onProgress(pct, "正在下载离线模型：${doneMb}MB / ${totalMb}MB ($pct%)")
                }

                val st = getStatus(context)
                if (st.ready) {
                    onProgress(100, "离线模型下载完成，正在预热...")
                    return@withContext st
                }
                throw IllegalStateException("模型文件校验不完整")
            } catch (e: Throwable) {
                lastError = e
            }
        }
        throw IllegalStateException("离线模型下载失败：${lastError?.message ?: "网络不可达"}", lastError)
    }

    private fun downloadFile(
        url: String,
        target: File,
        onBytes: (downloaded: Long, total: Long) -> Unit,
    ) {
        target.parentFile?.mkdirs()
        val part = File(target.parentFile, "${target.name}.part")
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0")
            .build()
        downloadClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code} ($url)")
            }
            val body = resp.body ?: throw IllegalStateException("空响应体")
            val total = body.contentLength()
            var downloaded = 0L
            var lastReportMs = 0L
            body.byteStream().use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastReportMs >= 250L) {
                            lastReportMs = now
                            onBytes(downloaded, total)
                        }
                    }
                    out.flush()
                }
            }
            onBytes(downloaded, total)
        }
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
    }
}

/**
 * Process-wide singleton holder for Sherpa-ONNX OfflineRecognizer so the 226MB SenseVoiceSmall
 * ONNX model stays hot in RAM across engine reloads & connectivity tests (~80-150ms per utterance).
 */
internal object LocalSenseVoiceHolder {
    private val lock = Mutex()
    private var recognizer: OfflineRecognizer? = null
    private var loadedModelPath: String = ""

    private fun getOrInitLocked(context: Context): OfflineRecognizer {
        val status = LocalSenseVoiceModelManager.getStatus(context)
        if (!status.ready) {
            throw IllegalStateException(
                "[本地离线ASR] 尚未安装 SenseVoice 模型，请在「配置」页点击「一键下载离线语音模型(226MB)」"
            )
        }
        val modelPath = File(status.modelDir, "model.int8.onnx").absolutePath
        val tokensPath = File(status.modelDir, "tokens.txt").absolutePath
        val existing = recognizer
        if (existing != null && loadedModelPath == modelPath) return existing

        runCatching { existing?.release() }
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = AudioCodec.SAMPLE_RATE, featureDim = 80),
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = modelPath,
                    language = "", // auto-detect zh / en / yue / ja / ko seamlessly on one model!
                    useInverseTextNormalization = true,
                ),
                tokens = tokensPath,
                numThreads = threads,
                debug = false,
                provider = "cpu",
            ),
        )
        val created = OfflineRecognizer(assetManager = null, config = config)
        recognizer = created
        loadedModelPath = modelPath
        return created
    }

    suspend fun warmup(context: Context) = withContext(Dispatchers.IO) {
        lock.withLock {
            getOrInitLocked(context)
        }
        Unit
    }

    suspend fun recognize(context: Context, pcm: ShortArray, sampleRate: Int): String = withContext(Dispatchers.IO) {
        if (pcm.isEmpty()) return@withContext ""
        val pcm16k = if (sampleRate == AudioCodec.SAMPLE_RATE) {
            pcm
        } else {
            AudioCodec.resamplePcm16(pcm, sampleRate, AudioCodec.SAMPLE_RATE)
        }
        val samples = AudioCodec.normalizeForAsr(pcm16k)

        lock.withLock {
            val rec = getOrInitLocked(context)
            val stream = rec.createStream()
            try {
                stream.acceptWaveform(samples, AudioCodec.SAMPLE_RATE)
                rec.decode(stream)
                val raw = rec.getResult(stream).text
                cleanAsrText(raw)
            } finally {
                runCatching { stream.release() }
            }
        }
    }
}

/**
 * 100% on-device offline SenseVoiceSmall INT8 ASR via Sherpa-ONNX (ARM64).
 * Zero network latency, zero API cost, never hits HTTP 402, ~60-180ms on modern ARM64 CPUs.
 */
class LocalSenseVoiceAsrEngine(private val context: Context) : AsrEngine {
    override suspend fun warmup() {
        LocalSenseVoiceHolder.warmup(context)
    }

    override suspend fun transcribe(
        pcm: ShortArray,
        sampleRate: Int,
        language: String,
        hotwordPrompt: String,
    ): String = LocalSenseVoiceHolder.recognize(context, pcm, sampleRate)
}
