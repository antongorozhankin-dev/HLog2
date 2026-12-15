import tempfile
import unittest
from pathlib import Path

import numpy as np

from hlog2train.data import (
    Clip,
    fit_length,
    focus_crop,
    hold_out_validation,
    load_split,
    read_wav,
)
from hlog2train.tokens import TOKENS, token_map
from .helpers import make_dataset, tone, write_wav


class ReadWavTest(unittest.TestCase):
    def test_reads_pcm16(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = write_wav(Path(tmp) / "x.wav", tone(0.1))
            audio = read_wav(path)
        self.assertEqual(audio.dtype, np.float32)
        self.assertAlmostEqual(audio.size, 1600, delta=2)
        self.assertLessEqual(float(np.max(np.abs(audio))), 1.0)

    def test_wrong_sample_rate(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = write_wav(Path(tmp) / "x.wav", tone(0.1), sample_rate=8000)
            with self.assertRaises(ValueError):
                read_wav(path)

    def test_missing_file(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(ValueError):
                read_wav(Path(tmp) / "nope.wav")

    def test_not_a_wav(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "x.wav"
            path.write_bytes(b"definitely not a wav")
            with self.assertRaises(ValueError):
                read_wav(path)


class FitLengthTest(unittest.TestCase):
    def test_center_crop_validation(self) -> None:
        audio = np.arange(100, dtype=np.float32)
        cropped = fit_length(audio, 40)
        self.assertEqual(cropped.size, 40)
        self.assertTrue(np.array_equal(cropped, audio[30:70]))

    def test_random_crop_training(self) -> None:
        audio = np.arange(100, dtype=np.float32)
        cropped = fit_length(audio, 40, np.random.default_rng(0))
        self.assertEqual(cropped.size, 40)
        self.assertTrue(np.isin(cropped[0], audio))

    def test_zero_pad(self) -> None:
        audio = np.ones(10, dtype=np.float32)
        padded = fit_length(audio, 25)
        self.assertEqual(padded.size, 25)
        self.assertTrue(np.all(padded[:10] == 1.0))
        self.assertTrue(np.all(padded[10:] == 0.0))

    def test_zero_length_is_noop(self) -> None:
        audio = np.ones(10, dtype=np.float32)
        self.assertEqual(fit_length(audio, 0).size, 10)


class LoadSplitTest(unittest.TestCase):
    def test_filters_and_counts(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = make_dataset(
                Path(tmp) / "dataset",
                train=[
                    ("s_1_pixel.wav", "R2ZIH", list("R2ZIH")),
                    ("s_2_pixel.wav", "R3ABC", list("R3ABC")),
                ],
                val=[("s_3_pixel.wav", "U1AA", list("U1AA"))],
                noise=["s_4_pixel.wav"],
            )
            mapping = token_map(TOKENS)
            split = load_split(root, "train", mapping)
            self.assertEqual(len(split.clips), 2)
            self.assertEqual(split.noise, 1)
            self.assertAlmostEqual(split.seconds, 2.0, delta=0.01)

            # Unknown token and a missing clip are reported, not raised.
            row = {
                "clip": "clips/s_2_pixel.wav",
                "status": "labeled",
                "tokens": ["R", "?"],
                "durationMs": 1000,
            }
            missing = {
                "clip": "clips/gone.wav",
                "status": "labeled",
                "tokens": ["R"],
                "durationMs": 1000,
            }
            import json

            with (root / "splits" / "val.jsonl").open("a", encoding="utf-8") as handle:
                handle.write(json.dumps(row) + "\n")
                handle.write(json.dumps(missing) + "\n")
            split = load_split(root, "val", mapping)
            self.assertEqual(len(split.clips), 1)
            self.assertEqual(split.unknown_tokens, 1)
            self.assertEqual(split.missing, 1)

    def test_include_noise_returns_empty_targets(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = make_dataset(
                Path(tmp) / "dataset",
                train=[("s_1_pixel.wav", "R2ZIH", list("R2ZIH"))],
                noise=["s_2_pixel.wav"],
            )
            split = load_split(
                root, "train", token_map(TOKENS), include_noise=True
            )
            self.assertEqual(len(split.clips), 2)
            self.assertEqual(split.noise, 0)
            noise_clips = [clip for clip in split.clips if clip.noise]
            self.assertEqual(len(noise_clips), 1)
            self.assertEqual(noise_clips[0].tokens, ())

    def test_missing_split_file_is_empty(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            split = load_split(Path(tmp), "train", token_map(TOKENS))
        self.assertEqual(len(split.clips), 0)
        self.assertEqual(split.seconds, 0.0)


class FocusCropTest(unittest.TestCase):
    def test_centres_on_loud_region(self) -> None:
        audio = np.zeros(4 * 16000, dtype=np.float32)
        audio[2 * 16000 : 3 * 16000] = tone(1.0, amplitude=0.5)[:16000]
        crop = focus_crop(audio, 8000, 16000)
        self.assertEqual(crop.size, 8000)
        # At least half of the crop must cover the loud second.
        self.assertGreater(float(np.sum(np.abs(crop))), 1000.0)

    def test_jitter_stays_inside_bounds(self) -> None:
        audio = np.zeros(4 * 16000, dtype=np.float32)
        audio[3 * 16000 :] = tone(1.0, amplitude=0.5)[:16000]
        for seed in range(5):
            crop = focus_crop(audio, 4000, 16000, np.random.default_rng(seed), jitter_ms=2000)
            self.assertEqual(crop.size, 4000)
            self.assertGreater(float(np.sum(np.abs(crop))), 0.0)

    def test_short_clip_is_padded(self) -> None:
        audio = np.ones(100, dtype=np.float32)
        crop = focus_crop(audio, 400, 16000)
        self.assertEqual(crop.size, 400)
        self.assertTrue(np.all(crop[:100] == 1.0))
        self.assertTrue(np.all(crop[100:] == 0.0))

    def test_silence_does_not_crash(self) -> None:
        crop = focus_crop(np.zeros(16000, dtype=np.float32), 4000, 16000)
        self.assertEqual(crop.size, 4000)
        self.assertTrue(np.all(crop == 0.0))


class CollateTest(unittest.TestCase):
    def test_pads_variable_length_waveforms(self) -> None:
        import torch

        from hlog2train.data import collate

        batch = [
            {
                "waveform": np.ones(10, dtype=np.float32),
                "targets": np.array([1, 2], dtype=np.int64),
                "callsign": "AB",
                "tokens": ["A", "B"],
            },
            {
                "waveform": np.full(4, 0.5, dtype=np.float32),
                "targets": np.array([], dtype=np.int64),
                "callsign": "",
                "tokens": [],
            },
        ]
        collated = collate(batch)
        self.assertEqual(collated["waveform"].shape, (2, 10))
        self.assertTrue(torch.equal(collated["waveform_lengths"], torch.tensor([10, 4])))
        self.assertTrue(torch.all(collated["waveform"][1, 4:] == 0))
        self.assertTrue(
            torch.equal(collated["target_lengths"], torch.tensor([2, 0]))
        )
        self.assertEqual(collated["targets"].tolist(), [1, 2])


class LengthBucketBatchSamplerTest(unittest.TestCase):
    def test_covers_all_indices_once_and_groups_lengths(self) -> None:
        from hlog2train.data import Clip, ClipDataset, LengthBucketBatchSampler

        clips = [
            Clip(
                Path(f"/data/{index}.wav"),
                ("R",),
                "R",
                duration_ms=1000 if index % 2 == 0 else 10000,
            )
            for index in range(19)
        ]
        dataset = ClipDataset(clips, token_map(TOKENS))
        sampler = LengthBucketBatchSampler(
            dataset, batch_size=4, seed=7, bucket_size=8
        )
        batches = list(sampler)
        self.assertEqual(len(sampler), 5)
        flat = [index for batch in batches for index in batch]
        self.assertEqual(sorted(flat), list(range(19)))
        self.assertEqual(sorted(len(batch) for batch in batches), [3, 4, 4, 4, 4])
        # Inside a bucket only two neighbouring durations (1 s or 10 s) mix.
        first = batches[0]
        self.assertLessEqual(
            len({clips[index].duration_ms for index in first}), 2
        )
        epoch_zero = list(sampler)
        self.assertEqual(epoch_zero, list(sampler))
        dataset.set_epoch(1)
        self.assertNotEqual(epoch_zero, list(sampler))

    def test_single_clip(self) -> None:
        from hlog2train.data import Clip, ClipDataset, LengthBucketBatchSampler

        dataset = ClipDataset(
            [Clip(Path("/data/0.wav"), ("R",), "R", duration_ms=500)],
            token_map(TOKENS),
        )
        sampler = LengthBucketBatchSampler(dataset, batch_size=8)
        self.assertEqual(list(sampler), [[0]])


class HoldOutTest(unittest.TestCase):
    def clips(self, count: int) -> list[Clip]:
        return [
            Clip(Path(f"/data/{index}.wav"), ("R",), "R")
            for index in range(count)
        ]

    def test_split_is_deterministic_and_non_empty(self) -> None:
        clips = self.clips(10)
        first_train, first_val = hold_out_validation(clips, 0.3)
        second_train, second_val = hold_out_validation(clips, 0.3)
        self.assertEqual([c.path for c in first_train], [c.path for c in second_train])
        self.assertEqual([c.path for c in first_val], [c.path for c in second_val])
        self.assertTrue(first_train)
        self.assertTrue(first_val)

    def test_zero_fraction(self) -> None:
        train, val = hold_out_validation(self.clips(5), 0.0)
        self.assertEqual(len(train), 5)
        self.assertEqual(val, [])

    def test_single_clip(self) -> None:
        train, val = hold_out_validation(self.clips(1), 0.5)
        self.assertEqual(len(train), 1)
        self.assertEqual(val, [])


if __name__ == "__main__":
    unittest.main()
