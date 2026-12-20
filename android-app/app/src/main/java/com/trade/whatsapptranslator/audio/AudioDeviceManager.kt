package com.trade.whatsapptranslator.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

data class AudioDeviceItem(
    val id: Int,
    val name: String,
    val type: Int,
    val typeLabel: String,
    val isUsb: Boolean,
    val isBluetooth: Boolean,
    val info: AudioDeviceInfo,
)

data class AudioDeviceSnapshot(
    val inputs: List<AudioDeviceItem> = emptyList(),
    val outputs: List<AudioDeviceItem> = emptyList(),
    val hasUsbInput: Boolean = false,
    val hasUsbOutput: Boolean = false,
    val hasBluetooth: Boolean = false,
)

class AudioDeviceManager(context: Context) {
    val audioManager: AudioManager =
        context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val _snapshot = MutableStateFlow(AudioDeviceSnapshot())
    val snapshot: StateFlow<AudioDeviceSnapshot> = _snapshot

    @Volatile
    var onBluetoothAvailabilityChanged: ((Boolean) -> Unit)? = null
    @Volatile
    private var lastHasBluetooth: Boolean? = null

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refresh()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refresh()
        }
    }

    init {
        audioManager.registerAudioDeviceCallback(callback, null)
        refresh()
    }

    fun refresh(): AudioDeviceSnapshot {
        val ins = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).map { toItem(it) }
            .filter { it.type != AudioDeviceInfo.TYPE_TELEPHONY }
        val outs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { toItem(it) }
            .filter { it.type != AudioDeviceInfo.TYPE_TELEPHONY }

        val hasBt = ins.any { it.isBluetooth } || outs.any { it.isBluetooth }
        val snap = AudioDeviceSnapshot(
            inputs = ins,
            outputs = outs,
            hasUsbInput = ins.any { it.isUsb },
            hasUsbOutput = outs.any { it.isUsb },
            hasBluetooth = hasBt,
        )
        _snapshot.value = snap
        val prevBt = lastHasBluetooth
        lastHasBluetooth = hasBt
        if (prevBt != null && prevBt != hasBt) {
            onBluetoothAvailabilityChanged?.invoke(hasBt)
        }
        return snap
    }

    fun hasBluetoothHeadset(): Boolean = refresh().outputs.any { it.isBluetooth }

    fun resolveUsbInput(preferredId: Int): AudioDeviceInfo? {
        val ins = refresh().inputs
        if (preferredId > 0) ins.find { it.id == preferredId }?.let { return it.info }
        return ins.firstOrNull { it.isUsb }?.info
    }

    fun resolveUsbOutput(preferredId: Int): AudioDeviceInfo? {
        val outs = refresh().outputs
        if (preferredId > 0) outs.find { it.id == preferredId }?.let { return it.info }
        return outs.firstOrNull { it.isUsb }?.info
    }

    fun resolveLocalInput(preferredId: Int, preferBluetooth: Boolean): AudioDeviceInfo? {
        val ins = refresh().inputs
        if (preferredId > 0) ins.find { it.id == preferredId }?.let { return it.info }
        if (preferBluetooth) {
            ins.firstOrNull { it.isBluetooth }?.let { return it.info }
        }
        return ins.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }?.info
            ?: ins.firstOrNull { !it.isUsb }?.info
    }

    fun resolveLocalOutput(preferredId: Int, preferBluetooth: Boolean): AudioDeviceInfo? {
        val outs = refresh().outputs
        if (preferredId > 0) outs.find { it.id == preferredId }?.let { return it.info }
        if (preferBluetooth) {
            outs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }?.let { return it.info }
            outs.firstOrNull { it.isBluetooth }?.let { return it.info }
        } else {
            // When Bluetooth SCO mic mode is off, ONLY auto-pick A2DP / BLE headset (never BT_SCO,
            // because ColorOS disables A2DP when USB audio is plugged in and USAGE_MEDIA cannot play
            // to an inactive BT_SCO route — falling back cleanly to phone speaker instead).
            outs.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && it.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
            }?.let { return it.info }
        }
        return outs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.info
            ?: outs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }?.info
            ?: outs.firstOrNull { !it.isUsb && it.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO }?.info
            ?: outs.firstOrNull { !it.isUsb }?.info
    }

    fun isUsbDevice(info: AudioDeviceInfo?): Boolean {
        if (info == null) return false
        return info.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            info.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            info.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
    }

    fun describeDevice(info: AudioDeviceInfo?): String {
        if (info == null) return "未检测到"
        val item = toItem(info)
        val prod = info.productName?.toString()?.trim().orEmpty()
        return if (prod.isNotEmpty() && prod != item.typeLabel) "${item.typeLabel}(${prod.take(18)})" else item.typeLabel
    }

    fun isMediaVolumeZero(): Boolean {
        return runCatching { audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) == 0 }.getOrDefault(false)
    }

    /**
     * Enables BT SCO / BLE communication routing ONLY when requested AND a Bluetooth
     * communication headset is actually connected; otherwise resets to MODE_NORMAL so
     * Phone B's built-in speaker/mic work cleanly without getting stuck in call mode.
     *
     * @return true if Bluetooth communication routing (SCO/BLE) is now active.
     */
    @Suppress("DEPRECATION")
    fun configureCommunicationRouting(enableBluetoothSco: Boolean): Boolean {
        if (enableBluetoothSco) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val bt = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
                if (bt != null) {
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    val ok = runCatching { audioManager.setCommunicationDevice(bt) }.getOrDefault(false)
                    if (ok) return true
                }
            } else if (hasBluetoothHeadset()) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                audioManager.startBluetoothSco()
                audioManager.isBluetoothScoOn = true
                return true
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { audioManager.clearCommunicationDevice() }
        } else {
            runCatching {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
            }
        }
        audioManager.mode = AudioManager.MODE_NORMAL
        return false
    }

    suspend fun playTestTone(device: AudioDeviceInfo?, freqHz: Double, gain: Float) = withContext(Dispatchers.IO) {
        val useBtSco = device?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        val activatedSco = if (useBtSco) configureCommunicationRouting(true) else false
        val tone = AudioCodec.generateTonePcm16(freqHz = freqHz, durationSec = 0.25, amplitude = 0.65)
        AudioCodec.applyGainInPlace(tone, gain)
        val gap = ShortArray(AudioCodec.SAMPLE_RATE / 8)
        val full = ShortArray(tone.size * 2 + gap.size)
        System.arraycopy(tone, 0, full, 0, tone.size)
        System.arraycopy(tone, 0, full, tone.size + gap.size, tone.size)

        val minBuf = AudioTrack.getMinBufferSize(
            AudioCodec.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(full.size * 2)

        val usage = if (activatedSco) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(AudioCodec.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()

        try {
            if (device != null) track.preferredDevice = device
            track.write(full, 0, full.size)
            track.play()
            Thread.sleep((full.size * 1000L / AudioCodec.SAMPLE_RATE) + 180L)
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
            if (activatedSco) configureCommunicationRouting(false)
        }
    }

    private fun toItem(info: AudioDeviceInfo): AudioDeviceItem {
        val isUsb = info.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            info.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            info.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
        val isBt = info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            info.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && info.type == AudioDeviceInfo.TYPE_BLE_HEADSET)
        val typeLabel = when (info.type) {
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB声卡"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙通话耳机"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "蓝牙音频"
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "手机内置麦克风"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "手机扬声器"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "手机听筒"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳麦"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有线耳机"
            else -> "音频设备(${info.type})"
        }
        val product = info.productName?.toString()?.takeIf { it.isNotBlank() } ?: typeLabel
        return AudioDeviceItem(
            id = info.id,
            name = "$typeLabel · $product (#${info.id})",
            type = info.type,
            typeLabel = typeLabel,
            isUsb = isUsb,
            isBluetooth = isBt,
            info = info,
        )
    }
}
