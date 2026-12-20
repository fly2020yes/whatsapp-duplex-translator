package com.trade.whatsapptranslator.audio

import java.util.ArrayDeque
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class VadConfig(
    val energyThreshold: Float = 0.015f,
    val duckingMultiplier: Float = 2.5f,
    val silenceMs: Int = 260,
    val minSpeechMs: Int = 240,
    val maxSpeechMs: Int = 10000,
    val preRollMs: Int = 160,
)

data class SpeechSegment(
    val pcm: ShortArray,
    val durationMs: Int,
)

/**
 * Full-duplex adaptive energy VAD with 50/60Hz AC hum high-pass pre-emphasis and dynamic
 * Soft Ducking threshold elevation while the paired output is playing.
 */
class DuplexVad(
    private var cfg: VadConfig,
    private val sampleRate: Int = AudioCodec.SAMPLE_RATE,
    private val frameMs: Int = 20,
    private val adaptiveNoiseFloor: Boolean = false,
) {
    private var preRollFrames = max(1, cfg.preRollMs / frameMs)
    private var silenceFramesNeeded = max(1, cfg.silenceMs / frameMs)
    private var minSpeechFrames = max(1, cfg.minSpeechMs / frameMs)
    private var maxSpeechFrames = max(1, cfg.maxSpeechMs / frameMs)

    private val preRoll = ArrayDeque<ShortArray>(preRollFrames + 2)
    private val speechBuf = ArrayList<ShortArray>()
    private var inSpeech = false
    private var silenceCount = 0
    private var prevIn = 0f
    private var prevOut = 0f
    private var noiseFloorRms = 0.0012f

    fun reset() {
        preRoll.clear()
        speechBuf.clear()
        inSpeech = false
        silenceCount = 0
        prevIn = 0f
        prevOut = 0f
    }

    fun processFrame(frame: ShortArray, peerIsPlaying: Boolean): SpeechSegment? {
        val rms = computeHighPassRms(frame)
        val baseThreshold = if (adaptiveNoiseFloor) {
            // For USB line-in (where Android UNPROCESSED capture disables mic pre-amp and clean
            // silence sits near -60 dB while WhatsApp VoIP speech may arrive at -44 ~ -30 dB),
            // adapt dynamically to the live noise floor instead of missing quiet remote voices!
            min(cfg.energyThreshold, max(0.0028f, noiseFloorRms * 2.8f))
        } else {
            cfg.energyThreshold
        }
        val threshold = if (peerIsPlaying) baseThreshold * cfg.duckingMultiplier else baseThreshold
        val isVoice = rms >= threshold

        if (!inSpeech) {
            if (adaptiveNoiseFloor && !isVoice && !peerIsPlaying) {
                noiseFloorRms = (noiseFloorRms * 0.96f + rms * 0.04f).coerceIn(0.0005f, 0.015f)
            }
            while (preRoll.size >= preRollFrames) preRoll.removeFirst()
            preRoll.addLast(frame.copyOf())
            if (isVoice) {
                inSpeech = true
                silenceCount = 0
                speechBuf.clear()
                speechBuf.addAll(preRoll)
                preRoll.clear()
            }
            return null
        }

        speechBuf.add(frame.copyOf())
        if (isVoice) {
            silenceCount = 0
        } else {
            silenceCount++
        }

        // Adaptive endpointing: once a phrase has run > 1.8s, tighten silence tail by 15%
        // (minimum 180ms) for snappier conversational turn-taking.
        val speechMs = speechBuf.size * frameMs
        val effectiveSilenceFrames = if (speechMs >= 1800) {
            max(9, (silenceFramesNeeded * 85) / 100)
        } else {
            silenceFramesNeeded
        }

        val reachedMax = speechBuf.size >= maxSpeechFrames
        val reachedSilence = silenceCount >= effectiveSilenceFrames
        if (reachedMax || reachedSilence) {
            return flush(trimTrailingSilence = reachedSilence)
        }
        return null
    }

    fun forceFlush(): SpeechSegment? {
        if (!inSpeech || speechBuf.isEmpty()) {
            reset()
            return null
        }
        return flush(trimTrailingSilence = false)
    }

    private fun flush(trimTrailingSilence: Boolean): SpeechSegment? {
        val frames = if (trimTrailingSilence && silenceCount > 2) {
            val keep = max(0, speechBuf.size - (silenceCount - 2))
            speechBuf.subList(0, keep).toList()
        } else {
            speechBuf.toList()
        }
        val effectiveCount = frames.size
        reset()
        if (effectiveCount < minSpeechFrames) return null

        val totalSamples = frames.sumOf { it.size }
        val merged = ShortArray(totalSamples)
        var offset = 0
        for (f in frames) {
            System.arraycopy(f, 0, merged, offset, f.size)
            offset += f.size
        }
        val durationMs = (totalSamples * 1000L / sampleRate).toInt()
        return SpeechSegment(merged, durationMs)
    }

    /**
     * True 1st-order DC/60Hz-blocking IIR high-pass filter (fc ~ 100 Hz at 16 kHz):
     * removes AC hum & DC offset while keeping 300-3400 Hz telephone speech at 0 dB unity gain.
     */
    private fun computeHighPassRms(frame: ShortArray): Float {
        if (frame.isEmpty()) return 0f
        var sumSq = 0.0
        var xPrev = prevIn
        var yPrev = prevOut
        for (s in frame) {
            val cur = s / 32768f
            val hp = cur - xPrev + 0.96f * yPrev
            xPrev = cur
            yPrev = hp
            sumSq += (hp * hp).toDouble()
        }
        prevIn = xPrev
        prevOut = yPrev
        return sqrt(sumSq / frame.size).toFloat()
    }
}

