package com.trade.whatsapptranslator.engines

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.trade.whatsapptranslator.audio.AudioCodec
import com.trade.whatsapptranslator.audio.StreamingMp3Decoder
import com.trade.whatsapptranslator.core.EngineSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

interface TtsEngine {
    suspend fun synthesize(text: String, language: String): ShortArray

    /**
     * Streaming TTS synthesis: invokes [onChunk] with 16kHz mono PCM16 chunks as soon as
     * they are decoded/received, dramatically cutting time-to-first-audio.
     */
    suspend fun synthesizeStream(
        text: String,
        language: String,
        onChunk: (ShortArray) -> Unit,
    ) {
        val pcm = synthesize(text, language)
        if (pcm.isNotEmpty()) onChunk(pcm)
    }

    /** Pre-warms network connections / local speech binders before the first utterance. */
    suspend fun warmup() {}

    fun release() {}
}

class DemoTtsEngine : TtsEngine {
    override suspend fun synthesize(text: String, language: String): ShortArray {
        val freq = if (language.startsWith("zh")) 660.0 else 880.0
        return AudioCodec.generateTonePcm16(freqHz = freq, durationSec = 0.28, amplitude = 0.35)
    }
}

/**
 * Offline Android system TTS that synthesizes directly to a WAV file so PCM can be
 * routed cleanly to the exact target AudioTrack (USB Sound Card 2 or Bluetooth/Local).
 * Thread-safe for concurrent A->B and B->A calls via Mutex + per-utterance map.
 */
class AndroidSystemTtsEngine(context: Context) : TtsEngine {
    private val ready = CompletableDeferred<Boolean>()
    private val synthLock = Mutex()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private var tts: TextToSpeech? = null
    private val cacheDir = File(context.cacheDir, "sys_tts").apply { mkdirs() }

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            val ok = status == TextToSpeech.SUCCESS
            if (ok) {
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        utteranceId?.let { pending.remove(it)?.complete(true) }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        utteranceId?.let { pending.remove(it)?.complete(false) }
                    }
                    override fun onError(utteranceId: String?, errorCode: Int) {
                        utteranceId?.let { pending.remove(it)?.complete(false) }
                    }
                })
            }
            ready.complete(ok)
        }
    }

    override suspend fun warmup() {
        runCatching { withTimeout(3000L) { ready.await() } }
    }

    override suspend fun synthesize(text: String, language: String): ShortArray = withContext(Dispatchers.IO) {
        val ok = withTimeout(5000L) { ready.await() }
        val engine = tts ?: throw IllegalStateException("[系统TTS] 引擎未初始化")
        if (!ok) throw IllegalStateException("[系统TTS] 初始化失败，请检查手机系统语音引擎设置")

        val locale = when (language.lowercase().take(2)) {
            "zh" -> Locale.SIMPLIFIED_CHINESE
            "en" -> Locale.US
            "es" -> Locale("es", "ES")
            "fr" -> Locale.FRANCE
            "de" -> Locale.GERMANY
            "ja" -> Locale.JAPAN
            "ko" -> Locale.KOREA
            else -> Locale.US
        }

        val uttId = UUID.randomUUID().toString()
        val outFile = File(cacheDir, "$uttId.wav")
        val done = CompletableDeferred<Boolean>()
        pending[uttId] = done

        try {
            synthLock.withLock {
                engine.language = locale
                engine.setSpeechRate(1.15f)
                val res = engine.synthesizeToFile(text, Bundle(), outFile, uttId)
                if (res != TextToSpeech.SUCCESS) {
                    pending.remove(uttId)
                    throw IllegalStateException("[系统TTS] 合成调用失败 (code=$res)")
                }
            }
            val finished = withTimeout(10_000L) { done.await() }
            if (!finished || !outFile.exists() || outFile.length() <= 44) {
                throw IllegalStateException("[系统TTS] 合成未产出音频，请确认手机已安装对应语种语音包")
            }
            AudioCodec.decodeAudioFileToPcm16(outFile, AudioCodec.SAMPLE_RATE)
        } finally {
            pending.remove(uttId)
            runCatching { outFile.delete() }
        }
    }

    override fun release() {
        pending.values.forEach { it.cancel() }
        pending.clear()
        runCatching { tts?.stop(); tts?.shutdown() }
        tts = null
    }
}

/**
 * Pure-Kotlin Edge-TTS v2 DRM token generator (matching edge-tts 2026 Sec-MS-GEC v2 spec).
 */
