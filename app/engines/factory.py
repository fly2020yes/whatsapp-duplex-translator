from __future__ import annotations

from app.config import EnginesConfig, resolve_engine_secrets
from app.engines.base import ASREngine, TTSEngine, TranslationEngine
from app.engines.edge_tts_engine import EdgeTTSEngine
from app.engines.mock_engine import DemoASREngine, DemoTTSEngine, DemoTranslator
from app.engines.openai_compat import OpenAICompatASR, OpenAICompatTTS, OpenAICompatTranslator
from app.engines.providers import DashScopeASR, DeepSeekTranslator, SiliconFlowASR


def build_engines(cfg: EnginesConfig) -> tuple[ASREngine, TranslationEngine, TTSEngine]:
    secrets = resolve_engine_secrets(cfg)
    asr_key = secrets["asr_key"]
    llm_key = secrets["llm_key"]
    tts_key = secrets["tts_key"]

    if cfg.asr_provider == "siliconflow":
        asr: ASREngine = SiliconFlowASR(
            base_url=cfg.asr_base_url,
            api_key=asr_key,
            model=cfg.asr_model,
        )
    elif cfg.asr_provider == "dashscope":
        asr = DashScopeASR(
            base_url=cfg.asr_base_url,
            api_key=asr_key,
            model=cfg.asr_model,
        )
    elif cfg.asr_provider == "openai_compat":
        asr = OpenAICompatASR(
            base_url=cfg.asr_base_url,
            api_key=asr_key,
            model=cfg.asr_model,
        )
    else:
        asr = DemoASREngine()

    if cfg.llm_provider == "deepseek":
        translator: TranslationEngine = DeepSeekTranslator(
            base_url=cfg.llm_base_url,
            api_key=llm_key,
            model=cfg.llm_model,
        )
    elif cfg.llm_provider == "openai_compat":
        translator = OpenAICompatTranslator(
            base_url=cfg.llm_base_url,
            api_key=llm_key,
            model=cfg.llm_model,
        )
    else:
        translator = DemoTranslator()

    if cfg.tts_provider == "edge_tts":
        tts: TTSEngine = EdgeTTSEngine(
            voice_zh=cfg.tts_voice_zh,
            voice_en=cfg.tts_voice_en,
            rate=cfg.tts_rate,
        )
    elif cfg.tts_provider == "openai_compat":
        tts = OpenAICompatTTS(
            base_url=cfg.tts_base_url,
            api_key=tts_key,
            model=cfg.tts_model,
            voice_zh=cfg.tts_openai_voice_zh,
            voice_en=cfg.tts_openai_voice_en,
        )
    else:
        tts = DemoTTSEngine()

    return asr, translator, tts
