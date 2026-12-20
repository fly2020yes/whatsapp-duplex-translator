from __future__ import annotations

import math
import re
from collections import Counter
from dataclasses import dataclass, field
from typing import Any

from app.knowledge.db import KnowledgeDB


_LATIN_WORD_RE = re.compile(r"[a-z0-9][a-z0-9\-/]*", re.IGNORECASE)
_CJK_RE = re.compile(r"[\u4e00-\u9fff]+")
_PUNCT_RE = re.compile(r"[^\w\u4e00-\u9fff]+")


def normalize_text(text: str) -> str:
    return _PUNCT_RE.sub(" ", text.lower()).strip()


def tokenize_mixed(text: str) -> list[str]:
    """Mixed Chinese + English tokenizer producing English words + CJK unigrams/bigrams
    for fast, zero-dependency lexical/semantic similarity retrieval."""
    tokens: list[str] = []
    lower = text.lower()
    tokens.extend(_LATIN_WORD_RE.findall(lower))
    for seg in _CJK_RE.findall(lower):
        # Unigrams + bigrams capture Chinese trade phrases well
        for ch in seg:
            tokens.append(ch)
        for i in range(len(seg) - 1):
            tokens.append(seg[i : i + 2])
    return tokens


def text_similarity(a: str, b: str) -> float:
    """Cosine similarity over mixed word + CJK n-gram bags."""
    na, nb = normalize_text(a), normalize_text(b)
    if not na or not nb:
        return 0.0
    if na == nb:
        return 1.0
    ca = Counter(tokenize_mixed(na))
    cb = Counter(tokenize_mixed(nb))
    if not ca or not cb:
        return 0.0
    dot = sum(ca[k] * cb[k] for k in ca.keys() & cb.keys())
    norm_a = math.sqrt(sum(v * v for v in ca.values()))
    norm_b = math.sqrt(sum(v * v for v in cb.values()))
    if norm_a == 0 or norm_b == 0:
        return 0.0
    return dot / (norm_a * norm_b)


def _is_ascii_term(term: str) -> bool:
    return all(ord(c) < 128 for c in term)


@dataclass
class RetrievalResult:
    asr_raw: str
    asr_corrected: str
    applied_hotword_fixes: list[dict[str, str]] = field(default_factory=list)
    matched_glossary: list[dict[str, Any]] = field(default_factory=list)
    similar_examples: list[dict[str, Any]] = field(default_factory=list)
    exact_memory_hit: dict[str, Any] | None = None


