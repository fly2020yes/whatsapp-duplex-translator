from __future__ import annotations

import os
from pathlib import Path
from typing import Optional

import yaml
from pydantic import BaseModel, Field


BASE_DIR = Path(__file__).resolve().parent.parent
CONFIG_PATH = BASE_DIR / "config.yaml"
ENV_PATH = BASE_DIR / ".env"
DATA_DIR = BASE_DIR / "data"
CLIPS_DIR = DATA_DIR / "clips"
DB_PATH = DATA_DIR / "knowledge.db"


def load_dotenv_map(env_path: Path = ENV_PATH) -> dict[str, str]:
    """Read key=value pairs from .env without modifying process env globally."""
    values: dict[str, str] = {}
    if not env_path.exists():
        return values
    for raw_line in env_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        k = k.strip()
        v = v.strip()
        if len(v) >= 2 and v[0] == v[-1] and v[0] in ("'", '"'):
            v = v[1:-1]
        if k:
            values[k] = v
    return values


def _lookup_env(names: list[str], dotenv_map: dict[str, str]) -> tuple[str, str]:
    for name in names:
        val = (os.environ.get(name) or dotenv_map.get(name) or "").strip()
        if val:
            return val, f"env:{name}"
    return "", "missing"


def _url_env_candidates(base_url: str) -> list[str]:
    low = (base_url or "").lower()
    if "siliconflow" in low:
        return ["SILICONFLOW_API_KEY"]
    if "dashscope" in low or "aliyuncs" in low:
        return ["DASHSCOPE_API_KEY"]
    if "deepseek" in low:
        return ["DEEPSEEK_API_KEY"]
    return ["OPENAI_API_KEY"]


class AudioConfig(BaseModel):
    host_api: str = "Windows WASAPI"
    sample_rate: int = 16000
    frame_ms: int = 20
    card1_input_device: Optional[int] = None
    card1_output_device: Optional[int] = None
    card1_input_gain: float = Field(default=1.0, ge=0.05, le=4.0)
    card1_output_gain: float = Field(default=0.25, ge=0.01, le=2.0)
    card2_input_device: Optional[int] = None
    card2_output_device: Optional[int] = None
    card2_input_gain: float = Field(default=1.0, ge=0.05, le=4.0)
    card2_output_gain: float = Field(default=0.25, ge=0.01, le=2.0)


class VadConfig(BaseModel):
    energy_threshold: float = Field(default=0.015, ge=0.001, le=0.5)
    ducking_multiplier: float = Field(default=2.5, ge=1.0, le=10.0)
    silence_ms: int = Field(default=550, ge=150, le=3000)
    min_speech_ms: int = Field(default=350, ge=100, le=3000)
    max_speech_ms: int = Field(default=12000, ge=2000, le=30000)
    pre_roll_ms: int = Field(default=240, ge=0, le=1000)


class ChannelsConfig(BaseModel):
    a_to_b_source_lang: str = "en"
    a_to_b_target_lang: str = "zh"
    b_to_a_source_lang: str = "zh"
    b_to_a_target_lang: str = "en"
    active_profile_id: int = 1
    context_turns: int = Field(default=4, ge=0, le=20)
    echo_window_sec: float = Field(default=6.0, ge=1.0, le=30.0)
    echo_similarity_threshold: float = Field(default=0.82, ge=0.5, le=1.0)
    record_clips: bool = True


class EnginesConfig(BaseModel):
    # asr_provider: demo | siliconflow | dashscope | openai_compat
    asr_provider: str = "demo"
    asr_base_url: str = "https://api.siliconflow.cn/v1"
    asr_api_key: str = ""
    asr_model: str = "FunAudioLLM/SenseVoiceSmall"

    # llm_provider: demo | deepseek | openai_compat
    llm_provider: str = "demo"
    llm_base_url: str = "https://api.deepseek.com/v1"
    llm_api_key: str = ""
    llm_model: str = "deepseek-flash"

    # tts_provider: demo | edge_tts | openai_compat
    tts_provider: str = "demo"
    tts_base_url: str = "https://api.openai.com/v1"
    tts_api_key: str = ""
    tts_model: str = "tts-1"
    tts_voice_zh: str = "zh-CN-XiaoxiaoNeural"
    tts_voice_en: str = "en-US-AndrewMultilingualNeural"
    tts_rate: str = "+8%"
    tts_openai_voice_zh: str = "nova"
    tts_openai_voice_en: str = "alloy"


