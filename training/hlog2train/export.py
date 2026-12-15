"""Export a trained checkpoint to ONNX (+ optional dynamic int8 quantisation).

The acoustic model is exported without the feature front-end: the app computes
log-mel features itself, exactly as the training pipeline did.  To make that
reproduction exact, the mel filter bank and the STFT window are written next to
the model as raw float32 arrays, and ``metadata.json`` documents every step.

Artifacts in ``--out``:

* ``callsign.onnx``      — float32 model, input ``features [1, T, 80]``;
* ``callsign_int8.onnx`` — quantised weights (with ``--quantize``);
* ``callsign.ort``      — ORT flatbuffer for onnxruntime-mobile (with ``--ort``);
* ``metadata.json``      — tokens, feature config, normalisation, IO contract;
* ``mel_bank.bin``       — ``[n_mels, n_fft // 2 + 1]`` float32, row-major;
* ``window.bin``         — ``[win_length]`` float32 Hann window.
"""

from __future__ import annotations

import json
import tempfile
from pathlib import Path

import numpy as np
import torch

from .config import FeatureConfig, TrainConfig, config_to_dict, save_json, train_config_from_dict
from .features import LogMelSpectrogram
from .model import ConformerCTC
from .tokens import load_tokens


def load_run(run_dir: Path, checkpoint: str = "best.pt") -> tuple[TrainConfig, list[str], ConformerCTC]:
    run_dir = run_dir.expanduser().resolve()
    config_path = run_dir / "config.json"
    if not config_path.exists():
        raise FileNotFoundError(
            f"в {run_dir} нет config.json: укажите папку запуска обучения (--run)"
        )
    config = train_config_from_dict(
        json.loads(config_path.read_text(encoding="utf-8"))
    )
    tokens_path = run_dir / "tokens.txt"
    if tokens_path.exists():
        tokens = load_tokens(tokens_path)
    else:
        dataset = Path(config.dataset).expanduser()
        candidates = [dataset / "splits" / "tokens.txt", dataset / "tokens.txt"]
        tokens = load_tokens(next((path for path in candidates if path.exists()), candidates[0]))
    checkpoint_path = run_dir / checkpoint
    if not checkpoint_path.exists():
        raise FileNotFoundError(f"нет чекпойнта {checkpoint_path}")
    payload = torch.load(checkpoint_path, map_location="cpu", weights_only=False)
    model = ConformerCTC(config.model, num_tokens=len(tokens))
    model.load_state_dict(payload["model"])
    model.eval()
    return config, tokens, model


def _export_float(model: ConformerCTC, path: Path, opset: int, sample_frames: int, n_mels: int) -> None:
    # The native fast path for MultiheadAttention is not ONNX-traceable.
    try:
        torch.backends.mha.set_fastpath_enabled(False)
    except AttributeError:  # pragma: no cover - older PyTorch
        pass
    dummy = torch.zeros(1, sample_frames, n_mels, dtype=torch.float32)
    dynamic_axes = {
        "features": {0: "batch", 1: "frames"},
        "logprobs": {0: "batch", 1: "out_frames"},
    }
    try:
        torch.onnx.export(
            model,
            (dummy,),
            str(path),
            input_names=["features"],
            output_names=["logprobs"],
            dynamic_axes=dynamic_axes,
            opset_version=opset,
            do_constant_folding=True,
            dynamo=False,
        )
    except TypeError:
        # Older PyTorch has no ``dynamo`` switch (the legacy exporter is default).
        torch.onnx.export(
            model,
            (dummy,),
            str(path),
            input_names=["features"],
            output_names=["logprobs"],
            dynamic_axes=dynamic_axes,
            opset_version=opset,
            do_constant_folding=True,
        )


def quantize_int8(source: Path, target: Path) -> None:
    """Dynamic int8 quantisation of weights; activations stay float."""
    try:
        from onnxruntime.quantization import QuantType, quantize_dynamic
    except ImportError as exc:  # pragma: no cover - depends on the environment
        raise RuntimeError(
            "для --quantize нужен onnxruntime: "
            "training/.venv/bin/pip install onnxruntime"
        ) from exc
    quantize_dynamic(
        model_input=str(source),
        model_output=str(target),
        weight_type=QuantType.QInt8,
    )