class ForeignTradeRetriever:
    """Sub-5ms local retriever connecting the SQLite knowledge base to ASR, LLM, and TTS."""

    def __init__(self, db: KnowledgeDB) -> None:
        self.db = db

    def get_asr_prompt(self, profile_id: int, source_lang: str, max_terms: int = 40) -> str:
        """Build a concise hotword prompt for Whisper / streaming ASR biasing."""
        terms: list[str] = []
        seen: set[str] = set()

        for row in self.db.list_hotwords(profile_id=profile_id, include_global=True):
            if row["lang"] not in (source_lang, "all"):
                continue
            t = row["correct_term"].strip()
            if t and t.lower() not in seen:
                seen.add(t.lower())
                terms.append(t)

        for row in self.db.list_glossary(profile_id=profile_id, include_global=True, source_lang=source_lang):
            t = row["source_term"].strip()
            if t and t.lower() not in seen:
                seen.add(t.lower())
                terms.append(t)

        if not terms:
            return ""
        selected = terms[:max_terms]
        if source_lang == "zh":
            return "外贸常用术语与型号：" + "、".join(selected)
        return "Foreign trade terms and product codes: " + ", ".join(selected)

    def correct_asr_text(
        self,
        text: str,
        profile_id: int,
        source_lang: str,
    ) -> tuple[str, list[dict[str, str]]]:
        """Apply learned accent/homophone correction rules before translation."""
        corrected = text
        applied: list[dict[str, str]] = []
        rules = self.db.list_hotwords(profile_id=profile_id, include_global=True)
        # Longer wrong phrases first so multi-word corrections win
        rules = [
            r
            for r in rules
            if r["wrong_phrase"] and r["lang"] in (source_lang, "all")
        ]
        rules.sort(key=lambda r: len(r["wrong_phrase"]), reverse=True)

        for r in rules:
            wrong = r["wrong_phrase"]
            right = r["correct_term"]
            if _is_ascii_term(wrong):
                pattern = re.compile(rf"(?<!\w){re.escape(wrong)}(?!\w)", re.IGNORECASE)
            else:
                pattern = re.compile(re.escape(wrong), re.IGNORECASE)
            new_text, count = pattern.subn(right, corrected)
            if count > 0:
                corrected = new_text
                applied.append({"wrong": wrong, "correct": right})
        return corrected, applied

    def match_glossary(
        self,
        text: str,
        profile_id: int,
        source_lang: str,
        target_lang: str,
    ) -> list[dict[str, Any]]:
        """Find all matching domain terms for the active profile (+ global profile 1).
        Profile-specific terms override global ones when the same source_term exists."""
        rows = self.db.list_glossary(
            profile_id=profile_id,
            include_global=True,
            source_lang=source_lang,
            target_lang=target_lang,
        )
        matched: list[dict[str, Any]] = []
        seen_terms: set[str] = set()
        for row in rows:
            term = row["source_term"]
            key = term.lower()
            if key in seen_terms:
                continue
            if _is_ascii_term(term):
                hit = re.search(rf"(?<!\w){re.escape(term)}(?!\w)", text, re.IGNORECASE) is not None
            else:
                hit = term.lower() in text.lower()
            if hit:
                seen_terms.add(key)
                matched.append(
                    {
                        "id": row["id"],
                        "source_term": term,
                        "target_term": row["target_term"],
                        "category": row["category"],
                        "notes": row["notes"],
                    }
                )
        return matched

    def retrieve_similar_examples(
        self,
        text: str,
        profile_id: int,
        source_lang: str,
        target_lang: str,
        top_k: int = 3,
        min_score: float = 0.28,
    ) -> tuple[list[dict[str, Any]], dict[str, Any] | None]:
        """Retrieve the most similar ground-truth Q&A pairs from translation_memory."""
        candidates = self.db.list_memory(
            profile_id=profile_id,
            include_global=True,
            source_lang=source_lang,
            target_lang=target_lang,
        )
        scored: list[tuple[float, dict[str, Any]]] = []
        for item in candidates:
            # Compare against both corrected source_text and raw ASR transcript
            s1 = text_similarity(text, item["source_text"])
            s2 = text_similarity(text, item.get("asr_raw") or "") if item.get("asr_raw") else 0.0
            score = max(s1, s2)
            # Slight boost for profile-specific ground truth over global profile
            if profile_id != 1 and item["profile_id"] == profile_id:
                score = min(1.0, score + 0.05)
            if score >= min_score:
                scored.append((score, item))

        scored.sort(key=lambda pair: pair[0], reverse=True)
        examples: list[dict[str, Any]] = []
        exact_hit: dict[str, Any] | None = None
        for score, item in scored[:top_k]:
            entry = {
                "id": item["id"],
                "source_text": item["source_text"],
                "target_text": item["target_text"],
                "score": round(score, 3),
                "tags": item.get("tags", ""),
                "notes": item.get("notes", ""),
            }
            examples.append(entry)
            if exact_hit is None and score >= 0.96:
                exact_hit = entry
        return examples, exact_hit

    def build_translation_context(
        self,
        asr_raw: str,
        profile_id: int,
        source_lang: str,
        target_lang: str,
    ) -> RetrievalResult:
        corrected, fixes = self.correct_asr_text(asr_raw, profile_id=profile_id, source_lang=source_lang)
        glossary = self.match_glossary(
            corrected,
            profile_id=profile_id,
            source_lang=source_lang,
            target_lang=target_lang,
        )
        examples, exact_hit = self.retrieve_similar_examples(
            corrected,
            profile_id=profile_id,
            source_lang=source_lang,
            target_lang=target_lang,
        )
        return RetrievalResult(
            asr_raw=asr_raw,
            asr_corrected=corrected,
            applied_hotword_fixes=fixes,
            matched_glossary=glossary,
            similar_examples=examples,
            exact_memory_hit=exact_hit,
        )

    def apply_tts_pronunciation(self, text: str, profile_id: int, target_lang: str) -> str:
        """Expand trade acronyms & product codes for clear TTS speech."""
        spoken = text
        rules = self.db.list_tts_rules(profile_id=profile_id, include_global=True)
        for r in rules:
            if r["lang"] not in (target_lang, "all"):
                continue
            term = r["term"]
            replacement = r["spoken_form"]
            if _is_ascii_term(term):
                pattern = re.compile(rf"(?<!\w){re.escape(term)}(?!\w)")
            else:
                pattern = re.compile(re.escape(term))
            spoken = pattern.sub(replacement, spoken)
        return spoken
