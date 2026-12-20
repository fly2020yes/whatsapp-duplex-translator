package com.trade.whatsapptranslator.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import com.trade.whatsapptranslator.core.AudioSettings
import com.trade.whatsapptranslator.core.DuplexMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class ChannelTelemetry(
    val running: Boolean = false,
    val activeMode: String = "idle", // idle | full_duplex | ptt_assist | loopback
    val usbInDb: Float = -60f,
    val usbInClip: Boolean = false,
    val usbOutDb: Float = -60f,
    val usbOutClip: Boolean = false,
    val usbPlaying: Boolean = false,
    val localInDb: Float = -60f,
    val localInClip: Boolean = false,
    val localOutDb: Float = -60f,
    val localOutClip: Boolean = false,
    val localPlaying: Boolean = false,
    val pttHolding: Boolean = false,
    val statusNote: String = "待机中",
)

/**
 * Dual-route native Android audio engine:
 *   Route USB   <-> Phone A (WhatsApp overseas client via USB Sound Card 2)
 *   Route Local <-> Salesperson (Phone B built-in mic/speaker or Bluetooth headset)
 *
 * Supports:
 *   1. FULL_DUPLEX: concurrent AudioRecord on USB + Local, with automatic fallback to PTT_ASSIST
 *      if the device's Android audio HAL forbids 2 simultaneous microphones.
 *   2. PTT_ASSIST: continuous hands-free USB capture (A->B), plus hold-to-talk Local capture (B->A).
 *   3. LOOPBACK: direct raw audio passthrough (USB<->Local) for hardware cable & gain testing.
 */
