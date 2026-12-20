from __future__ import annotations

from abc import ABC, abstractmethod
from collections.abc import AsyncIterator

import numpy as np

from app.knowledge.retriever import RetrievalResult


LANG_NAMES = {
    "zh": "Chinese (Simplified)",
    "en": "English",
    "es": "Spanish",
    "fr": "French",
    "de": "German",
    "ar": "Arabic",
    "ru": "Russian",
    "pt": "Portuguese",
    "ja": "Japanese",
    "ko": "Korean",
}


def build_trade_translation_messages(
    text: str,
    source_lang: str,
    target_lang: str,
    retrieval: RetrievalResult,
    history: list[dict[str, str]],
) -> list[dict[str, str]]:
    """Construct a low-latency, high-precision foreign-trade interpreter prompt
    combining matched glossary terms, retrieved ground-truth examples, and recent turns."""
    src_name = LANG_NAMES.get(source_lang, source_lang)
    tgt_name = LANG_NAMES.get(target_lang, target_lang)

    sys_lines = [
        f"You are a real-time simultaneous phone interpreter for international trade ({src_name} -> {tgt_name}).",
        "Rules:",
        "1. Output ONLY the spoken translation in the target language. Never answer the speaker, never explain, never add quotes or notes.",
        "2. Strictly preserve all numbers, prices, quantities, currencies, dates, Incoterms, and product model codes.",
        "3. Sound natural, polite, and professional like an experienced foreign-trade sales manager on a phone call.",
    ]

    if retrieval.matched_glossary:
        sys_lines.append("\nMandatory trade terminology (use these exact translations when applicable):")
        for item in retrieval.matched_glossary:
            note = f" ({item['notes']})" if item.get("notes") else ""
            sys_lines.append(f"- {item['source_term']} => {item['target_term']}{note}")

    if retrieval.similar_examples:
        sys_lines.append("\nApproved reference translations from this company's knowledge base:")
        for ex in retrieval.similar_examples:
            sys_lines.append(f"- Source: {ex['source_text']}\n  Approved: {ex['target_text']}")

    if history:
        sys_lines.append("\nRecent call context (for pronoun/topic continuity only, do not re-translate):")
        for turn in history[-6:]:
            sys_lines.append(f"- [{turn['speaker']}] {turn['source']} -> {turn['target']}")

    return [
        {"role": "system", "content": "\n".join(sys_lines)},
        {"role": "user", "content": text},
    ]


class ASREngine(ABC):
    @abstractmethod
    async def transcribe(
        self,
        pcm_int16: np.ndarray,
        sample_rate: int,
        language: str,
        hotword_prompt: str = "",
    ) -> str:
        ...

    async def aclose(self) -> None:
        return None


class TranslationEngine(ABC):
    @abstractmethod
    async def translate(
        self,
        text: str,
        source_lang: str,
        target_lang: str,
        retrieval: RetrievalResult,
        history: list[dict[str, str]],
    ) -> str:
        ...

    async def translate_clauses(
        self,
        text: str,
        source_lang: str,
        target_lang: str,
        retrieval: RetrievalResult,
        history: list[dict[str, str]],
    ) -> AsyncIterator[str]:
        """Yield translated clauses progressively so TTS can start speaking early.
        Default implementation falls back to yielding the full translation at once."""
        full = await self.translate(
            text=text,
            source_lang=source_lang,
            target_lang=target_lang,
            retrieval=retrieval,
            history=history,
        )
        if full.strip():
            yield full.strip()

    async def aclose(self) -> None:
        return None


class TTSEngine(ABC):
    @abstractmethod
    async def synthesize(
        self,
        text: str,
        language: str,
        target_rate: int = 16000,
    ) -> tuple[np.ndarray, int]:
        ...

    async def aclose(self) -> None:
        return None
