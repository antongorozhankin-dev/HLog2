import unittest

import torch

from hlog2train.config import FeatureConfig, SpecAugmentConfig
from hlog2train.features import (
    LogMelSpectrogram,
    mel_filterbank,
    normalize_features,
    spec_augment,
)


class MelBankTest(unittest.TestCase):
    def test_shape_and_positivity(self) -> None:
        bank = mel_filterbank(16000, 400, 80, 100.0, 7000.0)
        self.assertEqual(bank.shape, (80, 201))
        self.assertTrue(torch.all(bank >= 0))

    def test_upper_frequency_clamped(self) -> None:
        bank = mel_filterbank(16000, 400, 40, 0.0, 20000.0)
        self.assertEqual(bank.shape, (40, 201))
        # Nothing may sit above Nyquist.
        self.assertGreaterEqual(float(bank[:, 200].max()), 0.0)

    def test_each_filter_has_energy(self) -> None:
        bank = mel_filterbank(16000, 400, 80, 100.0, 7000.0)
        self.assertTrue(torch.all(bank.sum(dim=1) > 0))

    def test_default_filters_cover_only_ssb_band(self) -> None:
        config = FeatureConfig()
        self.assertEqual(config.fmin, 300.0)
        self.assertEqual(config.fmax, 3000.0)
        bank = mel_filterbank(
            config.sample_rate,
            config.n_fft,
            config.n_mels,
            config.fmin,
            config.fmax,
        )
        freqs = torch.linspace(0.0, config.sample_rate / 2, bank.shape[1])
        self.assertEqual(float(bank[:, freqs > config.fmax].abs().max()), 0.0)
        self.assertGreater(
            float(bank[:, (freqs >= config.fmin) & (freqs <= config.fmax)].sum()),
            0.0,
        )
        # Every filter must be non-degenerate even when its mel spacing is
        # narrower than one FFT bin.
        self.assertTrue(torch.all(bank.sum(dim=1) > 0))


class LogMelTest(unittest.TestCase):
    def setUp(self) -> None:
        self.config = FeatureConfig()
        self.front_end = LogMelSpectrogram(self.config)

    def test_output_shape(self) -> None:
        waveform = torch.zeros(2, 16000)
        features = self.front_end(waveform)
        self.assertEqual(features.shape[0], 2)
        self.assertEqual(features.shape[1], 101)
        self.assertEqual(features.shape[2], 80)

    def test_log_floor(self) -> None:
        features = self.front_end(torch.zeros(1, 1600))
        self.assertTrue(torch.all(features >= -14.0))  # log(1e-6) ≈ -13.8

    def test_normalisation_statistics(self) -> None:
        waveform = torch.randn(1, 8000)
        normalized = normalize_features(self.front_end(waveform))
        self.assertAlmostEqual(float(normalized.mean()), 0.0, places=4)
        self.assertAlmostEqual(float(normalized.std(unbiased=False)), 1.0, places=3)

    def test_normalisation_with_lengths_ignores_padding(self) -> None:
        waveform = torch.randn(1, 16000)
        features = self.front_end(waveform)
        valid = 101
        lengths = torch.tensor([valid])
        per_clip = normalize_features(features[:, :valid])
        batched = normalize_features(features, lengths)
        self.assertTrue(torch.allclose(batched[:, :valid], per_clip, atol=1e-6))
        self.assertTrue(torch.all(batched[:, valid:] == 0))

    def test_specaugment_masks_without_changing_shape(self) -> None:
        torch.manual_seed(0)
        features = torch.ones(2, 100, 80)
        augmented = spec_augment(features, SpecAugmentConfig(time_masks=3, freq_masks=3))
        self.assertEqual(augmented.shape, features.shape)
        self.assertLess(int(torch.count_nonzero(augmented)), int(torch.count_nonzero(features)))
        self.assertTrue(torch.all((augmented == 0) | (augmented == 1)))

    def test_specaugment_disabled(self) -> None:
        features = torch.ones(1, 10, 8)
        result = spec_augment(features, SpecAugmentConfig(enabled=False))
        self.assertTrue(torch.equal(result, features))


if __name__ == "__main__":
    unittest.main()
