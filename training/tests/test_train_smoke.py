import json
import tempfile
import unittest
from pathlib import Path

from hlog2train.config import (
    AugmentConfig,
    ModelConfig,
    SpecAugmentConfig,
    TrainConfig,
)
from hlog2train.train import load_history, train

from .helpers import make_dataset


def tiny_config(dataset: Path, out: Path, epochs: int = 1) -> TrainConfig:
    config = TrainConfig(
        dataset=str(dataset),
        out=str(out),
        epochs=epochs,
        batch_size=2,
        lr=1e-3,
        clip_seconds=1.0,
        workers=0,
        device="cpu",
        warmup_steps=1,
        limit_batches=1,
        max_val_batches=1,
        seed=5,
    )
    config.model = ModelConfig(
        n_mels=80,
        d_model=32,
        num_layers=1,
        num_heads=4,
        ff_mult=2,
        conv_kernel=7,
        dropout=0.0,
        max_positions=512,
    )
    config.augment = AugmentConfig(
        p_speed=0.0,
        p_gain=0.0,
        p_noise=0.0,
        p_qsb=0.0,
        p_crackle=0.0,
        p_clip=0.0,
    )
    config.specaugment = SpecAugmentConfig(enabled=False)
    return config


def make_tiny_dataset(root: Path) -> Path:
    return make_dataset(
        root,
        train=[
            ("s_1_pixel.wav", "R2ZIH", list("R2ZIH")),
            ("s_2_pixel.wav", "R3ABC", list("R3ABC")),
        ],
        val=[("s_3_pixel.wav", "U1AA", list("U1AA"))],
    )


class TrainSmokeTest(unittest.TestCase):
    def test_one_epoch_writes_run_artifacts(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            dataset = make_tiny_dataset(root / "dataset")
            out = root / "run"
            result = train(tiny_config(dataset, out, epochs=1))

            self.assertEqual(result["device"], "cpu")
            self.assertGreaterEqual(result["best_cer"], 0.0)
            self.assertLess(result["best_cer"], 1000.0)
            for name in ("config.json", "tokens.txt", "history.jsonl", "data.json"):
                self.assertTrue((out / name).exists(), name)
            self.assertTrue((out / "best.pt").exists())
            self.assertTrue((out / "last.pt").exists())

            history = load_history(out)
            self.assertEqual(len(history), 1)
            self.assertIn("train_loss", history[0])
            self.assertIn("val_cer", history[0])
            self.assertEqual(len((out / "tokens.txt").read_text().split()), 38)

            data = json.loads((out / "data.json").read_text(encoding="utf-8"))
            self.assertEqual(data["train"]["clips"], 2)
            self.assertEqual(data["val"]["clips"], 1)

    def test_resume_continues_history(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            dataset = make_tiny_dataset(root / "dataset")
            out = root / "run"
            train(tiny_config(dataset, out, epochs=1))
            train(tiny_config(dataset, out, epochs=2), resume_from=out / "last.pt")
            history = load_history(out)
        self.assertEqual(len(history), 2)
        self.assertEqual([row["epoch"] for row in history], [1, 2])

    def test_init_from_resets_history_and_optimizer(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            dataset = make_tiny_dataset(root / "dataset")
            first = root / "run1"
            train(tiny_config(dataset, first, epochs=1))
            second = root / "run2"
            result = train(
                tiny_config(dataset, second, epochs=1),
                init_from=first / "best.pt",
            )
            history = load_history(second)
            self.assertEqual(result["epochs"], 1)
            self.assertEqual(len(history), 1)
            self.assertEqual(history[0]["epoch"], 1)

            # Fine-tuning into the directory that already has history is refused.
            with self.assertRaises(ValueError):
                train(
                    tiny_config(dataset, second, epochs=1),
                    init_from=first / "best.pt",
                )

    def test_include_noise_empty_target(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            dataset = make_dataset(
                root / "dataset",
                train=[("s_1_pixel.wav", "R2ZIH", list("R2ZIH"))],
                val=[("s_3_pixel.wav", "U1AA", list("U1AA"))],
                noise=["s_2_pixel.wav"],
            )
            config = tiny_config(dataset, root / "run", epochs=1)
            config.include_noise = True
            config.limit_batches = 0
            train(config)
            data = json.loads((root / "run" / "data.json").read_text(encoding="utf-8"))
        self.assertEqual(data["train"]["clips"], 2)

    def test_empty_train_split_is_reported(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            dataset = make_dataset(root / "dataset", train=[], val=[])
            with self.assertRaises(ValueError) as context:
                train(tiny_config(dataset, root / "run"))
        self.assertIn("train", str(context.exception))

    def test_empty_validation_split_is_held_out(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            dataset = make_dataset(
                root / "dataset",
                train=[
                    (f"s_{index}_pixel.wav", "R2ZIH", list("R2ZIH"))
                    for index in range(4)
                ],
                val=[],
            )
            out = root / "run"
            train(tiny_config(dataset, out, epochs=1))
            data = json.loads((out / "data.json").read_text(encoding="utf-8"))
        self.assertTrue(data["val"]["held_out_from_train"])
        self.assertGreaterEqual(data["val"]["clips"], 1)
        self.assertGreaterEqual(data["train"]["clips"], 1)


if __name__ == "__main__":
    unittest.main()
