package com.trade.whatsapptranslator.core

import android.content.Context
import android.content.SharedPreferences

enum class DuplexMode(val label: String) {
    FULL_DUPLEX("全双工并发（自动兜底兼容）"),
    PTT_ASSIST("免提听外商 + 按住说中文（全机型兼容）")
}

data class EngineSettings(
    val asrProvider: String = "local_sensevoice", // local_sensevoice | siliconflow | dashscope | openai_compat | demo
    val asrBaseUrl: String = "https://api.siliconflow.cn/v1",
    val asrApiKey: String = "",
    val asrModel: String = "FunAudioLLM/SenseVoiceSmall",

    val llmProvider: String = "deepseek", // deepseek | openai_compat | demo
    val llmBaseUrl: String = "https://api.deepseek.com/v1",
    val llmApiKey: String = "",
    val llmModel: String = "deepseek-flash",

    val ttsProvider: String = "edge_tts", // edge_tts | android_tts | siliconflow_tts | openai_compat | demo
    val ttsBaseUrl: String = "https://api.openai.com/v1",
    val ttsApiKey: String = "",
    val ttsModel: String = "tts-1",
    val ttsVoiceZh: String = "zh-CN-XiaoxiaoNeural",
    val ttsVoiceEn: String = "en-US-AriaNeural",
    val ttsRate: String = "+15%",
)

data class AudioSettings(
    val usbInputDeviceId: Int = -1,    // -1 = auto-detect USB mic
    val usbOutputDeviceId: Int = -1,   // -1 = auto-detect USB headphone
    val localInputDeviceId: Int = -1,  // -1 = auto-detect Bluetooth / Built-in mic
    val localOutputDeviceId: Int = -1, // -1 = auto-detect Bluetooth / Earpiece / Speaker
    val usbInputGain: Float = 2.5f,
    val usbOutputGain: Float = 0.70f,  // Clear line-level TTS output into Phone A mic without clipping
    val localInputGain: Float = 1.0f,
    val localOutputGain: Float = 1.60f,
    val useBluetoothSco: Boolean = true, // true = 自动优先蓝牙耳机，未连接时自动手机外放
    val duplexMode: DuplexMode = DuplexMode.FULL_DUPLEX,
    val vadEnergyThreshold: Float = 0.015f,
    val vadDuckingMultiplier: Float = 2.5f,
    val vadSilenceMs: Int = 260,
    val vadMinSpeechMs: Int = 240,
    val vadMaxSpeechMs: Int = 10000,
    val vadPreRollMs: Int = 160,
)

data class ChannelSettings(
    val clientLang: String = "en", // Phone A (外商)
    val myLang: String = "zh",     // Phone B (我方)
    val activeProfileId: Long = 1L,
    val contextTurns: Int = 4,
    val recordClips: Boolean = true,
)

class AppSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("trade_translator_prefs", Context.MODE_PRIVATE)

    fun loadEngines(): EngineSettings = EngineSettings(
        asrProvider = prefs.getString("asr_provider", "local_sensevoice") ?: "local_sensevoice",
        asrBaseUrl = prefs.getString("asr_base_url", "https://api.siliconflow.cn/v1") ?: "https://api.siliconflow.cn/v1",
        asrApiKey = prefs.getString("asr_api_key", "") ?: "",
        asrModel = prefs.getString("asr_model", "FunAudioLLM/SenseVoiceSmall") ?: "FunAudioLLM/SenseVoiceSmall",

        llmProvider = prefs.getString("llm_provider", "deepseek") ?: "deepseek",
        llmBaseUrl = prefs.getString("llm_base_url", "https://api.deepseek.com/v1") ?: "https://api.deepseek.com/v1",
        llmApiKey = prefs.getString("llm_api_key", "") ?: "",
        llmModel = prefs.getString("llm_model", "deepseek-flash") ?: "deepseek-flash",

        ttsProvider = prefs.getString("tts_provider", "edge_tts") ?: "edge_tts",
        ttsBaseUrl = prefs.getString("tts_base_url", "https://api.openai.com/v1") ?: "https://api.openai.com/v1",
        ttsApiKey = prefs.getString("tts_api_key", "") ?: "",
        ttsModel = prefs.getString("tts_model", "tts-1") ?: "tts-1",
        ttsVoiceZh = prefs.getString("tts_voice_zh", "zh-CN-XiaoxiaoNeural") ?: "zh-CN-XiaoxiaoNeural",
        ttsVoiceEn = prefs.getString("tts_voice_en", "en-US-AriaNeural") ?: "en-US-AriaNeural",
        ttsRate = prefs.getString("tts_rate", "+15%") ?: "+15%",
    )

    fun saveEngines(s: EngineSettings) {
        prefs.edit()
            .putString("asr_provider", s.asrProvider)
            .putString("asr_base_url", s.asrBaseUrl)
            .putString("asr_api_key", s.asrApiKey)
            .putString("asr_model", s.asrModel)
            .putString("llm_provider", s.llmProvider)
            .putString("llm_base_url", s.llmBaseUrl)
            .putString("llm_api_key", s.llmApiKey)
            .putString("llm_model", s.llmModel)
            .putString("tts_provider", s.ttsProvider)
            .putString("tts_base_url", s.ttsBaseUrl)
            .putString("tts_api_key", s.ttsApiKey)
            .putString("tts_model", s.ttsModel)
            .putString("tts_voice_zh", s.ttsVoiceZh)
            .putString("tts_voice_en", s.ttsVoiceEn)
            .putString("tts_rate", s.ttsRate)
            .apply()
    }

    fun loadAudio(): AudioSettings {
        if (!prefs.getBoolean("audio_gain_migrated_v2", false)) {
            val oldUsbIn = prefs.getFloat("usb_in_gain", 2.5f)
            val oldUsbOut = prefs.getFloat("usb_out_gain", 0.70f)
            val ed = prefs.edit().putBoolean("audio_gain_migrated_v2", true)
            if (oldUsbIn <= 1.05f) ed.putFloat("usb_in_gain", 2.5f)
            if (oldUsbOut <= 0.30f) ed.putFloat("usb_out_gain", 0.70f)
            ed.apply()
        }
        if (!prefs.getBoolean("audio_gain_migrated_v3", false)) {
            val oldLocalOut = prefs.getFloat("local_out_gain", 1.60f)
            val ed = prefs.edit().putBoolean("audio_gain_migrated_v3", true)
            if (oldLocalOut <= 0.95f) ed.putFloat("local_out_gain", 1.60f)
            ed.apply()
        }
        if (!prefs.getBoolean("bt_auto_migrated_v1", false)) {
            prefs.edit()
                .putBoolean("bt_auto_migrated_v1", true)
                .putBoolean("use_bt_sco", true)
                .apply()
        }
        val modeName = prefs.getString("duplex_mode", DuplexMode.FULL_DUPLEX.name) ?: DuplexMode.FULL_DUPLEX.name
        val mode = runCatching { DuplexMode.valueOf(modeName) }.getOrDefault(DuplexMode.FULL_DUPLEX)
        return AudioSettings(
            usbInputDeviceId = prefs.getInt("usb_in_id", -1),
            usbOutputDeviceId = prefs.getInt("usb_out_id", -1),
            localInputDeviceId = prefs.getInt("local_in_id", -1),
            localOutputDeviceId = prefs.getInt("local_out_id", -1),
            usbInputGain = prefs.getFloat("usb_in_gain", 2.5f),
            usbOutputGain = prefs.getFloat("usb_out_gain", 0.70f),
            localInputGain = prefs.getFloat("local_in_gain", 1.0f),
            localOutputGain = prefs.getFloat("local_out_gain", 1.60f),
            useBluetoothSco = prefs.getBoolean("use_bt_sco", true),
            duplexMode = mode,
            vadEnergyThreshold = prefs.getFloat("vad_th", 0.015f),
            vadDuckingMultiplier = prefs.getFloat("vad_duck", 2.5f),
            vadSilenceMs = prefs.getInt("vad_sil", 260),
            vadMinSpeechMs = prefs.getInt("vad_min", 240),
            vadMaxSpeechMs = prefs.getInt("vad_max", 10000),
            vadPreRollMs = prefs.getInt("vad_pre", 160),
        )
    }

    fun saveAudio(s: AudioSettings) {
        prefs.edit()
            .putInt("usb_in_id", s.usbInputDeviceId)
            .putInt("usb_out_id", s.usbOutputDeviceId)
            .putInt("local_in_id", s.localInputDeviceId)
            .putInt("local_out_id", s.localOutputDeviceId)
            .putFloat("usb_in_gain", s.usbInputGain)
            .putFloat("usb_out_gain", s.usbOutputGain)
            .putFloat("local_in_gain", s.localInputGain)
            .putFloat("local_out_gain", s.localOutputGain)
            .putBoolean("use_bt_sco", s.useBluetoothSco)
            .putString("duplex_mode", s.duplexMode.name)
            .putFloat("vad_th", s.vadEnergyThreshold)
            .putFloat("vad_duck", s.vadDuckingMultiplier)
            .putInt("vad_sil", s.vadSilenceMs)
            .putInt("vad_min", s.vadMinSpeechMs)
            .putInt("vad_max", s.vadMaxSpeechMs)
            .putInt("vad_pre", s.vadPreRollMs)
            .apply()
    }

    fun loadChannels(): ChannelSettings = ChannelSettings(
        clientLang = prefs.getString("client_lang", "en") ?: "en",
        myLang = prefs.getString("my_lang", "zh") ?: "zh",
        activeProfileId = prefs.getLong("active_profile_id", 1L),
        contextTurns = prefs.getInt("context_turns", 4),
        recordClips = prefs.getBoolean("record_clips", true),
    )

    fun saveChannels(s: ChannelSettings) {
        prefs.edit()
            .putString("client_lang", s.clientLang)
            .putString("my_lang", s.myLang)
            .putLong("active_profile_id", s.activeProfileId)
            .putInt("context_turns", s.contextTurns)
            .putBoolean("record_clips", s.recordClips)
            .apply()
    }
}
