"""Command line interface: ``python3 -m hlog2train <command>``.

Commands:
    check   inspect the environment and the exported dataset splits;
    train   run CTC training and write ``runs/<name>/``;
    export  convert ``best.pt`` to ONNX (+ int8) with metadata;
    infer   transcribe WAV files with a checkpoint or an exported model.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_DATASET = REPO_ROOT / "dataset"
DEFAULT_RUN = Path("runs") / "exp1"


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="hlog2train",
        description="Обучение модели позывных: Conformer-small + CTC",
    )
    commands = parser.add_subparsers(dest="command", required=True)

    check = commands.add_parser("check", help="проверить окружение и датасет")
    check.add_argument("--dataset", default=str(DEFAULT_DATASET))
    check.add_argument("--run", default="", help="папка запуска для сводки истории")

    train = commands.add_parser("train", help="обучить модель")
    train.add_argument("--dataset", default="", help="папка датасета (dataset/)")
    train.add_argument("--out", default="", help="папка запуска (runs/exp1)")
    train.add_argument("--config", default="", help="JSON с настройками обучения")
    train.add_argument("--resume", default="", help="продолжить с last.pt")
    train.add_argument("--checkpoint", default="", help="явный чекпойнт для --resume")
    train.add_argument(
        "--init-from",
        default="",
        help="взять только веса чекпойнта для дообучения (эпохи и lr с нуля)",
    )
    train.add_argument("--epochs", type=int, default=None)
    train.add_argument("--batch-size", type=int, default=None)
    train.add_argument("--lr", type=float, default=None)
    train.add_argument("--device", default=None, help="auto | cpu | cuda | mps")
    train.add_argument("--workers", type=int, default=None)
    train.add_argument("--clip-seconds", type=float, default=None)
    train.add_argument("--patience", type=int, default=None)
    train.add_argument("--val-fraction", type=float, default=None)
    train.add_argument("--limit-batches", type=int, default=None, help="для дымового теста")
    train.add_argument("--max-val-batches", type=int, default=None)
    train.add_argument("--seed", type=int, default=None)
    train.add_argument("--d-model", type=int, default=None)
    train.add_argument("--num-layers", type=int, default=None)
    train.add_argument("--subsampling", type=int, choices=(4, 8), default=None)
    train.add_argument("--no-augment", action="store_true", help="выключить аугментации")
    train.add_argument("--no-specaugment", action="store_true")
    train.add_argument(
        "--include-noise",
        action="store_true",
        help="добавить клипы статуса noise как примеры с пустой целью",
    )
    train.add_argument(
        "--noise-loss-weight",
        type=float,
        default=None,
        help="вес пословного blank-loss для клипов noise (по умолчанию 0.25)",
    )

    export = commands.add_parser("export", help="экспортировать ONNX")
    export.add_argument("--run", default=str(DEFAULT_RUN))
    export.add_argument("--out", default="export/callsign")
    export.add_argument("--checkpoint", default="best.pt")
    export.add_argument("--opset", type=int, default=17)
    export.add_argument("--quantize", action="store_true", help="динамический int8")
    export.add_argument("--verify", action="store_true", help="сверить ONNX с PyTorch")
    export.add_argument("--ort", action="store_true", help="сделать ORT-модель для mobile")

    infer = commands.add_parser("infer", help="распознать WAV")
    infer.add_argument("wav", nargs="+", help="файлы 16 кГц моно PCM16")
    infer.add_argument("--run", default="", help="папка запуска с best.pt")
    infer.add_argument("--export", default="", help="папка с callsign.onnx")
    infer.add_argument("--checkpoint", default="best.pt")
    infer.add_argument("--quantize", action="store_true", help="использовать int8-модель")

    hints = commands.add_parser(
        "hints",
        help="сгенерировать подсказки модели для веб-разметчика",
    )
    hints.add_argument("--dataset", default=str(DEFAULT_DATASET))
    hints.add_argument("--export", default=str(REPO_ROOT / "export" / "callsign"))
    hints.add_argument("--out", default="", help="файл hints.jsonl (по умолчанию в датасете)")
    hints.add_argument("--quantize", action="store_true")
    hints.add_argument("--limit", type=int, default=0)

    return parser


def _load_config(args, base: TrainConfig | None = None):
    from .config import TrainConfig, train_config_from_dict

    if getattr(args, "config", ""):
        payload = json.loads(Path(args.config).read_text(encoding="utf-8"))
        config = train_config_from_dict(payload)
    elif base is not None:
        config = base
    else:
        config = TrainConfig()
    config.dataset = args.dataset or config.dataset
    config.out = args.out or config.out
    for name in (
        "epochs",
        "batch_size",
        "lr",
        "device",
        "workers",
        "clip_seconds",
        "patience",
        "val_fraction",
        "limit_batches",
        "max_val_batches",
        "seed",
    ):
        value = getattr(args, name, None)
        if value is not None:
            setattr(config, name, value)
    if args.d_model is not None:
        config.model.d_model = args.d_model
    if args.num_layers is not None:
        config.model.num_layers = args.num_layers
    if args.subsampling is not None:
        config.model.subsampling = args.subsampling
    if args.no_augment:
        config.augment.p_speed = 0.0
        config.augment.p_gain = 0.0
        config.augment.p_noise = 0.0
        config.augment.p_qsb = 0.0
        config.augment.p_crackle = 0.0
        config.augment.p_clip = 0.0
        config.augment.p_eq = 0.0
    if args.no_specaugment:
        config.specaugment.enabled = False
    if args.include_noise:
        config.include_noise = True
    if getattr(args, "noise_loss_weight", None) is not None:
        config.noise_loss_weight = args.noise_loss_weight
    return config


def _versions() -> dict:
    versions: dict = {"python": sys.version.split()[0]}
    for name in ("torch", "numpy", "onnx", "onnxruntime"):
        try:
            module = __import__(name)
            versions[name] = getattr(module, "__version__", "ok")
        except ImportError:
            versions[name] = None
    return versions


def _inspect_dataset(dataset: Path) -> dict:
    report: dict = {"path": str(dataset), "exists": dataset.exists(), "splits": {}}
    if not dataset.exists():
        return report
    for split in ("train", "val"):
        path = dataset / "splits" / f"{split}.jsonl"
        entry = {"clips": 0, "labeled": 0, "noise": 0, "missing": 0, "seconds": 0.0}
        if path.exists():
            for line in path.read_text(encoding="utf-8").splitlines():
                line = line.strip()
                if not line:
                    continue
                try:
                    row = json.loads(line)
                except json.JSONDecodeError:
                    continue
                entry["clips"] += 1
                duration = float(row.get("durationMs") or 0) / 1000.0
                if row.get("status") == "labeled":
                    entry["labeled"] += 1
                    entry["seconds"] += duration
                elif row.get("status") == "noise":
                    entry["noise"] += 1
                relative = str(row.get("clip") or "")
                if relative and not (dataset / relative).exists():
                    entry["missing"] += 1
        entry["seconds"] = round(entry["seconds"], 1)
        report["splits"][split] = entry
    return report


def _run_summary(run: Path) -> dict:
    if not run.exists():
        return {"path": str(run), "exists": False}
    summary: dict = {"path": str(run), "exists": True}
    history = run / "history.jsonl"
    if history.exists():
        entries = [
            json.loads(line)
            for line in history.read_text(encoding="utf-8").splitlines()
            if line.strip()
        ]
        if entries:
            summary["epochs"] = len(entries)
            summary["last"] = entries[-1]
            summary["best_cer"] = min(entry["val_cer"] for entry in entries)
    for name in ("config.json", "best.pt", "last.pt"):
        summary[name] = (run / name).exists()
    return summary


def command_check(args) -> int:
    from .train import pick_device

    payload = {
        "versions": _versions(),
        "device": str(pick_device("auto")),
        "dataset": _inspect_dataset(Path(args.dataset).expanduser()),
    }
    if args.run:
        payload["run"] = _run_summary(Path(args.run).expanduser())
    print(json.dumps(payload, ensure_ascii=False, indent=2))
    return 0


def command_train(args) -> int:
    import torch

    from .config import train_config_from_dict
    from .train import train

    resume = Path(args.resume or args.checkpoint) if (args.resume or args.checkpoint) else None
    init_from = Path(args.init_from) if args.init_from else None
    if resume is not None and init_from is not None:
        raise ValueError("нельзя одновременно --resume и --init-from")
    source = init_from if init_from is not None else resume
    base = None
    if source is not None:
        if not source.exists():
            raise FileNotFoundError(f"нет чекпойнта {source}")
        if not args.config:
            payload = torch.load(source, map_location="cpu", weights_only=False)
            if isinstance(payload.get("config"), dict):
                base = train_config_from_dict(payload["config"])
    config = _load_config(args, base)
    result = train(config, resume, init_from)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


def command_export(args) -> int:
    from .export import export_run

    metadata = export_run(
        Path(args.run),
        Path(args.out),
        checkpoint=args.checkpoint,
        quantize=args.quantize,
        verify=args.verify,
        ort=getattr(args, "ort", False),
        opset=args.opset,
    )
    print(
        json.dumps(
            {
                "out": args.out,
                "model": metadata["files"]["model"],
                "model_int8": metadata["files"]["model_int8"],
                "verification": metadata["verification"],
            },
            ensure_ascii=False,
            indent=2,
        )
    )
    return 0


def command_infer(args) -> int:
    from .infer import transcribe_checkpoint, transcribe_onnx

    if not args.run and not args.export:
        raise ValueError("укажите --run (чекпойнт) или --export (ONNX)")
    results = []
    for wav in args.wav:
        path = Path(wav).expanduser()
        if not path.exists():
            raise FileNotFoundError(f"нет файла {path}")
        if args.export:
            transcript = transcribe_onnx(Path(args.export), path, quantized=args.quantize)
        else:
            transcript = transcribe_checkpoint(
                Path(args.run), path, checkpoint=args.checkpoint
            )
        results.append({"wav": str(path), **transcript.to_dict()})
    print(json.dumps(results, ensure_ascii=False, indent=2))
    return 0


def command_hints(args) -> int:
    from .hints import generate_hints

    out = Path(args.out).expanduser() if args.out else None
    result = generate_hints(
        Path(args.dataset),
        Path(args.export),
        out=out,
        quantized=args.quantize,
        limit=args.limit,
    )
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    handlers = {
        "check": command_check,
        "train": command_train,
        "export": command_export,
        "infer": command_infer,
        "hints": command_hints,
    }
    try:
        return handlers[args.command](args)
    except ImportError as exc:
        print(
            f"Ошибка: нет модуля {exc.name}. Установите зависимости:\n"
            "  training/.venv/bin/pip install torch numpy onnx onnxruntime",
            file=sys.stderr,
        )
        return 2
    except (FileNotFoundError, ValueError, RuntimeError) as exc:
        print(f"Ошибка: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
