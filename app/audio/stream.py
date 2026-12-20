from __future__ import annotations

import asyncio
import queue
import threading
import time
from typing import Callable, Optional

import numpy as np
import sounddevice as sd

from app.audio.codec import compute_dbfs, int16_to_float32, resample_float32


class SoundCardIO:
    """Full-duplex audio wrapper for one physical sound card (Input + Output).
    Automatically adapts between the card's native Windows WASAPI sample rate (e.g. 48kHz)
    and the internal 16kHz mono PCM stream used by VAD/ASR/TTS."""

    def __init__(
        self,
        name: str,
        input_device: Optional[int],
        output_device: Optional[int],
        internal_rate: int = 16000,
        frame_ms: int = 20,
        input_gain: float = 1.0,
        output_gain: float = 0.25,
    ) -> None:
        self.name = name
        self.input_device = input_device
        self.output_device = output_device
        self.internal_rate = internal_rate
        self.frame_ms = frame_ms
        self.input_gain = input_gain
        self.output_gain = output_gain

        self._in_stream: Optional[sd.InputStream] = None
        self._out_stream: Optional[sd.OutputStream] = None
        self._in_rate = internal_rate
        self._out_rate = internal_rate

        self._play_queue: queue.Queue[np.ndarray] = queue.Queue(maxsize=256)
        self._play_buf = np.zeros(0, dtype=np.float32)
        self._play_lock = threading.Lock()
        self._last_play_ts = 0.0

        self._on_input_frame: Optional[Callable[[np.ndarray], None]] = None
        self._loop: Optional[asyncio.AbstractEventLoop] = None
        self._running = False

        # Live telemetry for Web UI VU meters
        self.input_rms_db = -96.0
        self.input_peak_db = -96.0
        self.input_clipping = False
        self.output_rms_db = -96.0
        self.output_peak_db = -96.0
        self.output_clipping = False

    @property
    def is_playing(self) -> bool:
        """True while audio is actively being written to this card's output (plus 180ms tail)."""
        with self._play_lock:
            has_data = self._play_buf.size > 0 or not self._play_queue.empty()
        return has_data or (time.monotonic() - self._last_play_ts) < 0.18

    @property
    def queued_chunks(self) -> int:
        return self._play_queue.qsize()

    def start(
        self,
        on_input_frame: Callable[[np.ndarray], None],
        loop: asyncio.AbstractEventLoop,
    ) -> None:
        self.stop()
        self._on_input_frame = on_input_frame
        self._loop = loop
        self._running = True

        if self.input_device is not None:
            in_info = sd.query_devices(self.input_device)
            self._in_rate = int(round(in_info["default_samplerate"])) or self.internal_rate
            in_block = max(64, int(round(self._in_rate * self.frame_ms / 1000.0)))
            self._in_stream = sd.InputStream(
                device=self.input_device,
                channels=1,
                samplerate=self._in_rate,
                blocksize=in_block,
                dtype="float32",
                callback=self._input_callback,
            )
            self._in_stream.start()

        if self.output_device is not None:
            out_info = sd.query_devices(self.output_device)
            self._out_rate = int(round(out_info["default_samplerate"])) or self.internal_rate
            out_block = max(64, int(round(self._out_rate * self.frame_ms / 1000.0)))
            self._out_stream = sd.OutputStream(
                device=self.output_device,
                channels=1,
                samplerate=self._out_rate,
                blocksize=out_block,
                dtype="float32",
                callback=self._output_callback,
            )
            self._out_stream.start()

    def stop(self) -> None:
        self._running = False
        for stream in (self._in_stream, self._out_stream):
            if stream is not None:
                try:
                    stream.stop()
                    stream.close()
                except Exception:
                    pass
        self._in_stream = None
        self._out_stream = None
        self.clear_playback()

    def clear_playback(self) -> None:
        with self._play_lock:
            self._play_buf = np.zeros(0, dtype=np.float32)
            while not self._play_queue.empty():
                try:
                    self._play_queue.get_nowait()
                except queue.Empty:
                    break

    def enqueue_pcm(self, pcm_int16: np.ndarray, sample_rate: int = 16000) -> None:
        """Push mono int16 PCM audio into this sound card's playback queue."""
        if not self._running or self._out_stream is None or pcm_int16.size == 0:
            return
        audio = int16_to_float32(pcm_int16)
        if sample_rate != self._out_rate:
            audio = resample_float32(audio, sample_rate, self._out_rate)
        try:
            self._play_queue.put_nowait(audio)
        except queue.Full:
            # Drop oldest chunk to keep real-time call latency bounded
            try:
                self._play_queue.get_nowait()
                self._play_queue.put_nowait(audio)
            except queue.Empty:
                pass

    def enqueue_float32(self, frame_float32: np.ndarray, sample_rate: int = 16000) -> None:
        """Direct float32 enqueue used for low-latency Loopback / Passthrough mode."""
        if not self._running or self._out_stream is None or frame_float32.size == 0:
            return
        audio = frame_float32.astype(np.float32, copy=False)
        if sample_rate != self._out_rate:
            audio = resample_float32(audio, sample_rate, self._out_rate)
        try:
            self._play_queue.put_nowait(audio)
        except queue.Full:
            pass

    def _input_callback(self, indata: np.ndarray, frames: int, time_info, status) -> None:
        if not self._running:
            return
        mono = indata[:, 0].astype(np.float32, copy=True) * float(self.input_gain)
        rms_db, peak_db, clip = compute_dbfs(mono)
        self.input_rms_db = rms_db
        self.input_peak_db = peak_db
        self.input_clipping = clip
        mono = np.clip(mono, -1.0, 1.0)
        if self._in_rate != self.internal_rate:
            mono = resample_float32(mono, self._in_rate, self.internal_rate)
        if self._on_input_frame and self._loop and not self._loop.is_closed():
            self._loop.call_soon_threadsafe(self._on_input_frame, mono)

    def _output_callback(self, outdata: np.ndarray, frames: int, time_info, status) -> None:
        out = np.zeros(frames, dtype=np.float32)
        filled = 0
        with self._play_lock:
            while filled < frames:
                if self._play_buf.size == 0:
                    try:
                        self._play_buf = self._play_queue.get_nowait()
                    except queue.Empty:
                        break
                take = min(frames - filled, self._play_buf.size)
                out[filled : filled + take] = self._play_buf[:take]
                self._play_buf = self._play_buf[take:]
                filled += take
        if filled > 0:
            out *= float(self.output_gain)
            self._last_play_ts = time.monotonic()
        rms_db, peak_db, clip = compute_dbfs(out)
        self.output_rms_db = rms_db
        self.output_peak_db = peak_db
        self.output_clipping = clip
        outdata[:, 0] = np.clip(out, -1.0, 1.0)

    def telemetry(self) -> dict:
        return {
            "name": self.name,
            "running": self._running,
            "input_device": self.input_device,
            "output_device": self.output_device,
            "input_gain": self.input_gain,
            "output_gain": self.output_gain,
            "input_rms_db": self.input_rms_db,
            "input_peak_db": self.input_peak_db,
            "input_clipping": self.input_clipping,
            "output_rms_db": self.output_rms_db,
            "output_peak_db": self.output_peak_db,
            "output_clipping": self.output_clipping,
            "is_playing": self.is_playing,
            "queued_chunks": self.queued_chunks,
        }
