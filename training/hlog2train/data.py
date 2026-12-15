"""Dataset loading for callsign CTC training.

Reads WAV files produced by the Android app and the split manifests written by
``tools.hlogdata export``.  Waveform augmentations run here, on CPU, in the
DataLoader workers; feature extraction runs on the training device.

Only NumPy is required to import this module; PyTorch is imported lazily where
batches are collated so the data logic can be tested on machines without it.
"""

from __future__ import annotations

import json
import wave
from dataclasses import dataclass, field
from pathlib import Path

import numpy as np

from .augment import WaveAugment


class WavError(ValueError):
    pass


def read_wav(path: Path, sample_rate: int = 16000) -> np.ndarray:
    """Reads mono PCM16 WAV as float32 in ``[-1, 1]``."""
    try:
        with wave.open(str(path), "rb") as wav:
            if wav.getnchannels() != 1:
                raise WavError(f"{path.name}: нужен моно")
            if wav.getsampwidth() != 2:
                raise WavError(f"{path.name}: нужен PCM16")
            if wav.getframerate() != sample_rate:
                raise WavError(f"{path.name}: нужен {sample_rate} Гц")
            frames = wav.getnframes()
            data = wav.readframes(frames)
    except WavError:
        raise
    except (wave.Error, OSError, EOFError) as exc:
        raise WavError(f"{path.name}: не читается ({exc})") from exc
    samples = np.frombuffer(data, dtype="<i2").astype(np.float32) / 32768.0
    return samples


