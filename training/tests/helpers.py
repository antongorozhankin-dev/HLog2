"""Shared fixtures: synthetic WAV clips and tiny exported datasets."""

from __future__ import annotations

import json
import math
import wave
from array import array
from pathlib import Path

SAMPLE_RATE = 16000


def tone(
    seconds: float = 1.0,
    frequency: float = 440.0,
    amplitude: float = 0.2,
    sample_rate: int = SAMPLE_RATE,
) -> array:
    count = max(1, int(round(seconds * sample_rate)))
    samples = array(
        "h",
        (
            int(amplitude * 32767 * math.sin(2.0 * math.pi * frequency * i / sample_rate))
            for i in range(count)
        ),
    )
    return samples


def write_wav(path: Path, samples: array, sample_rate: int = SAMPLE_RATE) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(sample_rate)
        handle.writeframes(samples.tobytes())
    return path


def _write_split(path: Path, rows: list[dict]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False) + "\n")


def make_dataset(
    root: Path,
    train: list[tuple[str, str, list[str]]],
    val: list[tuple[str, str, list[str]]] | None = None,
    tokens: list[str] | None = None,
    seconds: float = 1.0,
    noise: list[str] | None = None,
) -> Path:
    """Creates ``root`` with clips, sidecar WAVs and ``splits/*.jsonl``.

    ``train``/``val`` rows are ``(file name, callsign, tokens)`` tuples.
    """
    from hlog2train.tokens import TOKENS

    root = root.expanduser().resolve()
    token_list = tokens or list(TOKENS)
    rows: dict[str, list[dict]] = {"train": [], "val": []}

    def add_row(split: str, name: str, callsign: str, label_tokens: list[str]) -> None:
        clip = f"clips/{name}"
        write_wav(root / clip, tone(seconds))
        rows[split].append(
            {
                "id": len(rows["train"]) + len(rows["val"]),
                "clip": clip,
                "source": name.split("_")[0],
                "durationMs": int(seconds * 1000),
                "status": "labeled",
                "callsign": callsign,
                "callsigns": [callsign] if callsign else [],
                "tokens": label_tokens,
            }
        )

    for name, callsign, label_tokens in train:
        add_row("train", name, callsign, label_tokens)
    for name, callsign, label_tokens in val or []:
        add_row("val", name, callsign, label_tokens)

    if noise:
        for name in noise:
            write_wav(root / "clips" / name, tone(seconds))
            rows["train"].append(
                {
                    "id": len(rows["train"]) + len(rows["val"]),
                    "clip": f"clips/{name}",
                    "source": name.split("_")[0],
                    "durationMs": int(seconds * 1000),
                    "status": "noise",
                    "callsign": "",
                    "callsigns": [],
                    "tokens": [],
                }
            )

    _write_split(root / "splits" / "train.jsonl", rows["train"])
    _write_split(root / "splits" / "val.jsonl", rows["val"])
    (root / "splits" / "tokens.txt").write_text(
        "\n".join(token_list) + "\n", encoding="utf-8"
    )
    return root
