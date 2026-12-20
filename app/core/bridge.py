from __future__ import annotations

import asyncio
from collections import deque
from typing import Any, Optional

from app.audio.stream import SoundCardIO
from app.audio.vad import EchoGuard
from app.config import AppConfig, resolve_engine_secrets, save_config
from app.core.channel import TranslationChannel
from app.engines.base import ASREngine, TTSEngine, TranslationEngine
from app.engines.factory import build_engines
from app.knowledge.db import KnowledgeDB
from app.knowledge.retriever import ForeignTradeRetriever


class DuplexBridge:
    """Top-level full-duplex orchestrator bridging Phone A (Card 1) and Phone B (Card 2)."""

    def __init__(self, cfg: AppConfig, db: KnowledgeDB, retriever: ForeignTradeRetriever) -> None:
        self.cfg = cfg
        self.db = db
        self.retriever = retriever
        self.mode: str = "stopped"  # stopped | translating | loopback

        self._asr, self._translator, self._tts = build_engines(cfg.engines)
        self._history: deque[dict[str, str]] = deque(maxlen=max(1, cfg.channels.context_turns * 2))
        self.echo_guard = EchoGuard(
            window_sec=cfg.channels.echo_window_sec,
            similarity_threshold=cfg.channels.echo_similarity_threshold,
        )

        self.card1 = SoundCardIO(
            name="声卡 1 (手机 A)",
            input_device=cfg.audio.card1_input_device,
            output_device=cfg.audio.card1_output_device,
            internal_rate=cfg.audio.sample_rate,
            frame_ms=cfg.audio.frame_ms,
            input_gain=cfg.audio.card1_input_gain,
            output_gain=cfg.audio.card1_output_gain,
        )
        self.card2 = SoundCardIO(
            name="声卡 2 (手机 B)",
            input_device=cfg.audio.card2_input_device,
            output_device=cfg.audio.card2_output_device,
            internal_rate=cfg.audio.sample_rate,
            frame_ms=cfg.audio.frame_ms,
            input_gain=cfg.audio.card2_input_gain,
            output_gain=cfg.audio.card2_output_gain,
        )

        self.channel_a_to_b = TranslationChannel(
            channel_id="A_to_B",
            speaker_label="Phone A (外商)",
            source_card=self.card1,
            target_card=self.card2,
            source_card_key="card1",
            target_card_key="card2",
            cfg=self.cfg,
            db=self.db,
            retriever=self.retriever,
            echo_guard=self.echo_guard,
            get_engines=self.get_engines,
            get_history=self.get_history,
            append_history=self.append_history,
            emit_event=self.broadcast,
        )
        self.channel_b_to_a = TranslationChannel(
            channel_id="B_to_A",
            speaker_label="Phone B (我方)",
            source_card=self.card2,
            target_card=self.card1,
            source_card_key="card2",
            target_card_key="card1",
            cfg=self.cfg,
            db=self.db,
            retriever=self.retriever,
            echo_guard=self.echo_guard,
            get_engines=self.get_engines,
            get_history=self.get_history,
            append_history=self.append_history,
            emit_event=self.broadcast,
        )

        self._subscribers: set[asyncio.Queue[dict[str, Any]]] = set()
        self._telemetry_task: Optional[asyncio.Task] = None

    def get_engines(self) -> tuple[ASREngine, TranslationEngine, TTSEngine]:
        return self._asr, self._translator, self._tts

    def reload_engines(self) -> None:
        old = (self._asr, self._translator, self._tts)
        self._asr, self._translator, self._tts = build_engines(self.cfg.engines)
        try:
            loop = asyncio.get_running_loop()
            for eng in old:
                loop.create_task(eng.aclose())
        except RuntimeError:
            pass

    async def aclose(self) -> None:
        await self.stop()
        for eng in (self._asr, self._translator, self._tts):
            try:
                await eng.aclose()
            except Exception:
                pass

    def get_history(self) -> list[dict[str, str]]:
        return list(self._history)

    def append_history(self, speaker: str, source: str, target: str) -> None:
        self._history.append({"speaker": speaker, "source": source, "target": target})

    def clear_history(self) -> None:
        self._history.clear()

    def apply_config(self, new_cfg: AppConfig, persist: bool = True) -> None:
        self.cfg = new_cfg
        self.card1.input_device = new_cfg.audio.card1_input_device
        self.card1.output_device = new_cfg.audio.card1_output_device
        self.card1.input_gain = new_cfg.audio.card1_input_gain
        self.card1.output_gain = new_cfg.audio.card1_output_gain

        self.card2.input_device = new_cfg.audio.card2_input_device
        self.card2.output_device = new_cfg.audio.card2_output_device
        self.card2.input_gain = new_cfg.audio.card2_input_gain
        self.card2.output_gain = new_cfg.audio.card2_output_gain

        self.channel_a_to_b.cfg = new_cfg
        self.channel_b_to_a.cfg = new_cfg
        self.channel_a_to_b.vad.update_config(new_cfg.vad)
        self.channel_b_to_a.vad.update_config(new_cfg.vad)

        self.echo_guard.window_sec = new_cfg.channels.echo_window_sec
        self.echo_guard.similarity_threshold = new_cfg.channels.echo_similarity_threshold
        self._history = deque(self._history, maxlen=max(1, new_cfg.channels.context_turns * 2))
        self.reload_engines()
        if persist:
            save_config(new_cfg)

    async def start(self, mode: str = "translating") -> dict[str, Any]:
        if mode not in ("translating", "loopback"):
            raise ValueError("mode 必须为 translating 或 loopback")
        await self.stop()

        loop = asyncio.get_running_loop()
        is_loopback = mode == "loopback"
        self.channel_a_to_b.passthrough = is_loopback
        self.channel_b_to_a.passthrough = is_loopback

        self.channel_a_to_b.start_worker()
        self.channel_b_to_a.start_worker()

        try:
            self.card1.start(self.channel_a_to_b.on_audio_frame, loop)
            self.card2.start(self.channel_b_to_a.on_audio_frame, loop)
        except Exception:
            self.card1.stop()
            self.card2.stop()
            await self.channel_a_to_b.stop_worker()
            await self.channel_b_to_a.stop_worker()
            raise

        self.mode = mode
        if self._telemetry_task is None or self._telemetry_task.done():
            self._telemetry_task = asyncio.create_task(self._telemetry_loop(), name="vu-telemetry")
        state = self.status()
        await self.broadcast({"type": "status", "status": state})
        return state

    async def stop(self) -> dict[str, Any]:
        self.card1.stop()
        self.card2.stop()
        await self.channel_a_to_b.stop_worker()
        await self.channel_b_to_a.stop_worker()
        self.mode = "stopped"
        state = self.status()
        await self.broadcast({"type": "status", "status": state})
        return state

    def clear_queues(self) -> None:
        self.card1.clear_playback()
        self.card2.clear_playback()
        self.channel_a_to_b.vad.reset()
        self.channel_b_to_a.vad.reset()

    def set_mute(self, channel_id: str, muted: bool) -> None:
        if channel_id == "A_to_B":
            self.channel_a_to_b.muted = muted
        elif channel_id == "B_to_A":
            self.channel_b_to_a.muted = muted
        else:
            raise ValueError(f"Unknown channel: {channel_id}")

    def subscribe(self) -> asyncio.Queue[dict[str, Any]]:
        q: asyncio.Queue[dict[str, Any]] = asyncio.Queue(maxsize=128)
        self._subscribers.add(q)
        return q

    def unsubscribe(self, q: asyncio.Queue[dict[str, Any]]) -> None:
        self._subscribers.discard(q)

    async def broadcast(self, event: dict[str, Any]) -> None:
        dead: list[asyncio.Queue[dict[str, Any]]] = []
        for q in list(self._subscribers):
            try:
                q.put_nowait(event)
            except asyncio.QueueFull:
                try:
                    q.get_nowait()
                    q.put_nowait(event)
                except asyncio.QueueEmpty:
                    dead.append(q)
        for q in dead:
            self._subscribers.discard(q)

    async def _telemetry_loop(self) -> None:
        while self.mode != "stopped":
            if self._subscribers:
                await self.broadcast(
                    {
                        "type": "telemetry",
                        "card1": self.card1.telemetry(),
                        "card2": self.card2.telemetry(),
                        "a_to_b": self.channel_a_to_b.status(),
                        "b_to_a": self.channel_b_to_a.status(),
                    }
                )
            await asyncio.sleep(0.1)

    def status(self) -> dict[str, Any]:
        secrets = resolve_engine_secrets(self.cfg.engines)
        return {
            "mode": self.mode,
            "active_profile_id": self.cfg.channels.active_profile_id,
            "card1": self.card1.telemetry(),
            "card2": self.card2.telemetry(),
            "a_to_b": self.channel_a_to_b.status(),
            "b_to_a": self.channel_b_to_a.status(),
            "engines": {
                "asr": self.cfg.engines.asr_provider,
                "asr_model": self.cfg.engines.asr_model,
                "asr_key_source": secrets["asr_source"],
                "llm": self.cfg.engines.llm_provider,
                "llm_model": self.cfg.engines.llm_model,
                "llm_key_source": secrets["llm_source"],
                "tts": self.cfg.engines.tts_provider,
                "tts_key_source": secrets["tts_source"],
            },
        }
