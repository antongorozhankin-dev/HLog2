import contextlib
import io
import json
import tempfile
import unittest
from pathlib import Path

from hlog2train.__main__ import build_parser, main
from hlog2train.config import TrainConfig


class ParserTest(unittest.TestCase):
    def test_train_overrides(self) -> None:
        args = build_parser().parse_args(
            ["train", "--epochs", "3", "--batch-size", "8", "--no-augment"]
        )
        self.assertEqual(args.epochs, 3)
        self.assertEqual(args.batch_size, 8)
        self.assertTrue(args.no_augment)

    def test_defaults(self) -> None:
        args = build_parser().parse_args(["train"])
        self.assertEqual(args.dataset, "")
        self.assertIsNone(args.epochs)
        self.assertEqual(args.out, "")

    def test_infer_accepts_several_wavs(self) -> None:
        args = build_parser().parse_args(["infer", "a.wav", "b.wav", "--run", "runs/x"])
        self.assertEqual(args.wav, ["a.wav", "b.wav"])

    def test_hints_options(self) -> None:
        args = build_parser().parse_args(
            ["hints", "--dataset", "d", "--export", "e", "--quantize", "--limit", "5"]
        )
        self.assertEqual(args.dataset, "d")
        self.assertEqual(args.export, "e")
        self.assertTrue(args.quantize)
        self.assertEqual(args.limit, 5)

    def test_init_from_and_include_noise(self) -> None:
        args = build_parser().parse_args(
            ["train", "--init-from", "runs/a/best.pt", "--include-noise"]
        )
        self.assertEqual(args.init_from, "runs/a/best.pt")
        self.assertTrue(args.include_noise)


class CheckCommandTest(unittest.TestCase):
    def test_prints_environment_and_dataset(self) -> None:
        out = io.StringIO()
        with tempfile.TemporaryDirectory() as tmp:
            with contextlib.redirect_stdout(out):
                code = main(["check", "--dataset", tmp])
        self.assertEqual(code, 0)
        payload = json.loads(out.getvalue())
        self.assertIn("python", payload["versions"])
        self.assertIn("torch", payload["versions"])
        self.assertTrue(payload["dataset"]["exists"])
        self.assertIn("device", payload)


class IngestCommandTest(unittest.TestCase):
    def test_infer_without_model_reports_error(self) -> None:
        err = io.StringIO()
        with contextlib.redirect_stderr(err):
            code = main(["infer", "file.wav"])
        self.assertEqual(code, 2)
        self.assertIn("--run", err.getvalue())

    def test_export_missing_run_reports_error(self) -> None:
        err = io.StringIO()
        with tempfile.TemporaryDirectory() as tmp:
            with contextlib.redirect_stderr(err):
                code = main(["export", "--run", tmp, "--out", tmp])
        self.assertEqual(code, 2)
        self.assertIn("config.json", err.getvalue())

    def test_train_resume_missing_checkpoint(self) -> None:
        err = io.StringIO()
        with tempfile.TemporaryDirectory() as tmp:
            with contextlib.redirect_stderr(err):
                code = main(["train", "--resume", str(Path(tmp) / "nope.pt")])
        self.assertEqual(code, 2)
        self.assertIn("чекпойнта", err.getvalue())

    def test_config_defaults_point_to_repository_dataset(self) -> None:
        config = TrainConfig()
        self.assertTrue(Path(config.dataset).name == "dataset")


if __name__ == "__main__":
    unittest.main()
