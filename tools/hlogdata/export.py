"""Build a leakage-free train/validation split from labelled clips.

Splitting is done by *source recording*, never by clip: several clips cut from
the same five-minute part share the same speaker, channel and noise, so putting
them on both sides of the split would inflate validation accuracy.

Output (under ``dataset/splits``):
    train.jsonl, val.jsonl -- one row per clip usable for training;
    tokens.txt             -- model token list, index order included;
    stats.json             -- corpus statistics for the training report.
"""

from __future__ import annotations

import hashlib
import json
import re
import time
from dataclasses import dataclass, field
from pathlib import Path

from . import prepare, vocab

SPLITS_DIR = "splits"


@dataclass
class SplitResult:
    train: list[dict] = field(default_factory=list)
    validation: list[dict] = field(default_factory=list)
    skipped: int = 0

    def summary(self) -> dict:
        return {
            "train": len(self.train),
            "validation": len(self.validation),
            "skipped": self.skipped,
        }


def _bucket(key: str, seed: str) -> float:
    """Stable pseudo-random value in [0, 1) used for the split decision."""
    digest = hashlib.sha256(f"{seed}\0{key}".encode("utf-8")).digest()
    return int.from_bytes(digest[:8], "little") / 2**64


def _source_group(row: dict) -> str:
    """Original recording key: strips the ``_pNN`` part suffix from its WAV.

    Long recordings are split into two-minute parts (``slug_p01.wav``,
    ``slug_p02.wav``, ...).  All parts share speaker, channel and noise, so
    they must stay on the same side of the train/validation split.
    """
    source = str(row.get("source") or row.get("clip") or "")
    name = Path(source).name
    return re.sub(r"_p\d+(?=\.[^.]+$|$)", "", name) or source


def _row_from_label(label: dict, candidate: dict) -> dict:
    return {
        "id": int(label["id"]),
        "clip": candidate.get("clip", label.get("clip", "")),
        "source": candidate.get("source", label.get("source", "")),
        "startMs": int(label.get("startMs") or 0),
        "endMs": int(label.get("endMs") or 0),
        "durationMs": int(candidate.get("durationMs") or 0),
        "clipStartUtcMs": int(label.get("clipStartUtcMs") or 0),
        "deviceModel": candidate.get("deviceModel", ""),
        "language": label.get("language") or candidate.get("language", ""),
        "recorderCallsign": (
            candidate.get("recorderCallsign")
            or label.get("recorderCallsign", "")
        ),
        "status": label.get("status", ""),
        "callsign": label.get("callsign", ""),
        "callsigns": list(label.get("callsigns") or []),
        "tokens": list(label.get("tokens") or []),
    }


def export_splits(
    dataset: Path,
    val_fraction: float = 0.15,
    seed: str = "hlog2-v1",
    include_noise: bool = True,
) -> SplitResult:
    dataset = dataset.expanduser().resolve()
    manifest = prepare.read_jsonl(dataset / prepare.MANIFEST_FILE)
    if not manifest:
        raise FileNotFoundError(
            f"нет разметки: {dataset / prepare.MANIFEST_FILE} пуст или отсутствует"
        )
    candidates = {
        int(row["id"]): row
        for row in prepare.read_jsonl(dataset / prepare.CANDIDATES_FILE)
        if "id" in row
    }

    result = SplitResult()
    for label in manifest:
        cid = label.get("id")
        if cid is None:
            result.skipped += 1
            continue
        candidate = candidates.get(int(cid), {})
        clip_path = dataset / str(candidate.get("clip", label.get("clip", "")))
        if not clip_path.exists():
            result.skipped += 1
            continue

        status = label.get("status", "")
        if status == "labeled":
            if not label.get("tokens"):
                result.skipped += 1
                continue
        elif status == "noise":
            if not include_noise:
                result.skipped += 1
                continue
        else:  # "skip" and anything unknown never trains
            result.skipped += 1
            continue

        row = _row_from_label(label, candidate)
        group = _source_group(row)
        if _bucket(group, seed) < val_fraction:
            result.validation.append(row)
        else:
            result.train.append(row)

    # A split without any labelled clip on the validation side is useless.
    if not result.validation and result.train:
        result.validation.append(result.train.pop())

    splits = dataset / SPLITS_DIR
    splits.mkdir(parents=True, exist_ok=True)
    prepare.write_jsonl_atomic(splits / "train.jsonl", result.train)
    prepare.write_jsonl_atomic(splits / "val.jsonl", result.validation)
    (splits / "tokens.txt").write_text("\n".join(vocab.TOKENS) + "\n", encoding="utf-8")
    stats = corpus_stats(result)
    (splits / "stats.json").write_text(
        json.dumps(stats, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    return result


def corpus_stats(result: SplitResult) -> dict:
    def describe(rows: list[dict]) -> dict:
        tokens = [token for row in rows for token in row.get("tokens", [])]
        counted = sum(1 for row in rows if row.get("status") == "labeled")
        unique: set[str] = set()
        for row in rows:
            callsigns = row.get("callsigns") or []
            if not callsigns and row.get("callsign"):
                callsigns = str(row["callsign"]).split(",")
            unique.update(callsign for callsign in callsigns if callsign)
        return {
            "clips": len(rows),
            "labelled": counted,
            "noise": len(rows) - counted,
            "uniqueCallsigns": len(unique),
            "tokens": len(tokens),
            "audioSeconds": round(sum(int(row.get("durationMs") or 0) for row in rows) / 1000, 1),
            "audioLabelledSeconds": round(
                sum(
                    int(row.get("durationMs") or 0)
                    for row in rows
                    if row.get("status") == "labeled"
                )
                / 1000,
                1,
            ),
        }

    frequency: dict[str, int] = {}
    for row in result.train + result.validation:
        for token in row.get("tokens", []):
            frequency[token] = frequency.get(token, 0) + 1

    return {
        "generatedUtc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "tokenSet": len(vocab.TOKENS),
        "train": describe(result.train),
        "validation": describe(result.validation),
        "tokenFrequency": dict(sorted(frequency.items(), key=lambda item: (-item[1], item[0]))),
        "unusedTokens": [token for token in vocab.LETTERS + vocab.DIGITS if token not in frequency],
    }


def format_report(result: SplitResult) -> str:
    stats = corpus_stats(result)
    train, validation = stats["train"], stats["validation"]
    lines = [
        f"Обучающих клипов:  {train['clips']} "
        f"(позывных {train['labelled']}, шум {train['noise']}, "
        f"{train['audioLabelledSeconds']} с речи)",
        f"Проверочных клипов: {validation['clips']} "
        f"(позывных {validation['labelled']}, шум {validation['noise']}, "
        f"{validation['audioLabelledSeconds']} с речи)",
        f"Уникальных позывных: {train['uniqueCallsigns']} / {validation['uniqueCallsigns']} "
        f"(обучение / проверка)",
    ]
    if validation["clips"] and not validation["labelled"]:
        lines.append(
            "Внимание: в проверке нет размеченных клипов — добавьте записи "
            "или уменьшите --val, иначе CER не измерить."
        )
    missing = stats["unusedTokens"]
    if missing:
        lines.append(f"Не встречались в обучении: {' '.join(missing)}")
    rare = [
        f"{token}:{count}"
        for token, count in stats["tokenFrequency"].items()
        if count < 5
    ]
    if rare:
        lines.append(f"Редкие токены (<5): {' '.join(rare[:24])}")
    return "\n".join(lines)