def _decompose_layer_norm(source: Path, target: Path) -> bool:
    """Replaces ``LayerNormalization`` nodes with primitive ONNX ops.

    onnxruntime-mobile does not register the ``LayerNormalization`` kernel.
    All norms in the Conformer use ``axis=-1`` and only the first output, so
    they are expanded to ReduceMean/Sub/Mul/Sqrt/Div/Add with identical
    float32 maths.  Returns ``True`` when the graph was modified.
    """
    try:
        import onnx
        from onnx import helper, numpy_helper
    except ImportError as exc:  # pragma: no cover - depends on the environment
        raise RuntimeError("для --ort нужен onnx: pip install onnx") from exc

    model = onnx.load(str(source))
    if not any(node.op_type == "LayerNormalization" for node in model.graph.node):
        return False

    consumers: dict[str, int] = {}
    for node in model.graph.node:
        for name in node.input:
            consumers[name] = consumers.get(name, 0) + 1

    new_nodes = []
    new_inits = []
    counter = 0

    def unique(base: str) -> str:
        nonlocal counter
        counter += 1
        return f"{base}/ln_{counter}"

    for node in model.graph.node:
        if node.op_type != "LayerNormalization":
            new_nodes.append(node)
            continue
        attrs = {a.name: helper.get_attribute_value(a) for a in node.attribute}
        if attrs.get("axis", -1) != -1:
            raise ValueError(f"неподдерживаемая ось LayerNormalization: {attrs.get('axis')}")
        if len(node.input) < 3 or not node.input[2]:
            raise ValueError("LayerNormalization без bias не поддерживается")
        if any(consumers.get(out, 0) for out in list(node.output)[1:]):
            raise ValueError("используются дополнительные выходы LayerNormalization")
        eps = float(attrs.get("epsilon", 1e-5))
        x, scale, bias = node.input[0], node.input[1], node.input[2]
        out = node.output[0]
        base = node.name or out
        mean, sub, sq, var, add, std, div, mul, eps_name = (
            unique(base + suffix)
            for suffix in (
                "/mean",
                "/sub",
                "/sq",
                "/var",
                "/adde",
                "/sqrt",
                "/div",
                "/mul",
                "/eps",
            )
        )
        new_inits.append(
            numpy_helper.from_array(np.array(eps, dtype=np.float32), name=eps_name)
        )
        new_nodes.extend(
            [
                helper.make_node(
                    "ReduceMean", [x], [mean], name=mean, axes=[-1], keepdims=1
                ),
                helper.make_node("Sub", [x, mean], [sub], name=sub),
                helper.make_node("Mul", [sub, sub], [sq], name=sq),
                helper.make_node(
                    "ReduceMean", [sq], [var], name=var, axes=[-1], keepdims=1
                ),
                helper.make_node("Add", [var, eps_name], [add], name=add),
                helper.make_node("Sqrt", [add], [std], name=std),
                helper.make_node("Div", [sub, std], [div], name=div),
                helper.make_node("Mul", [div, scale], [mul], name=mul),
                helper.make_node("Add", [mul, bias], [out], name=out or base),
            ]
        )

    del model.graph.node[:]
    model.graph.node.extend(new_nodes)
    model.graph.initializer.extend(new_inits)
    onnx.checker.check_model(model)
    onnx.save(model, str(target))
    return True


def convert_to_ort(source: Path, target: Path) -> None:
    """Converts an ONNX model to the ORT flatbuffer for onnxruntime-mobile.

    onnxruntime-mobile neither parses ``.onnx`` protobuf nor contains the
    LayerNormalization/QuickGelu kernels, so norms are decomposed and graph
    optimisations are disabled when serialising the model.
    """
    try:
        import onnxruntime as ort
    except ImportError as exc:  # pragma: no cover - depends on the environment
        raise RuntimeError(
            "для --ort нужен onnxruntime: "
            "training/.venv/bin/pip install onnxruntime"
        ) from exc
    with tempfile.TemporaryDirectory(prefix="hlog2-ort-") as tmp:
        prepared = Path(tmp) / "model.onnx"
        if not _decompose_layer_norm(source, prepared):
            prepared = source
        options = ort.SessionOptions()
        options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_DISABLE_ALL
        options.optimized_model_filepath = str(target)
        options.add_session_config_entry("session.save_model_format", "ORT")
        ort.InferenceSession(
            str(prepared),
            sess_options=options,
            providers=["CPUExecutionProvider"],
        )
    if not target.exists():
        raise RuntimeError(f"ORT-конвертер не создал {target.name}")


