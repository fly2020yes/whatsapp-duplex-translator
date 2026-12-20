from __future__ import annotations

import io
import math
import shutil
import subprocess
import uuid
import wave
from datetime import datetime
from pathlib import Path

import numpy as np


def resample_float32(audio: np.ndarray, src_rate: int, dst_rate: int) -> np.ndarray:
    """Lightweight mono linear resampler using numpy."""
    if src_rate == dst_rate or audio.size == 0:
        return audio.astype(np.float32, copy=False)
    dst_len = max(1, int(round(audio.size * dst_rate / src_rate)))
    x_old = np.linspace(0.0, 1.0, num=audio.size, endpoint=False)
    x_new = np.linspace(0.0, 1.0, num=dst_len, endpoint=False)
    return np.interp(x_new, x_old, audio).astype(np.float32)


def float32_to_int16(audio: np.ndarray) -> np.ndarray:
    clipped = np.clip(audio, -1.0, 1.0)
    return (clipped * 32767.0).astype(np.int16)


def int16_to_float32(audio: np.ndarray) -> np.ndarray:
    return (audio.astype(np.float32) / 32768.0).clip(-1.0, 1.0)


def pcm_to_wav_bytes(pcm_int16: np.ndarray, sample_rate: int = 16000) -> bytes:
    buf = io.BytesIO()
    with wave.open(buf, "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(sample_rate)
        wf.writeframes(np.asarray(pcm_int16, dtype=np.int16).tobytes())
    return buf.getvalue()


def wav_bytes_to_pcm(data: bytes, target_rate: int = 16000) -> tuple[np.ndarray, int]:
    with wave.open(io.BytesIO(data), "rb") as wf:
        channels = wf.getnchannels()
        sampwidth = wf.getsampwidth()
        rate = wf.getframerate()
        raw = wf.readframes(wf.getnframes())

    if sampwidth == 2:
        arr = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
    elif sampwidth == 1:
        arr = (np.frombuffer(raw, dtype=np.uint8).astype(np.float32) - 128.0) / 128.0
    elif sampwidth == 4:
        arr = np.frombuffer(raw, dtype=np.int32).astype(np.float32) / 2147483648.0
    else:
        raise ValueError(f"Unsupported WAV sample width: {sampwidth} bytes")

    if channels > 1:
        arr = arr.reshape(-1, channels).mean(axis=1)

    if rate != target_rate:
        arr = resample_float32(arr, rate, target_rate)
    return float32_to_int16(arr), target_rate


def decode_audio_bytes(data: bytes, filename: str = "", target_rate: int = 16000) -> tuple[np.ndarray, int]:
    """Decode WAV / MP3 / OGG / FLAC / M4A / WebM bytes into mono int16 PCM at target_rate."""
    if len(data) >= 12 and data[:4] == b"RIFF" and data[8:12] == b"WAVE":
        return wav_bytes_to_pcm(data, target_rate=target_rate)

    # Try miniaudio (handles MP3, OGG Vorbis, FLAC, WAV in pure wheel)
    try:
        import miniaudio  # type: ignore

        decoded = miniaudio.decode(
            data,
            output_format=miniaudio.SampleFormat.SIGNED16,
            nchannels=1,
            sample_rate=target_rate,
        )
        pcm = np.frombuffer(decoded.samples, dtype=np.int16).copy()
        return pcm, target_rate
    except Exception:
        pass

    # Fallback to ffmpeg if installed (handles WhatsApp .ogg opus, .m4a, .webm)
    ffmpeg_bin = shutil.which("ffmpeg")
    if ffmpeg_bin:
        proc = subprocess.run(
            [
                ffmpeg_bin,
                "-hide_banner",
                "-loglevel",
                "error",
                "-i",
                "pipe:0",
                "-ac",
                "1",
                "-ar",
                str(target_rate),
                "-f",
                "s16le",
                "pipe:1",
            ],
            input=data,
            capture_output=True,
            check=False,
        )
        if proc.returncode == 0 and proc.stdout:
            return np.frombuffer(proc.stdout, dtype=np.int16).copy(), target_rate

    raise ValueError(
        f"无法解码音频文件 '{filename}'。请上传 WAV/MP3/OGG，或安装 miniaudio / ffmpeg。"
    )


def save_wav_clip(
    pcm_int16: np.ndarray,
    directory: Path,
    prefix: str = "clip",
    sample_rate: int = 16000,
) -> str:
    directory.mkdir(parents=True, exist_ok=True)
    ts = datetime.now().strftime("%Y%m%d_%H%M%S")
    name = f"{prefix}_{ts}_{uuid.uuid4().hex[:6]}.wav"
    out_path = directory / name
    out_path.write_bytes(pcm_to_wav_bytes(pcm_int16, sample_rate=sample_rate))
    return name


def generate_test_tone(
    freq: float = 880.0,
    duration: float = 0.6,
    sample_rate: int = 16000,
    amplitude: float = 0.25,
) -> np.ndarray:
    """Generate a two-beep localization tone (gentle envelope, no click)."""
    n = int(sample_rate * duration)
    t = np.arange(n, dtype=np.float32) / float(sample_rate)
    tone = np.sin(2.0 * math.pi * freq * t)
    # Split into two clean short beeps
    env = np.zeros_like(t)
    half = n // 2
    gap = int(sample_rate * 0.06)
    for start, end in [(0, max(1, half - gap)), (half, n)]:
        seg_len = end - start
        if seg_len <= 0:
            continue
        fade = min(int(sample_rate * 0.015), seg_len // 4)
        e = np.ones(seg_len, dtype=np.float32)
        if fade > 0:
            e[:fade] = np.linspace(0.0, 1.0, fade)
            e[-fade:] = np.linspace(1.0, 0.0, fade)
        env[start:end] = e
    return (tone * env * amplitude).astype(np.float32)


def compute_dbfs(audio_float32: np.ndarray) -> tuple[float, float, bool]:
    """Return (rms_dbfs, peak_dbfs, is_clipping)."""
    if audio_float32.size == 0:
        return -96.0, -96.0, False
    rms = float(np.sqrt(np.mean(np.square(audio_float32, dtype=np.float64))))
    peak = float(np.max(np.abs(audio_float32)))
    rms_db = 20.0 * math.log10(max(rms, 1e-5))
    peak_db = 20.0 * math.log10(max(peak, 1e-5))
    return round(rms_db, 1), round(peak_db, 1), peak >= 0.92
