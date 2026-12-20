package com.trade.whatsapptranslator.knowledge

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class TradeProfile(
    val id: Long,
    val name: String,
    val industry: String,
    val description: String,
)

data class HotwordRule(
    val id: Long,
    val profileId: Long,
    val lang: String,
    val wrongPhrase: String,
    val correctTerm: String,
    val notes: String,
)

data class GlossaryEntry(
    val id: Long,
    val profileId: Long,
    val sourceLang: String,
    val targetLang: String,
    val sourceTerm: String,
    val targetTerm: String,
    val category: String,
    val notes: String,
)

data class TranslationMemoryEntry(
    val id: Long,
    val profileId: Long,
    val sourceLang: String,
    val targetLang: String,
    val asrRaw: String,
    val sourceText: String,
    val targetText: String,
    val audioPath: String,
    val tags: String,
    val notes: String,
    val createdAt: String,
)

data class TtsPronunciationRule(
    val id: Long,
    val profileId: Long,
    val lang: String,
    val term: String,
    val spokenForm: String,
    val notes: String,
)

data class CallLogEntry(
    val id: Long,
    val profileId: Long,
    val channel: String, // A_to_B | B_to_A
    val sourceLang: String,
    val targetLang: String,
    val asrRaw: String,
    val asrCorrected: String,
    val translatedText: String,
    val audioPath: String,
    val matchedTermsSummary: String,
    val latencyMs: Int,
    val flagged: Boolean,
    val reviewed: Boolean,
    val createdAt: String,
)

data class KbStats(
    val glossaryCount: Int,
    val hotwordsCount: Int,
    val memoryCount: Int,
    val ttsRulesCount: Int,
    val flaggedPendingCount: Int,
)

