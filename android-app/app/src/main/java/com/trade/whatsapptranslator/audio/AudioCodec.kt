package com.trade.whatsapptranslator.audio

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

object AudioCodec {
    const val SAMPLE_RATE = 16000

    fun pcm16ToFloat(pcm: ShortArray): FloatArray {
        val out = FloatArray(pcm.size)
        for (i in pcm.indices) {
            out[i] = pcm[i] / 32768f
        }
        return out
    }

    /**
     * Peak-safe RMS normalization for ASR with 1st-order ~80 Hz high-pass / DC-blocking filter:
     * removes USB line-in DC offset and 50/60 Hz hum BEFORE measuring peak/RMS so quiet VoIP
     * English speech (-44 dB) is cleanly boosted to ~ -17 dBFS (target RMS 0.14, max gain +27.6 dB,
     * peak cap 0.88) without hum stealing headroom or triggering filler hallucinations.
     */
    fun normalizeForAsr(pcm: ShortArray): FloatArray {
        val out = pcm16ToFloat(pcm)
        if (out.isEmpty()) return out

        // 1st-order high-pass filter (~80 Hz cutoff at 16 kHz: alpha = 0.969)
        var prevIn = out[0]
        var prevOut = 0f
        val alpha = 0.969f
        out[0] = 0f
        for (i in 1 until out.size) {
            val x = out[i]
            val y = alpha * (prevOut + x - prevIn)
            prevIn = x
            prevOut = y
            out[i] = y
        }

        var peak = 0f
        var sumSq = 0.0
        for (v in out) {
            val a = abs(v)
            if (a > peak) peak = a
            sumSq += (v * v).toDouble()
        }
        val rms = sqrt(sumSq / out.size).toFloat()
        if (peak < 0.0020f || rms < 0.0005f) return out // pure silence (< -54 dB peak)
        val targetRms = 0.14f
        if (rms >= targetRms) return out
        val desiredGain = (targetRms / rms).coerceAtMost(24.0f)
        val safeGain = min(desiredGain, 0.88f / peak)
        if (safeGain <= 1.15f) return out
        for (i in out.indices) {
            out[i] = (out[i] * safeGain).coerceIn(-1f, 1f)
        }
        return out
    }

    fun applyGainInPlace(pcm: ShortArray, gain: Float): Boolean {
        var clipped = false
        if (abs(gain - 1.0f) < 0.001f) {
            for (s in pcm) {
                if (abs(s.toInt()) >= 32100) clipped = true
            }
            return clipped
        }
        for (i in pcm.indices) {
            val scaled = pcm[i] * gain
            if (scaled >= 32100f || scaled <= -32100f) clipped = true
            pcm[i] = scaled.coerceIn(-32768f, 32767f).roundToInt().toShort()
        }
        return clipped
    }

    fun computeDbfs(pcm: ShortArray): Float {
        if (pcm.isEmpty()) return -60f
        var sumSq = 0.0
        for (s in pcm) {
            val v = s / 32768.0
            sumSq += v * v
        }
        val rms = sqrt(sumSq / pcm.size)
        if (rms <= 1e-6) return -60f
        return (20.0 * log10(rms)).toFloat().coerceIn(-60f, 0f)
    }

    fun generateTonePcm16(
        freqHz: Double = 880.0,
        durationSec: Double = 0.35,
        sampleRate: Int = SAMPLE_RATE,
        amplitude: Double = 0.35
    ): ShortArray {
        val n = (durationSec * sampleRate).toInt().coerceAtLeast(1)
        val out = ShortArray(n)
        val fade = min(n / 10, (sampleRate * 0.015).toInt()).coerceAtLeast(1)
        for (i in 0 until n) {
            var env = 1.0
            if (i < fade) env = i.toDouble() / fade
            else if (i > n - fade) env = (n - i).toDouble() / fade
            val v = sin(2.0 * PI * freqHz * i / sampleRate) * amplitude * env
            out[i] = (v.coerceIn(-1.0, 1.0) * 32767.0).roundToInt().toShort()
        }
        return out
    }