internal object EdgeTtsDrm {
    private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    const val CHROMIUM_FULL_VERSION = "143.0.3650.75"
    const val CHROMIUM_MAJOR = "143"
    const val SEC_MS_GEC_VERSION = "2-$CHROMIUM_FULL_VERSION"
    const val WSS_BASE = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1?TrustedClientToken=$TRUSTED_CLIENT_TOKEN"

    private const val WIN_EPOCH = 11644473600L
    private const val U32 = 0xFFFFFFFFL

    private val SHA256_INIT = longArrayOf(
        0x6A09E667L, 0xBB67AE85L, 0x3C6EF372L, 0xA54FF53AL,
        0x510E527FL, 0x9B05688CL, 0x1F83D9ABL, 0x5BE0CD19L
    )
    private val SHA256_STATE = longArrayOf(
        0xFD9FBEA2L, 0x91243CE7L, 0xBE499094L, 0xCD2E1E0AL,
        0x6C006F49L, 0x04BD35ABL, 0xFEB0A7E4L, 0x03EFFBD2L
    )
    private val SHA256_SCHED = longArrayOf(
        0xEB24BF9EL, 0x1558691FL, 0xA0C09EE2L, 0x0CFA32BAL,
        0xA622EE8CL, 0xD1DD9491L, 0xC0DD25A0L, 0xF9E70AB6L,
        0xF0C31573L, 0x7058CE4EL, 0x7188E606L, 0x00E5AB33L,
        0xD258B060L, 0x72766564L
    )
    private val K = longArrayOf(
        0x428A2F98L, 0x71374491L, 0xB5C0FBCFL, 0xE9B5DBA5L, 0x3956C25BL, 0x59F111F1L, 0x923F82A4L, 0xAB1C5ED5L,
        0xD807AA98L, 0x12835B01L, 0x243185BEL, 0x550C7DC3L, 0x72BE5D74L, 0x80DEB1FEL, 0x9BDC06A7L, 0xC19BF174L,
        0xE49B69C1L, 0xEFBE4786L, 0x0FC19DC6L, 0x240CA1CCL, 0x2DE92C6FL, 0x4A7484AAL, 0x5CB0A9DCL, 0x76F988DAL,
        0x983E5152L, 0xA831C66DL, 0xB00327C8L, 0xBF597FC7L, 0xC6E00BF3L, 0xD5A79147L, 0x06CA6351L, 0x14292967L,
        0x27B70A85L, 0x2E1B2138L, 0x4D2C6DFCL, 0x53380D13L, 0x650A7354L, 0x766A0ABBL, 0x81C2C92EL, 0x92722C85L,
        0xA2BFE8A1L, 0xA81A664BL, 0xC24B8B70L, 0xC76C51A3L, 0xD192E819L, 0xD6990624L, 0xF40E3585L, 0x106AA070L,
        0x19A4C116L, 0x1E376C08L, 0x2748774CL, 0x34B0BCB5L, 0x391C0CB3L, 0x4ED8AA4AL, 0x5B9CCA4FL, 0x682E6FF3L,
        0x748F82EEL, 0x78A5636FL, 0x84C87814L, 0x8CC70208L, 0x90BEFFFAL, 0xA4506CEBL, 0xBEF9A3F7L, 0xC67178F2L
    )
    private const val SHA256_ADJ = 0xC9DC06A7L
    private val K_BLOCK = LongArray(64) { if (it == 14) SHA256_ADJ else K[it] }
    private const val SIGMA0_ADJ = 0x059C0B80L
    private const val SIGMA1_ADJ = 0x000B92C0L

    private val CS64_COEFF = arrayOf(
        longArrayOf(0xE82E91B1L, 0xB32700D0L),
        longArrayOf(0x44DE24C6L, 0x88DFF51DL),
        longArrayOf(0x3BEB65BCL, 0x29514038L),
        longArrayOf(0xC89C5933L, 0xB328CBDFL),
        longArrayOf(0x8D1EC211L, 0xD405B4D5L),
        longArrayOf(0x314EF5D5L, 0x26E55F3CL),
        longArrayOf(0xE92491B1L, 0x607801C6L),
        longArrayOf(0xF0A5B9D5L, 0x82B2C1FBL),
        longArrayOf(0x06064CF3L, 0xFA51A3DAL),
        longArrayOf(0xDA79FA60L, 0x207CC464L),
        longArrayOf(0xBED20560L, 0x3C3C74F3L),
        longArrayOf(0x89F9C9F8L, 0xD2D14B61L),
        longArrayOf(0x35FA38C6L, 0xBB04A2C1L),
        longArrayOf(0xCB49E3C6L, 0xC5626167L),
    )

