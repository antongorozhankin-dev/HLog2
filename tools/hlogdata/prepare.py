"""Import recorded parts and turn them into labelable clips."""

from __future__ import annotations

import hashlib
import json
import math
import os
import re
import shutil
import tempfile
import time
import zipfile
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path

from . import vad, wavlib

AUDIO_DIR = "audio"
CLIPS_DIR = "clips"
INDEX_FILE = "index.jsonl"
CANDIDATES_FILE = "candidates.jsonl"
MANIFEST_FILE = "manifest.jsonl"

_NAME_STAMP = re.compile(r"^s_(\d{8}T\d{6}Z)_")
STAMP_FORMAT = "%Y%m%dT%H%M%SZ"


@dataclass
class ImportResult:
    imported: int = 0
    duplicates: int = 0
    rejected: int = 0
    errors: list[str] = field(default_factory=list)


@dataclass
class SegmentResult:
    sources: int = 0
    skipped_sources: int = 0
    clips: int = 0


def ensure_layout(dataset: Path) -> None:
    (dataset / AUDIO_DIR).mkdir(parents=True, exist_ok=True)
    (dataset / CLIPS_DIR).mkdir(parents=True, exist_ok=True)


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
                rows.append(json.loads(line))
            except json.JSONDecodeError:
                continue
    return rows


def write_jsonl_atomic(path: Path, rows: list[dict]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    with temporary.open("w", encoding="utf-8") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False))
            handle.write("\n")
        handle.flush()
        os.fsync(handle.fileno())
    os.replace(temporary, path)


