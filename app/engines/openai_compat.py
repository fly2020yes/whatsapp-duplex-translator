from __future__ import annotations

import json
import re
from collections.abc import AsyncIterator
from typing import Optional

import httpx
import numpy as np

from app.audio.codec import decode_audio_bytes, pcm_to_wav_bytes
from app.engines.base import ASREngine, TTSEngine, TranslationEngine, build_trade_translation_messages
from app.knowledge.retriever import RetrievalResult


_SENSEVOICE_TAG_RE = re.compile(r"<\|[^|]+\|>")
_CLAUSE_END_RE = re.compile(r"([。！？!?；;]|\.(?:\s|$))")


def clean_asr_text(text: str) -> str:
    """Remove SenseVoice emotion/language/event special tokens if present."""
    return _SENSEVOICE_TAG_RE.sub("", text or "").strip()


def format_http_error(provider: str, exc: Exception) -> str:
    if isinstance(exc, httpx.HTTPStatusError):
        code = exc.response.status_code
        body = (exc.response.text or "")[:240]
        if code == 401:
            return f"{provider} 鉴权失败 (401)：请检查 API Key 是否正确。"
        if code == 402:
            return f"{provider} 余额不足 (402)：请检查账号额度或充值状态。"
        if code == 404:
            return f"{provider} 接口或模型不存在 (404)：请检查 Base URL 和模型名称。({body})"
        if code == 429:
            return f"{provider} 请求过于频繁或配额受限 (429)：请稍后重试。({body})"
        return f"{provider} 接口返回 HTTP {code}: {body}"
    if isinstance(exc, httpx.TimeoutException):
        return f"{provider} 请求超时，请检查网络连接或代理配置。"
    return f"{provider} 调用异常: {exc}"


class _PooledHttpMixin:
    """Maintains a persistent keep-alive httpx.AsyncClient to eliminate per-sentence TLS handshakes."""

    def __init__(self, timeout: float = 20.0) -> None:
        self.timeout = timeout
        self._client: Optional[httpx.AsyncClient] = None

    def _get_client(self) -> httpx.AsyncClient:
        if self._client is None or self._client.is_closed:
            self._client = httpx.AsyncClient(
                timeout=httpx.Timeout(self.timeout, connect=8.0),
                limits=httpx.Limits(max_keepalive_connections=8, max_connections=16),
            )
        return self._client

    async def aclose(self) -> None:
        if self._client is not None and not self._client.is_closed:
            await self._client.aclose()
        self._client = None


class OpenAICompatASR(_PooledHttpMixin, ASREngine):
    """OpenAI-compatible /audio/transcriptions client with keep-alive pooling.
    Works with OpenAI Whisper, Groq Whisper, local Faster-Whisper, and compatible endpoints."""

    def __init__(
        self,
        base_url: str,
        api_key: str,
        model: str = "whisper-1",
        timeout: float = 20.0,
        provider_label: str = "ASR",
        send_language: bool = True,
        send_prompt: bool = True,
    ) -> None:
        super().__init__(timeout=timeout)
        self.base_url = base_url.rstrip("/")
        self.api_key = api_key
        self.model = model
        self.provider_label = provider_label
        self.send_language = send_language
        self.send_prompt = send_prompt

    async def transcribe(
        self,
        pcm_int16: np.ndarray,
        sample_rate: int,
        language: str,
        hotword_prompt: str = "",
    ) -> str:
        wav_bytes = pcm_to_wav_bytes(pcm_int16, sample_rate=sample_rate)
        headers = {}
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"

        data: dict[str, str] = {"model": self.model}
        if self.send_language and language:
            data["language"] = language
        if self.send_prompt and hotword_prompt:
            data["prompt"] = hotword_prompt[:800]

        client = self._get_client()
        try:
            resp = await client.post(
                f"{self.base_url}/audio/transcriptions",
                headers=headers,
                data=data,
                files={"file": ("speech.wav", wav_bytes, "audio/wav")},
            )
            # Some providers reject extra fields like prompt/language with 400/422; auto-fallback once
            if resp.status_code in (400, 422) and len(data) > 1:
                resp = await client.post(
                    f"{self.base_url}/audio/transcriptions",
                    headers=headers,
                    data={"model": self.model},
                    files={"file": ("speech.wav", wav_bytes, "audio/wav")},
                )
            resp.raise_for_status()
            payload = resp.json()
            return clean_asr_text(payload.get("text") or "")
        except Exception as exc:
            raise RuntimeError(format_http_error(self.provider_label, exc)) from exc


