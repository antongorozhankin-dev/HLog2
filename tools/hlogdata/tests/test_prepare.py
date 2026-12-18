from __future__ import annotations

import json
import math
import tempfile
import unittest
import zipfile
from array import array
from pathlib import Path

from tools.hlogdata import prepare, wavlib

RATE = 16000


def tone_clip(seconds: float = 2.0, amplitude: int = 9000) -> array:
    """Two one-second-ish bursts separated by 0.4 s of near silence."""
    samples = array("h")
    burst = int(RATE * 0.6)
    gap = int(RATE * 0.4)
    for _ in range(burst):
        samples.append(amplitude)
    for _ in range(gap):
        samples.append(0)
    for _ in range(burst):
        samples.append(-amplitude)
    tail = max(0, int(RATE * seconds) - len(samples))
    for _ in range(tail):
        samples.append(0)
    return samples


def silence(seconds: float) -> array:
    return array("h", [0] * int(RATE * seconds))


class WavLibTest(unittest.TestCase):
    def test_roundtrip(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "a.wav"
            samples = tone_clip()
            wavlib.write_mono_pcm16(path, samples)
            rate, read = wavlib.read_mono_pcm16(path)
            self.assertEqual(rate, RATE)
            self.assertEqual(list(read), list(samples))
            self.assertEqual(wavlib.duration_ms(read), 2000)

    def test_rejects_empty(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "empty.wav"
            wavlib.write_mono_pcm16(path, array("h"))
            with self.assertRaises(wavlib.WavError):
                wavlib.read_mono_pcm16(path)

    def test_frame_db(self) -> None:
        levels, size = wavlib.frame_db(tone_clip(), frame_ms=20)
        self.assertEqual(size, 320)
        self.assertEqual(len(levels), 100)
        self.assertAlmostEqual(max(levels), 20 * math.log10(9000 / 32768), places=3)

    def test_percentile(self) -> None:
        self.assertEqual(wavlib.percentile([], 50), -120.0)
        self.assertAlmostEqual(wavlib.percentile([0.0, 10.0], 50), 5.0)


class ImportTest(unittest.TestCase):
    def _phone_dir(self, root: Path) -> Path:
        phone = root / "phone"
        phone.mkdir()
        samples = tone_clip()
        for index, name in enumerate(
            (
                "s_20261213T101500Z_r_2000ms_pixel.wav",
                "s_20261213T101500Z_r_2000ms_pixel_copy.wav",
            )
        ):
            wavlib.write_mono_pcm16(phone / name, samples)
            (phone / name.replace(".wav", ".json")).write_text(
                json.dumps(
                    {
                        "startUtcMs": 1_766_000_000_000 + index,
                        "deviceModel": "Pixel",
                        "source": "mic",
                        "language": "ru",
                        "recorderCallsign": "R2ZJT",
                    }
                ),
                encoding="utf-8",
            )
        return phone

    def test_import_dedup_and_index(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            phone = self._phone_dir(root)
            dataset = root / "dataset"

            first = prepare.import_sources(phone, dataset)
            self.assertEqual(first.imported, 1)
            self.assertEqual(first.duplicates, 1)

            second = prepare.import_sources(phone, dataset)
            self.assertEqual(second.imported, 0)
            self.assertEqual(second.duplicates, 2)

            rows = prepare.read_jsonl(dataset / prepare.INDEX_FILE)
            self.assertEqual(len(rows), 1)
            row = rows[0]
            self.assertTrue((dataset / row["file"]).exists())
            self.assertEqual(row["durationMs"], 2000)
            self.assertEqual(row["startUtcMs"], 1_766_000_000_000)
            self.assertEqual(row["deviceModel"], "Pixel")
            self.assertEqual(row["language"], "ru")
            self.assertEqual(row["recorderCallsign"], "R2ZJT")

    def test_import_from_zip(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            phone = self._phone_dir(root)
            archive = root / "samples.zip"
            with zipfile.ZipFile(archive, "w") as bundle:
                for path in sorted(phone.iterdir()):
                    bundle.write(path, path.name)

            dataset = root / "dataset"
            result = prepare.import_sources(archive, dataset)
            self.assertEqual(result.imported, 1)
            self.assertEqual(result.duplicates, 1)

            rows = prepare.read_jsonl(dataset / prepare.INDEX_FILE)
            self.assertEqual(rows[0]["deviceModel"], "Pixel")
            self.assertTrue((dataset / rows[0]["file"]).exists())

    def test_import_from_zip_folder_mix(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            phone = self._phone_dir(root)
            archive = root / "more.zip"
            name = "s_20261213T090000Z_r_2000ms_pixel.wav"
            wavlib.write_mono_pcm16(root / name, tone_clip(seconds=1.0))
            with zipfile.ZipFile(archive, "w") as bundle:
                bundle.write(root / name, name)

            dataset = root / "dataset"
            result = prepare.import_sources(phone, dataset)
            self.assertEqual(result.imported, 1)
            result = prepare.import_sources(archive, dataset)
            self.assertEqual(result.imported, 1)
            self.assertEqual(len(prepare.read_jsonl(dataset / prepare.INDEX_FILE)), 2)

    def test_import_single_wav(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            phone = self._phone_dir(root)
            wav = next(phone.glob("*.wav"))
            dataset = root / "dataset"
            result = prepare.import_sources(wav, dataset)
            self.assertEqual(result.imported, 1)

    def test_import_bad_zip(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            archive = root / "broken.zip"
            archive.write_bytes(b"PK\x03\x04broken")
            with self.assertRaises(FileNotFoundError):
                prepare.import_sources(archive, root / "dataset")

    def test_import_rejects_bad_wav(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            phone = root / "phone"
            phone.mkdir()
            (phone / "broken.wav").write_bytes(b"not a wav at all")
            result = prepare.import_sources(phone, root / "dataset")
            self.assertEqual(result.imported, 0)
            self.assertEqual(result.rejected, 1)

    def test_import_missing_folder(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(FileNotFoundError):
                prepare.import_sources(Path(tmp) / "nope", Path(tmp) / "dataset")

    def test_failed_import_does_not_create_layout(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            empty = root / "empty"
            empty.mkdir()
            dataset = root / "dataset"
            with self.assertRaises(FileNotFoundError):
                prepare.import_sources(empty, dataset)
            self.assertFalse((dataset / prepare.AUDIO_DIR).exists())
            self.assertFalse((dataset / prepare.CLIPS_DIR).exists())

    def test_manual_file_is_indexed_by_segment(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            dataset = Path(tmp) / "dataset"
            prepare.ensure_layout(dataset)
            name = "s_20261213T101500Z_r_2000ms_pixel.wav"
            wavlib.write_mono_pcm16(dataset / prepare.AUDIO_DIR / name, tone_clip())
            prepare.segment_sources(dataset)
            rows = prepare.read_jsonl(dataset / prepare.INDEX_FILE)
            self.assertEqual(len(rows), 1)
            self.assertEqual(rows[0]["file"], f"{prepare.AUDIO_DIR}/{name}")
            self.assertTrue(rows[0]["manual"])
            self.assertEqual(rows[0]["startUtcMs"], 1_797_156_900_000)
            self.assertEqual(rows[0]["durationMs"], 2000)

    def test_import_manual_folder_indexes_files(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            dataset = Path(tmp) / "dataset"
            prepare.ensure_layout(dataset)
            name = "s_20261213T101500Z_r_2000ms_pixel.wav"
            wavlib.write_mono_pcm16(dataset / prepare.AUDIO_DIR / name, tone_clip())
            result = prepare.import_sources(dataset / prepare.AUDIO_DIR, dataset)
            self.assertEqual(result.imported, 1)
            rows = prepare.read_jsonl(dataset / prepare.INDEX_FILE)
            self.assertEqual(len(rows), 1)

            again = prepare.import_sources(dataset, dataset)
            self.assertEqual(again.imported, 0)
            self.assertEqual(len(prepare.read_jsonl(dataset / prepare.INDEX_FILE)), 1)

    def test_name_timestamp(self) -> None:
        stamp = prepare.start_utc_from_name("s_20261213T101500Z_r_2000ms_pixel.wav")
        self.assertIsNotNone(stamp)
        self.assertEqual(prepare.utc_iso(stamp), "2026-12-13T10:15:00Z")
        self.assertIsNone(prepare.start_utc_from_name("random.wav"))


class SegmentTest(unittest.TestCase):
    def test_segment_creates_clips_and_candidates(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            phone = root / "phone"
            phone.mkdir()
            name = "s_20261213T101500Z_r_2000ms_pixel.wav"
            wavlib.write_mono_pcm16(phone / name, tone_clip())
            (phone / name.replace(".wav", ".json")).write_text(
                json.dumps(
                    {
                        "startUtcMs": 1_766_000_000_000,
                        "language": "en",
                        "recorderCallsign": "R2ZJT",
                    }
                ),
                encoding="utf-8",
            )
            dataset = root / "dataset"
            prepare.import_sources(phone, dataset)

            result = prepare.segment_sources(dataset)
            self.assertEqual(result.clips, 1)

            candidates = prepare.read_jsonl(dataset / prepare.CANDIDATES_FILE)
            self.assertEqual(len(candidates), 1)
            candidate = candidates[0]
            self.assertTrue((dataset / candidate["clip"]).exists())
            self.assertEqual(candidate["clipStartUtcMs"], 1_766_000_000_000)
            self.assertEqual(candidate["language"], "en")
            self.assertEqual(candidate["recorderCallsign"], "R2ZJT")
            self.assertGreater(candidate["peakDb"], candidate["meanDb"])

            again = prepare.segment_sources(dataset)
            self.assertEqual(again.clips, 0)

    def test_segment_skips_silence(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            dataset = Path(tmp) / "dataset"
            prepare.ensure_layout(dataset)
            wavlib.write_mono_pcm16(dataset / "audio" / "silent.wav", silence(1.0))
            prepare.segment_sources(dataset)
            self.assertEqual(prepare.read_jsonl(dataset / prepare.CANDIDATES_FILE), [])

    def test_force_clears_old_clips(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            dataset = Path(tmp) / "dataset"
            prepare.ensure_layout(dataset)
            wavlib.write_mono_pcm16(dataset / "audio" / "a.wav", tone_clip())
            prepare.segment_sources(dataset)
            first = prepare.read_jsonl(dataset / prepare.CANDIDATES_FILE)
            self.assertTrue(first)
            prepare.append_jsonl(
                dataset / prepare.MANIFEST_FILE,
                {"id": first[0]["id"], "status": "labeled", "callsign": "R2ZIH"},
            )

            prepare.segment_sources(dataset, force=True)
            self.assertTrue(any(dataset.glob("manifest.backup-*.jsonl")))
            candidates = prepare.read_jsonl(dataset / prepare.CANDIDATES_FILE)
            self.assertEqual(len(candidates), len(first))
            for row in candidates:
                self.assertTrue((dataset / row["clip"]).exists())

    def test_stats(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            dataset = Path(tmp) / "dataset"
            prepare.ensure_layout(dataset)
            wavlib.write_mono_pcm16(dataset / "audio" / "a.wav", tone_clip())
            prepare.segment_sources(dataset)
            stats = prepare.dataset_stats(dataset)
            self.assertEqual(stats["clips"], 1)
            self.assertEqual(stats["processed"], 0)
            self.assertEqual(stats["remaining"], 1)


if __name__ == "__main__":
    unittest.main()
