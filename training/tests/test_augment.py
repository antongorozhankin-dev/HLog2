import unittest

import numpy as np

from hlog2train.augment import (
    WaveAugment,
    add_crackle,
    add_noise,
    clip_signal,
    qsb_fading,
    spectral_tilt,
    speed_perturb,
)
from hlog2train.config import AugmentConfig


def tone(seconds: float = 0.5, rate: int = 16000, amplitude: float = 0.3) -> np.ndarray:
    times = np.arange(int(seconds * rate), dtype=np.float32) / rate
    return (amplitude * np.sin(2.0 * np.pi * 440.0 * times)).astype(np.float32)


class SpeedPerturbTest(unittest.TestCase):
    def test_length_scales_inversely(self) -> None:
        audio = tone()
        faster = speed_perturb(audio, 1.05)
        slower = speed_perturb(audio, 0.95)
        self.assertLess(faster.size, audio.size)
        self.assertGreater(slower.size, audio.size)
        self.assertAlmostEqual(faster.size, round(audio.size / 1.05), delta=2)

    def test_identity(self) -> None:
        audio = tone()
        self.assertTrue(np.array_equal(speed_perturb(audio, 1.0), audio))


class NoiseAndFadingTest(unittest.TestCase):
    def test_noise_increases_energy_at_low_snr(self) -> None:
        audio = tone()
        noisy = add_noise(audio, np.random.default_rng(0), 5.0)
        self.assertEqual(noisy.shape, audio.shape)
        self.assertGreater(float(np.std(noisy)), float(np.std(audio)))

    def test_noise_is_deterministic(self) -> None:
        audio = tone()
        first = add_noise(audio, np.random.default_rng(42), 10.0)
        second = add_noise(audio, np.random.default_rng(42), 10.0)
        self.assertTrue(np.array_equal(first, second))

    def test_qsb_zero_depth_is_identity(self) -> None:
        audio = tone()
        self.assertTrue(np.allclose(qsb_fading(audio, np.random.default_rng(0), 16000, 0.0), audio))

    def test_qsb_never_amplifies(self) -> None:
        audio = tone()
        faded = qsb_fading(audio, np.random.default_rng(0), 16000, 0.6)
        self.assertLessEqual(float(np.max(np.abs(faded))), float(np.max(np.abs(audio))) + 1e-6)


class CrackleAndClipTest(unittest.TestCase):
    def test_crackle_zero_rate_keeps_signal(self) -> None:
        audio = tone()
        self.assertTrue(np.array_equal(add_crackle(audio, np.random.default_rng(0), 16000, 0.0), audio))

    def test_crackle_adds_impulses(self) -> None:
        audio = np.zeros(16000, dtype=np.float32)
        noisy = add_crackle(audio, np.random.default_rng(1), 16000, 10.0)
        self.assertGreater(int(np.count_nonzero(noisy)), 0)
        self.assertEqual(noisy.shape, audio.shape)

    def test_clipping_bounds(self) -> None:
        audio = tone(amplitude=0.9)
        clipped = clip_signal(audio, 0.3)
        self.assertLessEqual(float(np.max(np.abs(clipped))), 0.3 + 1e-6)

    def test_spectral_tilt_keeps_length_and_range(self) -> None:
        audio = tone()
        tilted = spectral_tilt(audio, np.random.default_rng(3), 16000, 6.0)
        self.assertEqual(tilted.shape, audio.shape)
        self.assertTrue(np.isfinite(tilted).all())
        self.assertFalse(np.allclose(tilted, audio))


class WaveAugmentTest(unittest.TestCase):
    def make(self, **overrides) -> WaveAugment:
        config = AugmentConfig(**overrides)
        return WaveAugment(config, 16000)

    def test_output_shape_and_range(self) -> None:
        audio = tone()
        result = self.make()(audio, np.random.default_rng(0))
        self.assertEqual(result.shape, audio.shape)
        self.assertEqual(result.dtype, np.float32)
        self.assertLessEqual(float(np.max(np.abs(result))), 1.0)
        self.assertGreaterEqual(float(np.min(result)), -1.0)

    def test_deterministic_for_same_seed(self) -> None:
        audio = tone()
        first = self.make()(audio, np.random.default_rng(7))
        second = self.make()(audio, np.random.default_rng(7))
        self.assertTrue(np.array_equal(first, second))

    def test_all_disabled_keeps_signal(self) -> None:
        augmenter = self.make(
            p_speed=0.0,
            p_gain=0.0,
            p_noise=0.0,
            p_qsb=0.0,
            p_crackle=0.0,
            p_clip=0.0,
        )
        audio = tone()
        self.assertTrue(np.allclose(augmenter(audio, np.random.default_rng(0)), audio))

    def test_empty_audio(self) -> None:
        result = self.make()(np.zeros(0, dtype=np.float32), np.random.default_rng(0))
        self.assertEqual(result.size, 0)


if __name__ == "__main__":
    unittest.main()