class OpenAICompatTranslator(_PooledHttpMixin, TranslationEngine):
    """OpenAI-compatible /chat/completions translator with keep-alive pooling and
    streaming SSE clause pipelining (works with DeepSeek, OpenAI, DashScope Qwen, Ollama)."""

    def __init__(
        self,
        base_url: str,
        api_key: str,
        model: str = "deepseek-flash",
        timeout: float = 20.0,
        provider_label: str = "LLM",
        disable_thinking: bool = False,
    ) -> None:
        super().__init__(timeout=timeout)
        self.base_url = base_url.rstrip("/")
        self.api_key = api_key
        self.model = model
        self.provider_label = provider_label
        self.disable_thinking = disable_thinking or ("deepseek" in (model or "").lower())

    def _headers(self) -> dict[str, str]:
        headers = {"Content-Type": "application/json"}
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"
        return headers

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

        messages = build_trade_translation_messages(
            text=text,
            source_lang=source_lang,
            target_lang=target_lang,
            retrieval=retrieval,
            history=history,
        )
        body = {
            "model": self.model,
            "messages": messages,
            "temperature": 0.15,
            "max_tokens": 256,
            "stream": False,
        }
        if self.disable_thinking:
            body["thinking"] = {"type": "disabled"}
        client = self._get_client()
        try:
            resp = await client.post(f"{self.base_url}/chat/completions", headers=self._headers(), json=body)
            resp.raise_for_status()
            data = resp.json()
            return (data["choices"][0]["message"]["content"] or "").strip()
        except Exception as exc:
            raise RuntimeError(format_http_error(self.provider_label, exc)) from exc

    async def translate_clauses(
        self,
        text: str,
        source_lang: str,
        target_lang: str,
        retrieval: RetrievalResult,
        history: list[dict[str, str]],
    ) -> AsyncIterator[str]:
        """Stream tokens from DeepSeek / OpenAI-compatible SSE and yield each finished sentence
        so Edge-TTS can start synthesizing immediately for lower perceived latency."""
        if not text.strip():
            return
        if retrieval.exact_memory_hit is not None:
            yield retrieval.exact_memory_hit["target_text"]
            return

        messages = build_trade_translation_messages(
            text=text,
            source_lang=source_lang,
            target_lang=target_lang,
            retrieval=retrieval,
            history=history,
        )
        body = {
            "model": self.model,
            "messages": messages,
            "temperature": 0.15,
            "max_tokens": 256,
            "stream": True,
        }
        if self.disable_thinking:
            body["thinking"] = {"type": "disabled"}
        client = self._get_client()
        buf = ""
        try:
            async with client.stream(
                "POST",
                f"{self.base_url}/chat/completions",
                headers=self._headers(),
                json=body,
            ) as resp:
                resp.raise_for_status()
                async for raw_line in resp.aiter_lines():
                    line = raw_line.strip()
                    if not line or not line.startswith("data:"):
                        continue
                    payload_str = line[5:].strip()
                    if payload_str == "[DONE]":
                        break
                    try:
                        chunk = json.loads(payload_str)
                        delta = (chunk["choices"][0].get("delta") or {}).get("content") or ""
                    except (ValueError, KeyError, IndexError):
                        continue
                    if not delta:
                        continue
                    buf += delta
                    # Emit completed sentence clauses once long enough to sound natural in TTS
                    while len(buf) >= 12:
                        m = _CLAUSE_END_RE.search(buf)
                        if not m:
                            break
                        cut = m.end()
                        clause = buf[:cut].strip()
                        buf = buf[cut:].lstrip()
                        if clause:
                            yield clause
            if buf.strip():
                yield buf.strip()
        except Exception as exc:
            raise RuntimeError(format_http_error(self.provider_label, exc)) from exc


class OpenAICompatTTS(_PooledHttpMixin, TTSEngine):
    """OpenAI-compatible /audio/speech client returning 16kHz mono int16 PCM."""

    def __init__(
        self,
        base_url: str,
        api_key: str,
        model: str = "tts-1",
        voice_zh: str = "nova",
        voice_en: str = "alloy",
        timeout: float = 20.0,
    ) -> None:
        super().__init__(timeout=timeout)
        self.base_url = base_url.rstrip("/")
        self.api_key = api_key
        self.model = model
        self.voice_zh = voice_zh
        self.voice_en = voice_en

    async def synthesize(
        self,
        text: str,
        language: str,
        target_rate: int = 16000,
    ) -> tuple[np.ndarray, int]:
        if not text.strip():
            return np.zeros(0, dtype=np.int16), target_rate
        voice = self.voice_zh if language == "zh" else self.voice_en
        headers = {"Content-Type": "application/json"}
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"
        body = {
            "model": self.model,
            "input": text,
            "voice": voice,
            "response_format": "wav",
        }
        client = self._get_client()
        try:
            resp = await client.post(f"{self.base_url}/audio/speech", headers=headers, json=body)
            resp.raise_for_status()
            return decode_audio_bytes(resp.content, filename="tts.wav", target_rate=target_rate)
        except Exception as exc:
            raise RuntimeError(format_http_error("TTS API", exc)) from exc
