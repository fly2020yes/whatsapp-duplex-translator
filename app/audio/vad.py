from __future__ import annotations

import time
from collections import deque
from dataclasses import dataclass

import numpy as np

from app.audio.codec import float32_to_int16
from app.config import VadConfig
from app.knowledge.retriever import text_similarity


@dataclass
class SpeechSegment:
    pcm_int16: np.ndarray
    sample_rate: int
    duration_ms: int


class DuplexVAD:
    """Real-time Voice Activity Detector with:
    1. Speech-band hum filter (rejects 50/60Hz AC ground-loop hum via simple DC/low-freq diff)
    2. Dynamic threshold elevation (Soft Ducking) while the paired sound card output is playing,
       preventing 3.5mm splitter analog crosstalk from triggering self-feedback loops.
    3. Pre-roll buffering so initial syllables are never clipped.
    """

    def __init__(self, cfg: VadConfig, sample_rate: int = 16000, frame_ms: int = 20) -> None:
        self.cfg = cfg
        self.sample_rate = sample_rate
        self.frame_ms = frame_ms
        self._pre_roll_frames = max(1, cfg.pre_roll_ms // frame_ms)
        self._pre_roll: deque[np.ndarray] = deque(maxlen=self._pre_roll_frames)
        self._speech_frames: list[np.ndarray] = []
        self._in_speech = False
        self._silence_elapsed_ms = 0
        self._speech_elapsed_ms = 0

    def update_config(self, cfg: VadConfig) -> None:
        self.cfg = cfg
        self._pre_roll_frames = max(1, cfg.pre_roll_ms // self.frame_ms)
        self._pre_roll = deque(self._pre_roll, maxlen=self._pre_roll_frames)

    def reset(self) -> None:
        self._pre_roll.clear()
        self._speech_frames.clear()
        self._in_speech = False
        self._silence_elapsed_ms = 0
        self._speech_elapsed_ms = 0

    @staticmethod
    def _voice_rms(frame: np.ndarray) -> float:
        """Compute high-passed RMS (removes DC offset & suppresses 50/60Hz hum)."""
        if frame.size < 2:
            return 0.0
        centered = frame - float(np.mean(frame))
        # First-order pre-emphasis strongly attenuates 50/60Hz hum while keeping speech crisp
        hp = centered[1:] - 0.92 * centered[:-1]
        return float(np.sqrt(np.mean(np.square(hp, dtype=np.float64))))

    def process_frame(self, frame_float32: np.ndarray, peer_is_playing: bool = False) -> SpeechSegment | None:
        """Feed one audio frame (typically 20ms). Returns a completed SpeechSegment when utterance ends."""
        rms = self._voice_rms(frame_float32)
        threshold = self.cfg.energy_threshold
        if peer_is_playing:
            threshold *= self.cfg.ducking_multiplier

        is_voice = rms >= threshold

        if not self._in_speech:
            self._pre_roll.append(frame_float32.copy())
            if is_voice:
                self._in_speech = True
                self._speech_frames = list(self._pre_roll)
                self._pre_roll.clear()
                self._speech_elapsed_ms = len(self._speech_frames) * self.frame_ms
                self._silence_elapsed_ms = 0
            return None

        # Already inside a speech utterance
        self._speech_frames.append(frame_float32.copy())
        self._speech_elapsed_ms += self.frame_ms

        if is_voice:
            self._silence_elapsed_ms = 0
        else:
            self._silence_elapsed_ms += self.frame_ms

        should_flush = (
            self._silence_elapsed_ms >= self.cfg.silence_ms
            or self._speech_elapsed_ms >= self.cfg.max_speech_ms
        )
        if not should_flush:
            return None

        return self.flush()

    def flush(self) -> SpeechSegment | None:
        if not self._speech_frames:
            self._in_speech = False
            return None
        audio = np.concatenate(self._speech_frames)
        # Estimate active speech duration excluding trailing silence
        active_ms = max(0, self._speech_elapsed_ms - self._silence_elapsed_ms)
        self.reset()
        if active_ms < self.cfg.min_speech_ms:
            return None
        return SpeechSegment(
            pcm_int16=float32_to_int16(audio),
            sample_rate=self.sample_rate,
            duration_ms=int(round(audio.size * 1000 / self.sample_rate)),
        )


class EchoGuard:
    """Tracks recently played translations on each sound card and suppresses
    text echoes that leak back through the remote phone's speaker/mic."""

    def __init__(self, window_sec: float = 6.0, similarity_threshold: float = 0.82) -> None:
        self.window_sec = window_sec
        self.similarity_threshold = similarity_threshold
        self._recent: dict[str, deque[tuple[float, str]]] = {}

    def record_played(self, card_key: str, text: str) -> None:
        if not text.strip():
            return
        now = time.monotonic()
        q = self._recent.setdefault(card_key, deque(maxlen=16))
        q.append((now, text.strip()))

    def is_echo(self, card_key: str, incoming_text: str) -> bool:
        if not incoming_text.strip():
            return False
        now = time.monotonic()
        q = self._recent.get(card_key)
        if not q:
            return False
        while q and (now - q[0][0]) > self.window_sec:
            q.popleft()
        for _, played_text in q:
            if text_similarity(incoming_text, played_text) >= self.similarity_threshold:
                return True
        return False