def append_jsonl(path: Path, row: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a", encoding="utf-8") as handle:
        handle.write(json.dumps(row, ensure_ascii=False))
        handle.write("\n")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def start_utc_from_name(name: str) -> int | None:
    match = _NAME_STAMP.match(name)
    if not match:
        return None
    try:
        moment = datetime.strptime(match.group(1), STAMP_FORMAT).replace(tzinfo=timezone.utc)
    except ValueError:
        return None
    return int(moment.timestamp() * 1000)


def utc_iso(ms: int | None) -> str:
    if not ms or ms <= 0:
        return ""
    return datetime.fromtimestamp(ms / 1000, tz=timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _read_sidecar(wav_path: Path) -> dict:
    sidecar = wav_path.with_suffix(".json")
    if not sidecar.exists():
        return {}
    try:
        data = json.loads(sidecar.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except (OSError, json.JSONDecodeError):
        return {}


def sync_audio_index(dataset: Path) -> list[dict]:
    """Adds WAVs placed into ``dataset/audio`` by hand to ``index.jsonl``.

    This keeps ``segment``, ``stats`` and ``export`` working when files were
    copied from the phone with a file manager instead of ``import``.
    Returns the entries that were added.
    """
    ensure_layout(dataset)
    index_path = dataset / INDEX_FILE
    rows = read_jsonl(index_path)
    known = {str(row.get("file", "")) for row in rows}
    added: list[dict] = []
    for path in sorted((dataset / AUDIO_DIR).glob("*.wav")):
        relative = f"{AUDIO_DIR}/{path.name}"
        if relative in known:
            continue
        try:
            rate, frames = wavlib.inspect_mono_pcm16(path)
        except wavlib.WavError as exc:
            print(f"! {exc}")
            continue
        meta = _read_sidecar(path)
        start_utc = meta.get("startUtcMs")
        if not isinstance(start_utc, int) or start_utc <= 0:
            start_utc = start_utc_from_name(path.name)
        entry = {
            "file": relative,
            "sha256": sha256_file(path),
            "bytes": path.stat().st_size,
            "durationMs": round(frames * 1000 / rate),
            "sampleRate": rate,
            "startUtcMs": start_utc or 0,
            "deviceModel": meta.get("deviceModel", ""),
            "deviceManufacturer": meta.get("deviceManufacturer", ""),
            "kind": meta.get("kind", ""),
            "language": meta.get("language", ""),
            "recorderCallsign": meta.get("recorderCallsign", ""),
            "sourcePath": str(path),
            "importedUtc": int(time.time() * 1000),
            "manual": True,
        }
        rows.append(entry)
        known.add(relative)
        added.append(entry)
    if added:
        write_jsonl_atomic(index_path, rows)
    return added


def import_sources(src: Path, dataset: Path, move: bool = False) -> ImportResult:
    """Copies (or moves) all WAVs under ``src`` into ``dataset/audio``.

    Plain folders and ZIP archives produced by the app are accepted. Files are
    validated, de-duplicated by SHA-256 and indexed together with their JSON
    sidecars. Safe to re-run on the same folder.
    """
    result = ImportResult()
    index_path = dataset / INDEX_FILE
    index_rows = read_jsonl(index_path)
    seen: set[str] = {row.get("sha256", "") for row in index_rows}

    src = src.expanduser().resolve()
    if not src.exists():
        raise FileNotFoundError(f"нет такой папки: {src}")
    dataset_resolved = dataset.resolve()

    files: list[Path]
    archives: list[Path]
    if src.is_file():
        if src.suffix.lower() == ".wav":
            files, archives = [src], []
        elif src.suffix.lower() == ".zip":
            files, archives = [], [src]
        else:
            raise FileNotFoundError(f"поддерживаются WAV и ZIP, а не {src.name}")
    elif src.is_dir():
        files = sorted(
            path
            for path in src.rglob("*")
            if path.is_file()
            and path.suffix.lower() == ".wav"
            and dataset_resolved not in path.parents
        )
        archives = sorted(
            path for path in src.rglob("*") if path.is_file() and path.suffix.lower() == ".zip"
        )
    else:
        raise FileNotFoundError(f"нет такой папки: {src}")

    if not files and not archives:
        inside_dataset = src == dataset_resolved or dataset_resolved in src.parents
        if inside_dataset:
            added = sync_audio_index(dataset)
            result.imported = len(added)
            if added or any((dataset / AUDIO_DIR).glob("*.wav")):
                return result
        hints = [f"в {src} не найдено WAV-файлов или ZIP-архивов."]
        if inside_dataset:
            hints.append("Это папка датасета, и записей в ней пока нет.")
            hints.append(
                "Скопируйте записи с телефона из\n"
                "  /sdcard/Android/data/net.slvrprojects.hlog2/files/samples/"
            )
            hints.append(
                "Например: adb pull /sdcard/Android/data/net.slvrprojects.hlog2/files/samples ~/Downloads/hlog2\n"
                "Затем укажите эту папку в --src (или передайте ZIP из приложения)."
            )
        elif src.is_dir() and next(src.rglob("*.py"), None) is not None:
            hints.append(
                "Похоже, это папка с кодом инструмента. Укажите папку с записями "
                "телефона (WAV + JSON) или ZIP из приложения."
            )
        else:
            hints.append(
                "Записи с телефона лежат в\n"
                "  /sdcard/Android/data/net.slvrprojects.hlog2/files/samples/"
            )
            hints.append(
                "Скопируйте их: adb pull <этот путь> ~/Downloads/hlog2, "
                "или отправьте ZIP из приложения и укажите его в --src."
            )
        raise FileNotFoundError("\n".join(hints))

    ensure_layout(dataset)
    if not files and archives:
        # Only archives: extract WAV/JSON into a scratch folder for this run.
        with tempfile.TemporaryDirectory(prefix="hlog2-import-") as scratch:
            files = sorted(
                path
                for path in _extract_archives(archives, Path(scratch), result)
                if path.suffix.lower() == ".wav"
            )
            if not files:
                raise FileNotFoundError(
                    f"в архивах {src} нет WAV: " + "; ".join(result.errors[:3])
                )
            return _import_files(files, dataset, index_path, index_rows, seen, move, result)
    if archives:
        # Folder plus archives: import folder members first, then archives.
        _import_files(files, dataset, index_path, index_rows, seen, move, result)
        with tempfile.TemporaryDirectory(prefix="hlog2-import-") as scratch:
            extracted = _extract_archives(archives, Path(scratch), result)
            _import_files(
                [path for path in extracted if path.suffix.lower() == ".wav"],
                dataset,
                index_path,
                index_rows,
                seen,
                move,
                result,
            )
        return result

    return _import_files(files, dataset, index_path, index_rows, seen, move, result)


def _extract_archives(
    archives: list[Path], workdir: Path, result: ImportResult
) -> list[Path]:
    """Unpacks WAV/JSON members of app ZIPs into ``workdir`` (flat names)."""
    extracted: list[Path] = []
    for archive in archives:
        try:
            with zipfile.ZipFile(archive) as bundle:
                for info in bundle.infolist():
                    if info.is_dir():
                        continue
                    name = Path(info.filename).name
                    suffix = Path(name).suffix.lower()
                    if suffix not in (".wav", ".json") or not name:
                        continue
                    target = workdir / name
                    if target.exists():
                        tag = hashlib.sha256(info.filename.encode("utf-8")).hexdigest()[:8]
                        target = workdir / f"{Path(name).stem}_{tag}{suffix}"
                    with bundle.open(info) as source, target.open("wb") as destination:
                        shutil.copyfileobj(source, destination)
                    extracted.append(target)
        except (zipfile.BadZipFile, OSError, RuntimeError) as exc:
            result.rejected += 1
            result.errors.append(f"{archive.name}: не распакован ({exc})")
    return extracted


def _import_files(
    files: list[Path],
    dataset: Path,
    index_path: Path,
    index_rows: list[dict],
    seen: set[str],
    move: bool,
    result: ImportResult,
) -> ImportResult:
    for path in files:
        try:
            rate, samples = wavlib.read_mono_pcm16(path)
        except wavlib.WavError as exc:
            result.rejected += 1
            result.errors.append(str(exc))
            continue

        digest = sha256_file(path)
        if digest in seen:
            result.duplicates += 1
            continue

        destination = dataset / AUDIO_DIR / path.name
        if destination.exists():
            if sha256_file(destination) == digest:
                result.duplicates += 1
                continue
            destination = dataset / AUDIO_DIR / f"{path.stem}_{digest[:8]}{path.suffix}"

        meta = _read_sidecar(path)
        start_utc = meta.get("startUtcMs")
        if not isinstance(start_utc, int) or start_utc <= 0:
            start_utc = start_utc_from_name(path.name)

        try:
            if move:
                shutil.move(str(path), str(destination))
            else:
                shutil.copy2(path, destination)
            sidecar = path.with_suffix(".json")
            if sidecar.exists():
                shutil.copy2(sidecar, destination.with_suffix(".json"))
        except OSError as exc:
            result.rejected += 1
            result.errors.append(f"{path.name}: не скопирован ({exc})")
            continue

        entry = {
            "file": f"{AUDIO_DIR}/{destination.name}",
            "sha256": digest,
            "bytes": destination.stat().st_size,
            "durationMs": wavlib.duration_ms(samples, rate),
            "sampleRate": rate,
            "startUtcMs": start_utc or 0,
            "deviceModel": meta.get("deviceModel", ""),
            "deviceManufacturer": meta.get("deviceManufacturer", ""),
            "kind": meta.get("kind", ""),
            "language": meta.get("language", ""),
            "recorderCallsign": meta.get("recorderCallsign", ""),
            "sourcePath": str(path),
            "importedUtc": int(time.time() * 1000),
        }
        index_rows.append(entry)
        seen.add(digest)
        write_jsonl_atomic(index_path, index_rows)
        result.imported += 1

    return result


def _source_rows(dataset: Path) -> list[dict]:
    """Index rows, after registering files copied into ``dataset/audio``."""
    sync_audio_index(dataset)
    return read_jsonl(dataset / INDEX_FILE)


def segment_sources(
    dataset: Path,
    force: bool = False,
    frame_ms: int = 20,
    margin_db: float = 8.0,
    floor_db: float = -60.0,
    min_gap_ms: int = 1500,
    min_speech_ms: int = 300,
    max_clip_ms: int = 20_000,
    pre_ms: int = 300,
    post_ms: int = 400,
) -> SegmentResult:
    ensure_layout(dataset)
    clips_dir = dataset / CLIPS_DIR
    candidates_path = dataset / CANDIDATES_FILE
    result = SegmentResult()

    if force:
        manifest = dataset / MANIFEST_FILE
        if manifest.exists():
            backup = dataset / f"manifest.backup-{int(time.time())}.jsonl"
            manifest.replace(backup)
        for clip in clips_dir.glob("*.wav"):
            clip.unlink()
        if candidates_path.exists():
            candidates_path.unlink()

    candidates = read_jsonl(candidates_path)
    done_sources = {row.get("source", "") for row in candidates}
    next_id = max((int(row.get("id", 0)) for row in candidates), default=0) + 1

    sources = _source_rows(dataset)
    if not sources:
        raise FileNotFoundError("нет импортированных записей: сначала выполните import")

    for row in sources:
        relative = row.get("file", "")
        path = dataset / relative
        if not path.exists():
            result.skipped_sources += 1
            continue
        if relative in done_sources:
            continue

        try:
            rate, samples = wavlib.read_mono_pcm16(path)
        except wavlib.WavError as exc:
            print(f"! {exc}")
            result.skipped_sources += 1
            continue

        levels, frame_size = wavlib.frame_db(samples, rate, frame_ms)
        total_ms = wavlib.duration_ms(samples, rate)
        ranges = vad.detect_segments(
            levels,
            total_ms=total_ms,
            frame_ms=frame_ms,
            margin_db=margin_db,
            floor_db=floor_db,
            min_gap_ms=min_gap_ms,
            min_speech_ms=min_speech_ms,
            max_clip_ms=max_clip_ms,
            pre_ms=pre_ms,
            post_ms=post_ms,
        )
        source_start = int(row.get("startUtcMs") or 0)
        made = 0
        for start_ms, end_ms in ranges:
            start_index = int(start_ms * rate / 1000)
            end_index = min(len(samples), int(end_ms * rate / 1000))
            clip_samples = samples[start_index:end_index]
            if len(clip_samples) < frame_size:
                continue

            clip_name = f"{next_id:06d}.wav"
            clip_path = clips_dir / clip_name
            while clip_path.exists():
                next_id += 1
                clip_name = f"{next_id:06d}.wav"
                clip_path = clips_dir / clip_name
            wavlib.write_mono_pcm16(clip_path, clip_samples, rate)

            peak = max((abs(value) for value in clip_samples), default=0) / 32768.0
            total = sum(value * value for value in clip_samples)
            rms = (total / len(clip_samples)) ** 0.5 / 32768.0 if clip_samples else 0.0
            peak_db = 20.0 * math.log10(peak) if peak > 1e-9 else -120.0
            mean_db = 20.0 * math.log10(rms) if rms > 1e-9 else -120.0
            clip_start_utc = source_start + start_ms if source_start else 0

            candidate = {
                "id": next_id,
                "clip": f"{CLIPS_DIR}/{clip_name}",
                "source": relative,
                "sourceUtcMs": source_start,
                "clipStartUtcMs": clip_start_utc,
                "startMs": start_ms,
                "endMs": end_ms,
                "durationMs": wavlib.duration_ms(clip_samples, rate),
                "sampleRate": rate,
                "peakDb": round(peak_db, 1),
                "meanDb": round(mean_db, 1),
                "deviceModel": row.get("deviceModel", ""),
                "deviceManufacturer": row.get("deviceManufacturer", ""),
                "language": row.get("language", ""),
                "recorderCallsign": row.get("recorderCallsign", ""),
            }
            append_jsonl(candidates_path, candidate)
            candidates.append(candidate)
            next_id += 1
            made += 1

        result.sources += 1
        result.clips += made
        print(f"{relative}: {made} фрагм.")

    return result


def dataset_stats(dataset: Path) -> dict:
    index = _source_rows(dataset)
    candidates = read_jsonl(dataset / CANDIDATES_FILE)
    manifest = read_jsonl(dataset / MANIFEST_FILE)
    statuses = {"labeled": 0, "noise": 0, "skip": 0}
    for row in manifest:
        status = row.get("status", "")
        if status in statuses:
            statuses[status] += 1
    labeled_ids = {row.get("id") for row in manifest}
    audio_ms = sum(int(row.get("durationMs") or 0) for row in index)
    return {
        "sources": len(index),
        "audioHours": round(audio_ms / 3_600_000, 2),
        "clips": len(candidates),
        "processed": len(labeled_ids),
        "labeled": statuses["labeled"],
        "noise": statuses["noise"],
        "skip": statuses["skip"],
        "remaining": max(0, len(candidates) - len(labeled_ids)),
    }
