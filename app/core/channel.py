from __future__ import annotations

import asyncio
import time
from typing import Any, Awaitable, Callable, Optional

import numpy as np

from app.audio.codec import save_wav_clip
from app.audio.stream import SoundCardIO
from app.audio.vad import DuplexVAD, EchoGuard, SpeechSegment
from app.config import CLIPS_DIR, AppConfig
from app.engines.base import ASREngine, TTSEngine, TranslationEngine
from app.knowledge.db import KnowledgeDB
from app.knowledge.retriever import ForeignTradeRetriever


class TranslationChannel:
    """One directional translation pipeline (A_to_B or B_to_A).
    Runs completely independently from the reverse channel for true full-duplex operation."""

    def __init__(
        self,
        *,
        channel_id: str,
        speaker_label: str,
        source_card: SoundCardIO,
        target_card: SoundCardIO,
        source_card_key: str,
        target_card_key: str,
        cfg: AppConfig,
        db: KnowledgeDB,
        retriever: ForeignTradeRetriever,
        echo_guard: EchoGuard,
        get_engines: Callable[[], tuple[ASREngine, TranslationEngine, TTSEngine]],
        get_history: Callable[[], list[dict[str, str]]],
        append_history: Callable[[str, str, str], None],
        emit_event: Callable[[dict[str, Any]], Awaitable[None]],
    ) -> None:
        self.channel_id = channel_id
        self.speaker_label = speaker_label
        self.source_card = source_card
        self.target_card = target_card
        self.source_card_key = source_card_key
        self.target_card_key = target_card_key
        self.cfg = cfg
        self.db = db
        self.retriever = retriever
        self.echo_guard = echo_guard
        self._get_engines = get_engines
        self._get_history = get_history
        self._append_history = append_history
        self._emit_event = emit_event

        self.vad = DuplexVAD(
            cfg.vad,
            sample_rate=cfg.audio.sample_rate,
            frame_ms=cfg.audio.frame_ms,
        )
        self.muted = False
        self.passthrough = False
        self.busy = False
        self._segment_queue: asyncio.Queue[SpeechSegment] = asyncio.Queue(maxsize=8)
        self._worker_task: Optional[asyncio.Task] = None
        self._last_latency_ms = 0

    @property
    def source_lang(self) -> str:
        if self.channel_id == "A_to_B":
            return self.cfg.channels.a_to_b_source_lang
        return self.cfg.channels.b_to_a_source_lang

    @property
    def target_lang(self) -> str:
        if self.channel_id == "A_to_B":
            return self.cfg.channels.a_to_b_target_lang
        return self.cfg.channels.b_to_a_target_lang

    def start_worker(self) -> None:
        if self._worker_task is None or self._worker_task.done():
            self._worker_task = asyncio.create_task(self._worker_loop(), name=f"worker-{self.channel_id}")

    async def stop_worker(self) -> None:
        self.vad.reset()
        while not self._segment_queue.empty():
            try:
                self._segment_queue.get_nowait()
            except asyncio.QueueEmpty:
                break
        if self._worker_task is not None:
            self._worker_task.cancel()
            try:
                await self._worker_task
            except asyncio.CancelledError:
                pass
            self._worker_task = None

    def on_audio_frame(self, frame_float32: np.ndarray) -> None:
        """Called on the asyncio event loop for every 20ms frame captured from source_card."""
        if self.muted:
            return
        if self.passthrough:
            self.target_card.enqueue_float32(frame_float32, sample_rate=self.cfg.audio.sample_rate)
            return
        seg = self.vad.process_frame(frame_float32, peer_is_playing=self.source_card.is_playing)
        if seg is not None:
            try:
                self._segment_queue.put_nowait(seg)
            except asyncio.QueueFull:
                # Drop oldest queued utterance to avoid latency snowball during rapid speech
                try:
                    self._segment_queue.get_nowait()
                    self._segment_queue.put_nowait(seg)
                except asyncio.QueueEmpty:
                    pass

    async def _worker_loop(self) -> None:
        while True:
            seg = await self._segment_queue.get()
            self.busy = True
            try:
                await self.process_audio_segment(seg)
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                await self._emit_event(
                    {
                        "type": "error",
                        "channel": self.channel_id,
                        "message": f"{self.channel_id} 通道处理异常: {exc}",
                    }
                )
            finally:
                self.busy = False

    async def process_audio_segment(self, seg: SpeechSegment, play_to_card: bool = True) -> Optional[dict[str, Any]]:
        t0 = time.perf_counter()
        profile_id = self.cfg.channels.active_profile_id
        asr_engine, translator_engine, tts_engine = self._get_engines()

        audio_name = ""
        if self.cfg.channels.record_clips:
            audio_name = save_wav_clip(
                seg.pcm_int16,
                directory=CLIPS_DIR,
                prefix=self.channel_id.lower(),
                sample_rate=seg.sample_rate,
            )

        t_asr_start = time.perf_counter()
        hotword_prompt = self.retriever.get_asr_prompt(profile_id=profile_id, source_lang=self.source_lang)
        asr_raw = await asr_engine.transcribe(
            pcm_int16=seg.pcm_int16,
            sample_rate=seg.sample_rate,
            language=self.source_lang,
            hotword_prompt=hotword_prompt,
        )
        asr_ms = int(round((time.perf_counter() - t_asr_start) * 1000))
        if not asr_raw.strip():
            return None

        return await self._finish_from_text(
            asr_raw=asr_raw,
            audio_name=audio_name,
            t0=t0,
            asr_ms=asr_ms,
            play_to_card=play_to_card,
            translator_engine=translator_engine,
            tts_engine=tts_engine,
        )

    async def simulate_text_utterance(self, text: str, play_to_card: bool = True) -> Optional[dict[str, Any]]:
        """Inject a text utterance directly into this channel for testing terminology,
        translation memory hits, TTS pronunciation, and sound-card output."""
        if not text.strip():
            return None
        t0 = time.perf_counter()
        _, translator_engine, tts_engine = self._get_engines()
        return await self._finish_from_text(
            asr_raw=text.strip(),
            audio_name="",
            t0=t0,
            asr_ms=0,
            play_to_card=play_to_card,
            translator_engine=translator_engine,
            tts_engine=tts_engine,
        )

    async def _finish_from_text(
        self,
        *,
        asr_raw: str,
        audio_name: str,
        t0: float,
        asr_ms: int,
        play_to_card: bool,
        translator_engine: TranslationEngine,
        tts_engine: TTSEngine,
    ) -> Optional[dict[str, Any]]:
        profile_id = self.cfg.channels.active_profile_id

        # Drop acoustic echo if this matches what we just played onto source_card
        if self.echo_guard.is_echo(self.source_card_key, asr_raw):
            await self._emit_event(
                {
                    "type": "echo_suppressed",
                    "channel": self.channel_id,
                    "text": asr_raw,
                }
            )
            return None

        retrieval = self.retriever.build_translation_context(
            asr_raw=asr_raw,
            profile_id=profile_id,
            source_lang=self.source_lang,
            target_lang=self.target_lang,
        )

        # Stream translated clauses and immediately pipeline each clause into TTS
        clauses: list[str] = []
        spoken_parts: list[str] = []
        t_pipe_start = time.perf_counter()
        first_audio_ms: Optional[int] = None
        tts_total_ms = 0

        async for clause in translator_engine.translate_clauses(
            text=retrieval.asr_corrected,
            source_lang=self.source_lang,
            target_lang=self.target_lang,
            retrieval=retrieval,
            history=self._get_history(),
        ):
            clause = clause.strip()
            if not clause:
                continue
            clauses.append(clause)
            spoken_clause = self.retriever.apply_tts_pronunciation(
                clause,
                profile_id=profile_id,
                target_lang=self.target_lang,
            )
            spoken_parts.append(spoken_clause)
            self.echo_guard.record_played(self.target_card_key, clause)

            t_tts = time.perf_counter()
            pcm_out, out_rate = await tts_engine.synthesize(
                text=spoken_clause,
                language=self.target_lang,
                target_rate=self.cfg.audio.sample_rate,
            )
            tts_total_ms += int(round((time.perf_counter() - t_tts) * 1000))
            if play_to_card and pcm_out.size > 0:
                self.target_card.enqueue_pcm(pcm_out, sample_rate=out_rate)
            if first_audio_ms is None:
                first_audio_ms = int(round((time.perf_counter() - t0) * 1000))

        translated = " ".join(clauses).strip() if self.target_lang != "zh" else "".join(clauses).strip()
        if not translated:
            return None
        spoken_text = " ".join(spoken_parts).strip() if self.target_lang != "zh" else "".join(spoken_parts).strip()

        pipe_ms = int(round((time.perf_counter() - t_pipe_start) * 1000))
        llm_ms = max(0, pipe_ms - tts_total_ms)
        latency_ms = int(round((time.perf_counter() - t0) * 1000))
        self._last_latency_ms = latency_ms

        self.echo_guard.record_played(self.target_card_key, translated)
        self._append_history(self.speaker_label, retrieval.asr_corrected, translated)

        log_row = self.db.add_call_log(
            channel=self.channel_id,
            profile_id=profile_id,
            source_lang=self.source_lang,
            target_lang=self.target_lang,
            audio_path=audio_name,
            asr_raw=asr_raw,
            asr_corrected=retrieval.asr_corrected,
            translated_text=translated,
            matched_terms=retrieval.matched_glossary,
            latency_ms=latency_ms,
        )

        payload = {
            "type": "utterance",
            "log": log_row,
            "applied_hotword_fixes": retrieval.applied_hotword_fixes,
            "similar_examples": retrieval.similar_examples,
            "exact_memory_hit": retrieval.exact_memory_hit is not None,
            "spoken_text": spoken_text,
            "timings": {
                "asr_ms": asr_ms,
                "llm_ms": llm_ms,
                "tts_ms": tts_total_ms,
                "first_audio_ms": first_audio_ms or latency_ms,
                "total_ms": latency_ms,
            },
        }
        await self._emit_event(payload)
        return payload

    def status(self) -> dict[str, Any]:
        return {
            "channel_id": self.channel_id,
            "source_lang": self.source_lang,
            "target_lang": self.target_lang,
            "muted": self.muted,
            "passthrough": self.passthrough,
            "busy": self.busy,
            "queued_segments": self._segment_queue.qsize(),
            "last_latency_ms": self._last_latency_ms,
        }