class ServerConfig(BaseModel):
    host: str = "127.0.0.1"
    port: int = 8765


class AppConfig(BaseModel):
    audio: AudioConfig = Field(default_factory=AudioConfig)
    vad: VadConfig = Field(default_factory=VadConfig)
    channels: ChannelsConfig = Field(default_factory=ChannelsConfig)
    engines: EnginesConfig = Field(default_factory=EnginesConfig)
    server: ServerConfig = Field(default_factory=ServerConfig)


def resolve_engine_secrets(cfg: EnginesConfig, env_path: Path = ENV_PATH) -> dict[str, str]:
    """Resolve effective API keys and their source ('config', 'env:VAR', 'not_required', 'missing')."""
    dotenv_map = load_dotenv_map(env_path)

    # ASR key
    if cfg.asr_provider == "demo":
        asr_key, asr_src = "", "not_required"
    elif cfg.asr_api_key.strip():
        asr_key, asr_src = cfg.asr_api_key.strip(), "config"
    else:
        if cfg.asr_provider == "siliconflow":
            cands = ["SILICONFLOW_API_KEY", "ASR_API_KEY"]
        elif cfg.asr_provider == "dashscope":
            cands = ["DASHSCOPE_API_KEY", "ASR_API_KEY"]
        else:
            cands = ["ASR_API_KEY", *_url_env_candidates(cfg.asr_base_url), "OPENAI_API_KEY"]
        asr_key, asr_src = _lookup_env(cands, dotenv_map)

    # LLM key
    if cfg.llm_provider == "demo":
        llm_key, llm_src = "", "not_required"
    elif cfg.llm_api_key.strip():
        llm_key, llm_src = cfg.llm_api_key.strip(), "config"
    else:
        if cfg.llm_provider == "deepseek":
            cands = ["DEEPSEEK_API_KEY", "LLM_API_KEY"]
        else:
            cands = ["LLM_API_KEY", *_url_env_candidates(cfg.llm_base_url), "OPENAI_API_KEY"]
        llm_key, llm_src = _lookup_env(cands, dotenv_map)

    # TTS key
    if cfg.tts_provider in ("demo", "edge_tts"):
        tts_key, tts_src = "", "not_required"
    elif cfg.tts_api_key.strip():
        tts_key, tts_src = cfg.tts_api_key.strip(), "config"
    else:
        cands = ["TTS_API_KEY", *_url_env_candidates(cfg.tts_base_url), "OPENAI_API_KEY"]
        tts_key, tts_src = _lookup_env(cands, dotenv_map)

    return {
        "asr_key": asr_key,
        "asr_source": asr_src,
        "llm_key": llm_key,
        "llm_source": llm_src,
        "tts_key": tts_key,
        "tts_source": tts_src,
    }


def ensure_directories() -> None:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    CLIPS_DIR.mkdir(parents=True, exist_ok=True)


def load_config(path: Path = CONFIG_PATH) -> AppConfig:
    ensure_directories()
    if not path.exists():
        cfg = AppConfig()
        save_config(cfg, path)
        return cfg
    with path.open("r", encoding="utf-8") as f:
        raw = yaml.safe_load(f) or {}
    return AppConfig.model_validate(raw)


def save_config(cfg: AppConfig, path: Path = CONFIG_PATH) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8") as f:
        yaml.safe_dump(
            cfg.model_dump(mode="python"),
            f,
            allow_unicode=True,
            sort_keys=False,
        )
