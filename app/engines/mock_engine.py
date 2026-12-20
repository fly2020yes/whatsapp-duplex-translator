from __future__ import annotations

import re
import numpy as np

from app.audio.codec import float32_to_int16, generate_test_tone
from app.engines.base import ASREngine, TTSEngine, TranslationEngine
from app.knowledge.retriever import RetrievalResult


class DemoASREngine(ASREngine):
    """Offline demo ASR so users can verify hardware wiring, VAD slicing,
    knowledge-base retrieval, and daily annotation UI without any API keys."""

    async def transcribe(
        self,
        pcm_int16: np.ndarray,
        sample_rate: int,
        language: str,
        hotword_prompt: str = "",
    ) -> str:
        dur = round(pcm_int16.size / max(sample_rate, 1), 1)
        if language == "zh":
            return f"打样需要5到7天，大货交期大概25天左右。(演示识别 {dur}s)"
        return f"What is your m o cute and eff oh bee Shenzhen price? (demo {dur}s)"


class DemoTranslator(TranslationEngine):
    """Offline demo translator powered directly by the SQLite foreign-trade knowledge base."""

    async def translate(
        self,
        text: str,
        source_lang: str,
        target_lang: str,
        retrieval: RetrievalResult,
        history: list[dict[str, str]],
    ) -> str:
        if not text.strip():
            return ""
        if retrieval.exact_memory_hit is not None:
            return retrieval.exact_memory_hit["target_text"]

        # If a strong similar example exists (>= 0.72), return it directly in demo mode
        if retrieval.similar_examples and retrieval.similar_examples[0]["score"] >= 0.72:
            return retrieval.similar_examples[0]["target_text"]

        # Otherwise substitute all matched glossary terms so user sees KB rules working immediately
        out = text
        for item in retrieval.matched_glossary:
            st = item["source_term"]
            tt = item["target_term"]
            out = re.sub(re.escape(st), tt, out, flags=re.IGNORECASE)
        if out != text:
            return f"[演示译文/{target_lang}] {out}"
        return f"[演示译文/{target_lang}] {text}"


class DemoTTSEngine(TTSEngine):
    """Offline demo TTS producing a soft confirmation chime so sound-card routing can be heard."""

    async def synthesize(
        self,
        text: str,
        language: str,
        target_rate: int = 16000,
    ) -> tuple[np.ndarray, int]:
        if not text.strip():
            return np.zeros(0, dtype=np.int16), target_rate
        freq = 660.0 if language == "zh" else 880.0
        tone = generate_test_tone(freq=freq, duration=0.45, sample_rate=target_rate, amplitude=0.22)
        return float32_to_int16(tone), target_rate
