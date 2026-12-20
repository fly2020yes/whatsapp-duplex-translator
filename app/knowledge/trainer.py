from __future__ import annotations

import difflib
import re
from typing import Any

from app.knowledge.db import KnowledgeDB
from app.knowledge.retriever import ForeignTradeRetriever, text_similarity


_TOKEN_SPLIT_RE = re.compile(r"[A-Za-z0-9\-/]+|[\u4e00-\u9fff]")


def extract_correction_suggestions(asr_raw: str, corrected_source: str) -> list[dict[str, str]]:
    """Diff raw ASR output against the user's ground-truth transcript and propose
    reusable accent/homophone hotword rules (wrong_phrase -> correct_term)."""
    raw_tokens = _TOKEN_SPLIT_RE.findall(asr_raw.strip())
    cor_tokens = _TOKEN_SPLIT_RE.findall(corrected_source.strip())
    if not raw_tokens or not cor_tokens:
        return []

    matcher = difflib.SequenceMatcher(
        None,
        [t.lower() for t in raw_tokens],
        [t.lower() for t in cor_tokens],
    )
    suggestions: list[dict[str, str]] = []
    seen: set[tuple[str, str]] = set()
    for tag, i1, i2, j1, j2 in matcher.get_opcodes():
        if tag != "replace":
            continue
        wrong_span = raw_tokens[i1:i2]
        right_span = cor_tokens[j1:j2]
        # Skip huge rewrites; focus on compact 1..5 token term corrections
        if len(wrong_span) > 5 or len(right_span) > 5:
            continue
        wrong_str = _join_tokens(wrong_span)
        right_str = _join_tokens(right_span)
        if wrong_str.lower() == right_str.lower():
            continue
        key = (wrong_str.lower(), right_str.lower())
        if key not in seen:
            seen.add(key)
            suggestions.append({"wrong_phrase": wrong_str, "correct_term": right_str})
    return suggestions


def _join_tokens(tokens: list[str]) -> str:
    if not tokens:
        return ""
    out = tokens[0]
    for tok in tokens[1:]:
        prev_cjk = "\u4e00" <= out[-1] <= "\u9fff"
        curr_cjk = "\u4e00" <= tok[0] <= "\u9fff"
        if prev_cjk and curr_cjk:
            out += tok
        else:
            out += " " + tok
    return out


class ForeignTradeTrainer:
    """Handles daily voice annotation, call error review, and regression checks."""

    def __init__(self, db: KnowledgeDB, retriever: ForeignTradeRetriever) -> None:
        self.db = db
        self.retriever = retriever

    def save_annotated_sample(
        self,
        *,
        profile_id: int,
        source_lang: str,
        target_lang: str,
        asr_raw: str,
        source_text: str,
        target_text: str,
        audio_path: str = "",
        tags: str = "",
        notes: str = "",
        source_type: str = "daily",
        hotwords_to_add: list[dict[str, str]] | None = None,
        glossary_to_add: list[dict[str, str]] | None = None,
        call_log_id: int | None = None,
    ) -> dict[str, Any]:
        memory_item = self.db.add_memory(
            profile_id=profile_id,
            source_lang=source_lang,
            target_lang=target_lang,
            asr_raw=asr_raw,
            source_text=source_text,
            target_text=target_text,
            audio_path=audio_path,
            tags=tags,
            notes=notes,
            source_type=source_type,
        )

        added_hotwords = []
        for hw in hotwords_to_add or []:
            correct = (hw.get("correct_term") or "").strip()
            wrong = (hw.get("wrong_phrase") or "").strip()
            if correct:
                added_hotwords.append(
                    self.db.add_hotword(
                        profile_id=profile_id,
                        lang=source_lang,
                        wrong_phrase=wrong,
                        correct_term=correct,
                        weight=1.8,
                        notes=f"来自语料标注 #{memory_item['id']}",
                    )
                )

        added_glossary = []
        for gl in glossary_to_add or []:
            st = (gl.get("source_term") or "").strip()
            tt = (gl.get("target_term") or "").strip()
            if st and tt:
                added_glossary.append(
                    self.db.add_glossary(
                        profile_id=profile_id,
                        source_lang=source_lang,
                        target_lang=target_lang,
                        source_term=st,
                        target_term=tt,
                        category=(gl.get("category") or "语料提取").strip(),
                        notes=(gl.get("notes") or f"来自语料标注 #{memory_item['id']}").strip(),
                    )
                )

        if call_log_id is not None:
            self.db.mark_call_log_reviewed(call_log_id)

        return {
            "memory": memory_item,
            "added_hotwords": added_hotwords,
            "added_glossary": added_glossary,
        }

    async def run_regression_eval(self, translator: Any, profile_id: int) -> dict[str, Any]:
        """Re-run saved ground-truth samples through the current retriever + translator
        to measure how accurately the knowledge base reproduces standard answers."""
        samples = self.db.list_memory(profile_id=profile_id, include_global=True)
        results: list[dict[str, Any]] = []
        total_score = 0.0
        for item in samples:
            raw_in = item.get("asr_raw") or item["source_text"]
            ctx = self.retriever.build_translation_context(
                asr_raw=raw_in,
                profile_id=profile_id,
                source_lang=item["source_lang"],
                target_lang=item["target_lang"],
            )
            predicted = await translator.translate(
                text=ctx.asr_corrected,
                source_lang=item["source_lang"],
                target_lang=item["target_lang"],
                retrieval=ctx,
                history=[],
            )
            score = text_similarity(predicted, item["target_text"])
            total_score += score
            results.append(
                {
                    "id": item["id"],
                    "asr_raw": raw_in,
                    "asr_corrected": ctx.asr_corrected,
                    "expected": item["target_text"],
                    "predicted": predicted,
                    "similarity": round(score, 3),
                    "passed": score >= 0.85,
                    "matched_terms": [m["source_term"] for m in ctx.matched_glossary],
                }
            )
        avg = round(total_score / len(samples), 3) if samples else 1.0
        passed_count = sum(1 for r in results if r["passed"])
        return {
            "total": len(samples),
            "passed": passed_count,
            "avg_similarity": avg,
            "items": results,
        }