/**
 * Text-level EchoGuard: blocks acoustic/analog bleed if the recognized text closely
 * matches text that was just synthesized and played out on the paired channel.
 */
class EchoGuard(
    private val windowMs: Long = 7500L,
    private val similarityThreshold: Double = 0.65,
    private val crossChannelWindowMs: Long = 2800L,
    private val crossChannelSimilarity: Double = 0.60,
) {
    private data class Entry(val channel: String, val normalized: String, val tsMs: Long)
    private val recentPlayed = ArrayList<Entry>()
    private val recentRecognized = ArrayList<Entry>()

    @Synchronized
    fun recordPlayed(channel: String, text: String) {
        val norm = normalize(text)
        if (norm.length < 2) return
        val now = System.currentTimeMillis()
        recentPlayed.removeAll { now - it.tsMs > windowMs }
        recentPlayed.add(Entry(channel, norm, now))
    }

    /**
     * Blocks acoustic/analog/call-loopback echo if recognized text matches ANY TTS output
     * we just spoke on EITHER channel within windowMs (prevents self-feedback loops such as
     * Phone B speaker -> Phone A mic -> WhatsApp -> USB Sound Card 2 -> A_to_B repeating forever).
     */
    @Synchronized
    fun isEcho(@Suppress("UNUSED_PARAMETER") channel: String, recognizedText: String): Boolean {
        val norm = normalize(recognizedText)
        if (norm.length < 2) return false
        val now = System.currentTimeMillis()
        recentPlayed.removeAll { now - it.tsMs > windowMs }
        return recentPlayed.any {
            val sim = similarity(it.normalized, norm)
            if (sim >= similarityThreshold) return@any true
            val shorter = min(it.normalized.length, norm.length)
            shorter >= 3 && (it.normalized.contains(norm) || norm.contains(it.normalized))
        }
    }

    /**
     * Blocks same-voice cross-channel acoustic bleed (e.g. when Phone A and Phone B sit on
     * the same desk and both mics pick up the same speaker within ~2.8 seconds).
     */
    @Synchronized
    fun recordRecognized(channel: String, rawText: String) {
        val norm = normalize(rawText)
        if (norm.length < 2) return
        val now = System.currentTimeMillis()
        recentRecognized.removeAll { now - it.tsMs > crossChannelWindowMs }
        recentRecognized.add(Entry(channel, norm, now))
    }

    @Synchronized
    fun isCrossChannelDuplicate(channel: String, rawText: String): Boolean {
        val norm = normalize(rawText)
        if (norm.length < 2) return false
        val now = System.currentTimeMillis()
        recentRecognized.removeAll { now - it.tsMs > crossChannelWindowMs }
        return recentRecognized.any {
            if (it.channel == channel) return@any false
            val sim = similarity(it.normalized, norm)
            if (sim >= crossChannelSimilarity) return@any true
            val shorter = min(it.normalized.length, norm.length)
            shorter >= 3 && (it.normalized.contains(norm) || norm.contains(it.normalized))
        }
    }

    private fun normalize(s: String): String =
        s.lowercase().replace(Regex("[\\p{Punct}\\s，。？！、；：“”‘’（）]"), "")

    private fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a.contains(b) || b.contains(a)) {
            return min(a.length, b.length).toDouble() / max(a.length, b.length).toDouble()
        }
        val setA = a.windowed(2, 1, partialWindows = true).toSet()
        val setB = b.windowed(2, 1, partialWindows = true).toSet()
        val inter = setA.intersect(setB).size
        return (2.0 * inter) / (setA.size + setB.size)
    }
}
