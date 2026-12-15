"""Waveform augmentations for callsign training (NumPy only).

All operations work on float32 mono audio in ``[-1, 1]`` and are intended to
simulate a phone microphone next to a transceiver:

* speed / pitch perturbation (the same resampling changes both, as in the plan);
* random gain;
* additive white noise at a random SNR;
* QSB: slow amplitude fading;
* crackle: short impulse noise from nearby electronics;
* clipping: overloaded input.

The augmenter is deterministic for a given ``numpy.random.Generator``.
"""

from __future__ import annotations

import numpy as np

from .config import AugmentConfig


def speed_perturb(audio: np.ndarray, factor: float) -> np.ndarray:
    if abs(factor - 1.0) < 1e-6 or audio.size < 2:
        return audio
    new_length = max(2, int(round(audio.size / factor)))
    positions = np.linspace(0.0, audio.size - 1, new_length, dtype=np.float64)
    return np.interp(positions, np.arange(audio.size), audio).astype(np.float32)


def add_noise(audio: np.ndarray, rng: np.random.Generator, snr_db: float) -> np.ndarray:
    signal_rms = float(np.sqrt(np.mean(np.square(audio, dtype=np.float64)) + 1e-12))
    noise = rng.standard_normal(audio.size).astype(np.float32)
    noise_rms = float(np.sqrt(np.mean(np.square(noise, dtype=np.float64)) + 1e-12))
    scale = signal_rms / (noise_rms * (10.0 ** (snr_db / 20.0)) + 1e-12)
    return audio + noise * scale


def qsb_fading(
    audio: np.ndarray, rng: np.random.Generator, sample_rate: int, depth: float
) -> np.ndarray:
    duration = audio.size / sample_rate
    rate = rng.uniform(0.2, 2.0)
    phase = rng.uniform(0.0, 2.0 * np.pi)
    times = np.arange(audio.size, dtype=np.float32) / sample_rate
    envelope = 1.0 - depth * (0.5 + 0.5 * np.sin(2.0 * np.pi * rate * times + phase))
    if duration < 0.05:
        return audio
    return audio * envelope.astype(np.float32)


def add_crackle(
    audio: np.ndarray, rng: np.random.Generator, sample_rate: int, rate: float
) -> np.ndarray:
    duration = audio.size / sample_rate
    count = int(rng.poisson(max(0.0, rate * duration)))
    if count == 0 or audio.size == 0:
        return audio
    result = audio.copy()
    decay = max(4, int(sample_rate * 0.003))
    envelope = np.exp(-np.arange(decay, dtype=np.float32) / (decay / 3.0))
    for _ in range(count):
        position = int(rng.integers(0, audio.size))
        end = min(audio.size, position + decay)
        amplitude = rng.uniform(0.2, 0.8) * (1.0 if rng.random() < 0.5 else -1.0)
        result[position:end] += amplitude * envelope[: end - position]
    return result


def clip_signal(audio: np.ndarray, threshold: float) -> np.ndarray:
    return np.clip(audio, -threshold, threshold)


def spectral_tilt(
    audio: np.ndarray, rng: np.random.Generator, sample_rate: int, max_db_per_octave: float
) -> np.ndarray:
    """Applies a random zero-phase spectral tilt around 1 kHz."""
    if audio.size < 2 or max_db_per_octave <= 0:
        return audio
    tilt = rng.uniform(-max_db_per_octave, max_db_per_octave)
    spectrum = np.fft.rfft(audio)
    frequencies = np.fft.rfftfreq(audio.size, d=1.0 / sample_rate)
    octaves = np.log2(np.maximum(frequencies, 20.0) / 1000.0)
    gain_db = np.clip(tilt * octaves, -18.0, 18.0)
    gain = (10.0 ** (gain_db / 20.0)).astype(np.float64)
    gain[0] = 0.0
    result = np.fft.irfft(spectrum * gain, n=audio.size)
    return result.astype(np.float32)


class WaveAugment:
    """Randomly applies a subset of the augmentations above."""

    def __init__(self, config: AugmentConfig, sample_rate: int = 16000) -> None:
        self.config = config
        self.sample_rate = sample_rate

    def __call__(self, audio: np.ndarray, rng: np.random.Generator) -> np.ndarray:
        config = self.config
        result = np.asarray(audio, dtype=np.float32).copy()
        if result.size == 0:
            return result

        if rng.random() < config.p_speed and config.p_speed > 0:
            factor = rng.uniform(config.speed_min, config.speed_max)
            result = speed_perturb(result, factor)

        if rng.random() < config.p_eq and config.p_eq > 0:
            result = spectral_tilt(
                result, rng, self.sample_rate, config.tilt_db_per_octave
            )

        if rng.random() < config.p_gain and config.p_gain > 0:
            gain_db = rng.uniform(-config.gain_db, config.gain_db)
            result = result * np.float32(10.0 ** (gain_db / 20.0))

        if rng.random() < config.p_qsb and config.p_qsb > 0:
            depth = rng.uniform(config.qsb_depth_min, config.qsb_depth_max)
            result = qsb_fading(result, rng, self.sample_rate, depth)

        if rng.random() < config.p_noise and config.p_noise > 0:
            snr = rng.uniform(config.noise_snr_min, config.noise_snr_max)
            result = add_noise(result, rng, snr)

        if rng.random() < config.p_crackle and config.p_crackle > 0:
            result = add_crackle(result, rng, self.sample_rate, config.crackle_rate)

        if rng.random() < config.p_clip and config.p_clip > 0:
            threshold = rng.uniform(
                config.clip_threshold_min, config.clip_threshold_max
            )
            result = clip_signal(result, threshold)

        return np.clip(result, -1.0, 1.0).astype(np.float32)
