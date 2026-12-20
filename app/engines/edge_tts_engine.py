from __future__ import annotations

import asyncio

import numpy as np

from app.audio.codec import decode_audio_bytes
from app.engines.base import TTSEngine


DEFAULT_EDGE_VOICES: dict[str, str] = {
    "zh": "zh-CN-XiaoxiaoNeural",
    "en": "en-US-AndrewMultilingualNeural",
    "es": "es-ES-AlvaroNeural",
    "ar": "ar-SA-HamedNeural",
    "fr": "fr-FR-HenriNeural",
    "de": "de-DE-ConradNeural",
    "ru": "ru-RU-DmitryNeural",
    "pt": "pt-BR-AntonioNeural",
    "ja": "ja-JP-KeitaNeural",
    "ko": "ko-KR-InJoonNeural",
}


class EdgeTTSEngine(TTSEngine):
    """Free neural TTS powered by Microsoft Edge-TTS voices with multi-language fallback,
    adjustable phone-call speech rate, and single transient retry."""

    def __init__(
        self,
        voice_zh: str = "zh-CN-XiaoxiaoNeural",
        voice_en: str = "en-US-AndrewMultilingualNeural",
        rate: str = "+8%",
    ) -> None:
        self.voice_zh = voice_zh or DEFAULT_EDGE_VOICES["zh"]
        self.voice_en = voice_en or DEFAULT_EDGE_VOICES["en"]
        self.rate = rate or "+0%"

    def resolve_voice(self, language: str) -> str:
        lang = (language or "en").lower().split("-")[0]
        if lang == "zh":
            return self.voice_zh
        if lang == "en":
            return self.voice_en
        return DEFAULT_EDGE_VOICES.get(lang, self.voice_en)

    async def synthesize(
        self,
        text: str,
        language: str,
        target_rate: int = 16000,
    ) -> tuple[np.ndarray, int]:
        if not text.strip():
            return np.zeros(0, dtype=np.int16), target_rate
        import edge_tts  # type: ignore

        voice = self.resolve_voice(language)
        last_err: Exception | None = None
        for attempt in range(2):
            try:
                communicate = edge_tts.Communicate(text, voice=voice, rate=self.rate)
                mp3_chunks: list[bytes] = []
                async for chunk in communicate.stream():
                    if chunk.get("type") == "audio" and chunk.get("data"):
                        mp3_chunks.append(chunk["data"])
                if not mp3_chunks:
                    return np.zeros(0, dtype=np.int16), target_rate
                return decode_audio_bytes(b"".join(mp3_chunks), filename="edge_tts.mp3", target_rate=target_rate)
            except Exception as exc:
                last_err = exc
                if attempt == 0:
                    await asyncio.sleep(0.25)
        raise RuntimeError(f"Edge-TTS 合成失败 ({voice}): {last_err}") from last_err