def read_jsonl(path: Path) -> list[dict]:
    if not path.exists():
        return []
    rows: list[dict] = []
    with path.open("r", encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line:
                continue
            try:
                value = json.loads(line)
            except json.JSONDecodeError:
                continue
            if isinstance(value, dict):
                rows.append(value)
    return rows


@dataclass(frozen=True)
class Clip:
    path: Path
    tokens: tuple[str, ...]
    callsign: str
    duration_ms: int = 0
    noise: bool = False


@dataclass
class Split:
    clips: list[Clip] = field(default_factory=list)
    noise: int = 0
    missing: int = 0
    unknown_tokens: int = 0

    @property
    def seconds(self) -> float:
        return sum(clip.duration_ms for clip in self.clips) / 1000.0


def load_split(
    dataset: Path,
    split: str,
    token_to_id: dict[str, int],
    sample_rate: int = 16000,
    include_noise: bool = False,
) -> Split:
    """Loads ``dataset/splits/<split>.jsonl``.

    Labelled clips become CTC examples.  ``noise`` clips (confirmed to contain
    no callsign) are skipped and counted unless ``include_noise`` is set, in
    which case they are returned with an empty target and ``noise=True``.
    """
    dataset = dataset.resolve()
    result = Split()
    for row in read_jsonl(dataset / "splits" / f"{split}.jsonl"):
        status = row.get("status")
        relative = str(row.get("clip") or "")
        path = dataset / relative
        duration = int(row.get("durationMs") or 0)
        if status == "noise":
            if include_noise and relative and path.exists():
                result.clips.append(
                    Clip(path=path, tokens=(), callsign="", duration_ms=duration, noise=True)
                )
            else:
                result.noise += 1
            continue
        if status != "labeled":
            result.noise += 1
            continue
        tokens = tuple(str(token) for token in row.get("tokens") or [])
        if not tokens:
            result.noise += 1
            continue
        if any(token not in token_to_id for token in tokens):
            result.unknown_tokens += 1
            continue
        if not relative or not path.exists():
            result.missing += 1
            continue
        callsign = str(row.get("callsign") or "".join(tokens))
        result.clips.append(
            Clip(
                path=path,
                tokens=tokens,
                callsign=callsign,
                duration_ms=duration,
            )
        )
    return result


def fit_length(
    audio: np.ndarray, length: int, rng: np.random.Generator | None = None
) -> np.ndarray:
    """Random (train) or center (validation) crop, zero-pad if too short."""
    if length <= 0:
        return audio.astype(np.float32, copy=False)
    if audio.size >= length:
        if rng is None:
            start = (audio.size - length) // 2
        else:
            start = int(rng.integers(0, audio.size - length + 1))
        return audio[start : start + length].astype(np.float32, copy=False)
    padded = np.zeros(length, dtype=np.float32)
    padded[: audio.size] = audio
    return padded


def hold_out_validation(clips: list[Clip], fraction: float) -> tuple[list[Clip], list[Clip]]:
    """Deterministically splits clips when the export produced no val split."""
    import zlib

    if not clips:
        return [], []
    if fraction <= 0.0 or len(clips) < 2:
        return list(clips), []
    train: list[Clip] = []
    val: list[Clip] = []
    for clip in clips:
        bucket = zlib.crc32(str(clip.path).encode("utf-8")) % 1000
        (val if bucket < fraction * 1000.0 else train).append(clip)
    if not val:
        val.append(train.pop())
    if not train:
        train.append(val.pop())
    return train, val


def focus_crop(
    audio: np.ndarray,
    length: int,
    sample_rate: int = 16000,
    rng: np.random.Generator | None = None,
    jitter_ms: int = 400,
    hop_ms: int = 100,
    window_ms: int = 400,
) -> np.ndarray:
    """Crops around the highest-energy region, keeping the callsign inside.

    Clips from the segmenter may be up to 20 s long, while training uses fixed
    8 s windows.  A random crop can cut the callsign away entirely, so the
    window is centred on the loudest part of the clip; ``rng`` adds a small
    jitter during training so the model does not always see identical crops.
    """
    if length <= 0 or audio.size <= length:
        return fit_length(audio, length, rng)
    hop = max(1, int(sample_rate * hop_ms / 1000))
    window = max(1, min(audio.size, int(sample_rate * window_ms / 1000)))
    squares = np.square(audio, dtype=np.float64)
    cumulative = np.concatenate(([0.0], np.cumsum(squares)))
    energy = (cumulative[window:] - cumulative[:-window])[::hop]
    if energy.size == 0:
        return fit_length(audio, length, rng)
    center = int(np.argmax(energy)) * hop + window // 2
    offset = 0
    if rng is not None and jitter_ms > 0:
        offset = int(rng.integers(-jitter_ms, jitter_ms + 1) * sample_rate / 1000)
    start = max(0, min(center - length // 2 + offset, audio.size - length))
    return audio[start : start + length].astype(np.float32, copy=False)


class ClipDataset:
    """Indexable dataset returning waveform, target ids and call metadata."""

    def __init__(
        self,
        clips: list[Clip],
        token_to_id: dict[str, int],
        sample_rate: int = 16000,
        clip_seconds: float = 0.0,
        training: bool = False,
        augmenter: WaveAugment | None = None,
        seed: int = 1337,
    ) -> None:
        self.clips = clips
        self.token_to_id = token_to_id
        self.sample_rate = sample_rate
        self.length = int(round(clip_seconds * sample_rate)) if clip_seconds > 0 else 0
        self.training = training
        self.augmenter = augmenter
        self.seed = seed
        self.epoch = 0
        self._rng = np.random.default_rng(seed)

    def set_epoch(self, epoch: int) -> None:
        self.epoch = epoch

    def __len__(self) -> int:
        return len(self.clips)

    def __getitem__(self, index: int) -> dict:
        clip = self.clips[index]
        audio = read_wav(clip.path, self.sample_rate)
        rng = np.random.default_rng((self.seed, self.epoch, index))
        if self.training and self.augmenter is not None:
            audio = self.augmenter(audio, rng)
        if self.length > 0:
            audio = focus_crop(
                audio,
                self.length,
                self.sample_rate,
                rng if self.training else None,
            )
        else:
            audio = np.asarray(audio, dtype=np.float32)
        targets = np.asarray(
            [self.token_to_id[token] for token in clip.tokens], dtype=np.int64
        )
        return {
            "waveform": audio,
            "targets": targets,
            "callsign": clip.callsign,
            "tokens": list(clip.tokens),
        }


def collate(batch: list[dict]) -> dict:
    """Pads variable-length waveforms, returns lengths and concatenates CTC targets."""
    import torch

    lengths = [int(item["waveform"].size) for item in batch]
    max_length = max(lengths) if lengths else 0
    waveforms = np.zeros((len(batch), max_length), dtype=np.float32)
    for index, item in enumerate(batch):
        waveform = np.asarray(item["waveform"], dtype=np.float32)
        waveforms[index, : waveform.size] = waveform
    target_arrays = [item["targets"] for item in batch]
    targets = (
        np.concatenate(target_arrays)
        if target_arrays
        else np.zeros(0, dtype=np.int64)
    )
    return {
        "waveform": torch.from_numpy(waveforms),
        "waveform_lengths": torch.tensor(lengths, dtype=torch.long),
        "targets": torch.from_numpy(targets.astype(np.int64)),
        "target_lengths": torch.tensor(
            [len(array) for array in target_arrays], dtype=torch.long
        ),
        "callsigns": [item["callsign"] for item in batch],
        "token_lists": [item["tokens"] for item in batch],
    }


class LengthBucketBatchSampler:
    """Shuffled batches grouped by approximate clip duration.

    Real VAD clips are 15-20 s long while synthetic clips are 3-5 s.  Plain
    random batching pads every synthetic batch to 20 s whenever one long real
    clip lands in it, which makes CPU training several times slower.  Sorting
    into buckets and shuffling inside each bucket keeps the batches diverse
    while strongly reducing padding.
    """

    def __init__(
        self,
        dataset: ClipDataset,
        batch_size: int,
        seed: int = 1337,
        bucket_size: int | None = None,
    ) -> None:
        self.dataset = dataset
        self.batch_size = max(1, int(batch_size))
        self.seed = seed
        self.bucket_size = int(bucket_size or self.batch_size * 16)

    def __len__(self) -> int:
        return (len(self.dataset) + self.batch_size - 1) // self.batch_size

    def __iter__(self):
        count = len(self.dataset)
        if count == 0:
            return
        epoch = getattr(self.dataset, "epoch", 0)
        rng = np.random.default_rng((self.seed, epoch, 0xB0C4E7))
        # Approximate durations arrive with the split rows; if they are
        # missing fall back to the actual file size/header estimate.
        order = sorted(
            range(count),
            key=lambda index: (
                self.dataset.clips[index].duration_ms
                or self.dataset.clips[index].path.stat().st_size
            ),
        )
        batches: list[list[int]] = []
        for start in range(0, count, self.bucket_size):
            bucket = order[start : start + self.bucket_size]
            bucket_array = np.asarray(bucket, dtype=np.int64)
            rng.shuffle(bucket_array)
            values = bucket_array.tolist()
            for batch_start in range(0, len(values), self.batch_size):
                batches.append(values[batch_start : batch_start + self.batch_size])
        # Interleave batches of different duration/domain after length-aware
        # grouping so mixed synthetic/real steps do not oscillate.
        rng.shuffle(batches)
        yield from batches


def make_loader(
    dataset: ClipDataset,
    batch_size: int,
    shuffle: bool,
    workers: int = 0,
    seed: int = 1337,
):
    import torch

    generator = torch.Generator()
    generator.manual_seed(seed)
    if shuffle and len(dataset) > 1:
        return torch.utils.data.DataLoader(
            dataset,
            batch_sampler=LengthBucketBatchSampler(dataset, batch_size, seed=seed),
            num_workers=workers,
            collate_fn=collate,
            persistent_workers=workers > 0,
            generator=generator,
        )
    return torch.utils.data.DataLoader(
        dataset,
        batch_size=batch_size,
        shuffle=shuffle,
        num_workers=workers,
        collate_fn=collate,
        drop_last=False,
        persistent_workers=workers > 0,
        generator=generator,
    )
