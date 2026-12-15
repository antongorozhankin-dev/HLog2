from __future__ import annotations

import contextlib
import io
import unittest
from array import array
from pathlib import Path
from tempfile import TemporaryDirectory

from tools.hlogdata.__main__ import DEFAULT_DATASET, build_parser, main
from tools.hlogdata import wavlib


def tone_clip() -> array:
    return array("h", [5000, -5000] * 800)


class ParserTest(unittest.TestCase):
    def test_default_dataset(self) -> None:
        args = build_parser().parse_args(["stats"])
        self.assertEqual(Path(args.dataset), DEFAULT_DATASET)

    def test_dataset_before_command(self) -> None:
        args = build_parser().parse_args(["--dataset", "/tmp/a", "stats"])
        self.assertEqual(Path(args.dataset), Path("/tmp/a"))

    def test_dataset_after_command(self) -> None:
        args = build_parser().parse_args(["stats", "--dataset", "/tmp/b"])
        self.assertEqual(Path(args.dataset), Path("/tmp/b"))

    def test_import_arguments(self) -> None:
        args = build_parser().parse_args(
            ["import", "--src", "/tmp/phone", "--move", "--dataset", "/tmp/data"]
        )
        self.assertEqual(Path(args.src), Path("/tmp/phone"))
        self.assertTrue(args.move)
        self.assertEqual(Path(args.dataset), Path("/tmp/data"))


class ImportHintTest(unittest.TestCase):
    def test_code_folder_hint(self) -> None:
        stderr = io.StringIO()
        with TemporaryDirectory() as tmp:
            (Path(tmp) / "module.py").write_text("x = 1\n", encoding="utf-8")
            with contextlib.redirect_stderr(stderr):
                code = main(
                    [
                        "import",
                        "--src",
                        tmp,
                        "--dataset",
                        str(Path(tmp) / "dataset"),
                    ]
                )
        self.assertEqual(code, 2)
        self.assertIn("папка с кодом", stderr.getvalue())

    def test_empty_dataset_hint(self) -> None:
        stderr = io.StringIO()
        with TemporaryDirectory() as tmp:
            dataset = Path(tmp) / "dataset"
            dataset.mkdir()
            with contextlib.redirect_stderr(stderr):
                code = main(
                    ["import", "--src", str(dataset), "--dataset", str(dataset)]
                )
        self.assertEqual(code, 2)
        message = stderr.getvalue()
        self.assertIn("папка датасета", message)
        self.assertIn("samples/", message)
        self.assertIn("adb pull", message)

    def test_imported_dataset_is_indexed_without_error(self) -> None:
        with TemporaryDirectory() as tmp:
            dataset = Path(tmp) / "dataset"
            (dataset / "audio").mkdir(parents=True)
            wav = dataset / "audio" / "s_20261213T101500Z_r_2000ms_pixel.wav"
            wavlib.write_mono_pcm16(wav, tone_clip())
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                code = main(
                    ["import", "--src", str(dataset / "audio"), "--dataset", str(dataset)]
                )
        self.assertEqual(code, 0)
        self.assertIn("Импортировано: 1", out.getvalue())


if __name__ == "__main__":
    unittest.main()