class DualChannelAudioEngine(
    private val deviceManager: AudioDeviceManager,
) {
    companion object {
        private const val TAG = "TradeDuplex"
    }
    private val running = AtomicBoolean(false)
    private val pttPressed = AtomicBoolean(false)
    private val usbPlayingFlag = AtomicBoolean(false)
    private val localPlayingFlag = AtomicBoolean(false)
    private val usbMuted = AtomicBoolean(false)
    private val localMuted = AtomicBoolean(false)

    private val usbPlayQueue = LinkedBlockingQueue<ShortArray>(48)
    private val localPlayQueue = LinkedBlockingQueue<ShortArray>(48)
    private val btScoActive = AtomicBoolean(false)
    private val pendingOneShots = AtomicInteger(0)
    private val oneShotScoOn = AtomicBoolean(false)
    @Volatile private var lastLoopbackOnly: Boolean = false
    @Volatile private var pendingHotPlugTask: ScheduledFuture<*>? = null

    private val oneShotPlayExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Play-OneShot").apply { isDaemon = true }
    }
    private val hotPlugExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "Bt-HotPlug").apply { isDaemon = true }
    }

    init {
        deviceManager.onBluetoothAvailabilityChanged = { _ ->
            if (running.get() && settings.useBluetoothSco) {
                pendingHotPlugTask?.cancel(false)
                // Debounce 750ms so Android finishes registering SCO sink after A2DP connects
                pendingHotPlugTask = hotPlugExecutor.schedule({
                    if (!running.get() || !settings.useBluetoothSco) return@schedule
                    val nowHasBt = deviceManager.hasBluetoothHeadset()
                    if (nowHasBt != btScoActive.get()) {
                        val usbCb = onUsbUtterance ?: return@schedule
                        val localCb = onLocalUtterance ?: return@schedule
                        val errCb = onError ?: return@schedule
                        Log.i(TAG, "Bluetooth hot-plug detected (hasBt=$nowHasBt); re-routing audio engine")
                        start(settings, lastLoopbackOnly, usbCb, localCb, errCb)
                        errCb(
                            if (nowHasBt) "🎧 检测到蓝牙耳机已连接，已自动切到蓝牙耳机播放/收音"
                            else "🔊 蓝牙耳机已断开，已自动切回手机外放扬声器"
                        )
                    }
                }, 750, TimeUnit.MILLISECONDS)
            }
        }
    }

    /**
     * MediaTek's AudioALSAStreamManager maintains a single global mInputDevice across all open
     * AudioALSAStreamIn instances: opening a Built-In Mic AudioRecord while USB_HEADSET capture
     * is active causes MediaTek HAL to close AudioALSACaptureHandlerUsb and silently reroute the
     * USB stream onto Built-In Mic (0x80000004), even while AudioFlinger still reports USB_HEADSET.
     */
    private fun isMediaTekSingleInputHal(): Boolean {
        val hw = Build.HARDWARE.orEmpty().lowercase()
        val board = Build.BOARD.orEmpty().lowercase()
        val socMfr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MANUFACTURER.orEmpty().lowercase()
        } else ""
        return hw.startsWith("mt") || board.startsWith("mt") ||
            socMfr.contains("mediatek") || socMfr.contains("mtk")
    }

    private val _telemetry = MutableStateFlow(ChannelTelemetry())
    val telemetry: StateFlow<ChannelTelemetry> = _telemetry

    private var settings: AudioSettings = AudioSettings()
    private var usbVad = DuplexVad(VadConfig())
    private var localVad = DuplexVad(VadConfig())
    private val pttBuffer = ArrayList<ShortArray>()
    private val pttLock = Any()

    private val threads = ArrayList<Thread>()

    @Volatile private var onUsbUtterance: ((SpeechSegment) -> Unit)? = null
    @Volatile private var onLocalUtterance: ((SpeechSegment) -> Unit)? = null
    @Volatile private var onError: ((String) -> Unit)? = null

    fun setMute(channel: String, muted: Boolean) {
        if (channel == "A_to_B") usbMuted.set(muted) else localMuted.set(muted)
    }

    fun enqueuePlaybackToUsb(pcm: ShortArray) {
        if (pcm.isEmpty()) return
        if (!running.get()) {
            playOneShot(isUsb = true, pcm = pcm.copyOf())
            return
        }
        if (!usbPlayQueue.offer(pcm)) {
            usbPlayQueue.poll()
            usbPlayQueue.offer(pcm)
        }
    }

    fun enqueuePlaybackToLocal(pcm: ShortArray) {
        if (pcm.isEmpty()) return
        if (!running.get()) {
            playOneShot(isUsb = false, pcm = pcm.copyOf())
            return
        }
        if (!localPlayQueue.offer(pcm)) {
            localPlayQueue.poll()
            localPlayQueue.offer(pcm)
        }
    }

    private fun playOneShot(isUsb: Boolean, pcm: ShortArray) {
        pendingOneShots.incrementAndGet()
        oneShotPlayExecutor.execute {
            try {
                if (running.get()) return@execute
                val cfg = settings
                val preferBt = !isUsb && cfg.useBluetoothSco && deviceManager.hasBluetoothHeadset()
                val device = if (isUsb) {
                    deviceManager.resolveUsbOutput(cfg.usbOutputDeviceId)
                } else {
                    deviceManager.resolveLocalOutput(cfg.localOutputDeviceId, preferBt)
                }
                val useScoNow = !isUsb && preferBt && device?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                if (useScoNow && !oneShotScoOn.get()) {
                    val ok = deviceManager.configureCommunicationRouting(true)
                    oneShotScoOn.set(ok)
                }

                val gain = if (isUsb) cfg.usbOutputGain else cfg.localOutputGain
                val copy = pcm.copyOf()
                AudioCodec.applyGainInPlace(copy, gain)

                val use48kStereo = !useScoNow
                val rate = if (use48kStereo) 48000 else AudioCodec.SAMPLE_RATE
                val channelMask = if (use48kStereo) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
                val usage = if (useScoNow) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA
                val outPcm = if (use48kStereo) {
                    AudioCodec.monoToStereoPcm16(AudioCodec.resamplePcm16(copy, AudioCodec.SAMPLE_RATE, 48000))
                } else {
                    copy
                }
                val minBuf = AudioTrack.getMinBufferSize(
                    rate,
                    channelMask,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(if (use48kStereo) 19200 else 3200)
                val builder = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(usage)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(channelMask)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                if (!isUsb && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && use48kStereo) {
                    builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                }
                val track = runCatching { builder.build() }.getOrNull() ?: return@execute
                try {
                    if (device != null) track.preferredDevice = device
                    track.play()
                    val routed = runCatching { track.routedDevice }.getOrNull()
                    Log.i(TAG, "Play-OneShot(${if (isUsb) "USB" else "Local"}) -> pref=${deviceManager.describeDevice(device)} routed=${deviceManager.describeDevice(routed)} rate=$rate usage=$usage")
                    val writeSlice = if (use48kStereo) 9600 else 1600
                    var off = 0
                    while (off < outPcm.size) {
                        val slice = minOf(writeSlice, outPcm.size - off)
                        val w = track.write(outPcm, off, slice)
                        if (w <= 0) break
                        off += w
                    }
                    val durMs = (copy.size * 1000L / AudioCodec.SAMPLE_RATE).coerceIn(80L, 4000L)
                    Thread.sleep((durMs / 4).coerceIn(60L, 260L))
                } catch (_: Throwable) {
                } finally {
                    runCatching { track.stop() }
                    runCatching { track.release() }
                }
            } finally {
                if (pendingOneShots.decrementAndGet() <= 0 && !running.get() && oneShotScoOn.getAndSet(false)) {
                    deviceManager.configureCommunicationRouting(false)
                }
            }
        }
    }

    fun clearPlaybackQueues() {
        usbPlayQueue.clear()
        localPlayQueue.clear()
    }

    fun setPttPressed(pressed: Boolean) {
        val prev = pttPressed.getAndSet(pressed)
        _telemetry.value = _telemetry.value.copy(pttHolding = pressed)
        if (prev && !pressed) {
            // Release PTT -> flush collected local audio as an utterance!
            val merged = synchronized(pttLock) {
                if (pttBuffer.isEmpty()) return@synchronized null
                val total = pttBuffer.sumOf { it.size }
                val arr = ShortArray(total)
                var off = 0
                for (c in pttBuffer) {
                    System.arraycopy(c, 0, arr, off, c.size)
                    off += c.size
                }
                pttBuffer.clear()
                arr
            }
            if (merged != null && merged.size >= AudioCodec.SAMPLE_RATE / 4) {
                val durMs = (merged.size * 1000L / AudioCodec.SAMPLE_RATE).toInt()
                Log.i(TAG, "PTT emit B_to_A dur=${durMs}ms dbfs=${"%.1f".format(AudioCodec.computeDbfs(merged))}")
                onLocalUtterance?.invoke(SpeechSegment(merged, durMs))
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start(
        cfg: AudioSettings,
        loopbackOnly: Boolean,
        onUsbSpeech: (SpeechSegment) -> Unit,
        onLocalSpeech: (SpeechSegment) -> Unit,
        onEngineError: (String) -> Unit,
    ) {
        stop()
        settings = cfg
        lastLoopbackOnly = loopbackOnly
        onUsbUtterance = onUsbSpeech
        onLocalUtterance = onLocalSpeech
        onError = onEngineError

        val vadCfg = VadConfig(
            energyThreshold = cfg.vadEnergyThreshold,
            duckingMultiplier = cfg.vadDuckingMultiplier,
            silenceMs = cfg.vadSilenceMs,
            minSpeechMs = cfg.vadMinSpeechMs,
            maxSpeechMs = cfg.vadMaxSpeechMs,
            preRollMs = cfg.vadPreRollMs,
        )
        usbVad = DuplexVad(vadCfg, adaptiveNoiseFloor = true)
        localVad = DuplexVad(vadCfg, adaptiveNoiseFloor = false)

        // Auto-prefer connected Bluetooth headset when enabled; cleanly fall back to phone speaker/mic when none connected.
        val useBtNow = cfg.useBluetoothSco && deviceManager.hasBluetoothHeadset()
        val scoActivated = deviceManager.configureCommunicationRouting(useBtNow)
        btScoActive.set(scoActivated)
        Log.i(TAG, "Auto-route: prefBt=${cfg.useBluetoothSco} hasBt=${deviceManager.hasBluetoothHeadset()} scoActivated=$scoActivated")

        val usbIn = deviceManager.resolveUsbInput(cfg.usbInputDeviceId)
        val usbOut = deviceManager.resolveUsbOutput(cfg.usbOutputDeviceId)
        val localIn = deviceManager.resolveLocalInput(cfg.localInputDeviceId, useBtNow)
        val localOut = deviceManager.resolveLocalOutput(cfg.localOutputDeviceId, useBtNow)

        if (usbIn == null && usbOut == null) {
            onEngineError("未检测到 USB 声卡 2，请先用 OTG/Type-C 插入手机 B（也可以用下方模拟输入测试翻译）")
        }
        if (localOut != null && localOut.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER && deviceManager.isMediaVolumeZero()) {
            onEngineError("⚠️ 手机B扬声器媒体音量为 0（静音），您会听不到外商的中文翻译！请按侧边音量+键调大，或戴上蓝牙耳机")
        }

        val localOutLabel = deviceManager.describeDevice(localOut)

        running.set(true)
        usbPlayQueue.clear()
        localPlayQueue.clear()

        // Start playback worker threads (independent AudioTracks bound to USB Out & Local Out)
        startPlaybackThread("Play-USB", usbOut, usbPlayQueue, isUsb = true)
        startPlaybackThread("Play-Local", localOut, localPlayQueue, isUsb = false)

        if (loopbackOnly) {
            _telemetry.value = ChannelTelemetry(
                running = true,
                activeMode = "loopback",
                statusNote = "硬件原声直通测试中 | USB收:${deviceManager.describeDevice(usbIn)} → 我方听:$localOutLabel"
            )
            startLoopbackCapture(usbIn, localIn)
            return
        }

        if (cfg.duplexMode == DuplexMode.FULL_DUPLEX) {
            if (usbIn != null && isMediaTekSingleInputHal()) {
                Log.i(TAG, "MediaTek single-input HAL detected (${Build.HARDWARE}); auto-selecting PTT_ASSIST so USB capture stays exclusive")
                _telemetry.value = ChannelTelemetry(
                    running = true,
                    activeMode = "ptt_assist",
                    statusNote = "免提听外商 + 按住说中文（联发科芯片专用防抢麦模式）| USB收:${deviceManager.describeDevice(usbIn)} | 我方听:$localOutLabel"
                )
                onEngineError("已自动启用「免提听外商 + 按住下方绿色大按钮说中文」：避免本机联发科音频底层抢占 USB 声卡导致听不到外商")
                startTimeSlicedPttCapture(usbIn, localIn, localOutLabel)
            } else {
                val dualOk = startConcurrentDualCapture(usbIn, localIn, localOutLabel)
                if (dualOk) {
                    _telemetry.value = ChannelTelemetry(
                        running = true,
                        activeMode = "full_duplex",
                        statusNote = "全双工运行中 | USB收:${deviceManager.describeDevice(usbIn)} | 我方麦:${deviceManager.describeDevice(localIn)} | 我方听:$localOutLabel"
                    )
                } else {
                    // Automatic HAL fallback -> PTT_ASSIST so the user can still talk immediately!
                    _telemetry.value = ChannelTelemetry(
                        running = true,
                        activeMode = "ptt_assist",
                        statusNote = "兼容双工（单麦分时）| USB收:${deviceManager.describeDevice(usbIn)} | 我方听:$localOutLabel"
                    )
                    onEngineError("检测到当前手机系统限制同时开启两路麦克风，已自动切换为「免提听外商 + 按住下方大按钮说中文」兼容模式")
                    startTimeSlicedPttCapture(usbIn, localIn, localOutLabel)
                }
            }
        } else {
            _telemetry.value = ChannelTelemetry(
                running = true,
                activeMode = "ptt_assist",
                statusNote = "兼容双工（单麦分时）| USB收:${deviceManager.describeDevice(usbIn)} | 我方听:$localOutLabel"
            )
            startTimeSlicedPttCapture(usbIn, localIn, localOutLabel)
        }
    }

    fun stop() {
        pendingHotPlugTask?.cancel(false)
        pendingHotPlugTask = null
        running.set(false)
        pttPressed.set(false)
        btScoActive.set(false)
        oneShotScoOn.set(false)
        clearPlaybackQueues()
        synchronized(pttLock) { pttBuffer.clear() }
        for (t in threads) {
            t.interrupt()
        }
        for (t in threads) {
            runCatching { t.join(400) }
        }
        threads.clear()
        usbVad.reset()
        localVad.reset()
        deviceManager.configureCommunicationRouting(false)
        _telemetry.value = ChannelTelemetry(running = false, activeMode = "idle", statusNote = "已停止")
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(
        device: AudioDeviceInfo?,
        source: Int,
        sampleRate: Int = AudioCodec.SAMPLE_RATE,
    ): AudioRecord? {
        val frameSamples = sampleRate * 20 / 1000 // 20ms frame
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(frameSamples * 8)

        return try {
            val rec = AudioRecord.Builder()
                .setAudioSource(source)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .build()
            if (device != null) {
                rec.preferredDevice = device
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                null
            } else {
                rec
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Opens a USB AudioRecord at its native rate (48kHz / 44.1kHz -> Qualcomm hifi_input USB-only
     * MixPort) so it doesn't collide with primary_input / voip_tx on the phone's built-in mic.
     * Falls back cleanly to 16kHz if native rate init fails.
     */
    private fun openUsbAudioRecord(usbIn: AudioDeviceInfo?): Pair<AudioRecord, Int>? {
        val candidateRates = if (usbIn != null) {
            val devRates = usbIn.sampleRates
            buildList {
                if (devRates.isEmpty() || 48000 in devRates) add(48000)
                if (44100 in devRates) add(44100)
                add(AudioCodec.SAMPLE_RATE)
            }.distinct()
        } else {
            listOf(AudioCodec.SAMPLE_RATE)
        }
        val sources = listOf(MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.MIC)
        for (rate in candidateRates) {
            for (src in sources) {
                val r = createAudioRecord(usbIn, src, rate)
                if (r != null) return r to rate
            }
        }
        return null
    }

    private fun startConcurrentDualCapture(
        usbIn: AudioDeviceInfo?,
        localIn: AudioDeviceInfo?,
        localOutLabel: String,
    ): Boolean {
        val usbPair = openUsbAudioRecord(usbIn)
        val usbRec = usbPair?.first
        val usbRate = usbPair?.second ?: AudioCodec.SAMPLE_RATE

        // Use VOICE_COMMUNICATION (voip_tx MixPort) for Local Mic so Android opens a SECOND
        // independent Input thread (Built-In Mic / BT SCO) instead of merging both MIC tracks
        // onto primary_input (USB_HEADSET) when maxOpenCount == 1!
        val localRec = createAudioRecord(localIn, MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            ?: createAudioRecord(localIn, MediaRecorder.AudioSource.VOICE_RECOGNITION)
            ?: createAudioRecord(localIn, MediaRecorder.AudioSource.MIC)

        if (usbRec == null || localRec == null) {
            runCatching { usbRec?.release() }
            runCatching { localRec?.release() }
            return false
        }

        try {
            usbRec.startRecording()
            localRec.startRecording()
            if (usbRec.recordingState != AudioRecord.RECORDSTATE_RECORDING ||
                localRec.recordingState != AudioRecord.RECORDSTATE_RECORDING
            ) {
                runCatching { usbRec.stop(); usbRec.release() }
                runCatching { localRec.stop(); localRec.release() }
                return false
            }
        } catch (_: Throwable) {
            runCatching { usbRec.release() }
            runCatching { localRec.release() }
            return false
        }

        // Thread 1: USB Mic -> A_to_B VAD
        val tUsb = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            val usbFrameSamples = usbRate * 20 / 1000
            val buf = ShortArray(usbFrameSamples)
            var framesRead = 0
            var zeroFrames = 0
            var routeChecked = false
            var zeroWarned = false
            var windowPeakDb = -60f
            try {
                while (running.get()) {
                    val n = usbRec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    framesRead++
                    val raw = if (n == buf.size) buf.copyOf() else buf.copyOf(n)

                    var allZero = true
                    for (s in raw) {
                        if (s.toInt() != 0) {
                            allZero = false
                            break
                        }
                    }
                    if (allZero) zeroFrames++ else zeroFrames = 0

                    if (!routeChecked && framesRead >= 12) {
                        routeChecked = true
                        val actualUsb = runCatching { usbRec.routedDevice }.getOrNull()
                        val actualLocal = runCatching { localRec.routedDevice }.getOrNull()
                        val usbSilenced = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            runCatching { usbRec.activeRecordingConfiguration?.isClientSilenced == true }.getOrDefault(false)
                        } else false
                        val localSilenced = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            runCatching { localRec.activeRecordingConfiguration?.isClientSilenced == true }.getOrDefault(false)
                        } else false
                        val rateTag = "${usbRate / 1000}k"
                        val note = "全双工 | USB收:${deviceManager.describeDevice(actualUsb ?: usbIn)}($rateTag) | 我方麦:${deviceManager.describeDevice(actualLocal ?: localIn)} | 我方听:$localOutLabel"
                        _telemetry.value = _telemetry.value.copy(statusNote = note)
                        Log.i(
                            TAG,
                            "DualCapture active: usb=${deviceManager.describeDevice(actualUsb)}(rate=$usbRate,sil=$usbSilenced) " +
                                "local=${deviceManager.describeDevice(actualLocal)}(sil=$localSilenced) localOut=$localOutLabel"
                        )
                        if (usbSilenced) {
                            onError?.invoke("⚠️ 系统静音了 USB 声卡并发录音！请到「设置」将双工模式改为「兼容双工（免提听外商 + 按住说中文）」")
                        } else if (usbIn != null && actualUsb != null && !deviceManager.isUsbDevice(actualUsb)) {
                            onError?.invoke("⚠️ 系统把 USB 收音强行切回了「${deviceManager.describeDevice(actualUsb)}」！请到「设置」改用「兼容双工（单麦分时）」模式")
                        } else if (usbIn != null && actualLocal != null && deviceManager.isUsbDevice(actualLocal)) {
                            onError?.invoke("⚠️ 系统把我方麦克风也合并到了 USB 声卡！若我方说话无反应，请到「设置」改用「兼容双工（单麦分时）」模式")
                        }
                    }
                    if (!zeroWarned && zeroFrames >= 120) { // ~2.4s continuous exact digital zeros
                        zeroWarned = true
                        Log.w(TAG, "Cap-USB saw 120 consecutive exact-zero frames!")
                        onError?.invoke("⚠️ USB 声卡输入持续全零无信号：请检查 ①线（声卡1耳机孔→声卡2麦克风孔）是否插紧、手机A通话音量是否打开")
                    }

                    val frame = if (usbRate != AudioCodec.SAMPLE_RATE) {
                        AudioCodec.resamplePcm16(raw, usbRate, AudioCodec.SAMPLE_RATE)
                    } else raw
                    val clip = AudioCodec.applyGainInPlace(frame, settings.usbInputGain)
                    val db = AudioCodec.computeDbfs(frame)
                    if (db > windowPeakDb) windowPeakDb = db
                    if (framesRead % 100 == 0) {
                        if (windowPeakDb > -48f) {
                            Log.i(TAG, "Cap-USB 2s peak=${"%.1f".format(windowPeakDb)}dB playing=${usbPlayingFlag.get()}")
                        }
                        windowPeakDb = -60f
                    }
                    _telemetry.value = _telemetry.value.copy(usbInDb = db, usbInClip = clip)
                    if (!usbMuted.get()) {
                        val seg = usbVad.processFrame(frame, peerIsPlaying = usbPlayingFlag.get())
                        if (seg != null) {
                            Log.i(TAG, "VAD emit A_to_B dur=${seg.durationMs}ms dbfs=${"%.1f".format(AudioCodec.computeDbfs(seg.pcm))}")
                            onUsbUtterance?.invoke(seg)
                        }
                    }
                }
            } finally {
                runCatching { usbRec.stop() }
                runCatching { usbRec.release() }
            }
        }, "Cap-USB")

        // Thread 2: Local Mic -> B_to_A VAD (or PTT override if pressed)
        val tLocal = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            val buf = ShortArray(320)
            var framesRead = 0
            var windowPeakDb = -60f
            try {
                while (running.get()) {
                    val n = localRec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    framesRead++
                    val frame = if (n == buf.size) buf.copyOf() else buf.copyOf(n)
                    val clip = AudioCodec.applyGainInPlace(frame, settings.localInputGain)
                    val db = AudioCodec.computeDbfs(frame)
                    if (db > windowPeakDb) windowPeakDb = db
                    if (framesRead % 100 == 0) {
                        if (windowPeakDb > -48f) {
                            Log.i(TAG, "Cap-Local 2s peak=${"%.1f".format(windowPeakDb)}dB playing=${localPlayingFlag.get()}")
                        }
                        windowPeakDb = -60f
                    }
                    _telemetry.value = _telemetry.value.copy(localInDb = db, localInClip = clip)
                    if (pttPressed.get()) {
                        synchronized(pttLock) { pttBuffer.add(frame) }
                    } else if (!localMuted.get()) {
                        val seg = localVad.processFrame(frame, peerIsPlaying = localPlayingFlag.get())
                        if (seg != null) {
                            Log.i(TAG, "VAD emit B_to_A dur=${seg.durationMs}ms dbfs=${"%.1f".format(AudioCodec.computeDbfs(seg.pcm))}")
                            onLocalUtterance?.invoke(seg)
                        }
                    }
                }
            } finally {
                runCatching { localRec.stop() }
                runCatching { localRec.release() }
            }
        }, "Cap-Local")

        threads.add(tUsb)
        threads.add(tLocal)
        tUsb.start()
        tLocal.start()
        return true
    }

    /**
     * Single-active-recorder time-sliced duplex:
     * Continuously records USB (Phone A) hands-free; the instant user holds PTT button,
     * swaps AudioRecord cleanly to Local Mic (Phone B / Bluetooth), then resumes USB on release.
     */
    private fun startTimeSlicedPttCapture(
        usbIn: AudioDeviceInfo?,
        localIn: AudioDeviceInfo?,
        localOutLabel: String,
    ) {
        val t = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            var currentIsLocal = false
            var rec: AudioRecord? = null
            var currentRate = AudioCodec.SAMPLE_RATE
            var buf = ShortArray(320)

            var usbFrames = 0
            var usbZeroFrames = 0
            var usbZeroWarned = false
            var windowPeakDb = -60f

            fun openRecorder(forLocal: Boolean) {
                runCatching { rec?.stop() }
                runCatching { rec?.release() }
                rec = null
                // Brief settle window so MediaTek AudioALSAStreamManager finishes closing the
                // previous capture handler (USB <-> Built-In Mic) before opening the next one.
                runCatching { Thread.sleep(25) }
                if (forLocal) {
                    rec = if (btScoActive.get()) {
                        createAudioRecord(localIn, MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                            ?: createAudioRecord(localIn, MediaRecorder.AudioSource.MIC)
                    } else {
                        createAudioRecord(localIn, MediaRecorder.AudioSource.MIC)
                            ?: createAudioRecord(localIn, MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    }
                    currentRate = AudioCodec.SAMPLE_RATE
                } else {
                    val pair = openUsbAudioRecord(usbIn)
                    rec = pair?.first
                    currentRate = pair?.second ?: AudioCodec.SAMPLE_RATE
                }
                buf = ShortArray(currentRate * 20 / 1000)
                runCatching { rec?.startRecording() }
                currentIsLocal = forLocal
                val activeDev = runCatching { rec?.routedDevice }.getOrNull() ?: if (forLocal) localIn else usbIn
                val modeTag = if (forLocal) "按住说中文" else "免提收外商(${currentRate / 1000}k)"
                Log.i(
                    TAG,
                    "PTT-Duplex switched -> forLocal=$forLocal dev=${deviceManager.describeDevice(activeDev)} " +
                        "rate=$currentRate localOut=$localOutLabel"
                )
                _telemetry.value = _telemetry.value.copy(
                    statusNote = "免提听外商+按住说中文($modeTag) | 当前麦:${deviceManager.describeDevice(activeDev)} | 我方听:$localOutLabel"
                )
            }

            try {
                openRecorder(forLocal = false)
                while (running.get()) {
                    val wantLocal = pttPressed.get()
                    if (wantLocal != currentIsLocal) {
                        if (!wantLocal) {
                            // Returning to USB listening
                            usbVad.reset()
                        } else {
                            // Flush any pending client speech segment before switching
                            usbVad.forceFlush()?.let { seg ->
                                Log.i(TAG, "VAD flush A_to_B dur=${seg.durationMs}ms dbfs=${"%.1f".format(AudioCodec.computeDbfs(seg.pcm))}")
                                onUsbUtterance?.invoke(seg)
                            }
                            synchronized(pttLock) { pttBuffer.clear() }
                        }
                        openRecorder(forLocal = wantLocal)
                    }

                    val r = rec
                    if (r == null) {
                        Thread.sleep(40)
                        continue
                    }
                    val n = r.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    val raw = if (n == buf.size) buf.copyOf() else buf.copyOf(n)
                    val frame = if (currentRate != AudioCodec.SAMPLE_RATE) {
                        AudioCodec.resamplePcm16(raw, currentRate, AudioCodec.SAMPLE_RATE)
                    } else raw

                    if (currentIsLocal) {
                        val clip = AudioCodec.applyGainInPlace(frame, settings.localInputGain)
                        val db = AudioCodec.computeDbfs(frame)
                        _telemetry.value = _telemetry.value.copy(localInDb = db, localInClip = clip, usbInDb = -60f)
                        synchronized(pttLock) { pttBuffer.add(frame) }
                    } else {
                        usbFrames++
                        var allZero = true
                        for (s in raw) {
                            if (s.toInt() != 0) {
                                allZero = false
                                break
                            }
                        }
                        if (allZero) usbZeroFrames++ else usbZeroFrames = 0
                        if (!usbZeroWarned && usbZeroFrames >= 120) {
                            usbZeroWarned = true
                            Log.w(TAG, "Cap-USB(PTT) saw 120 consecutive exact-zero frames!")
                            onError?.invoke("⚠️ USB 声卡输入持续全零无信号：请检查 ①线（声卡1耳机孔→声卡2麦克风孔）是否插紧、手机A通话音量是否打开")
                        }
                        val clip = AudioCodec.applyGainInPlace(frame, settings.usbInputGain)
                        val db = AudioCodec.computeDbfs(frame)
                        if (db > windowPeakDb) windowPeakDb = db
                        if (usbFrames % 100 == 0) {
                            if (windowPeakDb > -48f) {
                                Log.i(TAG, "Cap-USB(PTT) 2s peak=${"%.1f".format(windowPeakDb)}dB playing=${usbPlayingFlag.get()}")
                            }
                            windowPeakDb = -60f
                        }
                        _telemetry.value = _telemetry.value.copy(usbInDb = db, usbInClip = clip, localInDb = -60f)
                        if (!usbMuted.get()) {
                            val seg = usbVad.processFrame(frame, peerIsPlaying = usbPlayingFlag.get())
                            if (seg != null) {
                                Log.i(TAG, "VAD emit A_to_B dur=${seg.durationMs}ms dbfs=${"%.1f".format(AudioCodec.computeDbfs(seg.pcm))}")
                                onUsbUtterance?.invoke(seg)
                            }
                        }
                    }
                }
            } finally {
                runCatching { rec?.stop() }
                runCatching { rec?.release() }
            }
        }, "Cap-PTT-Duplex")

        threads.add(t)
        t.start()
    }

    private fun startLoopbackCapture(usbIn: AudioDeviceInfo?, localIn: AudioDeviceInfo?) {
        val usbPair = openUsbAudioRecord(usbIn)
        val usbRec = usbPair?.first
        val usbRate = usbPair?.second ?: AudioCodec.SAMPLE_RATE
        // On MediaTek single-input HAL, opening localRec would hijack usbRec onto Built-In Mic,
        // so loopback focuses exclusively on verifying Line 1 (Phone A -> USB In -> Local Speaker).
        val localRec = if (usbRec != null && isMediaTekSingleInputHal()) {
            null
        } else {
            createAudioRecord(localIn, MediaRecorder.AudioSource.MIC)
        }

        if (usbRec != null) {
            runCatching { usbRec.startRecording() }
            val t = Thread({
                val buf = ShortArray(usbRate * 20 / 1000)
                try {
                    while (running.get()) {
                        val n = usbRec.read(buf, 0, buf.size)
                        if (n <= 0) continue
                        val raw = buf.copyOf(n)
                        val frame = if (usbRate != AudioCodec.SAMPLE_RATE) {
                            AudioCodec.resamplePcm16(raw, usbRate, AudioCodec.SAMPLE_RATE)
                        } else raw
                        val clip = AudioCodec.applyGainInPlace(frame, settings.usbInputGain)
                        _telemetry.value = _telemetry.value.copy(usbInDb = AudioCodec.computeDbfs(frame), usbInClip = clip)
                        enqueuePlaybackToLocal(frame)
                    }
                } finally {
                    runCatching { usbRec.stop(); usbRec.release() }
                }
            }, "Loop-USB")
            threads.add(t)
            t.start()
        }

        if (localRec != null && localRec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            val started = runCatching {
                localRec.startRecording()
                localRec.recordingState == AudioRecord.RECORDSTATE_RECORDING
            }.getOrDefault(false)
            if (started) {
                val t = Thread({
                    val buf = ShortArray(320)
                    try {
                        while (running.get()) {
                            val n = localRec.read(buf, 0, buf.size)
                            if (n <= 0) continue
                            val frame = buf.copyOf(n)
                            val clip = AudioCodec.applyGainInPlace(frame, settings.localInputGain)
                            _telemetry.value = _telemetry.value.copy(localInDb = AudioCodec.computeDbfs(frame), localInClip = clip)
                            enqueuePlaybackToUsb(frame)
                        }
                    } finally {
                        runCatching { localRec.stop(); localRec.release() }
                    }
                }, "Loop-Local")
                threads.add(t)
                t.start()
            } else {
                runCatching { localRec.release() }
            }
        }
    }

    private fun startPlaybackThread(
        name: String,
        device: AudioDeviceInfo?,
        queue: LinkedBlockingQueue<ShortArray>,
        isUsb: Boolean,
    ) {
        val t = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            val useScoTrack = !isUsb && btScoActive.get() && device?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            val useNative48kStereo = (isUsb && device != null && deviceManager.isUsbDevice(device)) ||
                (!isUsb && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !useScoTrack)
            val trackRate = if (useNative48kStereo) 48000 else AudioCodec.SAMPLE_RATE
            val channelMask = if (useNative48kStereo) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val usage = if (useScoTrack) {
                AudioAttributes.USAGE_VOICE_COMMUNICATION
            } else {
                AudioAttributes.USAGE_MEDIA
            }

            val minBuf = AudioTrack.getMinBufferSize(
                trackRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(if (useNative48kStereo) 19200 else 3200)

            val trackBuilder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(trackRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
            // Put Play-Local on FAST/LOW_LATENCY output thread (AudioOut_1D) while Play-USB uses
            // DEEP_BUFFER/USB thread (AudioOut_15) so the two output routes NEVER share or steal each other!
            if (!isUsb && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                usage == AudioAttributes.USAGE_MEDIA
            ) {
                trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            val track = trackBuilder.build()

            var active = false
            try {
                if (device != null) track.preferredDevice = device
                while (running.get()) {
                    val chunk = try {
                        queue.poll(220, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        break
                    }
                    if (chunk == null) {
                        if (active) {
                            // Pause idle track so Play-USB and Play-Local stay completely decoupled
                            runCatching {
                                track.pause()
                                track.flush()
                            }
                            active = false
                        }
                        if (isUsb) {
                            usbPlayingFlag.set(false)
                            _telemetry.value = _telemetry.value.copy(usbPlaying = false, usbOutDb = -60f, usbOutClip = false)
                        } else {
                            localPlayingFlag.set(false)
                            _telemetry.value = _telemetry.value.copy(localPlaying = false, localOutDb = -60f, localOutClip = false)
                        }
                        continue
                    }

                    if (!active) {
                        if (device != null) track.preferredDevice = device
                        track.play()
                        active = true
                        val routed = runCatching { track.routedDevice }.getOrNull()
                        Log.i(
                            TAG,
                            "$name play -> pref=${deviceManager.describeDevice(device)} " +
                                "routed=${deviceManager.describeDevice(routed)} rate=$trackRate usage=$usage"
                        )
                    }

                    val copy = chunk.copyOf()
                    val gain = if (isUsb) settings.usbOutputGain else settings.localOutputGain
                    val clip = AudioCodec.applyGainInPlace(copy, gain)
                    val db = AudioCodec.computeDbfs(copy)

                    if (isUsb) {
                        usbPlayingFlag.set(true)
                        _telemetry.value = _telemetry.value.copy(usbPlaying = true, usbOutDb = db, usbOutClip = clip)
                    } else {
                        localPlayingFlag.set(true)
                        _telemetry.value = _telemetry.value.copy(localPlaying = true, localOutDb = db, localOutClip = clip)
                    }

                    val outPcm = if (useNative48kStereo) {
                        AudioCodec.monoToStereoPcm16(AudioCodec.resamplePcm16(copy, AudioCodec.SAMPLE_RATE, 48000))
                    } else {
                        copy
                    }
                    val writeSlice = if (useNative48kStereo) 9600 else 1600
                    var offset = 0
                    while (offset < outPcm.size && running.get()) {
                        val slice = minOf(writeSlice, outPcm.size - offset)
                        val written = track.write(outPcm, offset, slice)
                        if (written <= 0) break
                        offset += written
                    }
                }
            } finally {
                if (isUsb) usbPlayingFlag.set(false) else localPlayingFlag.set(false)
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }, name)

        threads.add(t)
        t.start()
    }
}
