from __future__ import annotations

from typing import Any

import sounddevice as sd

from app.audio.codec import generate_test_tone


def list_audio_devices(preferred_host_api: str = "Windows WASAPI", show_all: bool = False) -> dict[str, Any]:
    """Enumerate local sound cards, preferring Windows WASAPI for low latency
    and clean USB sound-card separation."""
    hostapis = sd.query_hostapis()
    devices = sd.query_devices()

    preferred_idx: int | None = None
    for idx, api in enumerate(hostapis):
        if api["name"].lower() == preferred_host_api.lower():
            preferred_idx = idx
            break

    inputs: list[dict[str, Any]] = []
    outputs: list[dict[str, Any]] = []
    for idx, dev in enumerate(devices):
        if not show_all and preferred_idx is not None and dev["hostapi"] != preferred_idx:
            continue
        api_name = hostapis[dev["hostapi"]]["name"]
        entry = {
            "id": idx,
            "name": dev["name"],
            "host_api": api_name,
            "max_input_channels": int(dev["max_input_channels"]),
            "max_output_channels": int(dev["max_output_channels"]),
            "default_samplerate": int(round(dev["default_samplerate"])),
        }
        if entry["max_input_channels"] > 0:
            inputs.append(entry)
        if entry["max_output_channels"] > 0:
            outputs.append(entry)

    return {
        "preferred_host_api": preferred_host_api,
        "host_apis": [api["name"] for api in hostapis],
        "inputs": inputs,
        "outputs": outputs,
    }


def play_test_tone(device_id: int, freq: float = 880.0, duration: float = 0.65, gain: float = 0.25) -> dict[str, Any]:
    """Play a brief dual-beep localization tone on a specific output device."""
    dev = sd.query_devices(device_id)
    if dev["max_output_channels"] <= 0:
        raise ValueError(f"设备 #{device_id} ({dev['name']}) 不支持音频输出")
    rate = int(round(dev["default_samplerate"])) or 48000
    tone = generate_test_tone(freq=freq, duration=duration, sample_rate=rate, amplitude=min(0.6, max(0.02, gain)))
    sd.play(tone, samplerate=rate, device=device_id, blocking=True)
    return {
        "device_id": device_id,
        "device_name": dev["name"],
        "samplerate": rate,
        "freq": freq,
    }
