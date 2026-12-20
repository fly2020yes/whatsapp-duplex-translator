package com.trade.whatsapptranslator.knowledge

import java.util.regex.Pattern
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

data class HotwordFix(
    val wrong: String,
    val correct: String,
)

data class ScoredExample(
    val entry: TranslationMemoryEntry,
    val score: Double,
)

data class RetrievalContext(
    val asrRaw: String,
    val asrCorrected: String,
    val appliedFixes: List<HotwordFix>,
    val matchedGlossary: List<GlossaryEntry>,
    val similarExamples: List<ScoredExample>,
    val exactMemoryHit: TranslationMemoryEntry?,
)

class TradeRetriever(private val db: TradeKnowledgeDb) {

    fun getAsrHotwordPrompt(profileId: Long, sourceLang: String, maxTerms: Int = 35): String {
        val terms = LinkedHashSet<String>()
        for (h in db.listHotwords(profileId, sourceLang)) {
            if (h.correctTerm.isNotBlank()) terms.add(h.correctTerm)
        }
        for (g in db.listGlossary(profileId, sourceLang = sourceLang)) {
            if (g.sourceTerm.isNotBlank()) terms.add(g.sourceTerm)
        }
        val selected = terms.take(maxTerms)
        if (selected.isEmpty()) return ""
        return "Foreign trade domain terms: ${selected.joinToString(", ")}"
    }

    fun correctAsrText(raw: String, profileId: Long, sourceLang: String): Pair<String, List<HotwordFix>> {
        var text = raw
        val applied = ArrayList<HotwordFix>()
        val rules = db.listHotwords(profileId, sourceLang).filter { it.wrongPhrase.isNotBlank() }

        for (rule in rules) {
            val isAsciiWord = rule.wrongPhrase.all { it.code < 128 }
            val pattern = if (isAsciiWord) {
                Pattern.compile("\\b${Pattern.quote(rule.wrongPhrase)}\\b", Pattern.CASE_INSENSITIVE)
            } else {
                Pattern.compile(Pattern.quote(rule.wrongPhrase), Pattern.CASE_INSENSITIVE)
            }
            val matcher = pattern.matcher(text)
            if (matcher.find()) {
                text = matcher.replaceAll(java.util.regex.Matcher.quoteReplacement(rule.correctTerm))
                applied.add(HotwordFix(rule.wrongPhrase, rule.correctTerm))
            }
        }
        return text to applied
    }

    fun matchGlossary(text: String, profileId: Long, sourceLang: String, targetLang: String): List<GlossaryEntry> {
        val entries = db.listGlossary(profileId, sourceLang, targetLang)
        val matched = ArrayList<GlossaryEntry>()
        val seenTerms = HashSet<String>()
        for (g in entries) {
            val key = g.sourceTerm.lowercase()
            if (key in seenTerms) continue
            val isAscii = g.sourceTerm.all { it.code < 128 }
            val hit = if (isAscii) {
                Pattern.compile("\\b${Pattern.quote(g.sourceTerm)}\\b", Pattern.CASE_INSENSITIVE).matcher(text).find()
            } else {
                text.contains(g.sourceTerm, ignoreCase = true)
            }
            if (hit) {
                seenTerms.add(key)
                matched.add(g)
            }
        }
        return matched
    }

    fun buildTranslationContext(
        asrRaw: String,
        profileId: Long,
        sourceLang: String,
        targetLang: String,
        topK: Int = 3,
    ): RetrievalContext {
        val (corrected, fixes) = correctAsrText(asrRaw, profileId, sourceLang)
        val glossary = matchGlossary(corrected, profileId, sourceLang, targetLang)
        val memories = db.listMemory(profileId, sourceLang, targetLang)

        val normQuery = normalizeForExact(corrected)
        val normRaw = normalizeForExact(asrRaw)
        var exactHit: TranslationMemoryEntry? = null
        for (m in memories) {
            if (normalizeForExact(m.sourceText) == normQuery ||
                (m.asrRaw.isNotBlank() && normalizeForExact(m.asrRaw) == normRaw)
            ) {
                exactHit = m
                break
            }
        }

        val scored = rankSimilarExamples(corrected, memories, topK)
        if (exactHit == null && scored.isNotEmpty() && scored[0].score >= 0.93) {
            exactHit = scored[0].entry
        }

        return RetrievalContext(
            asrRaw = asrRaw,
            asrCorrected = corrected,
            appliedFixes = fixes,
            matchedGlossary = glossary,
            similarExamples = scored,
            exactMemoryHit = exactHit,
        )
    }

    fun applyTtsPronunciation(text: String, profileId: Long, targetLang: String): String {
        var out = text
        for (rule in db.listTtsRules(profileId, targetLang)) {
            val isAscii = rule.term.all { it.code < 128 }
            val pattern = if (isAscii) {
                Pattern.compile("\\b${Pattern.quote(rule.term)}\\b", Pattern.CASE_INSENSITIVE)
            } else {
                Pattern.compile(Pattern.quote(rule.term), Pattern.CASE_INSENSITIVE)
            }
            out = pattern.matcher(out).replaceAll(java.util.regex.Matcher.quoteReplacement(rule.spokenForm))
        }
        return out
    }

