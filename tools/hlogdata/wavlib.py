"""Minimal WAV helpers (standard library only).

The app always writes 16 kHz mono PCM16, so the dataset tools validate exactly
that instead of silently resampling mismatched files.
"""

from __future__ import annotations

import array
import math
import sys
import wave
from pathlib import Path

SAMPLE_RATE = 16000


class WavError(ValueError):
    """Raised for a file that is not a mono PCM16 WAV of the expected rate."""


def _validate(wav: wave.Wave_read, path: Path, expected_rate: int) -> int:
    channels = wav.getnchannels()
    width = wav.getsampwidth()
    rate = wav.getframerate()
    comptype = wav.getcomptype()
    if comptype != "NONE":
        raise WavError(f"{path.name}: сжатый WAV не поддерживается ({comptype})")
    if channels != 1:
        raise WavError(f"{path.name}: нужен моно, а тут {channels} каналов")
    if width != 2:
        raise WavError(f"{path.name}: нужен PCM16, а тут {width * 8} бит")
    if expected_rate and rate != expected_rate:
        raise WavError(f"{path.name}: нужен {expected_rate} Гц, а тут {rate} Гц")
    if wav.getnframes() <= 0:
        raise WavError(f"{path.name}: пустой файл")
    return rate


def inspect_mono_pcm16(path: Path, expected_rate: int = SAMPLE_RATE) -> tuple[int, int]:
    """Validates the header and returns ``(rate, frame_count)`` without decoding."""
    try:
        with wave.open(str(path), "rb") as wav:
            rate = _validate(wav, path, expected_rate)
            return rate, wav.getnframes()
    except WavError:
        raise
    except (wave.Error, EOFError, OSError) as exc:
        raise WavError(f"{path.name}: не читается как WAV ({exc})") from exc


def read_mono_pcm16(path: Path, expected_rate: int = SAMPLE_RATE) -> tuple[int, array.array]:
    try:
        with wave.open(str(path), "rb") as wav:
            rate = _validate(wav, path, expected_rate)
            frames = wav.getnframes()
            data = wav.readframes(frames)
    except WavError:
        raise
    except (wave.Error, EOFError, OSError) as exc:
        raise WavError(f"{path.name}: не читается как WAV ({exc})") from exc

    samples = array.array("h")
    samples.frombytes(data)
    if sys.byteorder != "little":
        samples.byteswap()
    return rate, samples


def write_mono_pcm16(path: Path, samples: array.array, rate: int = SAMPLE_RATE) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    data = array.array("h", samples)
    if sys.byteorder != "little":
        data.byteswap()
    with wave.open(str(path), "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(rate)
        wav.writeframes(data.tobytes())


def duration_ms(samples: array.array, rate: int = SAMPLE_RATE) -> int:
    return round(len(samples) * 1000 / rate)


def frame_db(samples: array.array, rate: int = SAMPLE_RATE, frame_ms: int = 20) -> tuple[list[float], int]:
    """Returns per-frame RMS level in dBFS and the frame size in samples."""
    size = max(1, rate * frame_ms // 1000)
    levels: list[float] = []
    count = len(samples) // size
    for index in range(count):
        start = index * size
        total = 0
        for i in range(start, start + size):
            value = samples[i]
            total += value * value
        rms = math.sqrt(total / size) / 32768.0
        levels.append(20.0 * math.log10(rms) if rms > 1e-9 else -120.0)
    return levels, size


def percentile(values: list[float], percent: float) -> float:
    if not values:
        return -120.0
    ordered = sorted(values)
    position = (len(ordered) - 1) * percent / 100.0
    low = int(math.floor(position))
    high = min(low + 1, len(ordered) - 1)
    fraction = position - low
    return ordered[low] * (1.0 - fraction) + ordered[high] * fraction
