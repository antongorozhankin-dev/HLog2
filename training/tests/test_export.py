import json
import tempfile
import unittest
from pathlib import Path

from hlog2train.export import export_run
from hlog2train.infer import transcribe_checkpoint, transcribe_onnx
from hlog2train.tokens import TOKENS
from hlog2train.train import train

from .helpers import make_dataset
from .test_train_smoke import tiny_config


class ExportTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.temp = tempfile.TemporaryDirectory()
        root = Path(cls.temp.name)
        cls.root = root
        cls.dataset = make_dataset(
            root / "dataset",
            train=[
                ("s_1_pixel.wav", "R2ZIH", list("R2ZIH")),
                ("s_2_pixel.wav", "R3ABC", list("R3ABC")),
            ],
            val=[("s_3_pixel.wav", "U1AA", list("U1AA"))],
        )
        cls.run_dir = root / "run"
        train(tiny_config(cls.dataset, cls.run_dir, epochs=1))
        cls.export = root / "export"
        cls.metadata = export_run(cls.run_dir, cls.export, quantize=True, verify=True)

    @classmethod
    def tearDownClass(cls) -> None:
        cls.temp.cleanup()

    def test_artifacts_exist(self) -> None:
        for name in (
            "callsign.onnx",
            "callsign_int8.onnx",
            "metadata.json",
            "mel_bank.bin",
            "window.bin",
        ):
            self.assertTrue((self.export / name).exists(), name)

    def test_metadata_contract(self) -> None:
        metadata = json.loads((self.export / "metadata.json").read_text(encoding="utf-8"))
        self.assertEqual(metadata["tokens"], TOKENS)
        self.assertEqual(metadata["blank_id"], 0)
        self.assertEqual(metadata["subsampling"], 4)
        self.assertEqual(metadata["input"]["name"], "features")
        self.assertEqual(metadata["features"]["n_mels"], 80)
        self.assertTrue(metadata["quantized"])
        self.assertEqual(metadata["files"]["model_int8"], "callsign_int8.onnx")

    def test_float_model_matches_torch(self) -> None:
        report = self.metadata["verification"]["float32"]
        self.assertLess(report["max_abs_diff"], 1e-3)
        self.assertGreater(report["frame_agreement"], 0.99)
        self.assertEqual(report["output_shape"][2], len(TOKENS))

    def test_onnx_accepts_other_frame_counts(self) -> None:
        dynamic = self.metadata["verification"]["float32"]["dynamic_frames"]
        self.assertLess(dynamic["max_abs_diff"], 1e-3)
        self.assertGreater(dynamic["frame_agreement"], 0.99)

    def test_quantised_model_keeps_shape(self) -> None:
        report = self.metadata["verification"]["int8"]
        self.assertEqual(report["output_shape"], self.metadata["verification"]["float32"]["output_shape"])

    def test_feature_artifacts_have_expected_size(self) -> None:
        bank = (self.export / "mel_bank.bin").stat().st_size
        window = (self.export / "window.bin").stat().st_size
        self.assertEqual(bank, 80 * 201 * 4)
        self.assertEqual(window, 400 * 4)

    def test_inference_paths_agree(self) -> None:
        wav = self.dataset / "clips" / "s_1_pixel.wav"
        from_checkpoint = transcribe_checkpoint(self.run_dir, wav)
        from_onnx = transcribe_onnx(self.export, wav)
        self.assertEqual(from_checkpoint.text, from_onnx.text)
        self.assertEqual(from_checkpoint.tokens, from_onnx.tokens)
        self.assertGreaterEqual(from_checkpoint.confidence, 0.0)
        self.assertLessEqual(from_checkpoint.confidence, 1.0)
        for token in from_checkpoint.tokens:
            self.assertIn(token, TOKENS)


if __name__ == "__main__":
    unittest.main()