    private fun rotr(x: Long, n: Int): Long = ((x ushr n) or (x shl (32 - n))) and U32
    private fun rol16(x: Long): Long = (((x and U32) shl 16) or ((x and U32) ushr 16)) and U32
    private fun sigma0(x: Long): Long = (rotr(x, 7) xor rotr(x, 18) xor (x ushr 3)) and U32
    private fun sigma1(x: Long): Long = (rotr(x, 17) xor rotr(x, 19) xor (x ushr 10)) and U32

    private fun expand(w: LongArray, from: Int = 16) {
        for (i in from until 64) {
            w[i] = (sigma1(w[i - 2]) + w[i - 7] + sigma0(w[i - 15]) + w[i - 16]) and U32
        }
    }

    private fun rounds(state: LongArray, w: LongArray, first: Int = 0): LongArray {
        var a = state[0]; var b = state[1]; var c = state[2]; var d = state[3]
        var e = state[4]; var f = state[5]; var g = state[6]; var h = state[7]
        val cnst = if (first == 14) K_BLOCK else K
        for (i in first until 64) {
            val s1 = rotr(e, 6) xor rotr(e, 11) xor rotr(e, 25)
            val ch = (e and f) xor ((e.inv() and U32) and g)
            val t1 = (h + s1 + ch + cnst[i] + w[i]) and U32
            val s0 = rotr(a, 2) xor rotr(a, 13) xor rotr(a, 22)
            val maj = (a and b) xor (a and c) xor (b and c)
            val t2 = (s0 + maj) and U32
            h = g; g = f; f = e; e = (d + t1) and U32
            d = c; c = b; b = a; a = (t1 + t2) and U32
        }
        return longArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun sha256Init(head7: ByteArray): LongArray {
        val w = LongArray(64)
        w[14] = ((head7[0].toLong() and 0xFF) shl 16) or ((head7[1].toLong() and 0xFF) shl 8) or (head7[2].toLong() and 0xFF)
        w[15] = ((head7[3].toLong() and 0xFF) shl 24) or ((head7[4].toLong() and 0xFF) shl 16) or ((head7[5].toLong() and 0xFF) shl 8) or (head7[6].toLong() and 0xFF)
        for (i in 16 until 30) {
            var v = SHA256_SCHED[i - 16]
            if (i - 2 >= 14) v += if (i == 16) (sigma1(w[i - 2]) xor SIGMA1_ADJ) else sigma1(w[i - 2])
            if (i - 7 >= 14) v += w[i - 7]
            if (i - 15 >= 14) v += if (i == 29) (sigma0(w[i - 15]) xor SIGMA0_ADJ) else sigma0(w[i - 15])
            w[i] = v and U32
        }
        w[30] = (sigma1(w[28]) + w[23] + sigma0(w[15]) + w[14] + SHA256_ADJ - K[14]) and U32
        expand(w, 31)
        val working = rounds(SHA256_STATE, w, 14)
        return LongArray(8) { (SHA256_INIT[it] + working[it]) and U32 }
    }

    private fun sha256Digest(data: ByteArray): ByteArray {
        val len = 57 + data.size
        val tail = data.copyOfRange(7, data.size)
        val padZeros = ((55 - len) % 64 + 64) % 64
        val padded = ByteArray(tail.size + 1 + padZeros + 8)
        System.arraycopy(tail, 0, padded, 0, tail.size)
        padded[tail.size] = 0x80.toByte()
        val bitLen = len.toLong() * 8L
        ByteBuffer.wrap(padded, padded.size - 8, 8).order(ByteOrder.BIG_ENDIAN).putLong(bitLen)

        var state = sha256Init(data.copyOfRange(0, 7))
        val bb = ByteBuffer.wrap(padded).order(ByteOrder.BIG_ENDIAN)
        for (off in 0 until padded.size step 64) {
            val w = LongArray(64)
            for (i in 0 until 16) w[i] = bb.getInt(off + i * 4).toLong() and U32
            expand(w)
            val working = rounds(state, w)
            state = LongArray(8) { (state[it] + working[it]) and U32 }
        }
        val out = ByteArray(32)
        val ob = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        for (v in state) ob.putInt(v.toInt())
        return out
    }

    private fun cs64Digest(data: ByteArray, digest: ByteArray): Pair<Long, Long> {
        val db = ByteBuffer.wrap(digest).order(ByteOrder.LITTLE_ENDIAN)
        val keyA = (db.int.toLong() and U32) or 1L
        val keyB = (db.int.toLong() and U32) or 1L
        val facA = (keyA * 0x82893933L) and U32
        val facB = (keyB * 0x82893933L) and U32

        val terms = ArrayList<Long>()
        val offsets = ArrayList<Long>()
        for (i in CS64_COEFF.indices) {
            val fac = if (i % 2 == 0) facA else facB
            terms.add((CS64_COEFF[i][0] * fac) and U32)
            offsets.add(CS64_COEFF[i][1])
        }

        val withZero = ByteArray(1 + data.size)
        System.arraycopy(data, 0, withZero, 1, data.size)
        val padLen = (4 - (withZero.size % 4)) % 4
        val padded = ByteArray(withZero.size + padLen)
        System.arraycopy(withZero, 0, padded, 0, withZero.size)
        val wb = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN)
        val words = ArrayList<Long>()
        for (i in 0 until padded.size / 4) words.add(wb.int.toLong() and U32)
        if (words.size % 2 == 1) words.add(0L)

        for (i in words.indices) {
            val w = words[i]
            var term = (w * (if (i % 2 == 0) keyA else keyB)) and U32
            var off = (rol16(w) * (if (i % 2 == 0) 0xEF0569FBL else 0xC31713DBL)) and U32
            if (i == 0) {
                term = (term + (0xF2F90B1AL * facA)) and U32
                off = (off + 0x0B1A0000L) and U32
            }
            terms.add(term)
            offsets.add(off)
        }

        var swapAcc = 0L; var swapLast = 0L; var state = 0L; var acc = 0L
        for (i in 0 until terms.size step 2) {
            val x = terms[i]; val y = terms[i + 1]
            var t = rol16((offsets[i] + x) and U32)
            var q = (t * 0x76F50F34L) and U32
            swapAcc = (swapAcc + ((rol16(q) * 0xC3EFEA97L + q) and U32)) and U32
            t = rol16((offsets[i + 1] + y) and U32)
            q = (t * 0x1881CE3CL) and U32
            swapLast = (rol16(q) * 0x35BD1EC9L + q) and U32
            swapAcc = (swapAcc + swapLast) and U32

            state = (state * keyA + x) and U32
            state = (rol16(state) * 0xCF98B111L) and U32
            state = (rol16(state) * 0x87085B9FL) and U32
            state = (rol16(state) * 0x12CEB96DL) and U32
            state = (rol16(state) * 0x257E1D83L) and U32
            acc = (acc + state) and U32

            t = (state * keyB + y) and U32
            t = (rol16(t) * 0xA27416F5L) and U32
            t = (rol16(t) * 0xD38396FFL) and U32
            state = (rol16((rol16(t) * 0x7C932B89L) and U32) * 0xBFA49F69L) and U32
            acc = (acc + state) and U32
        }
        return (swapLast xor state) to (swapAcc xor acc)
    }

