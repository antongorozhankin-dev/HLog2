"""Log-mel features and SpecAugment.

Feature parameters are stored in the checkpoint and exported to ``model.json``:
the Android decoder must reproduce them exactly (log-mel, then per-utterance
mean/std normalisation).
"""

from __future__ import annotations

import math

import torch
from torch import nn

from .config import FeatureConfig, SpecAugmentConfig


def hz_to_mel(frequency: float) -> float:
    return 2595.0 * math.log10(1.0 + frequency / 700.0)


def mel_to_hz(mel: float) -> float:
    return 700.0 * (10.0 ** (mel / 2595.0) - 1.0)


def mel_filterbank(
    sample_rate: int,
    n_fft: int,
    n_mels: int,
    fmin: float,
    fmax: float,
) -> torch.Tensor:
    """Returns an ``[n_mels, n_fft // 2 + 1]`` triangle filter bank."""
    fmax = min(fmax, sample_rate / 2.0)
    mel_points = torch.linspace(
        hz_to_mel(fmin), hz_to_mel(fmax), n_mels + 2, dtype=torch.float64
    )
    hz_points = 700.0 * (10.0 ** (mel_points / 2595.0) - 1.0)
    bins = torch.floor((n_fft + 1) * hz_points / sample_rate).to(torch.int64)
    bins = torch.clamp(bins, 0, n_fft // 2)

    max_bin = n_fft // 2
    bank = torch.zeros(n_mels, max_bin + 1, dtype=torch.float32)
    for index in range(n_mels):
        left = int(bins[index])
        center = int(bins[index + 1])
        right = int(bins[index + 2])
        # With narrow filters (80 mels over 300-3000 Hz at 40 Hz FFT bins)
        # floor() can collapse all three points onto one bin.  Expand the
        # triangle by at least one bin so no filter is identically zero.
        if center <= left:
            center = left + 1
        if right <= center:
            right = center + 1
        if right > max_bin:
            right = max_bin
            center = min(center, right - 1)
            left = min(left, center - 1)
        left = max(0, left)
        for bin_index in range(left, center):
            bank[index, bin_index] = (bin_index - left) / max(1, center - left)
        for bin_index in range(center, right):
            bank[index, bin_index] = (right - bin_index) / max(1, right - center)
    return bank


class LogMelSpectrogram(nn.Module):
    def __init__(self, config: FeatureConfig) -> None:
        super().__init__()
        self.config = config
        self.register_buffer(
            "mel_bank",
            mel_filterbank(
                config.sample_rate,
                config.n_fft,
                config.n_mels,
                config.fmin,
                config.fmax,
            ),
        )
        self.register_buffer("window", torch.hann_window(config.win_length))

    def forward(self, waveform: torch.Tensor) -> torch.Tensor:
        """``[B, samples]`` -> ``[B, frames, n_mels]`` log-mel energies."""
        spectrum = torch.stft(
            waveform,
            n_fft=self.config.n_fft,
            hop_length=self.config.hop_length,
            win_length=self.config.win_length,
            window=self.window,
            center=True,
            return_complex=True,
            pad_mode="reflect",
        )
        power = spectrum.abs().square()
        mel = torch.matmul(power.transpose(-1, -2), self.mel_bank.transpose(0, 1))
        return torch.log(mel + 1e-6)


def normalize_features(
    features: torch.Tensor, lengths: torch.Tensor | None = None
) -> torch.Tensor:
    """Per-utterance mean/std over time; the app must do the same.

    ``lengths`` are valid frame counts for a padded batch.  When given,
    statistics are computed over valid frames only and padded frames become
    zero so they do not leak into normalisation or attention.
    """
    if lengths is None:
        mean = features.mean(dim=1, keepdim=True)
        std = features.std(dim=1, keepdim=True, unbiased=False)
        return (features - mean) / (std + 1e-5)

    batch, frames, bins = features.shape
    result = torch.zeros_like(features)
    for index in range(batch):
        valid = max(1, min(int(lengths[index].item()), frames))
        segment = features[index, :valid]
        mean = segment.mean(dim=0, keepdim=True)
        std = segment.std(dim=0, keepdim=True, unbiased=False)
        result[index, :valid] = (segment - mean) / (std + 1e-5)
    return result


def spec_augment(
    features: torch.Tensor, config: SpecAugmentConfig
) -> torch.Tensor:
    """Zeros random time and frequency bands (in place)."""
    if not config.enabled:
        return features
    augmented = features.clone()
    batch, frames, bins = augmented.shape
    for index in range(batch):
        for _ in range(config.time_masks):
            width = int(torch.randint(0, config.time_width + 1, (1,)).item())
            if 0 < width < frames:
                start = int(torch.randint(0, frames - width, (1,)).item())
                augmented[index, start : start + width, :] = 0.0
        for _ in range(config.freq_masks):
            width = int(torch.randint(0, config.freq_width + 1, (1,)).item())
            if 0 < width < bins:
                start = int(torch.randint(0, bins - width, (1,)).item())
                augmented[index, :, start : start + width] = 0.0
    return augmented