    fun encodeWavBytes(pcm: ShortArray, sampleRate: Int = SAMPLE_RATE): ByteArray {
        val dataSize = pcm.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16) // PCM chunk size
        header.putShort(1) // PCM format
        header.putShort(1) // mono
        header.putInt(sampleRate)
        header.putInt(sampleRate * 2) // byte rate
        header.putShort(2) // block align
        header.putShort(16) // bits per sample
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize)

        val out = ByteArray(44 + dataSize)
        System.arraycopy(header.array(), 0, out, 0, 44)
        val bb = ByteBuffer.wrap(out, 44, dataSize).order(ByteOrder.LITTLE_ENDIAN)
        for (s in pcm) bb.putShort(s)
        return out
    }

    fun saveWavFile(pcm: ShortArray, file: File, sampleRate: Int = SAMPLE_RATE): File {
        file.parentFile?.mkdirs()
        FileOutputStream(file).use { it.write(encodeWavBytes(pcm, sampleRate)) }
        return file
    }

    fun resamplePcm16(pcm: ShortArray, srcRate: Int, dstRate: Int): ShortArray {
        if (pcm.isEmpty() || srcRate == dstRate || srcRate <= 0 || dstRate <= 0) return pcm
        // Fast anti-aliased boxcar downsampling for exact integer ratios (e.g. 48kHz -> 16kHz = 3x)
        if (srcRate > dstRate && srcRate % dstRate == 0) {
            val factor = srcRate / dstRate
            val dstLen = max(1, pcm.size / factor)
            val out = ShortArray(dstLen)
            for (i in 0 until dstLen) {
                var sum = 0
                val base = i * factor
                for (k in 0 until factor) {
                    sum += pcm[base + k].toInt()
                }
                out[i] = (sum / factor).coerceIn(-32768, 32767).toShort()
            }
            return out
        }
        val ratio = dstRate.toDouble() / srcRate.toDouble()
        val dstLen = max(1, (pcm.size * ratio).roundToInt())
        val out = ShortArray(dstLen)
        val invRatio = srcRate.toDouble() / dstRate.toDouble()
        val lastIdx = pcm.size - 1
        for (i in 0 until dstLen) {
            val pos = i * invRatio
            val idx0 = pos.toInt().coerceIn(0, lastIdx)
            val idx1 = min(idx0 + 1, lastIdx)
            val frac = pos - idx0
            val v = pcm[idx0] * (1.0 - frac) + pcm[idx1] * frac
            out[i] = v.roundToInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    fun monoToStereoPcm16(mono: ShortArray): ShortArray {
        val stereo = ShortArray(mono.size * 2)
        for (i in mono.indices) {
            val s = mono[i]
            stereo[i * 2] = s
            stereo[i * 2 + 1] = s
        }
        return stereo
    }

    fun decodeWavBytesToPcm16(wavBytes: ByteArray, targetRate: Int = SAMPLE_RATE): ShortArray {
        if (wavBytes.size < 44) return ShortArray(0)
        val bb = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
        val riff = ByteArray(4).also { bb.get(it) }.toString(Charsets.US_ASCII)
        if (riff != "RIFF") return ShortArray(0)
        bb.int // chunk size
        val wave = ByteArray(4).also { bb.get(it) }.toString(Charsets.US_ASCII)
        if (wave != "WAVE") return ShortArray(0)

        var channels = 1
        var sampleRate = targetRate
        var bitsPerSample = 16
        var dataStart = -1
        var dataLen = 0

        while (bb.remaining() >= 8) {
            val chunkId = ByteArray(4).also { bb.get(it) }.toString(Charsets.US_ASCII)
            val chunkSize = bb.int
            if (chunkId == "fmt ") {
                val start = bb.position()
                bb.short // audioFormat
                channels = bb.short.toInt().coerceAtLeast(1)
                sampleRate = bb.int
                bb.int // byteRate
                bb.short // blockAlign
                bitsPerSample = bb.short.toInt()
                bb.position(min(wavBytes.size, start + chunkSize))
            } else if (chunkId == "data") {
                dataStart = bb.position()
                dataLen = min(chunkSize, bb.remaining())
                break
            } else {
                val next = bb.position() + chunkSize + (chunkSize and 1)
                if (next > wavBytes.size) break
                bb.position(next)
            }
        }
        if (dataStart < 0 || dataLen <= 0 || bitsPerSample != 16) return ShortArray(0)

        val totalShorts = dataLen / 2
        val dataBuf = ByteBuffer.wrap(wavBytes, dataStart, totalShorts * 2).order(ByteOrder.LITTLE_ENDIAN)
        val monoLen = totalShorts / channels
        val mono = ShortArray(monoLen)
        for (i in 0 until monoLen) {
            var acc = 0
            for (c in 0 until channels) {
                acc += dataBuf.short.toInt()
            }
            mono[i] = (acc / channels).toShort()
        }
        return resamplePcm16(mono, sampleRate, targetRate)
    }

    /**
     * Decode MP3 / M4A / OGG / WAV / AMR audio files natively on Android via MediaExtractor + MediaCodec.
     */
    fun decodeAudioFileToPcm16(file: File, targetRate: Int = SAMPLE_RATE): ShortArray {
        val raw = file.readBytes()
        if (raw.size >= 12 &&
            raw[0] == 'R'.code.toByte() && raw[1] == 'I'.code.toByte() &&
            raw[2] == 'F'.code.toByte() && raw[3] == 'F'.code.toByte()
        ) {
            val wav = decodeWavBytesToPcm16(raw, targetRate)
            if (wav.isNotEmpty()) return wav
        }

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var audioTrack = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    format = f
                    break
                }
            }
            if (audioTrack < 0 || format == null) {
                throw IllegalArgumentException("无法识别音频轨道: ${file.name}")
            }
            extractor.selectTrack(audioTrack)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            var srcRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else targetRate
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val pcmOut = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)!!
                        if (info.size > 0) {
                            val chunk = ByteArray(info.size)
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            outBuf.get(chunk)
                            pcmOut.write(chunk)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                }
            }

            val bytes = pcmOut.toByteArray()
            val totalShorts = bytes.size / 2
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val ch = channels.coerceAtLeast(1)
            val monoLen = totalShorts / ch
            val mono = ShortArray(monoLen)
            for (i in 0 until monoLen) {
                var acc = 0
                for (c in 0 until ch) acc += bb.short.toInt()
                mono[i] = (acc / ch).toShort()
            }
            return resamplePcm16(mono, srcRate, targetRate)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}