    fun generateSecMsGecV2(): String {
        val nowSec = System.currentTimeMillis() / 1000L
        var ticks = nowSec + WIN_EPOCH
        ticks -= ticks % 300L
        val fileTime = ticks * 10_000_000L
        val input = "$fileTime$TRUSTED_CLIENT_TOKEN".toByteArray(Charsets.US_ASCII)
        val sha = sha256Digest(input)
        val (w0, w1) = cs64Digest(input, sha)
        val csBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(w0.toInt()).putInt(w1.toInt()).array()
        val csHex = csBuf.joinToString("") { "%02X".format(it) }
        val shaHex = sha.joinToString("") { "%02X".format(it) }
        return "$csHex-$shaHex"
    }

    fun generateMuid(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02X".format(it) }
    }
}

/**
 * Low-latency persistent WebSocket + real-time streaming MP3->PCM Edge-TTS engine.
 * - Keeps a small warm pool of pre-connected WebSockets (eliminating 600-1500ms TLS+WS handshake per utterance).
 * - Decodes incoming Path:audio MP3 frames on the fly via StreamingMp3Decoder (MediaCodec) and
 *   streams 16kHz PCM chunks straight into AudioTrack without waiting for Path:turn.end or temp files.
 * - Falls back automatically to offline Android System TTS if network/Edge is unreachable.
 */