    /**
     * Compare ASR raw text vs human-corrected text and propose accent/homophone correction rules.
     */
    fun extractCorrectionSuggestions(asrRaw: String, corrected: String): List<HotwordFix> {
        val a = tokenizeWords(asrRaw)
        val b = tokenizeWords(corrected)
        if (a.isEmpty() || b.isEmpty() || asrRaw.equals(corrected, ignoreCase = true)) return emptyList()

        // LCS alignment to find contiguous replacement spans
        val m = a.size
        val n = b.size
        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in m - 1 downTo 0) {
            for (j in n - 1 downTo 0) {
                dp[i][j] = if (a[i].equals(b[j], ignoreCase = true)) dp[i + 1][j + 1] + 1
                else max(dp[i + 1][j], dp[i][j + 1])
            }
        }

        val suggestions = ArrayList<HotwordFix>()
        var i = 0
        var j = 0
        while (i < m && j < n) {
            if (a[i].equals(b[j], ignoreCase = true)) {
                i++
                j++
            } else {
                val startI = i
                val startJ = j
                while (i < m && j < n && !a[i].equals(b[j], ignoreCase = true)) {
                    if (dp[i + 1][j] >= dp[i][j + 1]) i++ else j++
                }
                val wrongSpan = a.subList(startI, i).joinToString(if (isMostlyCjk(asrRaw)) "" else " ").trim()
                val rightSpan = b.subList(startJ, j).joinToString(if (isMostlyCjk(corrected)) "" else " ").trim()
                if (wrongSpan.isNotEmpty() && rightSpan.isNotEmpty() && !wrongSpan.equals(rightSpan, ignoreCase = true)) {
                    suggestions.add(HotwordFix(wrongSpan, rightSpan))
                }
            }
        }
        return suggestions.distinctBy { it.wrong.lowercase() to it.correct.lowercase() }.take(5)
    }

    private fun rankSimilarExamples(
        query: String,
        candidates: List<TranslationMemoryEntry>,
        topK: Int,
    ): List<ScoredExample> {
        if (candidates.isEmpty()) return emptyList()
        val docs = candidates.map { tokenizeNgrams(it.sourceText) }
        val qTokens = tokenizeNgrams(query)
        if (qTokens.isEmpty()) return emptyList()

        val df = HashMap<String, Int>()
        for (doc in docs) {
            for (tok in doc.toSet()) df[tok] = (df[tok] ?: 0) + 1
        }
        val nDocs = docs.size + 1.0

        fun tfIdfVec(tokens: List<String>): Map<String, Double> {
            val tf = HashMap<String, Int>()
            for (t in tokens) tf[t] = (tf[t] ?: 0) + 1
            val vec = HashMap<String, Double>()
            for ((t, c) in tf) {
                val idf = ln(nDocs / (1.0 + (df[t] ?: 0))) + 1.0
                vec[t] = c * idf
            }
            return vec
        }

        val qVec = tfIdfVec(qTokens)
        return candidates.mapIndexed { idx, entry ->
            val dVec = tfIdfVec(docs[idx])
            ScoredExample(entry, cosine(qVec, dVec))
        }.filter { it.score >= 0.22 }
            .sortedByDescending { it.score }
            .take(topK)
    }

    private fun cosine(a: Map<String, Double>, b: Map<String, Double>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for ((k, v) in a) {
            na += v * v
            b[k]?.let { dot += v * it }
        }
        for ((_, v) in b) nb += v * v
        if (na <= 0.0 || nb <= 0.0) return 0.0
        return dot / (sqrt(na) * sqrt(nb))
    }

    private fun tokenizeNgrams(text: String): List<String> {
        val out = ArrayList<String>()
        val clean = text.lowercase()
        val matcher = Pattern.compile("[a-z0-9/\\-]+|[\\u4e00-\\u9fff]+").matcher(clean)
        while (matcher.find()) {
            val seg = matcher.group()
            if (seg[0].code >= 0x4e00) {
                for (c in seg) out.add(c.toString())
                for (i in 0 until seg.length - 1) out.add(seg.substring(i, i + 2))
            } else {
                out.add(seg)
            }
        }
        return out
    }

    private fun tokenizeWords(text: String): List<String> {
        val out = ArrayList<String>()
        val matcher = Pattern.compile("[A-Za-z0-9/\\-]+|[\\u4e00-\\u9fff]").matcher(text)
        while (matcher.find()) out.add(matcher.group())
        return out
    }

    private fun isMostlyCjk(s: String): Boolean {
        val cjk = s.count { it.code in 0x4e00..0x9fff }
        return cjk * 2 >= s.length
    }

    private fun normalizeForExact(s: String): String =
        s.lowercase().replace(Regex("[\\p{Punct}\\s，。？！、；：“”‘’（）]"), "")
}
