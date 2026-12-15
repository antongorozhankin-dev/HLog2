"""Quick inference helpers for sanity checks.

Two paths are supported and must agree:

* a PyTorch checkpoint from ``runs/<name>/best.pt``;
* the exported ``callsign.onnx`` (optionally int8) together with ``metadata.json``.

Both consume 16 kHz mono PCM16 WAV — the format the Android app writes.
"""

from __future__ import annotations

import json
from dataclasses import dataclass
from pathlib import Path

import numpy as np
import torch

from .ctc import greedy_decode, ids_to_text
from .data import read_wav
from .export import load_run
from .features import LogMelSpectrogram, normalize_features


@dataclass
class Transcript:
    text: str
    tokens: list[str]
    confidence: float

    def to_dict(self) -> dict:
        return {
            "text": self.text,
            "tokens": self.tokens,
            "confidence": round(self.confidence, 4),
        }


def _decode_with_confidence(
    log_probs: np.ndarray, tokens: list[str], blank: int = 0
) -> Transcript:
    """Greedy decode of ``[frames, tokens]`` with a mean frame probability."""
    ids = log_probs.argmax(axis=-1)
    probabilities = np.exp(log_probs.max(axis=-1))
    decoded_ids = greedy_decode(ids.tolist(), blank=blank)
    scores: list[float] = []
    previous = blank
    for frame, token in enumerate(ids.tolist()):
        if token != blank and token != previous:
            scores.append(float(probabilities[frame]))
        previous = token
    confidence = float(np.mean(scores)) if scores else 0.0
    return Transcript(
        text=ids_to_text(decoded_ids, tokens),
        tokens=[tokens[index] for index in decoded_ids if index < len(tokens)],
        confidence=confidence,
    )


def transcribe_checkpoint(
    run_dir: Path,
    wav: Path,
    checkpoint: str = "best.pt",
    sample_rate: int = 16000,
) -> Transcript:
    config, tokens, model = load_run(run_dir, checkpoint)
    audio = read_wav(wav, sample_rate)
    waveform = torch.from_numpy(audio).unsqueeze(0)
    front_end = LogMelSpectrogram(config.feature)
    with torch.no_grad():
        features = normalize_features(front_end(waveform))
        log_probs = model(features)[0].numpy()
    return _decode_with_confidence(log_probs, tokens)


def transcribe_onnx(
    export_dir: Path,
    wav: Path,
    quantized: bool = False,
    sample_rate: int = 16000,
) -> Transcript:
    export_dir = export_dir.expanduser().resolve()
    metadata = json.loads((export_dir / "metadata.json").read_text(encoding="utf-8"))
    tokens = [str(token) for token in metadata["tokens"]]
    from .config import FeatureConfig

    feature = FeatureConfig(**metadata["features"])
    filename = metadata["files"]["model_int8" if quantized else "model"]
    if not filename:
        raise FileNotFoundError("int8-модель не экспортировалась: нет metadata.files.model_int8")
    model_path = export_dir / filename

    audio = read_wav(wav, sample_rate)
    waveform = torch.from_numpy(audio).unsqueeze(0)
    with torch.no_grad():
        features = normalize_features(LogMelSpectrogram(feature)(waveform)).numpy()

    import onnxruntime as ort

    options = ort.SessionOptions()
    options.log_severity_level = 3
    session = ort.InferenceSession(
        str(model_path), sess_options=options, providers=["CPUExecutionProvider"]
    )
    (log_probs,) = session.run(None, {"features": features.astype(np.float32)})
    return _decode_with_confidence(log_probs[0], tokens)