class EdgeTtsEngine(
    private val context: Context,
    private val voiceZh: String,
    private val voiceEn: String,
    private val rate: String,
) : TtsEngine {
    private val cacheDir = File(context.cacheDir, "edge_tts").apply { mkdirs() }
    private val fallbackTts by lazy { AndroidSystemTtsEngine(context) }

    private val poolLock = Any()
    private val idlePool = ArrayDeque<WarmEdgeSocket>()
    @Volatile private var released = false

    private inner class WarmEdgeSocket {
        val opened = CompletableDeferred<Unit>()
        @Volatile var alive: Boolean = true
        @Volatile var connectedAtMs: Long = 0L
        @Volatile var lastUsedMs: Long = 0L
        @Volatile var activeChannel: Channel<ByteArray>? = null
        val ws: WebSocket

        init {
            val connId = UUID.randomUUID().toString().replace("-", "")
            val url = "${EdgeTtsDrm.WSS_BASE}&Sec-MS-GEC=${EdgeTtsDrm.generateSecMsGecV2()}" +
                "&Sec-MS-GEC-Version=${EdgeTtsDrm.SEC_MS_GEC_VERSION}&ConnectionId=$connId"

            val req = Request.Builder()
                .url(url)
                .header("Pragma", "no-cache")
                .header("Cache-Control", "no-cache")
                .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                        "Chrome/${EdgeTtsDrm.CHROMIUM_MAJOR}.0.0.0 Safari/537.36 Edg/${EdgeTtsDrm.CHROMIUM_MAJOR}.0.0.0"
                )
                .header("Cookie", "muid=${EdgeTtsDrm.generateMuid()};")
                .build()

            ws = HttpPool.client.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val ts = rfcDate()
                    val cfgMsg = "X-Timestamp:$ts\r\n" +
                        "Content-Type:application/json; charset=utf-8\r\n" +
                        "Path:speech.config\r\n\r\n" +
                        """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}"""
                    webSocket.send(cfgMsg)
                    val now = System.currentTimeMillis()
                    connectedAtMs = now
                    lastUsedMs = now
                    opened.complete(Unit)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.contains("Path:turn.end")) {
                        val ch = activeChannel
                        activeChannel = null
                        ch?.close()
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val ch = activeChannel ?: return
                    val raw = bytes.toByteArray()
                    if (raw.size < 2) return
                    val headerLen = ((raw[0].toInt() and 0xFF) shl 8) or (raw[1].toInt() and 0xFF)
                    val dataStart = 2 + headerLen
                    if (dataStart < raw.size) {
                        val header = String(raw, 2, headerLen, Charsets.UTF_8)
                        if (header.contains("Path:audio")) {
                            ch.trySend(raw.copyOfRange(dataStart, raw.size))
                        }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    alive = false
                    val err = IllegalStateException("WS ${response?.code ?: ""}: ${t.message}", t)
                    if (!opened.isCompleted) opened.completeExceptionally(err)
                    val ch = activeChannel
                    activeChannel = null
                    ch?.close(err)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    alive = false
                    val err = IllegalStateException("Edge-TTS 连接关闭 ($code $reason)")
                    if (!opened.isCompleted) opened.completeExceptionally(err)
                    val ch = activeChannel
                    activeChannel = null
                    ch?.close(err)
                }
            })
        }

        fun isFresh(): Boolean {
            if (!alive || released) return false
            val now = System.currentTimeMillis()
            // Sec-MS-GEC token rotates every 5 min; discard sockets older than 4 min or idle > 90s
            return (now - connectedAtMs) < 240_000L && (now - lastUsedMs) < 90_000L
        }

        fun closeQuietly() {
            alive = false
            val ch = activeChannel
            activeChannel = null
            ch?.close()
            runCatching { ws.close(1000, "bye") }
            runCatching { ws.cancel() }
        }
    }

    private suspend fun acquireSocket(): Pair<WarmEdgeSocket, Boolean> {
        var reused: WarmEdgeSocket? = null
        synchronized(poolLock) {
            while (idlePool.isNotEmpty()) {
                val cand = idlePool.removeFirst()
                if (cand.isFresh()) {
                    reused = cand
                    break
                } else {
                    cand.closeQuietly()
                }
            }
        }
        if (reused != null) return reused!! to true

        val fresh = WarmEdgeSocket()
        try {
            withTimeout(8_000L) { fresh.opened.await() }
            return fresh to false
        } catch (t: Throwable) {
            fresh.closeQuietly()
            throw t
        }
    }

    private fun releaseSocket(sock: WarmEdgeSocket, healthy: Boolean) {
        if (!healthy || !sock.isFresh() || released) {
            sock.closeQuietly()
            return
        }
        sock.lastUsedMs = System.currentTimeMillis()
        synchronized(poolLock) {
            if (released || idlePool.size >= 2) {
                sock.closeQuietly()
            } else {
                idlePool.addLast(sock)
            }
        }
    }

    override suspend fun warmup(): Unit = withContext(Dispatchers.IO) {
        if (released) return@withContext
        val hasWarm = synchronized(poolLock) { idlePool.any { it.isFresh() } }
        if (hasWarm) return@withContext
        runCatching {
            val (sock, _) = acquireSocket()
            releaseSocket(sock, healthy = true)
        }
        Unit
    }

    private fun resolveVoice(language: String): String = when (language.lowercase().take(2)) {
        "zh" -> voiceZh.ifBlank { "zh-CN-XiaoxiaoNeural" }
        "en" -> voiceEn.ifBlank { "en-US-AriaNeural" }
        "es" -> "es-ES-AlvaroNeural"
        "fr" -> "fr-FR-HenriNeural"
        "de" -> "de-DE-ConradNeural"
        "ar" -> "ar-SA-HamedNeural"
        "ru" -> "ru-RU-DmitryNeural"
        "ja" -> "ja-JP-KeitaNeural"
        "ko" -> "ko-KR-InJoonNeural"
        "pt" -> "pt-BR-AntonioNeural"
        else -> voiceEn.ifBlank { "en-US-AriaNeural" }
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun rfcDate(): String {
        val fmt = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    override suspend fun synthesize(text: String, language: String): ShortArray {
        val chunks = ArrayList<ShortArray>()
        var total = 0
        synthesizeStream(text, language) { chunk ->
            chunks.add(chunk)
            total += chunk.size
        }
        val merged = ShortArray(total)
        var off = 0
        for (c in chunks) {
            System.arraycopy(c, 0, merged, off, c.size)
            off += c.size
        }
        return merged
    }

    override suspend fun synthesizeStream(
        text: String,
        language: String,
        onChunk: (ShortArray) -> Unit,
    ) = withContext(Dispatchers.IO) {
        try {
            streamEdgeWithRetry(text, language, onChunk)
        } catch (edgeErr: Throwable) {
            // Seamless mobile fallback to offline Android System TTS so a live call never goes silent!
            val fallbackPcm = runCatching { fallbackTts.synthesize(text, language) }.getOrElse {
                throw IllegalStateException("[Edge-TTS] 合成失败 (${edgeErr.message})，且系统离线语音回退失败", edgeErr)
            }
            if (fallbackPcm.isNotEmpty()) onChunk(fallbackPcm)
        }
    }

    private suspend fun streamEdgeWithRetry(
        text: String,
        language: String,
        onChunk: (ShortArray) -> Unit,
    ) {
        var emittedAny = false
        val wrappedChunk: (ShortArray) -> Unit = { pcm ->
            if (pcm.isNotEmpty()) {
                emittedAny = true
                onChunk(pcm)
            }
        }
        val (sock, wasReused) = acquireSocket()
        try {
            runTurnOnSocket(sock, text, language, wrappedChunk)
            releaseSocket(sock, healthy = true)
        } catch (e: Throwable) {
            releaseSocket(sock, healthy = false)
            // If a reused idle socket dropped before emitting audio, retry once on a fresh socket
            if (wasReused && !emittedAny) {
                val (fresh, _) = acquireSocket()
                try {
                    runTurnOnSocket(fresh, text, language, wrappedChunk)
                    releaseSocket(fresh, healthy = true)
                } catch (e2: Throwable) {
                    releaseSocket(fresh, healthy = false)
                    throw e2
                }
            } else {
                throw e
            }
        }
    }

    private suspend fun runTurnOnSocket(
        sock: WarmEdgeSocket,
        text: String,
        language: String,
        onChunk: (ShortArray) -> Unit,
    ) {
        val voice = resolveVoice(language)
        val reqId = UUID.randomUUID().toString().replace("-", "")
        val ts = rfcDate()
        val safeRate = rate.ifBlank { "+15%" }
        val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
            "<voice name='$voice'><prosody pitch='+0Hz' rate='$safeRate' volume='+0%'>${escapeXml(text)}</prosody></voice></speak>"
        val ssmlMsg = "X-RequestId:$reqId\r\n" +
            "Content-Type:application/ssml+xml\r\n" +
            "X-Timestamp:${ts}Z\r\n" +
            "Path:ssml\r\n\r\n$ssml"

        val ch = Channel<ByteArray>(Channel.UNLIMITED)
        sock.activeChannel = ch
        if (!sock.ws.send(ssmlMsg)) {
            sock.activeChannel = null
            ch.close()
            throw IllegalStateException("Edge-TTS 发送 SSML 失败")
        }

        // Try direct in-memory streaming MP3->PCM decode via MediaCodec; keep fallback buffer only if decoder fails to init
        val decoder = runCatching {
            StreamingMp3Decoder(
                targetRate = AudioCodec.SAMPLE_RATE,
                initialSampleRate = 24000,
                initialChannels = 1,
                onPcmChunk = onChunk,
            )
        }.getOrNull()
        val fallbackBuf = if (decoder == null) ByteArrayOutputStream() else null
        var receivedBytes = 0

        try {
            withTimeout(12_000L) {
                for (mp3Slice in ch) {
                    receivedBytes += mp3Slice.size
                    if (decoder != null) {
                        decoder.feed(mp3Slice)
                    } else {
                        fallbackBuf?.write(mp3Slice)
                    }
                }
            }
            if (receivedBytes == 0) throw IllegalStateException("Edge-TTS 返回空音频")

            if (decoder != null) {
                decoder.finish()
                if (decoder.emittedSamples == 0) {
                    throw IllegalStateException("StreamingMp3Decoder 未输出采样")
                }
            } else if (fallbackBuf != null) {
                val tmpFile = File(cacheDir, "$reqId.mp3")
                try {
                    tmpFile.writeBytes(fallbackBuf.toByteArray())
                    val pcm = AudioCodec.decodeAudioFileToPcm16(tmpFile, AudioCodec.SAMPLE_RATE)
                    if (pcm.isNotEmpty()) onChunk(pcm)
                } finally {
                    runCatching { tmpFile.delete() }
                }
            }
        } finally {
            if (sock.activeChannel === ch) sock.activeChannel = null
            runCatching { decoder?.close() }
        }
    }

    override fun release() {
        released = true
        synchronized(poolLock) {
            while (idlePool.isNotEmpty()) {
                idlePool.removeFirst().closeQuietly()
            }
        }
        runCatching { fallbackTts.release() }
    }
}

/**
 * SiliconFlow CosyVoice2-0.5B streaming raw 16kHz PCM16 TTS (~250-400ms TTFB, zero codec overhead).
 * Automatically falls back to streaming Edge-TTS on HTTP 402 (insufficient balance) or network errors.
 */
class SiliconFlowTtsEngine(
    private val baseUrl: String,
    private val apiKey: String,
    private val fallbackEdge: EdgeTtsEngine,
) : TtsEngine {

    override suspend fun warmup() {
        fallbackEdge.warmup()
    }

    override suspend fun synthesize(text: String, language: String): ShortArray {
        val chunks = ArrayList<ShortArray>()
        var total = 0
        synthesizeStream(text, language) { c ->
            chunks.add(c)
            total += c.size
        }
        val merged = ShortArray(total)
        var off = 0
        for (c in chunks) {
            System.arraycopy(c, 0, merged, off, c.size)
            off += c.size
        }
        return merged
    }

    override suspend fun synthesizeStream(
        text: String,
        language: String,
        onChunk: (ShortArray) -> Unit,
    ) = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            fallbackEdge.synthesizeStream(text, language, onChunk)
            return@withContext
        }
        try {
            val url = "${baseUrl.trimEnd('/')}/audio/speech"
            val voice = if (language.startsWith("zh")) {
                "FunAudioLLM/CosyVoice2-0.5B:anna"
            } else {
                "FunAudioLLM/CosyVoice2-0.5B:alex"
            }
            val payload = JSONObject().apply {
                put("model", "FunAudioLLM/CosyVoice2-0.5B")
                put("input", text)
                put("voice", voice)
                put("response_format", "pcm")
                put("sample_rate", AudioCodec.SAMPLE_RATE)
                put("stream", true)
                put("speed", 1.15)
            }.toString()

            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $apiKey")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()

            HttpPool.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = resp.body?.string().orEmpty()
                    throw IllegalStateException(HttpPool.formatHttpError("硅基流动 TTS", resp.code, err))
                }
                val stream = resp.body?.byteStream() ?: throw IllegalStateException("空音频流")
                val buf = ByteArray(6400) // 200ms @ 16kHz mono 16-bit PCM
                var carryByte: Byte? = null
                var emitted = 0
                while (true) {
                    val n = stream.read(buf)
                    if (n <= 0) break
                    val totalBytes = n + (if (carryByte != null) 1 else 0)
                    val evenBytes = totalBytes and -2
                    if (evenBytes >= 2) {
                        val samples = ShortArray(evenBytes / 2)
                        var srcIdx = 0
                        var outIdx = 0
                        val prevCarry = carryByte
                        if (prevCarry != null) {
                            val lo = prevCarry.toInt() and 0xFF
                            val hi = buf[0].toInt()
                            samples[outIdx++] = ((hi shl 8) or lo).toShort()
                            srcIdx = 1
                            carryByte = null
                        }
                        while (srcIdx + 1 < n && outIdx < samples.size) {
                            val lo = buf[srcIdx].toInt() and 0xFF
                            val hi = buf[srcIdx + 1].toInt()
                            samples[outIdx++] = ((hi shl 8) or lo).toShort()
                            srcIdx += 2
                        }
                        if (srcIdx < n) carryByte = buf[srcIdx]
                        if (outIdx > 0) {
                            emitted += outIdx
                            onChunk(if (outIdx == samples.size) samples else samples.copyOf(outIdx))
                        }
                    } else if (n == 1) {
                        carryByte = buf[0]
                    }
                }
                if (emitted == 0) throw IllegalStateException("硅基流动 TTS 返回空音频")
            }
        } catch (_: Throwable) {
            // Seamless fallback to persistent streaming Edge-TTS (e.g. on HTTP 402 insufficient balance)
            fallbackEdge.synthesizeStream(text, language, onChunk)
        }
    }

    override fun release() {
        fallbackEdge.release()
    }
}