class TradeKnowledgeDb(context: Context) : SQLiteOpenHelper(context, "trade_knowledge.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE profiles (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL UNIQUE,
                industry TEXT DEFAULT '',
                description TEXT DEFAULT '',
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE asr_hotwords (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                profile_id INTEGER NOT NULL DEFAULT 1,
                lang TEXT NOT NULL,
                wrong_phrase TEXT DEFAULT '',
                correct_term TEXT NOT NULL,
                notes TEXT DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE glossary (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                profile_id INTEGER NOT NULL DEFAULT 1,
                source_lang TEXT NOT NULL,
                target_lang TEXT NOT NULL,
                source_term TEXT NOT NULL,
                target_term TEXT NOT NULL,
                category TEXT DEFAULT '通用外贸',
                notes TEXT DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE translation_memory (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                profile_id INTEGER NOT NULL DEFAULT 1,
                source_lang TEXT NOT NULL,
                target_lang TEXT NOT NULL,
                asr_raw TEXT DEFAULT '',
                source_text TEXT NOT NULL,
                target_text TEXT NOT NULL,
                audio_path TEXT DEFAULT '',
                tags TEXT DEFAULT '',
                notes TEXT DEFAULT '',
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE tts_pronunciation (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                profile_id INTEGER NOT NULL DEFAULT 1,
                lang TEXT NOT NULL,
                term TEXT NOT NULL,
                spoken_form TEXT NOT NULL,
                notes TEXT DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE call_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                profile_id INTEGER NOT NULL DEFAULT 1,
                channel TEXT NOT NULL,
                source_lang TEXT NOT NULL,
                target_lang TEXT NOT NULL,
                asr_raw TEXT DEFAULT '',
                asr_corrected TEXT DEFAULT '',
                translated_text TEXT DEFAULT '',
                audio_path TEXT DEFAULT '',
                matched_terms TEXT DEFAULT '',
                latency_ms INTEGER DEFAULT 0,
                flagged INTEGER DEFAULT 0,
                reviewed INTEGER DEFAULT 0,
                created_at TEXT NOT NULL
            )
        """)
        seedDefaults(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 initial schema
    }

    private fun nowStr(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

    private fun seedDefaults(db: SQLiteDatabase) {
        val ts = nowStr()
        db.insert("profiles", null, ContentValues().apply {
            put("id", 1L)
            put("name", "通用外贸")
            put("industry", "综合进出口")
            put("description", "内置常用贸易术语与行话，所有客户/产品线档案自动继承")
            put("created_at", ts)
        })

        val hotwords = listOf(
            arrayOf("en", "m o cute", "MOQ", "常见口音误识别"),
            arrayOf("en", "m o q", "MOQ", "缩写空格连读"),
            arrayOf("en", "eff oh bee", "FOB", "口音拼读"),
            arrayOf("en", "f o b", "FOB", "缩写空格"),
            arrayOf("en", "see eye eff", "CIF", "口音拼读"),
            arrayOf("en", "dee dee pee", "DDP", "口音拼读"),
            arrayOf("en", "e x w", "EXW", "缩写空格"),
            arrayOf("en", "", "Incoterms", "贸易术语热词"),
            arrayOf("en", "", "tooling cost", "开模费热词"),
            arrayOf("en", "", "bill of lading", "提单热词"),
            arrayOf("zh", "开魔费", "开模费", "中文同音错词"),
            arrayOf("zh", "提单复映件", "提单复印件", "中文同音错词"),
        )
        for (h in hotwords) {
            db.insert("asr_hotwords", null, ContentValues().apply {
                put("profile_id", 1L)
                put("lang", h[0])
                put("wrong_phrase", h[1])
                put("correct_term", h[2])
                put("notes", h[3])
            })
        }

        val glossary = listOf(
            arrayOf("en", "zh", "FOB", "FOB离岸价", "贸易条款", "Free On Board"),
            arrayOf("en", "zh", "CIF", "CIF到岸价", "贸易条款", "Cost Insurance Freight"),
            arrayOf("en", "zh", "DDP", "DDP双清包税到门", "贸易条款", "Delivered Duty Paid"),
            arrayOf("en", "zh", "EXW", "EXW工厂交货价", "贸易条款", "Ex Works"),
            arrayOf("en", "zh", "MOQ", "起订量", "订单条款", "Minimum Order Quantity"),
            arrayOf("en", "zh", "lead time", "交期", "订单条款", "生产周期"),
            arrayOf("en", "zh", "B/L", "提单", "单证", "Bill of Lading"),
            arrayOf("en", "zh", "T/T", "电汇", "付款", "Telegraphic Transfer"),
            arrayOf("zh", "en", "开模费", "tooling cost", "报价与定制", "模具开发费"),
            arrayOf("zh", "en", "大货", "mass production", "生产", "批量生产订单"),
            arrayOf("zh", "en", "打样", "sampling", "开发", "制作样品"),
            arrayOf("zh", "en", "散货", "LCL shipment", "物流", "拼箱海运"),
            arrayOf("zh", "en", "整柜", "FCL shipment", "物流", "整箱海运"),
            arrayOf("zh", "en", "尾款见提单复印件", "balance against copy of B/L", "付款", "外贸常见结汇"),
            arrayOf("zh", "en", "双清包税", "DDP door-to-door with customs clearance and duty paid", "物流", "跨境门到门"),
            arrayOf("zh", "en", "起订量", "MOQ", "订单条款", "最小起订量"),
        )
        for (g in glossary) {
            db.insert("glossary", null, ContentValues().apply {
                put("profile_id", 1L)
                put("source_lang", g[0])
                put("target_lang", g[1])
                put("source_term", g[2])
                put("target_term", g[3])
                put("category", g[4])
                put("notes", g[5])
            })
        }

        val memories = listOf(
            arrayOf("en", "zh", "What is your m o cute and eff oh bee Shenzhen price?", "What is your MOQ and FOB Shenzhen price?", "请问你们的起订量和FOB深圳离岸价是多少？", "报价,MOQ,FOB"),
            arrayOf("zh", "en", "开模费两千美金，大货满五千件可以退还", "开模费两千美金，大货满五千件可以退还", "The tooling cost is 2,000 US dollars, and it is refundable once mass production reaches 5,000 pieces.", "开模费,大货"),
            arrayOf("zh", "en", "我们标准付款方式是百分之三十定金，尾款见提单复印件", "我们标准付款方式是30%定金，尾款见提单复印件", "Our standard payment term is 30% T/T deposit, and the balance against copy of B/L.", "付款,提单"),
            arrayOf("en", "zh", "Can you arrange DDP air shipping to Los Angeles?", "Can you arrange DDP air shipping to Los Angeles?", "你们能安排空运双清包税到洛杉矶吗？", "物流,DDP"),
        )
        for (m in memories) {
            db.insert("translation_memory", null, ContentValues().apply {
                put("profile_id", 1L)
                put("source_lang", m[0])
                put("target_lang", m[1])
                put("asr_raw", m[2])
                put("source_text", m[3])
                put("target_text", m[4])
                put("audio_path", "")
                put("tags", m[5])
                put("notes", "内置外贸示范句对")
                put("created_at", ts)
            })
        }

        val ttsRules = listOf(
            arrayOf("en", "FOB", "F O B", "逐字母拼读"),
            arrayOf("en", "CIF", "C I F", "逐字母拼读"),
            arrayOf("en", "DDP", "D D P", "逐字母拼读"),
            arrayOf("en", "EXW", "E X W", "逐字母拼读"),
            arrayOf("en", "MOQ", "M O Q", "逐字母拼读"),
            arrayOf("en", "B/L", "bill of lading", "读全称"),
            arrayOf("en", "T/T", "T T", "电汇拼读"),
            arrayOf("zh", "FOB", "F O B", "中英混读"),
            arrayOf("zh", "MOQ", "M O Q", "中英混读"),
        )
        for (r in ttsRules) {
            db.insert("tts_pronunciation", null, ContentValues().apply {
                put("profile_id", 1L)
                put("lang", r[0])
                put("term", r[1])
                put("spoken_form", r[2])
                put("notes", r[3])
            })
        }
    }

    private fun profileScopeSql(profileId: Long): Pair<String, Array<String>> =
        if (profileId == 1L) "profile_id = ?" to arrayOf("1")
        else "profile_id IN (1, ?)" to arrayOf(profileId.toString())

    // ---------- Profiles ----------
    @Synchronized
    fun listProfiles(): List<TradeProfile> {
        val list = ArrayList<TradeProfile>()
        readableDatabase.rawQuery("SELECT id, name, industry, description FROM profiles ORDER BY id ASC", null).use { c ->
            while (c.moveToNext()) {
                list.add(TradeProfile(c.getLong(0), c.getString(1), c.getString(2), c.getString(3)))
            }
        }
        return list
    }

    @Synchronized
    fun createProfile(name: String, industry: String, description: String): Long {
        return writableDatabase.insertOrThrow("profiles", null, ContentValues().apply {
            put("name", name.trim())
            put("industry", industry.trim())
            put("description", description.trim())
            put("created_at", nowStr())
        })
    }

    // ---------- Hotwords ----------
    @Synchronized
    fun listHotwords(profileId: Long, lang: String? = null): List<HotwordRule> {
        val (scope, args) = profileScopeSql(profileId)
        val sql = if (lang != null) {
            "SELECT id, profile_id, lang, wrong_phrase, correct_term, notes FROM asr_hotwords WHERE $scope AND lang = ? ORDER BY CASE WHEN profile_id = 1 THEN 1 ELSE 0 END, LENGTH(wrong_phrase) DESC, id DESC"
        } else {
            "SELECT id, profile_id, lang, wrong_phrase, correct_term, notes FROM asr_hotwords WHERE $scope ORDER BY id DESC"
        }
        val fullArgs = if (lang != null) args + lang else args
        val list = ArrayList<HotwordRule>()
        readableDatabase.rawQuery(sql, fullArgs).use { c ->
            while (c.moveToNext()) {
                list.add(HotwordRule(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5)))
            }
        }
        return list
    }

    @Synchronized
    fun addHotword(profileId: Long, lang: String, wrongPhrase: String, correctTerm: String, notes: String = ""): Long {
        return writableDatabase.insert("asr_hotwords", null, ContentValues().apply {
            put("profile_id", profileId)
            put("lang", lang.trim())
            put("wrong_phrase", wrongPhrase.trim())
            put("correct_term", correctTerm.trim())
            put("notes", notes.trim())
        })
    }

    @Synchronized
    fun deleteHotword(id: Long) {
        writableDatabase.delete("asr_hotwords", "id = ?", arrayOf(id.toString()))
    }

    // ---------- Glossary ----------
    @Synchronized
    fun listGlossary(profileId: Long, sourceLang: String? = null, targetLang: String? = null): List<GlossaryEntry> {
        val (scope, args) = profileScopeSql(profileId)
        val sb = StringBuilder("SELECT id, profile_id, source_lang, target_lang, source_term, target_term, category, notes FROM glossary WHERE $scope")
        val argList = args.toMutableList()
        if (sourceLang != null) {
            sb.append(" AND source_lang = ?")
            argList.add(sourceLang)
        }
        if (targetLang != null) {
            sb.append(" AND target_lang = ?")
            argList.add(targetLang)
        }
        sb.append(" ORDER BY CASE WHEN profile_id = 1 THEN 1 ELSE 0 END, LENGTH(source_term) DESC, id DESC")
        val list = ArrayList<GlossaryEntry>()
        readableDatabase.rawQuery(sb.toString(), argList.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                list.add(
                    GlossaryEntry(
                        c.getLong(0), c.getLong(1), c.getString(2), c.getString(3),
                        c.getString(4), c.getString(5), c.getString(6), c.getString(7)
                    )
                )
            }
        }
        return list
    }

    @Synchronized
    fun addGlossary(
        profileId: Long,
        sourceLang: String,
        targetLang: String,
        sourceTerm: String,
        targetTerm: String,
        category: String = "外贸行话",
        notes: String = "",
    ): Long {
        return writableDatabase.insert("glossary", null, ContentValues().apply {
            put("profile_id", profileId)
            put("source_lang", sourceLang.trim())
            put("target_lang", targetLang.trim())
            put("source_term", sourceTerm.trim())
            put("target_term", targetTerm.trim())
            put("category", category.trim())
            put("notes", notes.trim())
        })
    }

    @Synchronized
    fun deleteGlossary(id: Long) {
        writableDatabase.delete("glossary", "id = ?", arrayOf(id.toString()))
    }

    // ---------- Translation Memory ----------
    @Synchronized
    fun listMemory(profileId: Long, sourceLang: String? = null, targetLang: String? = null): List<TranslationMemoryEntry> {
        val (scope, args) = profileScopeSql(profileId)
        val sb = StringBuilder("SELECT id, profile_id, source_lang, target_lang, asr_raw, source_text, target_text, audio_path, tags, notes, created_at FROM translation_memory WHERE $scope")
        val argList = args.toMutableList()
        if (sourceLang != null) {
            sb.append(" AND source_lang = ?")
            argList.add(sourceLang)
        }
        if (targetLang != null) {
            sb.append(" AND target_lang = ?")
            argList.add(targetLang)
        }
        sb.append(" ORDER BY id DESC")
        val list = ArrayList<TranslationMemoryEntry>()
        readableDatabase.rawQuery(sb.toString(), argList.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                list.add(
                    TranslationMemoryEntry(
                        c.getLong(0), c.getLong(1), c.getString(2), c.getString(3),
                        c.getString(4), c.getString(5), c.getString(6), c.getString(7),
                        c.getString(8), c.getString(9), c.getString(10)
                    )
                )
            }
        }
        return list
    }

    @Synchronized
    fun addMemory(
        profileId: Long,
        sourceLang: String,
        targetLang: String,
        asrRaw: String,
        sourceText: String,
        targetText: String,
        audioPath: String = "",
        tags: String = "",
        notes: String = "",
    ): Long {
        return writableDatabase.insert("translation_memory", null, ContentValues().apply {
            put("profile_id", profileId)
            put("source_lang", sourceLang.trim())
            put("target_lang", targetLang.trim())
            put("asr_raw", asrRaw.trim())
            put("source_text", sourceText.trim())
            put("target_text", targetText.trim())
            put("audio_path", audioPath.trim())
            put("tags", tags.trim())
            put("notes", notes.trim())
            put("created_at", nowStr())
        })
    }

    @Synchronized
    fun deleteMemory(id: Long) {
        writableDatabase.delete("translation_memory", "id = ?", arrayOf(id.toString()))
    }

    // ---------- TTS Pronunciation ----------
    @Synchronized
    fun listTtsRules(profileId: Long, lang: String? = null): List<TtsPronunciationRule> {
        val (scope, args) = profileScopeSql(profileId)
        val sql = if (lang != null) {
            "SELECT id, profile_id, lang, term, spoken_form, notes FROM tts_pronunciation WHERE $scope AND lang = ? ORDER BY LENGTH(term) DESC, id DESC"
        } else {
            "SELECT id, profile_id, lang, term, spoken_form, notes FROM tts_pronunciation WHERE $scope ORDER BY id DESC"
        }
        val fullArgs = if (lang != null) args + lang else args
        val list = ArrayList<TtsPronunciationRule>()
        readableDatabase.rawQuery(sql, fullArgs).use { c ->
            while (c.moveToNext()) {
                list.add(TtsPronunciationRule(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5)))
            }
        }
        return list
    }

    @Synchronized
    fun addTtsRule(profileId: Long, lang: String, term: String, spokenForm: String, notes: String = ""): Long {
        return writableDatabase.insert("tts_pronunciation", null, ContentValues().apply {
            put("profile_id", profileId)
            put("lang", lang.trim())
            put("term", term.trim())
            put("spoken_form", spokenForm.trim())
            put("notes", notes.trim())
        })
    }

    @Synchronized
    fun deleteTtsRule(id: Long) {
        writableDatabase.delete("tts_pronunciation", "id = ?", arrayOf(id.toString()))
    }

    // ---------- Call Logs ----------
    @Synchronized
    fun addCallLog(
        profileId: Long,
        channel: String,
        sourceLang: String,
        targetLang: String,
        asrRaw: String,
        asrCorrected: String,
        translatedText: String,
        audioPath: String,
        matchedTermsSummary: String,
        latencyMs: Int,
    ): CallLogEntry {
        val ts = nowStr()
        val id = writableDatabase.insert("call_logs", null, ContentValues().apply {
            put("profile_id", profileId)
            put("channel", channel)
            put("source_lang", sourceLang)
            put("target_lang", targetLang)
            put("asr_raw", asrRaw)
            put("asr_corrected", asrCorrected)
            put("translated_text", translatedText)
            put("audio_path", audioPath)
            put("matched_terms", matchedTermsSummary)
            put("latency_ms", latencyMs)
            put("flagged", 0)
            put("reviewed", 0)
            put("created_at", ts)
        })
        return CallLogEntry(
            id, profileId, channel, sourceLang, targetLang, asrRaw, asrCorrected,
            translatedText, audioPath, matchedTermsSummary, latencyMs, false, false, ts
        )
    }

    @Synchronized
    fun listCallLogs(flaggedOnly: Boolean = false, limit: Int = 50): List<CallLogEntry> {
        val where = if (flaggedOnly) "WHERE flagged = 1" else ""
        val sql = "SELECT id, profile_id, channel, source_lang, target_lang, asr_raw, asr_corrected, translated_text, audio_path, matched_terms, latency_ms, flagged, reviewed, created_at FROM call_logs $where ORDER BY id DESC LIMIT $limit"
        val list = ArrayList<CallLogEntry>()
        readableDatabase.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                list.add(
                    CallLogEntry(
                        c.getLong(0), c.getLong(1), c.getString(2), c.getString(3), c.getString(4),
                        c.getString(5), c.getString(6), c.getString(7), c.getString(8), c.getString(9),
                        c.getInt(10), c.getInt(11) == 1, c.getInt(12) == 1, c.getString(13)
                    )
                )
            }
        }
        return list
    }

    @Synchronized
    fun setCallLogFlagged(id: Long, flagged: Boolean) {
        writableDatabase.update(
            "call_logs",
            ContentValues().apply { put("flagged", if (flagged) 1 else 0) },
            "id = ?",
            arrayOf(id.toString())
        )
    }

    @Synchronized
    fun markCallLogReviewed(id: Long) {
        writableDatabase.update(
            "call_logs",
            ContentValues().apply { put("reviewed", 1) },
            "id = ?",
            arrayOf(id.toString())
        )
    }

    @Synchronized
    fun stats(profileId: Long): KbStats {
        return KbStats(
            glossaryCount = listGlossary(profileId).size,
            hotwordsCount = listHotwords(profileId).size,
            memoryCount = listMemory(profileId).size,
            ttsRulesCount = listTtsRules(profileId).size,
            flaggedPendingCount = listCallLogs(flaggedOnly = true, limit = 200).count { !it.reviewed },
        )
    }
}
