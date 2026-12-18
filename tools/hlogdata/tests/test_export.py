from __future__ import annotations

import json
import unittest
from array import array
from pathlib import Path
from tempfile import TemporaryDirectory

from tools.hlogdata import export, prepare, vocab, wavlib


def make_dataset(root: Path, sources: int = 4, clips_per_source: int = 3) -> Path:
    dataset = root / "dataset"
    prepare.ensure_layout(dataset)
    candidates = []
    cid = 1
    for source in range(sources):
        for index in range(clips_per_source):
            name = f"{cid:06d}.wav"
            wavlib.write_mono_pcm16(
                dataset / prepare.CLIPS_DIR / name, array("h", [1000] * 1600)
            )
            candidates.append(
                {
                    "id": cid,
                    "clip": f"{prepare.CLIPS_DIR}/{name}",
                    "source": f"{prepare.AUDIO_DIR}/part{source}.wav",
                    "startMs": index * 5000,
                    "endMs": index * 5000 + 3000,
                    "durationMs": 3000,
                    "clipStartUtcMs": 1_766_000_000_000 + cid * 5000,
                    "deviceModel": "Pixel",
                    "recorderCallsign": "R2ZJT",
                }
            )
            cid += 1
    prepare.write_jsonl_atomic(dataset / prepare.CANDIDATES_FILE, candidates)

    manifest = []
    for row in candidates:
        if row["id"] % 5 == 0:
            manifest.append(
                {"id": row["id"], "status": "noise", "callsign": "", "tokens": []}
            )
        else:
            callsign = "R2ZIH" if row["id"] % 2 else "UA3ABC"
            manifest.append(
                {
                    "id": row["id"],
                    "status": "labeled",
                    "callsign": callsign,
                    "tokens": list(callsign),
                }
            )
    prepare.write_jsonl_atomic(dataset / prepare.MANIFEST_FILE, manifest)
    return dataset


class ExportTest(unittest.TestCase):
    def test_split_keeps_sources_apart(self) -> None:
        with TemporaryDirectory() as tmp:
            dataset = make_dataset(Path(tmp))
            result = export.export_splits(dataset, val_fraction=0.34, seed="test")
            self.assertTrue(result.train)
            self.assertTrue(result.validation)

            train_sources = {row["source"] for row in result.train}
            validation_sources = {row["source"] for row in result.validation}
            self.assertFalse(train_sources & validation_sources)

            train_rows = prepare.read_jsonl(dataset / export.SPLITS_DIR / "train.jsonl")
            validation_rows = prepare.read_jsonl(dataset / export.SPLITS_DIR / "val.jsonl")
            self.assertEqual(len(train_rows), len(result.train))
            self.assertEqual(len(validation_rows), len(result.validation))
            self.assertEqual(train_rows[0]["recorderCallsign"], "R2ZJT")

    def test_split_groups_parts_of_same_recording(self) -> None:
        with TemporaryDirectory() as tmp:
            dataset = make_dataset(Path(tmp), sources=2, clips_per_source=3)
            candidates = prepare.read_jsonl(dataset / prepare.CANDIDATES_FILE)
            for row in candidates:
                if "part0" in row["source"]:
                    row["source"] = f"{prepare.AUDIO_DIR}/recording_a_p0{1 + row['id'] % 2}.wav"
                else:
                    row["source"] = f"{prepare.AUDIO_DIR}/recording_b_p0{1 + row['id'] % 2}.wav"
            prepare.write_jsonl_atomic(dataset / prepare.CANDIDATES_FILE, candidates)

            result = export.export_splits(dataset, val_fraction=0.5, seed="test")
            self.assertTrue(result.train)
            self.assertTrue(result.validation)
            train_groups = {export._source_group(row) for row in result.train}
            val_groups = {export._source_group(row) for row in result.validation}
            self.assertEqual(train_groups & val_groups, set())
            all_ids = {row["id"] for row in result.train + result.validation}
            for prefix in ("recording_a.wav", "recording_b.wav"):
                ids = {
                    row["id"]
                    for row in result.train + result.validation
                    if export._source_group(row) == prefix
                }
                self.assertEqual(len(ids), 3)
                self.assertTrue(ids <= {row["id"] for row in result.train} or ids <= {row["id"] for row in result.validation})
            self.assertEqual(len(all_ids), 6)

    def test_tokens_and_stats_written(self) -> None:
        with TemporaryDirectory() as tmp:
            dataset = make_dataset(Path(tmp), sources=3, clips_per_source=2)
            result = export.export_splits(dataset, val_fraction=0.3)
            tokens_file = dataset / export.SPLITS_DIR / "tokens.txt"
            self.assertTrue(tokens_file.exists())
            self.assertEqual(
                tokens_file.read_text(encoding="utf-8").split(),
                vocab.TOKENS,
            )

            stats = json.loads(
                (dataset / export.SPLITS_DIR / "stats.json").read_text(encoding="utf-8")
            )
            total = len(result.train) + len(result.validation)
            self.assertEqual(stats["train"]["clips"] + stats["validation"]["clips"], total)
            self.assertIn("tokenFrequency", stats)
            self.assertIn("R", stats["tokenFrequency"])

            def unique_count(rows: list[dict]) -> int:
                names: set[str] = set()
                for row in rows:
                    names.update(
                        row.get("callsigns")
                        or (row["callsign"].split(",") if row["callsign"] else [])
                    )
                return len(names)

            self.assertEqual(stats["train"]["uniqueCallsigns"], unique_count(result.train))
            self.assertEqual(
                stats["validation"]["uniqueCallsigns"], unique_count(result.validation)
            )

    def test_noise_can_be_excluded(self) -> None:
        with TemporaryDirectory() as tmp:
            dataset = make_dataset(Path(tmp))
            result = export.export_splits(dataset, include_noise=False)
            for row in result.train + result.validation:
                self.assertEqual(row["status"], "labeled")

    def test_missing_clip_is_skipped(self) -> None:
        with TemporaryDirectory() as tmp:
            dataset = make_dataset(Path(tmp), sources=2, clips_per_source=2)
            (dataset / prepare.CLIPS_DIR / "000003.wav").unlink()
            result = export.export_splits(dataset)
            self.assertEqual(result.skipped, 1)
            ids = {row["id"] for row in result.train + result.validation}
            self.assertNotIn(3, ids)

    def test_validation_is_never_empty(self) -> None:
        with TemporaryDirectory() as tmp:
            dataset = make_dataset(Path(tmp), sources=1, clips_per_source=2)
            result = export.export_splits(dataset, val_fraction=0.0)
            self.assertTrue(result.validation)

    def test_missing_manifest(self) -> None:
        with TemporaryDirectory() as tmp:
            dataset = Path(tmp) / "dataset"
            prepare.ensure_layout(dataset)
            with self.assertRaises(FileNotFoundError):
                export.export_splits(dataset)

    def test_report_mentions_rare_tokens(self) -> None:
        with TemporaryDirectory() as tmp:
            dataset = make_dataset(Path(tmp), sources=2, clips_per_source=1)
            result = export.export_splits(dataset, val_fraction=0.4)
            report = export.format_report(result)
            self.assertIn("Обучающих клипов", report)
            self.assertIn("Не встречались", report)


if __name__ == "__main__":
    unittest.main()
