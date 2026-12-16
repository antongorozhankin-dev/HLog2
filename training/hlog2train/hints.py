"""Generate model hints for the web labeler.

Hints are suggestions only: they are stored in a separate ``hints.jsonl``
file and never copied into ``manifest.jsonl`` or used as training labels.
The model stays local; only the resulting hints file may be uploaded to the
labeler server together with the dataset.
"""

from __future__ import annotations

import json
import os
from pathlib import Path

import numpy as np
import torch

from .config import FeatureConfig
from .data import read_jsonl, read_wav
from .features import LogMelSpectrogram, normalize_features
from .infer import _decode_with_confidence
from .parse import parse_callsigns


def _write_jsonl_atomic(path: Path, rows: list[dict]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_suffix(path.suffix + ".tmp")
    with temporary.open("w", encoding="utf-8") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False))
            handle.write("\n")
        handle.flush()
        os.fsync(handle.fileno())
    os.replace(temporary, path)


def _transcribe(
    session,
    feature: FeatureConfig,
    input_name: str,
    tokens: list[str],
    blank_id: int,
    wav_path: Path,
):
    audio = read_wav(wav_path, feature.sample_rate)
    waveform = torch.from_numpy(audio).unsqueeze(0)
    with torch.no_grad():
        features = normalize_features(LogMelSpectrogram(feature)(waveform)).numpy()
    (log_probs,) = session.run(
        None, {input_name: features.astype(np.float32)}
    )
    return _decode_with_confidence(log_probs[0], tokens, blank=blank_id)


def generate_hints(
    dataset: Path,
    export_dir: Path,
    out: Path | None = None,
    quantized: bool = False,
    limit: int = 0,
) -> dict:
    """Runs the exported ONNX model over ``dataset/candidates.jsonl`` clips."""
    dataset = dataset.expanduser().resolve()
    export_dir = export_dir.expanduser().resolve()
    metadata_path = export_dir / "metadata.json"
    if not metadata_path.exists():
        raise FileNotFoundError(f"нет {metadata_path}")
    metadata = json.loads(metadata_path.read_text(encoding="utf-8"))
    tokens = [str(token) for token in metadata["tokens"]]
    blank_id = int(metadata.get("blank_id", 0))
    feature = FeatureConfig(**metadata["features"])
    keys = metadata["files"]
    filename = keys["model_int8" if quantized else "model"]
    if not filename:
        raise FileNotFoundError("int8-модель не экспортировалась: нет metadata.files.model_int8")
    model_path = export_dir / filename
    if not model_path.exists():
        raise FileNotFoundError(f"нет {model_path}")

    candidates = read_jsonl(dataset / "candidates.jsonl")
    import onnxruntime as ort

    options = ort.SessionOptions()
    options.log_severity_level = 3
    session = ort.InferenceSession(
        str(model_path), sess_options=options, providers=["CPUExecutionProvider"]
    )
    input_name = str(metadata.get("input", {}).get("name", "features"))

    rows: list[dict] = []
    missing = 0
    with_callsigns = 0
    for candidate in candidates:
        if "id" not in candidate:
            continue
        if limit and len(rows) >= limit:
            break
        cid = int(candidate["id"])
        relative = str(candidate.get("clip") or "")
        wav_path = dataset / relative
        if not relative or not wav_path.is_file():
            missing += 1
            continue
        transcript = _transcribe(
            session,
            feature,
            input_name,
            tokens,
            blank_id,
            wav_path,
        )
        callsigns = parse_callsigns(transcript.text)
        if callsigns:
            with_callsigns += 1
        rows.append(
            {
                "id": cid,
                "callsign": ",".join(callsigns),
                "callsigns": callsigns,
                "raw": transcript.text,
                "confidence": round(float(transcript.confidence), 4),
            }
        )

    target = out.expanduser() if out is not None else dataset / "hints.jsonl"
    _write_jsonl_atomic(target, rows)
    return {
        "out": str(target),
        "clips": len(rows),
        "withCallsigns": with_callsigns,
        "missing": missing,
        "model": str(model_path),
    }
