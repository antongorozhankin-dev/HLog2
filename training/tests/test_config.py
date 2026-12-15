import json
import tempfile
import unittest
from pathlib import Path

from hlog2train.config import (
    REPO_ROOT,
    AugmentConfig,
    FeatureConfig,
    SpecAugmentConfig,
    TrainConfig,
    config_to_dict,
    train_config_from_dict,
)


class ConfigRoundTripTest(unittest.TestCase):
    def test_default_dataset_points_at_repository(self) -> None:
        self.assertEqual(Path(TrainConfig().dataset), REPO_ROOT / "dataset")

    def test_round_trip_preserves_nested_values(self) -> None:
        config = TrainConfig(epochs=7, batch_size=3, lr=0.002, seed=9)
        config.feature = FeatureConfig(n_mels=64, hop_length=128)
        config.model.d_model = 96
        config.augment = AugmentConfig(p_noise=0.1, noise_snr_min=12.0)
        config.specaugment = SpecAugmentConfig(time_masks=1)

        restored = train_config_from_dict(config_to_dict(config))
        self.assertEqual(restored.epochs, 7)
        self.assertEqual(restored.batch_size, 3)
        self.assertEqual(restored.lr, 0.002)
        self.assertEqual(restored.feature.n_mels, 64)
        self.assertEqual(restored.feature.hop_length, 128)
        self.assertEqual(restored.model.d_model, 96)
        self.assertEqual(restored.augment.p_noise, 0.1)
        self.assertEqual(restored.augment.noise_snr_min, 12.0)
        self.assertEqual(restored.specaugment.time_masks, 1)

    def test_unknown_keys_are_ignored(self) -> None:
        payload = {
            "epochs": 2,
            "future_option": True,
            "model": {"d_model": 64, "future": 1},
            "feature": {"n_mels": 40, "whatever": "x"},
        }
        config = train_config_from_dict(payload)
        self.assertEqual(config.epochs, 2)
        self.assertEqual(config.model.d_model, 64)
        self.assertEqual(config.feature.n_mels, 40)

    def test_json_serialisable(self) -> None:
        payload = config_to_dict(TrainConfig())
        self.assertEqual(json.loads(json.dumps(payload))["epochs"], 60)
        self.assertIn("feature", payload)
        self.assertIn("augment", payload)


if __name__ == "__main__":
    unittest.main()