def _session(path: Path):
    import onnxruntime as ort

    options = ort.SessionOptions()
    options.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
    options.log_severity_level = 3
    return ort.InferenceSession(str(path), sess_options=options, providers=["CPUExecutionProvider"])


def verify_onnx(path: Path, model: ConformerCTC, feature_config: FeatureConfig, frames: int = 300) -> dict:
    """Runs torch and ONNX on the same random features and reports the difference."""
    session = _session(path)
    generator = torch.Generator().manual_seed(0)
    dummy = torch.randn(1, frames, feature_config.n_mels, generator=generator)
    with torch.no_grad():
        reference = model(dummy).numpy()
    (result,) = session.run(None, {"features": dummy.numpy()})
    if result.shape != reference.shape:
        raise RuntimeError(
            f"ONNX вернул форму {result.shape}, ожидалась {reference.shape}"
        )
    difference = float(np.max(np.abs(result - reference)))
    reference_tokens = reference.argmax(axis=-1).tolist()
    result_tokens = result.argmax(axis=-1).tolist()
    agreement = float(
        np.mean([a == b for a, b in zip(reference_tokens[0], result_tokens[0])])
    )
    return {
        "max_abs_diff": difference,
        "frame_agreement": agreement,
        "output_shape": list(result.shape),
    }


def export_run(
    run_dir: Path,
    out_dir: Path,
    checkpoint: str = "best.pt",
    quantize: bool = False,
    verify: bool = False,
    ort: bool = False,
    opset: int = 17,
    sample_frames: int = 200,
) -> dict:
    config, tokens, model = load_run(run_dir, checkpoint)
    out_dir = out_dir.expanduser().resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    model_path = out_dir / "callsign.onnx"
    _export_float(model, model_path, opset, sample_frames, config.feature.n_mels)

    front_end = LogMelSpectrogram(config.feature)
    bank = front_end.mel_bank.detach().cpu().numpy()
    window = front_end.window.detach().cpu().numpy()
    (out_dir / "mel_bank.bin").write_bytes(
        np.ascontiguousarray(bank, dtype=np.float32).tobytes()
    )
    (out_dir / "window.bin").write_bytes(
        np.ascontiguousarray(window, dtype=np.float32).tobytes()
    )

    reports: dict[str, dict] = {}
    if verify:
        first = verify_onnx(model_path, model, config.feature, frames=300)
        second = verify_onnx(model_path, model, config.feature, frames=517)
        first["dynamic_frames"] = {
            "frames": 517,
            "max_abs_diff": second["max_abs_diff"],
            "frame_agreement": second["frame_agreement"],
        }
        reports["float32"] = first

    quantized_path: Path | None = None
    if quantize:
        quantized_path = out_dir / "callsign_int8.onnx"
        quantize_int8(model_path, quantized_path)
        if verify:
            reports["int8"] = verify_onnx(quantized_path, model, config.feature)

    ort_path: Path | None = None
    if ort:
        ort_path = out_dir / "callsign.ort"
        convert_to_ort(model_path, ort_path)
        if verify:
            reports["ort"] = verify_onnx(ort_path, model, config.feature)

    metadata = {
        "format": "hlog2-callsign",
        "version": 1,
        "tokens": tokens,
        "blank_id": 0,
        "subsampling": config.model.subsampling,
        "input": {
            "name": "features",
            "layout": "batch, frames, n_mels",
            "shape": [1, "frames", config.feature.n_mels],
        },
        "output": {
            "name": "logprobs",
            "layout": "batch, out_frames, tokens",
            "shape": [
                1,
                f"frames / {config.model.subsampling} (rounded up per conv stage)",
                len(tokens),
            ],
        },
        "features": config_to_dict(config)["feature"],
        "normalization": {
            "kind": "per-utterance mean/std over time",
            "std_unbiased": False,
            "epsilon": 1e-5,
            "log_epsilon": 1e-6,
            "stft": {
                "center": True,
                "pad_mode": "reflect",
                "window": "hann",
                "mel_bank": "mel_bank.bin",
                "window_file": "window.bin",
            },
        },
        "model": config_to_dict(config)["model"],
        "quantized": quantized_path is not None,
        "opset": opset,
        "checkpoint": checkpoint,
        "run": str(run_dir),
        "files": {
            "model": model_path.name,
            "model_int8": quantized_path.name if quantized_path else None,
            "model_ort": ort_path.name if ort_path else None,
        },
        "verification": reports,
    }
    save_json(out_dir / "metadata.json", metadata)
    return metadata
