from __future__ import annotations

import csv
import io
import json
import sqlite3
import threading
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Optional


def _now_iso() -> str:
    return datetime.now(timezone.utc).astimezone().isoformat(timespec="seconds")


class KnowledgeDB:
    """Thread-safe SQLite store for foreign-trade terminology, accent rules,
    translation memory (ground-truth answers), TTS rules, and call review logs."""

    def __init__(self, db_path: Path) -> None:
        self.db_path = Path(db_path)
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()
        self._init_schema()
        self._seed_defaults()

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(str(self.db_path), check_same_thread=False)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA foreign_keys = ON;")
        return conn

    def _init_schema(self) -> None:
        with self._lock, self._connect() as conn:
            conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS profiles (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL UNIQUE,
                    industry TEXT DEFAULT '',
                    description TEXT DEFAULT '',
                    created_at TEXT NOT NULL
                );

                CREATE TABLE IF NOT EXISTS asr_hotwords (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    profile_id INTEGER NOT NULL DEFAULT 1,
                    lang TEXT NOT NULL DEFAULT 'en',
                    wrong_phrase TEXT DEFAULT '',
                    correct_term TEXT NOT NULL,
                    weight REAL NOT NULL DEFAULT 1.0,
                    notes TEXT DEFAULT '',
                    created_at TEXT NOT NULL,
                    FOREIGN KEY (profile_id) REFERENCES profiles(id) ON DELETE CASCADE
                );

                CREATE TABLE IF NOT EXISTS glossary (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    profile_id INTEGER NOT NULL DEFAULT 1,
                    source_lang TEXT NOT NULL,
                    target_lang TEXT NOT NULL,
                    source_term TEXT NOT NULL,
                    target_term TEXT NOT NULL,
                    category TEXT DEFAULT '通用外贸',
                    notes TEXT DEFAULT '',
                    created_at TEXT NOT NULL,
                    FOREIGN KEY (profile_id) REFERENCES profiles(id) ON DELETE CASCADE
                );

                CREATE TABLE IF NOT EXISTS translation_memory (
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
                    source_type TEXT DEFAULT 'daily',
                    created_at TEXT NOT NULL,
                    FOREIGN KEY (profile_id) REFERENCES profiles(id) ON DELETE CASCADE
                );

                CREATE TABLE IF NOT EXISTS tts_pronunciation (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    profile_id INTEGER NOT NULL DEFAULT 1,
                    lang TEXT NOT NULL DEFAULT 'en',
                    term TEXT NOT NULL,
                    spoken_form TEXT NOT NULL,
                    notes TEXT DEFAULT '',
                    created_at TEXT NOT NULL,
                    FOREIGN KEY (profile_id) REFERENCES profiles(id) ON DELETE CASCADE
                );

                CREATE TABLE IF NOT EXISTS call_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    profile_id INTEGER NOT NULL DEFAULT 1,
                    channel TEXT NOT NULL,
                    source_lang TEXT NOT NULL,
                    target_lang TEXT NOT NULL,
                    audio_path TEXT DEFAULT '',
                    asr_raw TEXT DEFAULT '',
                    asr_corrected TEXT DEFAULT '',
                    translated_text TEXT DEFAULT '',
                    matched_terms_json TEXT DEFAULT '[]',
                    latency_ms INTEGER DEFAULT 0,
                    flagged INTEGER NOT NULL DEFAULT 0,
                    reviewed INTEGER NOT NULL DEFAULT 0,
                    created_at TEXT NOT NULL
                );
                """
            )

    def _seed_defaults(self) -> None:
        with self._lock, self._connect() as conn:
            row = conn.execute("SELECT COUNT(*) AS cnt FROM profiles").fetchone()
            if row["cnt"] > 0:
                return
            now = _now_iso()
            conn.execute(
                "INSERT INTO profiles (id, name, industry, description, created_at) VALUES (1, ?, ?, ?, ?)",
                ("通用外贸 (默认)", "综合进出口", "所有客户档案自动继承的通用外贸基础术语库", now),
            )
            conn.execute(
                "INSERT INTO profiles (name, industry, description, created_at) VALUES (?, ?, ?, ?)",
                ("五金与机械制造", "五金/CNC/紧固件", "示例行业档案，可按自家产品线或大客户新建专属档案", now),
            )

            seed_hotwords = [
                (1, "en", "eff oh bee", "FOB", 2.0, "常见口音把 FOB 拆成拼读"),
                (1, "en", "m o cute", "MOQ", 2.0, "MOQ 常被误识别"),
                (1, "en", "see eye eff", "CIF", 1.8, "CIF 口音纠偏"),
                (1, "en", "bill of leading", "bill of lading", 1.8, "提单常见同音误识别"),
                (1, "en", "ex works", "EXW", 1.5, "出厂价简称"),
                (1, "en", "", "DDP", 1.8, "热词注入"),
                (1, "en", "", "HS code", 1.6, "海关编码热词"),
                (1, "zh", "福布", "FOB", 2.0, "中文混说 FOB 纠偏"),
                (1, "zh", "提单复印件", "提单复印件", 1.5, "高频结算热词"),
                (1, "zh", "开模费", "开模费", 1.5, "定制加工热词"),
            ]
            conn.executemany(
                """INSERT INTO asr_hotwords (profile_id, lang, wrong_phrase, correct_term, weight, notes, created_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?)""",
                [(p, l, w, c, wt, n, now) for (p, l, w, c, wt, n) in seed_hotwords],
            )

            seed_glossary = [
                (1, "zh", "en", "开模费", "tooling cost", "报价与定制", "模具开发费用，不要直译成 open mold fee"),
                (1, "zh", "en", "大货", "mass production", "生产排期", "批量生产订单"),
                (1, "zh", "en", "打样", "sampling", "样品阶段", "制作样品"),
                (1, "zh", "en", "起订量", "MOQ", "报价条款", "Minimum Order Quantity"),
                (1, "zh", "en", "交期", "lead time", "生产排期", "生产交付周期"),
                (1, "zh", "en", "含税含运", "DDP price", "贸易术语", "完税后交货价"),
                (1, "zh", "en", "出厂价", "EXW price", "贸易术语", "不含国内运费和报关"),
                (1, "zh", "en", "定金", "deposit", "付款方式", "通常为 30% T/T deposit"),
                (1, "zh", "en", "尾款见提单复印件", "balance against B/L copy", "付款方式", "外贸经典付款条件"),
                (1, "zh", "en", "装柜", "container loading", "物流出运", "装集装箱"),
                (1, "en", "zh", "MOQ", "起订量", "报价条款", "Minimum Order Quantity"),
                (1, "en", "zh", "lead time", "交期", "生产排期", "生产到发货时间"),
                (1, "en", "zh", "tooling cost", "开模费", "报价与定制", "模具费"),
                (1, "en", "zh", "bill of lading", "提单", "单证物流", "B/L"),
                (1, "en", "zh", "FOB", "FOB 离岸价", "贸易术语", "Free On Board"),
                (1, "en", "zh", "CIF", "CIF 到岸价", "贸易术语", "含运费和保险"),
                (1, "en", "zh", "DDP", "DDP 双清包税到门价", "贸易术语", "Delivered Duty Paid"),
                (1, "en", "zh", "OEM", "贴牌代工 (OEM)", "定制业务", "按客户品牌生产"),
            ]
            conn.executemany(
                """INSERT INTO glossary (profile_id, source_lang, target_lang, source_term, target_term, category, notes, created_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                [(p, sl, tl, st, tt, cat, n, now) for (p, sl, tl, st, tt, cat, n) in seed_glossary],
            )

            seed_memory = [
                (
                    1,
                    "zh",
                    "en",
                    "我们标准付款方式是30%定金，70%尾款见提单复印件。",
                    "我们标准付款方式是30%定金，70%尾款见提单复印件。",
                    "Our standard payment term is 30% T/T deposit in advance, and 70% balance against the B/L copy.",
                    "",
                    "付款,T/T,提单",
                    "高频付款条款标准译法",
                    "seed",
                ),
                (
                    1,
                    "zh",
                    "en",
                    "打样需要5到7天，大货交期大概25天左右。",
                    "打样需要5到7天，大货交期大概25天左右。",
                    "Sampling takes 5 to 7 days, and the lead time for mass production is around 25 days.",
                    "",
                    "打样,大货,交期",
                    "交期回复标准译法",
                    "seed",
                ),
                (
                    1,
                    "en",
                    "zh",
                    "What is your m o cute and eff oh bee Shenzhen price?",
                    "What is your MOQ and FOB Shenzhen price?",
                    "你们的起订量是多少？深圳 FOB 离岸价怎么报？",
                    "",
                    "MOQ,FOB,询价",
                    "典型带口音外商询盘",
                    "seed",
                ),
                (
                    1,
                    "en",
                    "zh",
                    "Can you quote DDP to Los Angeles including customs clearance?",
                    "Can you quote DDP to Los Angeles including customs clearance?",
                    "你们能报包含清关的洛杉矶 DDP 双清包税到门价吗？",
                    "",
                    "DDP,清关,报价",
                    "美国客户高频问题",
                    "seed",
                ),
            ]
            conn.executemany(
                """INSERT INTO translation_memory
                   (profile_id, source_lang, target_lang, asr_raw, source_text, target_text, audio_path, tags, notes, source_type, created_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                [(*item, now) for item in seed_memory],
            )

            seed_tts = [
                (1, "en", "MOQ", "M O Q", "逐字母拼读更清晰"),
                (1, "en", "FOB", "F O B", "避免被合成成单词"),
                (1, "en", "CIF", "C I F", "避免读成西夫"),
                (1, "en", "DDP", "D D P", "贸易术语逐字母念"),
                (1, "en", "EXW", "E X W", "出厂价逐字母念"),
                (1, "en", "B/L", "bill of lading", "读成全称对方更容易听懂"),
                (1, "en", "T/T", "T T", "电汇简称"),
                (1, "en", "L/C", "L C", "信用证简称"),
            ]
            conn.executemany(
                """INSERT INTO tts_pronunciation (profile_id, lang, term, spoken_form, notes, created_at)
                   VALUES (?, ?, ?, ?, ?, ?)""",
                [(p, l, t, s, n, now) for (p, l, t, s, n) in seed_tts],
            )

    def _profile_ids(self, profile_id: int) -> list[int]:
        if profile_id == 1:
            return [1]
        return [1, profile_id]

    # ---------- Profiles ----------
    def list_profiles(self) -> list[dict[str, Any]]:
        with self._lock, self._connect() as conn:
            rows = conn.execute("SELECT * FROM profiles ORDER BY id ASC").fetchall()
            return [dict(r) for r in rows]

    def create_profile(self, name: str, industry: str = "", description: str = "") -> dict[str, Any]:
        with self._lock, self._connect() as conn:
            now = _now_iso()
            cur = conn.execute(
                "INSERT INTO profiles (name, industry, description, created_at) VALUES (?, ?, ?, ?)",
                (name.strip(), industry.strip(), description.strip(), now),
            )
            row = conn.execute("SELECT * FROM profiles WHERE id = ?", (cur.lastrowid,)).fetchone()
            return dict(row)

    def delete_profile(self, profile_id: int) -> bool:
        if profile_id == 1:
            raise ValueError("默认通用外贸档案不可删除")
        with self._lock, self._connect() as conn:
            cur = conn.execute("DELETE FROM profiles WHERE id = ?", (profile_id,))
            return cur.rowcount > 0

    # ---------- ASR Hotwords ----------
    def list_hotwords(self, profile_id: Optional[int] = None, include_global: bool = True) -> list[dict[str, Any]]:
        with self._lock, self._connect() as conn:
            if profile_id is None:
                rows = conn.execute("SELECT * FROM asr_hotwords ORDER BY id DESC").fetchall()
            else:
                pids = self._profile_ids(profile_id) if include_global else [profile_id]
                ph = ",".join("?" for _ in pids)
                rows = conn.execute(
                    f"SELECT * FROM asr_hotwords WHERE profile_id IN ({ph}) ORDER BY weight DESC, id DESC",
                    pids,
                ).fetchall()
            return [dict(r) for r in rows]

    def add_hotword(
        self,
        correct_term: str,
        lang: str = "en",
        wrong_phrase: str = "",
        weight: float = 1.5,
        notes: str = "",
        profile_id: int = 1,
    ) -> dict[str, Any]:
        with self._lock, self._connect() as conn:
            now = _now_iso()
            cur = conn.execute(
                """INSERT INTO asr_hotwords (profile_id, lang, wrong_phrase, correct_term, weight, notes, created_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?)""",
                (profile_id, lang, wrong_phrase.strip(), correct_term.strip(), weight, notes.strip(), now),
            )
            row = conn.execute("SELECT * FROM asr_hotwords WHERE id = ?", (cur.lastrowid,)).fetchone()
            return dict(row)

    def delete_hotword(self, item_id: int) -> bool:
        with self._lock, self._connect() as conn:
            return conn.execute("DELETE FROM asr_hotwords WHERE id = ?", (item_id,)).rowcount > 0

    # ---------- Glossary ----------
    def list_glossary(
        self,
        profile_id: Optional[int] = None,
        include_global: bool = True,
        source_lang: Optional[str] = None,
        target_lang: Optional[str] = None,
    ) -> list[dict[str, Any]]:
        with self._lock, self._connect() as conn:
            clauses: list[str] = []
            params: list[Any] = []
            if profile_id is not None:
                pids = self._profile_ids(profile_id) if include_global else [profile_id]
                clauses.append(f"profile_id IN ({','.join('?' for _ in pids)})")
                params.extend(pids)
            if source_lang:
                clauses.append("source_lang = ?")
                params.append(source_lang)
            if target_lang:
                clauses.append("target_lang = ?")
                params.append(target_lang)
            where = f"WHERE {' AND '.join(clauses)}" if clauses else ""
            rows = conn.execute(
                f"SELECT * FROM glossary {where} ORDER BY profile_id DESC, LENGTH(source_term) DESC, id DESC",
                params,
            ).fetchall()
            return [dict(r) for r in rows]

    def add_glossary(
        self,
        source_term: str,
        target_term: str,
        source_lang: str = "zh",
        target_lang: str = "en",
        category: str = "通用外贸",
        notes: str = "",
        profile_id: int = 1,
    ) -> dict[str, Any]:
        with self._lock, self._connect() as conn:
            now = _now_iso()
            cur = conn.execute(
                """INSERT INTO glossary (profile_id, source_lang, target_lang, source_term, target_term, category, notes, created_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                (
                    profile_id,
                    source_lang,
                    target_lang,
                    source_term.strip(),
                    target_term.strip(),
                    category.strip() or "通用外贸",
                    notes.strip(),
                    now,
                ),
            )
            row = conn.execute("SELECT * FROM glossary WHERE id = ?", (cur.lastrowid,)).fetchone()
            return dict(row)

    def delete_glossary(self, item_id: int) -> bool:
        with self._lock, self._connect() as conn:
            return conn.execute("DELETE FROM glossary WHERE id = ?", (item_id,)).rowcount > 0

    # ---------- Translation Memory (Ground-Truth Q&A / Recordings) ----------
    def list_memory(
        self,
        profile_id: Optional[int] = None,
        include_global: bool = True,
        source_lang: Optional[str] = None,
        target_lang: Optional[str] = None,
    ) -> list[dict[str, Any]]:
        with self._lock, self._connect() as conn:
            clauses: list[str] = []
            params: list[Any] = []
            if profile_id is not None:
                pids = self._profile_ids(profile_id) if include_global else [profile_id]
                clauses.append(f"profile_id IN ({','.join('?' for _ in pids)})")
                params.extend(pids)
            if source_lang:
                clauses.append("source_lang = ?")
                params.append(source_lang)
            if target_lang:
                clauses.append("target_lang = ?")
                params.append(target_lang)
            where = f"WHERE {' AND '.join(clauses)}" if clauses else ""
            rows = conn.execute(
                f"SELECT * FROM translation_memory {where} ORDER BY id DESC",
                params,
            ).fetchall()
            return [dict(r) for r in rows]

    def add_memory(
        self,
        source_text: str,
        target_text: str,
        source_lang: str = "en",
        target_lang: str = "zh",
        asr_raw: str = "",
        audio_path: str = "",
        tags: str = "",
        notes: str = "",
        source_type: str = "daily",
        profile_id: int = 1,
    ) -> dict[str, Any]:
        with self._lock, self._connect() as conn:
            now = _now_iso()
            cur = conn.execute(
                """INSERT INTO translation_memory
                   (profile_id, source_lang, target_lang, asr_raw, source_text, target_text, audio_path, tags, notes, source_type, created_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                (
                    profile_id,
                    source_lang,
                    target_lang,
                    asr_raw.strip(),
                    source_text.strip(),
                    target_text.strip(),
                    audio_path.strip(),
                    tags.strip(),
                    notes.strip(),
                    source_type,
                    now,
                ),
            )
            row = conn.execute("SELECT * FROM translation_memory WHERE id = ?", (cur.lastrowid,)).fetchone()
            return dict(row)

    def delete_memory(self, item_id: int) -> bool:
        with self._lock, self._connect() as conn:
            return conn.execute("DELETE FROM translation_memory WHERE id = ?", (item_id,)).rowcount > 0

    # ---------- TTS Pronunciation ----------
    def list_tts_rules(self, profile_id: Optional[int] = None, include_global: bool = True) -> list[dict[str, Any]]:
        with self._lock, self._connect() as conn:
            if profile_id is None:
                rows = conn.execute("SELECT * FROM tts_pronunciation ORDER BY id DESC").fetchall()
            else:
                pids = self._profile_ids(profile_id) if include_global else [profile_id]
                ph = ",".join("?" for _ in pids)
                rows = conn.execute(
                    f"SELECT * FROM tts_pronunciation WHERE profile_id IN ({ph}) ORDER BY LENGTH(term) DESC, id DESC",
                    pids,
                ).fetchall()
            return [dict(r) for r in rows]

    def add_tts_rule(
        self,
        term: str,
        spoken_form: str,
        lang: str = "en",
        notes: str = "",
        profile_id: int = 1,
    ) -> dict[str, Any]:
        with self._lock, self._connect() as conn:
            now = _now_iso()
            cur = conn.execute(
                """INSERT INTO tts_pronunciation (profile_id, lang, term, spoken_form, notes, created_at)
                   VALUES (?, ?, ?, ?, ?, ?)""",
                (profile_id, lang, term.strip(), spoken_form.strip(), notes.strip(), now),
            )
            row = conn.execute("SELECT * FROM tts_pronunciation WHERE id = ?", (cur.lastrowid,)).fetchone()
            return dict(row)

    def delete_tts_rule(self, item_id: int) -> bool:
        with self._lock, self._connect() as conn:
            return conn.execute("DELETE FROM tts_pronunciation WHERE id = ?", (item_id,)).rowcount > 0

    # ---------- Call Logs & Flagging ----------
    def add_call_log(
        self,
        channel: str,
        source_lang: str,
        target_lang: str,
        asr_raw: str,
        asr_corrected: str,
        translated_text: str,
        matched_terms: list[dict[str, Any]],
        latency_ms: int,
        audio_path: str = "",
        profile_id: int = 1,
    ) -> dict[str, Any]:
        with self._lock, self._connect() as conn:
            now = _now_iso()
            cur = conn.execute(
                """INSERT INTO call_logs
                   (profile_id, channel, source_lang, target_lang, audio_path, asr_raw, asr_corrected, translated_text, matched_terms_json, latency_ms, flagged, reviewed, created_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, ?)""",
                (
                    profile_id,
                    channel,
                    source_lang,
                    target_lang,
                    audio_path,
                    asr_raw,
                    asr_corrected,
                    translated_text,
                    json.dumps(matched_terms, ensure_ascii=False),
                    latency_ms,
                    now,
                ),
            )
            row = conn.execute("SELECT * FROM call_logs WHERE id = ?", (cur.lastrowid,)).fetchone()
            return self._inflate_call_log(row)

    def list_call_logs(self, flagged_only: bool = False, limit: int = 100) -> list[dict[str, Any]]:
        with self._lock, self._connect() as conn:
            if flagged_only:
                rows = conn.execute(
                    "SELECT * FROM call_logs WHERE flagged = 1 ORDER BY reviewed ASC, id DESC LIMIT ?",
                    (limit,),
                ).fetchall()
            else:
                rows = conn.execute(
                    "SELECT * FROM call_logs ORDER BY id DESC LIMIT ?",
                    (limit,),
                ).fetchall()
            return [self._inflate_call_log(r) for r in rows]

    def get_call_log(self, log_id: int) -> Optional[dict[str, Any]]:
        with self._lock, self._connect() as conn:
            row = conn.execute("SELECT * FROM call_logs WHERE id = ?", (log_id,)).fetchone()
            return self._inflate_call_log(row) if row else None

    def set_call_log_flag(self, log_id: int, flagged: bool) -> Optional[dict[str, Any]]:
        with self._lock, self._connect() as conn:
            conn.execute("UPDATE call_logs SET flagged = ? WHERE id = ?", (1 if flagged else 0, log_id))
            row = conn.execute("SELECT * FROM call_logs WHERE id = ?", (log_id,)).fetchone()
            return self._inflate_call_log(row) if row else None

    def mark_call_log_reviewed(self, log_id: int) -> None:
        with self._lock, self._connect() as conn:
            conn.execute("UPDATE call_logs SET reviewed = 1 WHERE id = ?", (log_id,))

    @staticmethod
    def _inflate_call_log(row: sqlite3.Row) -> dict[str, Any]:
        d = dict(row)
        try:
            d["matched_terms"] = json.loads(d.pop("matched_terms_json", "[]") or "[]")
        except json.JSONDecodeError:
            d["matched_terms"] = []
        d["flagged"] = bool(d.get("flagged"))
        d["reviewed"] = bool(d.get("reviewed"))
        return d

    # ---------- CSV Import / Export ----------
    def export_glossary_csv(self, profile_id: Optional[int] = None) -> str:
        items = self.list_glossary(profile_id=profile_id, include_global=False)
        buf = io.StringIO()
        writer = csv.DictWriter(
            buf,
            fieldnames=["profile_id", "source_lang", "target_lang", "source_term", "target_term", "category", "notes"],
        )
        writer.writeheader()
        for item in items:
            writer.writerow({k: item[k] for k in writer.fieldnames})
        return buf.getvalue()

    def import_glossary_csv(self, csv_text: str, profile_id: int = 1) -> int:
        reader = csv.DictReader(io.StringIO(csv_text.lstrip("\ufeff")))
        count = 0
        for row in reader:
            src = (row.get("source_term") or "").strip()
            tgt = (row.get("target_term") or "").strip()
            if not src or not tgt:
                continue
            self.add_glossary(
                source_term=src,
                target_term=tgt,
                source_lang=(row.get("source_lang") or "zh").strip(),
                target_lang=(row.get("target_lang") or "en").strip(),
                category=(row.get("category") or "导入术语").strip(),
                notes=(row.get("notes") or "").strip(),
                profile_id=profile_id,
            )
            count += 1
        return count

    def get_stats(self, profile_id: int = 1) -> dict[str, int]:
        return {
            "profiles": len(self.list_profiles()),
            "hotwords": len(self.list_hotwords(profile_id=profile_id)),
            "glossary": len(self.list_glossary(profile_id=profile_id)),
            "memory": len(self.list_memory(profile_id=profile_id)),
            "tts_rules": len(self.list_tts_rules(profile_id=profile_id)),
            "unreviewed_flags": sum(
                1 for item in self.list_call_logs(flagged_only=True, limit=500) if not item["reviewed"]
            ),
        }
