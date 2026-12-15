"""Command line interface: ``python3 -m tools.hlogdata <command>``."""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

from . import export, labeler, prepare, vocab

DEFAULT_DATASET = Path(__file__).resolve().parents[2] / "dataset"


def _dataset(value: str) -> Path:
    return Path(value).expanduser()


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="python3 -m tools.hlogdata",
        description="Сбор и разметка датасета позывных Hlog2.",
        epilog=(
            "Команды выполняются по одной, например:\n"
            "  python3 -m tools.hlogdata import --src ~/Downloads/hlog2\n"
            "  python3 -m tools.hlogdata segment\n"
            "  python3 -m tools.hlogdata label"
        ),
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument(
        "--dataset",
        type=_dataset,
        default=DEFAULT_DATASET,
        help=f"папка датасета (по умолчанию {DEFAULT_DATASET})",
    )
    # Accept --dataset both before and after the subcommand.
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument(
        "--dataset",
        type=_dataset,
        default=argparse.SUPPRESS,
        help="папка датасета (можно указать после команды)",
    )
    commands = parser.add_subparsers(dest="command", required=True)

    importer = commands.add_parser(
        "import", parents=[common], help="скопировать WAV-записи из телефона/архива в датасет"
    )
    importer.add_argument("--src", required=True, type=_dataset, help="папка с WAV/JSON или ZIP")
    importer.add_argument(
        "--move",
        action="store_true",
        help="переносить файлы вместо копирования (ZIP не удаляются)",
    )

    segmenter = commands.add_parser(
        "segment", parents=[common], help="нарезать записи на короткие клипы по энергии"
    )
    segmenter.add_argument(
        "--force",
        action="store_true",
        help="пересоздать клипы (старая разметка уйдёт в backup)",
    )
    segmenter.add_argument("--margin-db", type=float, default=8.0)
    segmenter.add_argument("--floor-db", type=float, default=-60.0)
    segmenter.add_argument("--gap-ms", type=int, default=1500)
    segmenter.add_argument("--min-speech-ms", type=int, default=300)
    segmenter.add_argument("--max-clip-ms", type=int, default=20_000)
    segmenter.add_argument("--pre-ms", type=int, default=300)
    segmenter.add_argument("--post-ms", type=int, default=400)

    labeler_cmd = commands.add_parser(
        "label", parents=[common], help="открыть веб-разметчик"
    )
    labeler_cmd.add_argument("--host", default="127.0.0.1")
    labeler_cmd.add_argument("--port", type=int, default=8765)
    labeler_cmd.add_argument(
        "--no-browser",
        action="store_true",
        help="не открывать браузер автоматически",
    )

    commands.add_parser("stats", parents=[common], help="показать состояние датасета")

    exporter = commands.add_parser(
        "export", parents=[common], help="собрать train/val и статистику"
    )
    exporter.add_argument("--val", type=float, default=0.15, help="доля проверки (0..1)")
    exporter.add_argument("--seed", default="hlog2-v1")
    exporter.add_argument(
        "--no-noise",
        action="store_true",
        help="не включать клипы «нет позывного»",
    )

    commands.add_parser(
        "check", parents=[common], help="проверить целостность датасета (файлы, разметка, токены)"
    )
    return parser


def _print_stats(dataset: Path) -> None:
    stats = prepare.dataset_stats(dataset)
    print(f"Датасет: {dataset}")
    print(
        f"  записей: {stats['sources']} ({stats['audioHours']} ч), "
        f"клипов: {stats['clips']}"
    )
    print(
        f"  обработано: {stats['processed']}, размечено: {stats['labeled']}, "
        f"без позывного: {stats['noise']}, пропущено: {stats['skip']}, "
        f"осталось: {stats['remaining']}"
    )


def _check(dataset: Path) -> int:
    problems = 0
    candidates = {int(row["id"]): row for row in prepare.read_jsonl(dataset / prepare.CANDIDATES_FILE) if "id" in row}
    manifest = prepare.read_jsonl(dataset / prepare.MANIFEST_FILE)

    for cid, row in candidates.items():
        path = dataset / str(row.get("clip", ""))
        if not path.exists():
            print(f"! клип #{cid} отсутствует: {path}")
            problems += 1

    unknown = {token for token in vocab.TOKENS if token != vocab.BLANK_TOKEN}
    for row in manifest:
        cid = row.get("id")
        if cid is None or int(cid) not in candidates:
            print(f"! разметка без клипа: id={cid}")
            problems += 1
            continue
        for token in row.get("tokens", []):
            if token not in unknown:
                print(f"! клип #{cid}: неизвестный токен {token!r}")
                problems += 1
        if row.get("status") == "labeled" and not row.get("callsign"):
            print(f"! клип #{cid}: статус labeled без позывного")
            problems += 1

    if problems:
        print(f"Проблем: {problems}")
        return 1
    print(f"Всё в порядке: клипов {len(candidates)}, размечено {len(manifest)}.")
    return 0


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    dataset: Path = args.dataset

    try:
        if args.command == "import":
            result = prepare.import_sources(args.src, dataset, move=args.move)
            print(
                f"Импортировано: {result.imported}, дубликатов: {result.duplicates}, "
                f"отклонено: {result.rejected}"
            )
            for message in result.errors[:10]:
                print(f"! {message}")
            if len(result.errors) > 10:
                print(f"! … ещё {len(result.errors) - 10} сообщений")
            _print_stats(dataset)
            return 0

        if args.command == "segment":
            result = prepare.segment_sources(
                dataset,
                force=args.force,
                margin_db=args.margin_db,
                floor_db=args.floor_db,
                min_gap_ms=args.gap_ms,
                min_speech_ms=args.min_speech_ms,
                max_clip_ms=args.max_clip_ms,
                pre_ms=args.pre_ms,
                post_ms=args.post_ms,
            )
            print(
                f"Обработано записей: {result.sources}, клипов создано: {result.clips}, "
                f"пропущено записей: {result.skipped_sources}"
            )
            _print_stats(dataset)
            return 0

        if args.command == "label":
            labeler.serve(
                dataset,
                host=args.host,
                port=args.port,
                open_browser=not args.no_browser,
            )
            return 0

        if args.command == "stats":
            _print_stats(dataset)
            return 0

        if args.command == "export":
            result = export.export_splits(
                dataset,
                val_fraction=args.val,
                seed=args.seed,
                include_noise=not args.no_noise,
            )
            print(export.format_report(result))
            print(f"Готово: {dataset / export.SPLITS_DIR}")
            return 0

        if args.command == "check":
            return _check(dataset)
    except (FileNotFoundError, ValueError, vocab.LabelError) as exc:
        print(f"Ошибка: {exc}".replace("\n", "\n  "), file=sys.stderr)
        return 2
    except KeyboardInterrupt:
        return 130

    return 1


if __name__ == "__main__":
    raise SystemExit(main())