class OpenAiCompatTtsEngine(
    context: Context,
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val voiceZh: String,
    private val voiceEn: String,
) : TtsEngine {
    private val cacheDir = File(context.cacheDir, "oai_tts").apply { mkdirs() }

    override suspend fun synthesize(text: String, language: String): ShortArray = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) throw IllegalStateException("[TTS] 未填写 API Key")
        val url = "${baseUrl.trimEnd('/')}/audio/speech"
        val voice = if (language.startsWith("zh")) voiceZh.ifBlank { "nova" } else voiceEn.ifBlank { "alloy" }
        val payload = JSONObject().apply {
            put("model", model.ifBlank { "tts-1" })
            put("input", text)
            put("voice", voice)
            put("response_format", "mp3")
        }.toString()

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val mp3 = HttpPool.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException(HttpPool.formatHttpError("TTS", resp.code, resp.body?.string().orEmpty()))
            }
            resp.body?.bytes() ?: ByteArray(0)
        }
        val tmp = File(cacheDir, "${UUID.randomUUID()}.mp3")
        try {
            tmp.writeBytes(mp3)
            AudioCodec.decodeAudioFileToPcm16(tmp, AudioCodec.SAMPLE_RATE)
        } finally {
            runCatching { tmp.delete() }
        }
    }
}

fun buildTtsEngine(context: Context, cfg: EngineSettings): TtsEngine = when (cfg.ttsProvider) {
    "edge_tts" -> EdgeTtsEngine(context, cfg.ttsVoiceZh, cfg.ttsVoiceEn, cfg.ttsRate)
    "android_tts" -> AndroidSystemTtsEngine(context)
    "siliconflow_tts" -> {
        val sfKey = cfg.ttsApiKey.ifBlank {
            if (cfg.asrProvider == "siliconflow") cfg.asrApiKey else ""
        }
        val sfBase = if (cfg.asrProvider == "siliconflow" && cfg.asrBaseUrl.isNotBlank()) {
            cfg.asrBaseUrl
        } else {
            "https://api.siliconflow.cn/v1"
        }
        SiliconFlowTtsEngine(
            baseUrl = sfBase,
            apiKey = sfKey,
            fallbackEdge = EdgeTtsEngine(context, cfg.ttsVoiceZh, cfg.ttsVoiceEn, cfg.ttsRate),
        )
    }
    "openai_compat" -> OpenAiCompatTtsEngine(context, cfg.ttsBaseUrl, cfg.ttsApiKey, cfg.ttsModel, "nova", "alloy")
    else -> DemoTtsEngine()
}