/**
 * Real-time in-memory streaming MP3 → 16kHz mono PCM16 decoder using Android MediaCodec
 * directly (zero disk writes, zero MediaExtractor startup overhead, emits decoded PCM chunks
 * as MP3 frames arrive over a WebSocket or HTTP stream).
 */
class StreamingMp3Decoder(
    private val targetRate: Int = AudioCodec.SAMPLE_RATE,
    initialSampleRate: Int = 24000,
    initialChannels: Int = 1,
    private val onPcmChunk: (ShortArray) -> Unit,
) : AutoCloseable {

    private val codec: MediaCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_MPEG)
    private val info = MediaCodec.BufferInfo()
    private var srcRate: Int = initialSampleRate
    private var channels: Int = initialChannels
    private var ptsUs: Long = 0L
    private var closed = false
    var emittedSamples: Int = 0
        private set

    init {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_MPEG,
            initialSampleRate,
            initialChannels,
        ).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32768)
        }
        codec.configure(format, null, null, 0)
        codec.start()
    }

    fun feed(mp3Bytes: ByteArray, offset: Int = 0, length: Int = mp3Bytes.size - offset) {
        if (closed || length <= 0) return
        var pos = offset
        val end = offset + length
        while (pos < end) {
            val inIdx = codec.dequeueInputBuffer(5_000)
            if (inIdx >= 0) {
                val inBuf = codec.getInputBuffer(inIdx) ?: break
                inBuf.clear()
                val toWrite = min(end - pos, inBuf.capacity())
                inBuf.put(mp3Bytes, pos, toWrite)
                codec.queueInputBuffer(inIdx, 0, toWrite, ptsUs, 0)
                ptsUs += 24_000L
                pos += toWrite
            }
            drainOutput(waitUs = 0)
        }
    }

    fun finish() {
        if (closed) return
        val deadline = System.currentTimeMillis() + 600L
        var eosQueued = false
        while (!eosQueued && System.currentTimeMillis() < deadline) {
            val inIdx = codec.dequeueInputBuffer(5_000)
            if (inIdx >= 0) {
                codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                eosQueued = true
            } else {
                drainOutput(waitUs = 2_000)
            }
        }
        while (System.currentTimeMillis() < deadline) {
            val eos = drainOutput(waitUs = 5_000)
            if (eos) break
        }
    }

    private fun drainOutput(waitUs: Long): Boolean {
        var sawEos = false
        while (true) {
            val outIdx = codec.dequeueOutputBuffer(info, waitUs)
            when {
                outIdx >= 0 -> {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size >= 2) {
                        val bytes = ByteArray(info.size)
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        outBuf.get(bytes)
                        emitRawPcm(bytes)
                    }
                    val isEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    codec.releaseOutputBuffer(outIdx, false)
                    if (isEos) {
                        sawEos = true
                        break
                    }
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outFmt = codec.outputFormat
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        srcRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                    }
                }
                else -> break
            }
        }
        return sawEos
    }

    private fun emitRawPcm(bytes: ByteArray) {
        val totalShorts = bytes.size / 2
        val ch = channels.coerceAtLeast(1)
        val monoLen = totalShorts / ch
        if (monoLen <= 0) return
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val mono = ShortArray(monoLen)
        for (i in 0 until monoLen) {
            var acc = 0
            for (c in 0 until ch) acc += bb.short.toInt()
            mono[i] = (acc / ch).toShort()
        }
        val resampled = AudioCodec.resamplePcm16(mono, srcRate, targetRate)
        if (resampled.isNotEmpty()) {
            emittedSamples += resampled.size
            onPcmChunk(resampled)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }
}
