package com.trade.whatsapptranslator.engines

import com.trade.whatsapptranslator.core.EngineSettings
import com.trade.whatsapptranslator.knowledge.RetrievalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class ChatTurn(
    val speaker: String,
    val sourceText: String,
    val translatedText: String,
)

interface TranslationEngine {
    fun translateClauses(
        text: String,
        sourceLang: String,
        targetLang: String,
        retrieval: RetrievalContext,
        history: List<ChatTurn>,
    ): Flow<String>
}

private fun langDisplayName(code: String): String = when (code.lowercase().take(2)) {
    "zh" -> "中文"
    "en" -> "English"
    "es" -> "Español"
    "fr" -> "Français"
    "de" -> "Deutsch"
    "ar" -> "العربية"
    "ru" -> "Русский"
    "ja" -> "日本語"
    "ko" -> "한국어"
    "pt" -> "Português"
    else -> code
}

internal fun buildTradeMessages(
    text: String,
    sourceLang: String,
    targetLang: String,
    retrieval: RetrievalContext,
    history: List<ChatTurn>,
): JSONArray {
    val sys = StringBuilder().apply {
        append("You are a senior international foreign-trade live voice interpreter for WhatsApp calls. ")
        append("Translate spoken utterances from ${langDisplayName(sourceLang)} into natural, concise, accurate spoken ${langDisplayName(targetLang)}. ")
        append("Preserve ALL numbers, currencies, Incoterms (FOB/CIF/DDP/EXW), SKU model numbers, and quantities faithfully. ")
        append("Output ONLY the final spoken translation with no explanations, quotes, or prefixes.")

        if (retrieval.matchedGlossary.isNotEmpty()) {
            append("\n\nMANDATORY FOREIGN-TRADE GLOSSARY (strictly use these translations):")
            for (g in retrieval.matchedGlossary) {
                append("\n- ${g.sourceTerm} => ${g.targetTerm}")
                if (g.notes.isNotBlank()) append(" (${g.notes})")
            }
        }
        if (retrieval.similarExamples.isNotEmpty()) {
            append("\n\nVERIFIED REFERENCE TRANSLATIONS FROM USER'S OWN CALLS (follow this style and wording):")
            for (ex in retrieval.similarExamples) {
                append("\n- Source: ${ex.entry.sourceText} -> Target: ${ex.entry.targetText}")
            }
        }
        if (history.isNotEmpty()) {
            append("\n\nRECENT CONVERSATION CONTEXT (for reference only; ALWAYS translate ONLY the latest user utterance into ${langDisplayName(targetLang)}, never repeat previous lines or switch target language):")
            for (turn in history.takeLast(4)) {
                append("\n- ${turn.speaker}: ${turn.sourceText} => ${turn.translatedText}")
            }
        }
    }

    val messages = JSONArray()
    messages.put(JSONObject().apply {
        put("role", "system")
        put("content", sys.toString())
    })
    messages.put(JSONObject().apply {
        put("role", "user")
        put("content", text)
    })
    return messages
}

class DemoTranslatorEngine : TranslationEngine {
    override fun translateClauses(
        text: String,
        sourceLang: String,
        targetLang: String,
        retrieval: RetrievalContext,
        history: List<ChatTurn>,
    ): Flow<String> = flow {
        retrieval.exactMemoryHit?.let {
            emit(it.targetText)
            return@flow
        }
        var out = text
        for (g in retrieval.matchedGlossary) {
            out = out.replace(g.sourceTerm, g.targetTerm, ignoreCase = true)
        }
        emit(if (out == text) "[演示译文 ${sourceLang}→${targetLang}] $out" else out)
    }
}

/**
 * DeepSeek / OpenAI-compatible SSE streaming translator.
 * Streams token deltas and emits each completed clause immediately so TTS can start early.
 */
class StreamingOpenAiTranslatorEngine(
    private val providerName: String,
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
) : TranslationEngine {

    private val sentenceClauseRegex = Regex("^(.*?[。！？!?；;\\n]|.*?\\.\\s+)(.*)$", RegexOption.DOT_MATCHES_ALL)
    private val commaClauseRegex = Regex("^(.{14,}?[，、]|.{14,}?,\\s+)(.*)$", RegexOption.DOT_MATCHES_ALL)

    override fun translateClauses(
        text: String,
        sourceLang: String,
        targetLang: String,
        retrieval: RetrievalContext,
        history: List<ChatTurn>,
    ): Flow<String> = flow {
        retrieval.exactMemoryHit?.let {
            emit(it.targetText)
            return@flow
        }
        if (apiKey.isBlank()) {
            throw IllegalStateException("[$providerName] 未填写 API Key，请在「配置」页填入后重试")
        }

        val resolvedModel = model.ifBlank { "deepseek-flash" }
        val url = "${baseUrl.trimEnd('/')}/chat/completions"
        val payload = JSONObject().apply {
            put("model", resolvedModel)
            put("messages", buildTradeMessages(text, sourceLang, targetLang, retrieval, history))
            put("temperature", 0.15)
            put("max_tokens", 320)
            put("stream", true)
            if (providerName == "DeepSeek" || resolvedModel.contains("deepseek", ignoreCase = true)) {
                put("thinking", JSONObject().apply { put("type", "disabled") })
            }
        }.toString()

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "text/event-stream")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        HttpPool.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string().orEmpty()
                throw IllegalStateException(HttpPool.formatHttpError(providerName, resp.code, errBody))
            }
            val reader = resp.body?.charStream()?.buffered() ?: return@use
            val buf = StringBuilder()

            while (true) {
                val line = reader.readLine() ?: break
                val trimmed = line.trim()
                if (!trimmed.startsWith("data:")) continue
                val data = trimmed.removePrefix("data:").trim()
                if (data == "[DONE]") break
                if (data.isEmpty()) continue

                val delta = runCatching {
                    JSONObject(data)
                        .optJSONArray("choices")
                        ?.optJSONObject(0)
                        ?.optJSONObject("delta")
                        ?.optString("content", "")
                        .orEmpty()
                }.getOrDefault("")
                if (delta.isEmpty()) continue

                buf.append(delta)
                while (true) {
                    val cur = buf.toString()
                    val m = sentenceClauseRegex.matchEntire(cur) ?: commaClauseRegex.matchEntire(cur) ?: break
                    val clause = m.groupValues[1].trim()
                    val rest = m.groupValues[2]
                    if (clause.length >= 4) {
                        emit(clause)
                        buf.clear()
                        buf.append(rest)
                    } else {
                        break
                    }
                }
            }

            val tail = buf.toString().trim()
            if (tail.isNotEmpty()) emit(tail)
        }
    }.flowOn(Dispatchers.IO)
}

fun buildTranslationEngine(cfg: EngineSettings): TranslationEngine = when (cfg.llmProvider) {
    "deepseek" -> StreamingOpenAiTranslatorEngine("DeepSeek", cfg.llmBaseUrl, cfg.llmApiKey, cfg.llmModel)
    "openai_compat" -> StreamingOpenAiTranslatorEngine("LLM", cfg.llmBaseUrl, cfg.llmApiKey, cfg.llmModel)
    else -> DemoTranslatorEngine()
}
