from __future__ import annotations

import base64

import numpy as np

from app.audio.codec import pcm_to_wav_bytes
from app.engines.base import ASREngine
from app.engines.openai_compat import (
    OpenAICompatASR,
    OpenAICompatTranslator,
    _PooledHttpMixin,
    clean_asr_text,
    format_http_error,
)


class SiliconFlowASR(OpenAICompatASR):
    """Dedicated SiliconFlow (硅基流动) ASR adapter for FunAudioLLM/SenseVoiceSmall
    and TeleAI/TeleSpeechASR. Sends clean multipart fields and strips SenseVoice tags."""

    def __init__(
        self,
        api_key: str,
        model: str = "FunAudioLLM/SenseVoiceSmall",
        base_url: str = "https://api.siliconflow.cn/v1",
        timeout: float = 20.0,
    ) -> None:
        super().__init__(
            base_url=base_url or "https://api.siliconflow.cn/v1",
            api_key=api_key,
            model=model or "FunAudioLLM/SenseVoiceSmall",
            timeout=timeout,
            provider_label="硅基流动 ASR",
            send_language=False,
            send_prompt=False,
        )


class DashScopeASR(_PooledHttpMixin, ASREngine):
    """Dedicated Aliyun Bailian / DashScope (阿里百炼) ASR adapter using the
    compatible-mode multimodal /chat/completions endpoint (qwen3-asr-flash / qwen-audio-turbo).
    Supports injecting foreign-trade hotwords directly into the system prompt."""

    def __init__(
        self,
        api_key: str,
        model: str = "qwen3-asr-flash",
        base_url: str = "https://dashscope.aliyuncs.com/compatible-mode/v1",
        timeout: float = 20.0,
    ) -> None:
        super().__init__(timeout=timeout)
        self.base_url = (base_url or "https://dashscope.aliyuncs.com/compatible-mode/v1").rstrip("/")
        self.api_key = api_key
        self.model = model or "qwen3-asr-flash"

    async def transcribe(
        self,
        pcm_int16: np.ndarray,
        sample_rate: int,
        language: str,
        hotword_prompt: str = "",
    ) -> str:
        wav_bytes = pcm_to_wav_bytes(pcm_int16, sample_rate=sample_rate)
        b64_audio = base64.b64encode(wav_bytes).decode("ascii")
        headers = {"Content-Type": "application/json"}
        if self.api_key:
            headers["Authorization"] = f"Bearer {self.api_key}"

        messages = []
        if hotword_prompt:
            messages.append({"role": "system", "content": hotword_prompt[:800]})
        messages.append(
            {
                "role": "user",
                "content": [
                    {
                        "type": "input_audio",
                        "input_audio": {
                            "data": f"data:audio/wav;base64,{b64_audio}",
                            "format": "wav",
                        },
                    }
                ],
            }
        )
        body: dict = {
            "model": self.model,
            "messages": messages,
            "stream": False,
        }
        # Pass DashScope asr_options language hint when targeting qwen3-asr models
        if "asr" in self.model.lower() and language:
            body["extra_body"] = {"asr_options": {"language": language, "enable_itn": True}}

        client = self._get_client()
        try:
            resp = await client.post(f"{self.base_url}/chat/completions", headers=headers, json=body)
            if resp.status_code in (400, 422) and "extra_body" in body:
                body.pop("extra_body", None)
                resp = await client.post(f"{self.base_url}/chat/completions", headers=headers, json=body)
            resp.raise_for_status()
            data = resp.json()
            content = data["choices"][0]["message"]["content"]
            if isinstance(content, list):
                text = "".join(part.get("text", "") for part in content if isinstance(part, dict))
            else:
                text = str(content or "")
            return clean_asr_text(text)
        except Exception as exc:
            raise RuntimeError(format_http_error("阿里百炼 ASR", exc)) from exc


class DeepSeekTranslator(OpenAICompatTranslator):
    """Dedicated DeepSeek translator pre-configured with DeepSeek endpoint, streaming support,
    and thinking disabled by default for ultra-low-latency live voice translation."""

    def __init__(
        self,
        api_key: str,
        model: str = "deepseek-flash",
        base_url: str = "https://api.deepseek.com/v1",
        timeout: float = 20.0,
    ) -> None:
        super().__init__(
            base_url=base_url or "https://api.deepseek.com/v1",
            api_key=api_key,
            model=model or "deepseek-flash",
            timeout=timeout,
            provider_label="DeepSeek 翻译",
            disable_thinking=True,
        )
