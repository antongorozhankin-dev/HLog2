#!/usr/bin/env python3
"""Скачивание открытых записей QSO и нарезка их на клипы до 2 минут.

Источник — Internet Archive, только записи с лицензией public domain / CC0.
Скачанные mp3 лежат в source/, нарезанные WAV 16 кГц моно — в clips/.
Каждый клип описан в manifest.jsonl (файл, источник, лицензия, границы).

Запуск:
    python3 tools/qso_pool.py fetch
    python3 tools/qso_pool.py split
    python3 tools/qso_pool.py all --only contest

Только стандартная библиотека + ffmpeg/ffprobe в PATH.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.parse
import urllib.request
import wave
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
POOL = ROOT / "external-qso"
SOURCE_DIR = POOL / "source"
CLIP_DIR = POOL / "clips"
ZIP_DIR = POOL / "zips"
MANIFEST = POOL / "manifest.jsonl"

MAX_CLIP_SECONDS = 120.0
TARGET_CLIP_SECONDS = 105.0
MIN_CLIP_SECONDS = 6.0
SILENCE_NOISE_DB = -32
SILENCE_MIN_MS = 350

# Только любительские диапазоны с официальными позывными. Записи со 100-метрового
# «пиратского» диапазона (радиохулиганы, позывных нет) в пул не включаются.
# priority: 1 — самые полезные для обучения (плотность позывных), 3 — добивка.
SOURCES = [
    {
        "slug": "wpx-contest",
        "id": "cq-world-wide-wpx-contest-40-meter-section.-stayed-on-one-frequency.-sat.-to-sun",
        "filename": "CQ World Wide WPX contest, 40 meter section. Stayed on one frequency. Sat. to Sun. websdr_recording_2025-03-30T07_17_29Z_7199.0kHz.mp3",
        "title": "CQ World Wide WPX Contest, 40 m",
        "license": "public domain mark 1.0",
        "language": "en",
        "mode": "LSB",
        "note": "контест: позывные и обмен повторяются постоянно",
        "priority": 1,
    },
    {
        "slug": "long-cq-qso",
        "id": "40-meter.-long-qso-that-began-with-cq-call.-w.-to-th.-2025-01-02-t-09-40-48-z-7199.0k-hz",
        "filename": "40 meter. Long QSO that began with CQ call.  W. to Th. 2025-01-02T09_40_48Z_7199.0kHz.mp3",
        "title": "40 m long QSO that began with a CQ call",
        "license": "public domain mark 1.0",
        "language": "en",
        "mode": "LSB",
        "note": "полноценный QSO с начала: CQ, позывные, рапорты",
        "priority": 1,
    },
    {
        "slug": "random-qso",
        "id": "random-qso-from-some-hams.-early-tues.-2026-09-15-t-10-01-54-z-7157.0k-hz",
        "filename": "Random QSO from some hams.  early Tues. 2026-09-15T10_01_54Z_7157.0kHz.mp3",
        "title": "Random QSO from some hams, 40 m",
        "license": "public domain mark 1.0",
        "language": "en",
        "mode": "LSB",
        "note": "бытовой QSO, позывные в начале/конце передачи",
        "priority": 1,
    },
    {
        "slug": "na5b-qso",
        "id": "40-meter-lsb-qso.-tues.-na-5-b.-2026-08-25-t-09-26-49-z-7195.0k-hz",
        "filename": "40 meter LSB QSO. Tues. NA5B. 2026-08-25T09_26_49Z_7195.0kHz.mp3",
        "title": "40 m LSB QSO (NA5B)",
        "license": "public domain mark 1.0",
        "language": "en",
        "mode": "LSB",
        "note": "короткий QSO, хороший SNR",
        "priority": 1,
    },
    {
        "slug": "east-coast-qso",
        "id": "east-coast-ham-radio-qso.-2024-12-30-t-06-14-17-z-3933.0k-hz",
        "filename": "East Coast ham radio QSO. 2024-12-30T06_14_17Z_3933.0kHz.mp3",
        "title": "East Coast ham radio QSO, 75 m",
        "license": "public domain mark 1.0",
        "language": "en",
        "mode": "LSB",
        "note": "75 м, другой голос/акцент",
        "priority": 1,
    },
    {
        "slug": "40m-lsb-qso",
        "id": "40m-lsb-qso.-sun.-2025-11-24-t-07-16-56-z-3900.0k-hz",
        "filename": "40m LSB QSO. Sun. 2025-11-24T07_16_56Z_3900.0kHz.mp3",
        "title": "40m LSB QSO",
        "license": "public domain mark 1.0",
        "language": "en",
        "mode": "LSB",
        "note": "короткая запись для быстрой проверки",
        "priority": 2,
    },
    {
        "slug": "hhh-net-qso",
        "id": "qso-going-on-at-same-time-as-hhh-net.-early-thurs.-2025-06-26-t-08-02-30-z-7200.0k-hz",
        "filename": "QSO going on at same time as HHH net. Early Thurs. 2025-06-26T08_02_30Z_7200.0kHz.mp3",
        "title": "QSO next to the HHH net, 40 m",
        "license": "public domain mark 1.0",
        "language": "en",
        "mode": "LSB",
        "note": "фоновая сеть + QSO, полезно для устойчивости",
        "priority": 2,
    },
    {
        "slug": "virginia-qso-party",
        "id": "virgina-qso-party.-sun.-2024-03-17-t-23-26-35-z-3875.0k-hz",
        "filename": "Virgina QSO party.  Sun. 2024-03-17T23_26_35Z_3875.0kHz.mp3",
        "title": "Virginia QSO Party, 75 m",
        "license": "public domain mark 1.0",
        "language": "en",
        "mode": "LSB",
        "note": "контест-обмен, короткие передачи",
        "priority": 1,
    },
    {
        "slug": "monster-lsb",
        "id": "monster-lsb-transmission-qso-with-net-operator.-2023-11-08-t-04-55-08-z-3878.0k-hz",
        "filename": "Monster LSB transmission, QSO with net operator. 2023-11-08T04_55_08Z_3878.0kHz.mp3",
        "title": "Monster LSB transmission, QSO with net operator",
        "license": "public domain mark 1.0",
        "language": "en",
        "mode": "LSB",
        "note": "громкий сигнал, перегруз/искажения",
        "priority": 3,
    },
    {
        "slug": "ssb-net-end",
        "id": "either-the-end-of-a-ssb-net-or-just-a-qso.-easter-sun.-2023-04-10-t-03-13-20-z-3912.9k-hz",
        "filename": "Either the end of a SSB net or Just a QSO. Easter Sun. 2023-04-10T03_13_20Z_3912.9kHz.mp3",
        "title": "End of an SSB net or just a QSO",
        "license": "public domain mark 1.0",
        "language": "en",
        "mode": "LSB",
        "note": "короткая запись, 75 м",
        "priority": 3,
    },
]


def selected(only: list[str] | None) -> list[dict]:
    if not only:
        return SOURCES
    wanted = set(only)
    picked = [s for s in SOURCES if s["slug"] in wanted]
    missing = wanted - {s["slug"] for s in picked}
    if missing:
        raise SystemExit("неизвестные источники: " + ", ".join(sorted(missing)))
    return picked


def source_url(item: dict) -> str:
    return "https://archive.org/download/{}/{}".format(
        urllib.parse.quote(item["id"]), urllib.parse.quote(item["filename"])
    )


def download(item: dict, force: bool = False) -> Path:
    dst = SOURCE_DIR / (item["slug"] + ".mp3")
    if dst.exists() and dst.stat().st_size > 1024 and not force:
        print(f"уже есть: {dst.name} ({dst.stat().st_size / 1e6:.1f} МБ)")
        return dst
    url = source_url(item)
    tmp = dst.with_suffix(".part")
    print(f"качаю {item['slug']}: {url}")
    request = urllib.request.Request(url, headers={"User-Agent": "hlog2-dataset/1.0"})
    with urllib.request.urlopen(request, timeout=60) as response, tmp.open("wb") as out:
        total = int(response.headers.get("Content-Length") or 0)
        done = 0
        while True:
            chunk = response.read(256 * 1024)
            if not chunk:
                break
            out.write(chunk)
            done += len(chunk)
            if total:
                pct = 100.0 * done / total
                print(f"\r  {done / 1e6:6.1f}/{total / 1e6:.1f} МБ ({pct:5.1f}%)", end="")
        print()
    if tmp.stat().st_size < 1024:
        tmp.unlink(missing_ok=True)
        raise RuntimeError(f"пустой файл: {url}")
    tmp.replace(dst)
    return dst


def run(cmd: list[str]) -> subprocess.CompletedProcess:
    return subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)


def to_wav(src: Path, dst: Path) -> None:
    proc = run(
        ["ffmpeg", "-y", "-v", "error", "-i", str(src), "-ac", "1", "-ar", "16000",
         "-c:a", "pcm_s16le", str(dst)]
    )
    if proc.returncode != 0:
        raise RuntimeError(f"ffmpeg не смог перекодировать {src}:\n{proc.stderr}")


def wav_duration(path: Path) -> float:
    with wave.open(str(path), "rb") as w:
        return w.getnframes() / float(w.getframerate())


def detect_silences(path: Path) -> list[tuple[float, float]]:
    proc = run(
        ["ffmpeg", "-hide_banner", "-nostats", "-i", str(path), "-af",
         f"silencedetect=noise={SILENCE_NOISE_DB}dB:d={SILENCE_MIN_MS / 1000:.2f}",
         "-f", "null", "-"]
    )
    starts = [float(m) for m in re.findall(r"silence_start:\s*(-?[\d.]+)", proc.stderr)]
    ends = [float(m) for m in re.findall(r"silence_end:\s*(-?[\d.]+)", proc.stderr)]
    pairs = []
    for i, start in enumerate(starts):
        start = max(0.0, start)
        end = ends[i] if i < len(ends) else None
        if end is not None and end > start:
            pairs.append((start, end))
    return pairs


def plan_cuts(
    duration: float,
    silences: list[tuple[float, float]],
    target: float = TARGET_CLIP_SECONDS,
    hard_max: float = MAX_CLIP_SECONDS,
    min_clip: float = MIN_CLIP_SECONDS,
) -> list[tuple[float, float]]:
    """Границы клипов: режем в тишине, ближайшей к target, но не длиннее hard_max."""
    if duration <= 0:
        return []
    cuts = [0.0]
    pos = 0.0
    while duration - pos > hard_max:
        lo = pos + max(min_clip, 45.0)
        hi = pos + hard_max
        centers = [(s + e) / 2.0 for s, e in silences if lo <= (s + e) / 2.0 <= hi]
        if centers:
            cut = min(centers, key=lambda c: abs(c - (pos + target)))
        else:
            cut = hi
        # не оставляем огрызок меньше min_clip: сдвигаем рез чуть раньше
        if duration - cut < min_clip:
            cut = duration - min_clip
        cuts.append(cut)
        pos = cut
    cuts.append(duration)
    spans = [(cuts[i], cuts[i + 1]) for i in range(len(cuts) - 1)]
    return [(s, e) for s, e in spans if e - s >= min_clip]


def slice_wav(src: Path, dst: Path, start: float, end: float) -> None:
    proc = run(
        ["ffmpeg", "-y", "-v", "error", "-ss", f"{start:.3f}", "-to", f"{end:.3f}",
         "-i", str(src), "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", str(dst)]
    )
    if proc.returncode != 0:
        raise RuntimeError(f"ffmpeg не смог нарезать {src}:\n{proc.stderr}")


def load_manifest() -> list[dict]:
    if not MANIFEST.exists():
        return []
    rows = []
    with MANIFEST.open(encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if line:
                rows.append(json.loads(line))
    return rows


def split_one(item: dict, force: bool = False) -> list[dict]:
    src = SOURCE_DIR / (item["slug"] + ".mp3")
    if not src.exists():
        print(f"нет файла {src}, сначала fetch")
        return []
    existing = [r for r in load_manifest() if r.get("source_slug") == item["slug"]]
    if existing and not force:
        print(f"{item['slug']}: уже нарезан ({len(existing)} клипов)")
        return existing
    if force:
        for row in existing:
            (POOL / row["file"]).unlink(missing_ok=True)

    with tempfile.TemporaryDirectory(prefix="qso-") as tmpdir:
        wav = Path(tmpdir) / "full.wav"
        to_wav(src, wav)
        duration = wav_duration(wav)
        silences = detect_silences(wav)
        spans = plan_cuts(duration, silences)
        print(f"{item['slug']}: {duration / 60:.1f} мин -> {len(spans)} клипов")
        rows = []
        for part, (start, end) in enumerate(spans, start=1):
            name = f"{item['slug']}--{part:03d}.wav"
            dst = CLIP_DIR / name
            slice_wav(wav, dst, start, end)
            rows.append({
                "file": f"clips/{name}",
                "source_slug": item["slug"],
                "source_id": item["id"],
                "source_title": item["title"],
                "source_url": source_url(item),
                "license": item["license"],
                "language": item["language"],
                "mode": item["mode"],
                "priority": item["priority"],
                "note": item["note"],
                "start_s": round(start, 2),
                "end_s": round(end, 2),
                "duration_s": round(end - start, 2),
                "sample_rate": 16000,
                "channels": 1,
            })
        # перезаписываем манифест целиком, сохраняя другие источники
        keep = [r for r in load_manifest() if r.get("source_slug") != item["slug"]]
        all_rows = keep + rows
        all_rows.sort(key=lambda r: (r.get("priority", 9), r["source_slug"], r["file"]))
        with MANIFEST.open("w", encoding="utf-8") as fh:
            for row in all_rows:
                fh.write(json.dumps(row, ensure_ascii=False) + "\n")
        return rows


def cmd_zip(only: list[str] | None, force: bool) -> None:
    ZIP_DIR.mkdir(parents=True, exist_ok=True)
    rows = load_manifest()
    if not rows:
        print("манифест пуст, сначала split")
        return
    wanted = set(only) if only else None
    groups: dict[str, list[dict]] = {}
    for row in rows:
        if wanted is not None and row["source_slug"] not in wanted:
            continue
        groups.setdefault(row["source_slug"], []).append(row)
    p1 = [r for r in rows if r.get("priority") == 1]
    if p1 and (wanted is None or any(r["source_slug"] in wanted for r in p1)):
        groups["priority-1"] = p1
    for slug, items in sorted(groups.items()):
        dst = ZIP_DIR / (slug + ".zip")
        if dst.exists() and not force:
            print(f"уже есть: {dst.name}")
            continue
        with zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
            for row in items:
                zf.write(POOL / row["file"], arcname=Path(row["file"]).name)
        minutes = sum(r["duration_s"] for r in items) / 60.0
        print(f"{dst.name}: {len(items)} клипов, {minutes:.0f} мин, {dst.stat().st_size / 1e6:.1f} МБ")
    write_readme(rows)


def write_readme(rows: list[dict]) -> None:
    groups: dict[str, list[dict]] = {}
    for row in rows:
        groups.setdefault(row["source_slug"], []).append(row)
    total_min = sum(r["duration_s"] for r in rows) / 60.0
    lines = [
        "# Внешние записи QSO",
        "",
        "Публичные записи любительских QSO с Internet Archive под лицензией",
        "public domain mark 1.0. Нарезаны на WAV 16 кГц моно PCM16, не длиннее",
        "2 минут, рез — в тишине. Только любительские диапазоны (40/75 м) с",
        "официальными позывными: записи 100-метрового «пиратского» диапазона",
        "(радиохулиганы без позывных) в пул не входят.",
        "",
        f"Всего: **{len(rows)} клипов, {total_min:.0f} мин** ({total_min / 60:.1f} ч).",
        "",
        "**Разметка:** загрузить нужные WAV на страницу разметчика и",
        "указать позывные через запятую. Клипы не обязаны быть размечены все:",
        "приоритет 1 — самые полезные (контест, CQ, короткие передачи).",
        "",
        "| приоритет | источник | язык | режим | клипов | минут | лицензия |",
        "|-----------|----------|------|-------|--------|-------|----------|",
    ]
    for slug, items in sorted(groups.items(), key=lambda kv: (kv[1][0].get("priority", 9), kv[0])):
        first = items[0]
        minutes = sum(r["duration_s"] for r in items) / 60.0
        lines.append(
            "| {p} | [{title}]({url}) | {lang} | {mode} | {n} | {m:.0f} | {lic} |".format(
                p=first.get("priority", "?"),
                title=first["source_title"],
                url=first["source_url"],
                lang=first["language"],
                mode=first["mode"],
                n=len(items),
                m=minutes,
                lic=first["license"],
            )
        )
    lines += [
        "",
        "## Как размечать",
        "",
        "Метка ставится **не на файл и не на QSO**, а на каждый клип после",
        "автонарезки. После загрузки ZIP разметчик режет запись: пауза от 1.5 с —",
        "граница, максимум 20 с на клип. Поэтому 2-минутный файл превращается",
        "в 4–10 коротких клипов, а 30 минут контеста — примерно в 110–120 клипов.",
        "",
        "В каждом клипе вводятся только позывные, которые слышны, через запятую",
        "в порядке звучания:",
        "",
        "| Что в клипе | Что ввести |",
        "|-------------|------------|",
        "| «CQ WPX, Whiskey One Alpha Whiskey» | `W1AW` |",
        "| «W1AW 59 05, K2ABC 59 13» | `W1AW,K2ABC` |",
        "| «Роман два Зинаида Иван Харитон, дробь портативный» | `R2ZIH/P` |",
        "| позывной повторён трижды | один раз, `W1AW` |",
        "| середина связи, только рапорт и «QRZ» | `N` — нет позывного |",
        "| позывной обрезан или не разобрать | `S` — пропустить |",
        "",
        "Рапорты (59), номера, штаты, имена, QTH, «73», «CQ», «de» не вводятся.",
        "Повтор одного и того же позывного в клипе не дублируется. Если в клипе",
        "каша из 5+ позывных — лучше `S`, чистых клипов хватит. Кириллицу вводить",
        "нельзя: только латиница (`R2ZIH`) или фонетика («Роман два Зинаида…»).",
        "",
        "Клипы без позывного (`N`) — не мусор, а отрицательные примеры: модель",
        "должна научиться не выдумывать позывной в обычной речи и шуме.",
        "",
        "## Что это за записи",
        "",
    ]
    for slug, items in sorted(groups.items(), key=lambda kv: (kv[1][0].get("priority", 9), kv[0])):
        first = items[0]
        lines.append(
            f"- **{first['source_title']}** (`{slug}`, {first['mode']}, {first['language']}): {first['note']}"
        )
    lines += ["", "## Архивы для загрузки в разметчик", ""]
    p1 = [r for r in rows if r.get("priority") == 1]
    if ZIP_DIR.is_dir():
        lines += ["| архив | клипов | минут |", "|--------|--------|-------|"]
        zips = [(slug, items) for slug, items in groups.items()]
        if p1:
            zips.append(("priority-1", p1))
        for slug, items in sorted(zips):
            path = ZIP_DIR / (slug + ".zip")
            if not path.exists():
                continue
            minutes = sum(r["duration_s"] for r in items) / 60.0
            lines.append(f"| `zips/{slug}.zip` | {len(items)} | {minutes:.0f} |")
        lines.append("")
        if p1:
            lines.append(
                f"`priority-1.zip` — стартовая пачка ({sum(r['duration_s'] for r in p1) / 60:.0f} мин,"
                " самые плотные по позывным)."
            )
        lines.append("Начинать разметку лучше с `wpx-contest.zip` и `virginia-qso-party.zip`.")
    lines += [
        "",
        "## Манифест",
        "",
        "`manifest.jsonl` — по строке на клип: файл, источник, ссылка, лицензия,",
        "границы в исходнике, длительность, язык, режим, приоритет.",
        "",
        "## Как получить заново",
        "",
        "```bash",
        "python3 tools/qso_pool.py fetch   # скачать mp3 в source/",
        "python3 tools/qso_pool.py split   # нарезать WAV в clips/",
        "python3 tools/qso_pool.py zip     # собрать zips/ по источникам",
        "python3 tools/qso_pool.py check   # проверить формат и длительность",
        "```",
        "",
        "Исходные mp3 сохраняются: при смене правил нарезки клипы можно пересобрать.",
        "",
    ]
    (POOL / "README.md").write_text("\n".join(lines), encoding="utf-8")


def cmd_fetch(only: list[str] | None, force: bool) -> None:
    SOURCE_DIR.mkdir(parents=True, exist_ok=True)
    for item in selected(only):
        try:
            download(item, force=force)
        except Exception as exc:  # noqa: BLE001 — один сбой не должен ронять пачку
            print(f"ОШИБКА {item['slug']}: {exc}", file=sys.stderr)


def cmd_split(only: list[str] | None, force: bool) -> None:
    CLIP_DIR.mkdir(parents=True, exist_ok=True)
    for item in selected(only):
        try:
            split_one(item, force=force)
        except Exception as exc:  # noqa: BLE001
            print(f"ОШИБКА {item['slug']}: {exc}", file=sys.stderr)
    write_readme(load_manifest())


def cmd_check() -> int:
    rows = load_manifest()
    if not rows:
        print("манифест пуст", file=sys.stderr)
        return 1
    problems = []
    total = 0.0
    for row in rows:
        path = POOL / row["file"]
        if not path.exists():
            problems.append(f"нет файла: {row['file']}")
            continue
        try:
            with wave.open(str(path), "rb") as w:
                rate, channels, width = w.getframerate(), w.getnchannels(), w.getsampwidth()
                duration = w.getnframes() / float(rate)
        except (wave.Error, EOFError, OSError) as exc:
            problems.append(f"не читается: {row['file']} ({exc})")
            continue
        if (rate, channels, width) != (16000, 1, 2):
            problems.append(f"формат {rate}/{channels}/{width}: {row['file']}")
        if duration > MAX_CLIP_SECONDS + 0.05:
            problems.append(f"{duration:.1f} с > {MAX_CLIP_SECONDS:.0f} с: {row['file']}")
        total += duration
    print(f"клипов: {len(rows)}, минут: {total / 60:.1f}")
    if problems:
        print(f"проблем: {len(problems)}", file=sys.stderr)
        for problem in problems:
            print("  " + problem, file=sys.stderr)
        return 1
    print("все клипы на месте, 16 кГц моно PCM16, не длиннее 2 минут")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["fetch", "split", "zip", "check", "all"])
    parser.add_argument("--only", action="append", help="слаги источников (можно повторять)")
    parser.add_argument("--force", action="store_true", help="перекачать/перенарезать")
    args = parser.parse_args(argv)

    if shutil.which("ffmpeg") is None:
        print("нужен ffmpeg в PATH", file=sys.stderr)
        return 2

    if args.command in ("fetch", "all"):
        cmd_fetch(args.only, args.force)
    if args.command in ("split", "all"):
        cmd_split(args.only, args.force)
    if args.command in ("zip", "all"):
        cmd_zip(args.only, args.force)
    if args.command == "check":
        return cmd_check()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
