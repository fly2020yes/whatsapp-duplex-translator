package com.trade.whatsapptranslator.engines

import android.content.Context
import android.util.Base64
import com.trade.whatsapptranslator.audio.AudioCodec
import com.trade.whatsapptranslator.core.EngineSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

interface AsrEngine {
    suspend fun transcribe(pcm: ShortArray, sampleRate: Int, language: String, hotwordPrompt: String): String
    suspend fun warmup() {}
}

private val SENSEVOICE_TAG_REGEX = Regex("<\\|[^|>]+\\|>")
private val EMOJI_SYMBOL_REGEX = Regex("[\\p{So}\\p{Cs}\\uFE0F\\u200D]+")

internal fun cleanAsrText(raw: String): String =
    SENSEVOICE_TAG_REGEX.replace(raw, "")
        .let { EMOJI_SYMBOL_REGEX.replace(it, "") }
        .replace(Regex("\\s+"), " ")
        .trim()

class DemoAsrEngine : AsrEngine {
    override suspend fun transcribe(pcm: ShortArray, sampleRate: Int, language: String, hotwordPrompt: String): String {
        val dur = String.format("%.1f", pcm.size.toDouble() / sampleRate.coerceAtLeast(1))
        return if (language.startsWith("zh")) {
            "开模费两千美金，大货满五千件可以退还（演示 ${dur}s）"
        } else {
            "What is your m o cute and eff oh bee Shenzhen price? (demo ${dur}s)"
        }
    }
}

/**
 * 硅基流动 SiliconFlow ASR (FunAudioLLM/SenseVoiceSmall).
 * Strips SenseVoice special tags and sends clean multipart without unsupported fields.
 */
class SiliconFlowAsrEngine(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
) : AsrEngine {
    override suspend fun transcribe(pcm: ShortArray, sampleRate: Int, language: String, hotwordPrompt: String): String =
        withContext(Dispatchers.IO) {
            if (apiKey.isBlank()) throw IllegalStateException("[硅基流动 ASR] 未填写 API Key，请在「配置」页填入后重试")
            val wav = AudioCodec.encodeWavBytes(pcm, sampleRate)
            val url = "${baseUrl.trimEnd('/')}/audio/transcriptions"
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", model.ifBlank { "FunAudioLLM/SenseVoiceSmall" })
                .addFormDataPart("file", "audio.wav", wav.toRequestBody("audio/wav".toMediaType()))
                .build()

            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $apiKey")
                .post(body)
                .build()

            HttpPool.client.newCall(req).execute().use { resp ->
                val respBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException(HttpPool.formatHttpError("硅基流动 ASR", resp.code, respBody))
                }
                val text = runCatching { JSONObject(respBody).optString("text", "") }.getOrDefault(respBody)
                cleanAsrText(text)
            }
        }
}

/**
 * 阿里百炼 DashScope ASR (qwen3-asr-flash) via OpenAI compatible-mode /chat/completions
 * with base64 WAV input_audio and foreign-trade hotword system prompt.
 */
class DashScopeAsrEngine(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
) : AsrEngine {
    override suspend fun transcribe(pcm: ShortArray, sampleRate: Int, language: String, hotwordPrompt: String): String =
        withContext(Dispatchers.IO) {
            if (apiKey.isBlank()) throw IllegalStateException("[阿里百炼 ASR] 未填写 API Key，请在「配置」页填入后重试")
            val wav = AudioCodec.encodeWavBytes(pcm, sampleRate)
            val b64 = Base64.encodeToString(wav, Base64.NO_WRAP)
            val url = "${baseUrl.trimEnd('/')}/chat/completions"

            val messages = JSONArray()
            if (hotwordPrompt.isNotBlank()) {
                messages.put(JSONObject().apply {
                    put("role", "system")
                    put("content", hotwordPrompt)
                })
            }
            val userContent = JSONArray().apply {
                put(JSONObject().apply {
                    put("type", "input_audio")
                    put("input_audio", JSONObject().apply {
                        put("data", "data:audio/wav;base64,$b64")
                        put("format", "wav")
                    })
                })
            }
            messages.put(JSONObject().apply {
                put("role", "user")
                put("content", userContent)
            })

            fun buildPayload(withAsrOptions: Boolean): String = JSONObject().apply {
                put("model", model.ifBlank { "qwen3-asr-flash" })
                put("messages", messages)
                put("stream", false)
                if (withAsrOptions) {
                    put("extra_body", JSONObject().apply {
                        put("asr_options", JSONObject().apply {
                            put("language", language.take(2).lowercase())
                            put("enable_itn", true)
                        })
                    })
                }
            }.toString()

            val jsonType = "application/json; charset=utf-8".toMediaType()
            var respCode = 0
            var respBody = ""
            for (withOpts in listOf(true, false)) {
                val req = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $apiKey")
                    .post(buildPayload(withOpts).toRequestBody(jsonType))
                    .build()
                HttpPool.client.newCall(req).execute().use { resp ->
                    respCode = resp.code
                    respBody = resp.body?.string().orEmpty()
                }
                if (respCode in 200..299) break
                if (respCode != 400 && respCode != 422) break
            }
            if (respCode !in 200..299) {
                throw IllegalStateException(HttpPool.formatHttpError("阿里百炼 ASR", respCode, respBody))
            }
            val json = JSONObject(respBody)
            val content = json.optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content", "")
                .orEmpty()
            cleanAsrText(content)
        }
}

class OpenAiCompatAsrEngine(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
) : AsrEngine {
    override suspend fun transcribe(pcm: ShortArray, sampleRate: Int, language: String, hotwordPrompt: String): String =
        withContext(Dispatchers.IO) {
            if (apiKey.isBlank()) throw IllegalStateException("[ASR] 未填写 API Key")
            val wav = AudioCodec.encodeWavBytes(pcm, sampleRate)
            val url = "${baseUrl.trimEnd('/')}/audio/transcriptions"
            val builder = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", model.ifBlank { "whisper-1" })
                .addFormDataPart("file", "audio.wav", wav.toRequestBody("audio/wav".toMediaType()))
            if (language.isNotBlank()) builder.addFormDataPart("language", language.take(2))
            if (hotwordPrompt.isNotBlank()) builder.addFormDataPart("prompt", hotwordPrompt.take(400))

            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $apiKey")
                .post(builder.build())
                .build()
            HttpPool.client.newCall(req).execute().use { resp ->
                val respBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException(HttpPool.formatHttpError("ASR", resp.code, respBody))
                }
                val text = runCatching { JSONObject(respBody).optString("text", "") }.getOrDefault(respBody)
                cleanAsrText(text)
            }
        }
}

fun buildAsrEngine(context: Context, cfg: EngineSettings): AsrEngine = when (cfg.asrProvider) {
    "local_sensevoice" -> LocalSenseVoiceAsrEngine(context.applicationContext)
    "siliconflow" -> SiliconFlowAsrEngine(cfg.asrBaseUrl, cfg.asrApiKey, cfg.asrModel)
    "dashscope" -> DashScopeAsrEngine(cfg.asrBaseUrl, cfg.asrApiKey, cfg.asrModel)
    "openai_compat" -> OpenAiCompatAsrEngine(cfg.asrBaseUrl, cfg.asrApiKey, cfg.asrModel)
    else -> DemoAsrEngine()
}
