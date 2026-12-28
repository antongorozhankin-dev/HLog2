"""Local web labeler for callsign clips.

Runs a tiny HTTP server (standard library only), serves prepared clips and
stores one JSON object per labelled clip in ``dataset/manifest.jsonl``.
"""

from __future__ import annotations

import json
import re
import shutil
import tempfile
import threading
import time
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

from . import prepare, vocab, wavlib

UI_FILE = Path(__file__).with_name("ui.html")
WAVEFORM_BUCKETS = 260
MAX_UPLOAD_BYTES = 64 * 1024 * 1024
UPLOAD_CHUNK = 256 * 1024
UPLOAD_SUFFIXES = (".wav",)
HISTORY_FILE = "label_events.jsonl"
APP_LEASE_SECONDS = 900
REQUEST_CACHE_SECONDS = 600
LANGUAGES = ("ru", "en")
DEFAULT_LANGUAGE = "ru"
_MAX_UPLOAD_NAME = 180
_UPLOAD_NAME = re.compile(r"^[^\x00-\x1f\x7f/\\]+\.wav$", re.IGNORECASE)
_UPLOAD_CONTENT_TYPES = {
    "audio/wav",
    "audio/x-wav",
    "audio/wave",
    "audio/vnd.wave",
}


def _upload_name(raw: str) -> str | None:
    """Returns a safe WAV basename or None when upload is not allowed."""
    name = raw.strip()
    if not name or len(name) > _MAX_UPLOAD_NAME or name.startswith("."):
        return None
    if Path(name).name != name or not _UPLOAD_NAME.fullmatch(name):
        return None
    if not name.lower().endswith(UPLOAD_SUFFIXES):
        return None
    return name


def _language(value: object, default: str = DEFAULT_LANGUAGE) -> str:
    """Normalizes a language track tag to ``ru`` or ``en``."""
    text = str(value or "").strip().lower()
    if not text:
        return default
    if text not in LANGUAGES:
        raise ValueError("неизвестный язык (нужен ru или en)")
    return text


def _optional_language(value: object) -> str | None:
    text = str(value or "").strip().lower()
    if not text:
        return None
    return _language(text)


def _optional_recorder_callsign(value: object) -> str | None:
    """Normalizes the optional recorder callsign; drops invalid input."""
    text = re.sub(r"[\x00-\x1f\x7f]", "", str(value or "")).strip()
    if not text:
        return None
    try:
        return vocab.normalize(text)
    except vocab.LabelError:
        return None


def _localize_label_error(message: str, language: str) -> str:
    if language != "en":
        return message
    exact = {
        "пустой позывной": "empty callsign",
        "введите позывной": "enter a callsign",
        "не понял ввод": "could not parse the input",
        "позывной может содержать только A-Z, 0-9 и / (суффикс)":
            "callsign may contain only A-Z, 0-9 and / (suffix)",
        "длина позывного должна быть от 3 до 20 символов":
            "callsign length must be 3 to 20 characters",
        "смешанный ввод: укажите либо латиницей, либо фонетикой":
            "mixed input: use either Latin spelling or phonetic words",
        "два позывных в одной строке: разделите их запятой":
            "two callsigns in one chunk: separate them with a comma",
        "кириллица не поддерживается: наберите латиницей или "
        "фонетическими словами (Роман, два, Зинаида, ...)":
            "Cyrillic is not supported: type Latin letters or phonetic "
            "words (Роман, два, Зинаида, ...)",
        "позывной должен быть в формате любительского позывного "
        "(например, R2ZIH или UA3ABC/P)":
            "callsign must look like an amateur radio callsign "
            "(for example, R2ZIH or UA3ABC/P)",
        "слишком длинный ввод (максимум 300 символов)":
            "input is too long (300 characters max)",
        "слишком много позывных в одной метке (максимум 4)":
            "too many callsigns in one label (4 max)",
        "недопустимые символы: используйте латиницу, кириллицу "
        "для фонетики, цифры, пробел, запятую и /":
            "invalid characters: use Latin letters, Cyrillic phonetic "
            "words, digits, spaces, commas and /",
    }
    if message in exact:
        return exact[message]
    prefix = "не понял слово «"
    if message.startswith(prefix) and message.endswith("»"):
        return f"unknown word \"{message[len(prefix):-1]}\""
    return message


def _header_text(value: object, limit: int = 128) -> str:
    """Strips control characters and limits untrusted client metadata."""
    text = re.sub(r"[\x00-\x1f\x7f]", " ", str(value or "")).strip()
    return text[:limit]


def _public_metadata(value: object, limit: int, pattern: str) -> str:
    """Keeps only allowed characters for metadata shown in the labeler."""
    text = re.sub(r"\s+", " ", str(value or "")).strip()
    text = re.sub(f"[^{pattern}]", "", text)
    if not text or vocab.is_offensive(text):
        return ""
    return text[:limit]


def _looks_like_wav(path: Path) -> bool:
    try:
        with path.open("rb") as handle:
            header = handle.read(12)
    except OSError:
        return False
    return len(header) == 12 and header[:4] == b"RIFF" and header[8:12] == b"WAVE"


class LabelerState:
    def __init__(self, dataset: Path):
        self.dataset = dataset
        self.lock = threading.Lock()
        self.upload_lock = threading.Lock()
        self.waveforms: dict[int, list[float]] = {}
        self.leases: dict[int, tuple[str, float]] = {}
        self.request_cache: dict[str, tuple[float, dict]] = {}
        self._load()

    def _load(self) -> None:
        self.candidates = prepare.read_jsonl(self.dataset / prepare.CANDIDATES_FILE)
        self.by_id: dict[int, dict] = {
            int(row["id"]): row for row in self.candidates if "id" in row
        }
        self.order: list[int] = [int(row["id"]) for row in self.candidates if "id" in row]
        self.index_of: dict[int, int] = {cid: i for i, cid in enumerate(self.order)}
        self.labels: dict[int, dict] = {
            int(row["id"]): row
            for row in prepare.read_jsonl(self.dataset / prepare.MANIFEST_FILE)
            if "id" in row
        }

    def reload(self) -> None:
        """Re-reads candidates and labels after new recordings were imported."""
        with self.lock:
            self.candidates = prepare.read_jsonl(self.dataset / prepare.CANDIDATES_FILE)
            self.by_id = {
                int(row["id"]): row for row in self.candidates if "id" in row
            }
            self.order = [
                int(row["id"]) for row in self.candidates if "id" in row
            ]
            self.index_of = {cid: i for i, cid in enumerate(self.order)}
            self.labels = {
                int(row["id"]): row
                for row in prepare.read_jsonl(self.dataset / prepare.MANIFEST_FILE)
                if "id" in row
            }
            self.waveforms = {}

    def add_upload(self, path: Path) -> dict:
        """Imports one WAV, cuts new clips and refreshes the labeler state."""
        with self.upload_lock:
            imported = prepare.import_sources(path, self.dataset)
            clips = 0
            if imported.imported:
                clips = prepare.segment_sources(self.dataset).clips
            self.reload()
            return {
                "imported": imported.imported,
                "duplicates": imported.duplicates,
                "rejected": imported.rejected,
                "errors": imported.errors[:10],
                "clips": clips,
                "total": self.total,
            }

    @property
    def total(self) -> int:
        return len(self.order)

    def counts(self) -> dict:
        labeled = sum(1 for row in self.labels.values() if row.get("status") == "labeled")
        noise = sum(1 for row in self.labels.values() if row.get("status") == "noise")
        skipped = sum(1 for row in self.labels.values() if row.get("status") == "skip")
        processed = len(self.labels)
        total_ms = 0
        labeled_ms = 0
        for cid in self.order:
            candidate = self.by_id.get(cid, {})
            try:
                duration_ms = max(0, int(candidate.get("durationMs") or 0))
            except (TypeError, ValueError):
                duration_ms = 0
            total_ms += duration_ms
            if self.labels.get(cid, {}).get("status") == "labeled":
                labeled_ms += duration_ms
        return {
            "total": self.total,
            "processed": processed,
            "labeled": labeled,
            "noise": noise,
            "skip": skipped,
            "remaining": max(0, self.total - processed),
            "durationMs": total_ms,
            "labeledDurationMs": labeled_ms,
        }

    def first_unprocessed(self) -> int:
        for index, cid in enumerate(self.order):
            if cid not in self.labels:
                return index
        return 0

    def next_unprocessed(self, after: int) -> int:
        if not self.order:
            return 0
        for index in range(after + 1, self.total):
            if self.order[index] not in self.labels:
                return index
        for index in range(0, self.total):
            if self.order[index] not in self.labels:
                return index
        return min(after + 1, self.total - 1)

    def recent(self, limit: int = 8) -> list[dict]:
        rows = sorted(
            self.labels.values(),
            key=lambda row: int(row.get("labeledAt") or 0),
            reverse=True,
        )[:limit]
        return [
            {
                "id": int(row["id"]),
                "i": self.index_of.get(int(row["id"])),
                "callsign": row.get("callsign", ""),
                "status": row.get("status", ""),
            }
            for row in rows
        ]

    def state_payload(self, index: int | None) -> dict:
        if not self.order:
            return {
                "i": 0,
                "counts": self.counts(),
                "clip": None,
                "recent": self.recent(),
            }
        if index is None:
            index = self.first_unprocessed()
        index = max(0, min(index, self.total - 1))
        cid = self.order[index]
        candidate = self.by_id[cid]
        label = self.labels.get(cid, {})
        payload = {
            "i": index,
            "counts": self.counts(),
            "clip": {
                "id": cid,
                "source": Path(candidate.get("source", "")).name,
                "deviceModel": candidate.get("deviceModel", ""),
                "startMs": int(candidate.get("startMs") or 0),
                "endMs": int(candidate.get("endMs") or 0),
                "durationMs": int(candidate.get("durationMs") or 0),
                "clipStartUtcMs": int(candidate.get("clipStartUtcMs") or 0),
                "peakDb": candidate.get("peakDb"),
                "meanDb": candidate.get("meanDb"),
                "status": label.get("status", ""),
                "callsign": label.get("callsign", ""),
                "callsigns": label.get("callsigns", []),
                "tokens": label.get("tokens", []),
                "language": label.get("language") or candidate.get("language", ""),
                "recorderCallsign": (
                    label.get("recorderCallsign")
                    or candidate.get("recorderCallsign", "")
                ),
                "waveform": self._waveform(cid, candidate),
            },
            "recent": self.recent(),
        }
        return payload

    def _waveform(self, cid: int, candidate: dict) -> list[float]:
        cached = self.waveforms.get(cid)
        if cached is not None:
            return cached
        path = self.dataset / str(candidate.get("clip", ""))
        try:
            _, samples = wavlib.read_mono_pcm16(path)
        except wavlib.WavError:
            return []
        if not samples:
            return []
        bucket = max(1, len(samples) // WAVEFORM_BUCKETS)
        peaks: list[float] = []
        for start in range(0, len(samples), bucket):
            end = min(len(samples), start + bucket)
            peak = 0
            for i in range(start, end):
                value = abs(samples[i])
                if value > peak:
                    peak = value
            peaks.append(round(peak / 32768.0, 3))
            if len(peaks) >= WAVEFORM_BUCKETS:
                break
        self.waveforms[cid] = peaks
        return peaks

    def app_clip_payload(self, cid: int) -> dict:
        candidate = self.by_id[cid]
        label = self.labels.get(cid, {})
        return {
            "id": cid,
            "deviceModel": candidate.get("deviceModel", ""),
            "startMs": int(candidate.get("startMs") or 0),
            "endMs": int(candidate.get("endMs") or 0),
            "durationMs": int(candidate.get("durationMs") or 0),
            "clipStartUtcMs": int(candidate.get("clipStartUtcMs") or 0),
            "status": label.get("status", ""),
            "callsign": label.get("callsign", ""),
            "callsigns": label.get("callsigns", []),
            "tokens": label.get("tokens", []),
            "language": label.get("language") or candidate.get("language", ""),
            "recorderCallsign": (
                label.get("recorderCallsign")
                or candidate.get("recorderCallsign", "")
            ),
            "waveform": self._waveform(cid, candidate),
        }

    def _prune_leases(self, now: float) -> None:
        expired = [
            cid for cid, (_, expires) in self.leases.items() if expires <= now
        ]
        for cid in expired:
            self.leases.pop(cid, None)

    def next_clip(self, device: str, now: float | None = None) -> dict:
        """Leases the next unlabelled clip for the mobile app."""
        now = time.time() if now is None else now
        with self.lock:
            self._prune_leases(now)
            chosen: int | None = None
            for cid in self.order:
                if cid in self.labels:
                    continue
                lease = self.leases.get(cid)
                if lease is None or lease[0] == device:
                    chosen = cid
                    break
            if chosen is None:
                busy = any(cid not in self.labels for cid in self.order)
                return {
                    "ok": True,
                    "clip": None,
                    "counts": self.counts(),
                    "busy": busy,
                }
            expires = now + APP_LEASE_SECONDS
            self.leases[chosen] = (device, expires)
            return {
                "ok": True,
                "clip": self.app_clip_payload(chosen),
                "counts": self.counts(),
                "leaseExpiresAt": int(expires * 1000),
            }

    def clip_state(self, cid: int) -> dict:
        """Returns one clip with its current label for re-labelling."""
        if cid not in self.by_id or cid not in self.index_of:
            raise ValueError("неверный номер клипа")
        with self.lock:
            return {
                "ok": True,
                "clip": self.app_clip_payload(cid),
                "counts": self.counts(),
            }

    def recent_payload(self, limit: int = 12) -> dict:
        limit = max(1, min(int(limit), 50))
        with self.lock:
            return {"ok": True, "recent": self.recent(limit)}

    def _append_history(self, event: dict) -> None:
        path = self.dataset / HISTORY_FILE
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open("a", encoding="utf-8") as handle:
            handle.write(json.dumps(event, ensure_ascii=False))
            handle.write("\n")
            handle.flush()

    def save(
        self,
        index: int,
        status: str,
        text: str,
        language: str = DEFAULT_LANGUAGE,
        meta: dict | None = None,
    ) -> dict:
        if status not in ("labeled", "noise", "skip"):
            raise ValueError("неизвестный статус")
        if not 0 <= index < self.total:
            raise ValueError("неверный номер клипа")
        language = _language(language, DEFAULT_LANGUAGE)
        meta = meta or {}
        cid = self.order[index]
        candidate = self.by_id[cid]

        request_id = _header_text(meta.get("requestId", ""), 80)
        cache_key = f"{meta.get('device', '')}:{request_id}" if request_id else ""
        if cache_key:
            now = time.time()
            with self.lock:
                cached = self.request_cache.get(cache_key)
                if cached and now - cached[0] < REQUEST_CACHE_SECONDS:
                    result = dict(cached[1])
                    result["counts"] = self.counts()
                    result["recent"] = self.recent()
                    return result
                for key in list(self.request_cache):
                    if now - self.request_cache[key][0] >= REQUEST_CACHE_SECONDS:
                        self.request_cache.pop(key, None)

        if status == "labeled":
            try:
                callsigns, tokens = vocab.parse_labels(text)
            except vocab.LabelError as exc:
                raise vocab.LabelError(
                    _localize_label_error(str(exc), language)
                ) from exc
            callsign = ",".join(callsigns)
        else:
            callsigns, callsign, tokens = [], "", []

        row = {
            "id": cid,
            "clip": candidate.get("clip", ""),
            "source": candidate.get("source", ""),
            "startMs": candidate.get("startMs", 0),
            "endMs": candidate.get("endMs", 0),
            "clipStartUtcMs": candidate.get("clipStartUtcMs", 0),
            "status": status,
            "callsign": callsign,
            "callsigns": callsigns,
            "tokens": tokens,
            "language": language,
            "recorderCallsign": candidate.get("recorderCallsign", ""),
            "labeledAt": int(time.time() * 1000),
        }
        with self.lock:
            previous = self.labels.get(cid)
            self.labels[cid] = row
            rows = sorted(self.labels.values(), key=lambda item: int(item["id"]))
            prepare.write_jsonl_atomic(self.dataset / prepare.MANIFEST_FILE, rows)
            self.leases.pop(cid, None)
            self._append_history(
                {
                    "at": row["labeledAt"],
                    "id": cid,
                    "source": _header_text(meta.get("source", "web"), 16) or "web",
                    "device": _header_text(meta.get("device", ""), 64),
                    "deviceModel": _header_text(meta.get("deviceModel", ""), 120),
                    "android": _header_text(meta.get("android", ""), 64),
                    "appVersion": _header_text(meta.get("appVersion", ""), 32),
                    "ip": _header_text(meta.get("ip", ""), 64),
                    "requestId": request_id,
                    "previous": previous,
                    "row": row,
                }
            )
            result = {
                "ok": True,
                "clipId": cid,
                "callsign": callsign,
                "callsigns": callsigns,
                "tokens": tokens,
                "language": language,
                "replaced": previous is not None,
                "counts": self.counts(),
                "recent": self.recent(),
                "nextIndex": self.next_unprocessed(index),
            }
            if cache_key:
                self.request_cache[cache_key] = (time.time(), dict(result))
                while len(self.request_cache) > 500:
                    self.request_cache.pop(next(iter(self.request_cache)))
        return result


class LabelerServer(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, address: tuple[str, int], state: LabelerState):
        super().__init__(address, LabelerHandler)
        self.state = state


class LabelerHandler(BaseHTTPRequestHandler):
    server_version = "Hlog2Labeler/1.0"

    def log_message(self, fmt: str, *args) -> None:  # noqa: A003 - base API
        pass

    def do_GET(self) -> None:  # noqa: N802 - base API
        parsed = urlparse(self.path)
        try:
            if parsed.path in ("/", "/index.html"):
                self._send_file(UI_FILE, "text/html; charset=utf-8")
                return
            if parsed.path == "/api/state":
                query = parse_qs(parsed.query)
                index = int(query["i"][0]) if "i" in query else None
                self._send_json(self.server.state.state_payload(index))
                return
            if parsed.path == "/api/app/next":
                query = parse_qs(parsed.query)
                device = _header_text(
                    self.headers.get("X-Hlog2-Device", "")
                    or query.get("device", [""])[0],
                    64,
                ) or "unknown"
                self._send_json(self.server.state.next_clip(device))
                return
            if parsed.path == "/api/app/clip":
                query = parse_qs(parsed.query)
                try:
                    cid = int(query.get("id", [""])[0])
                except (TypeError, ValueError) as exc:
                    raise ValueError("неверный номер клипа") from exc
                self._send_json(self.server.state.clip_state(cid))
                return
            if parsed.path == "/api/app/recent":
                query = parse_qs(parsed.query)
                try:
                    limit = int(query.get("limit", ["12"])[0])
                except (TypeError, ValueError):
                    limit = 12
                self._send_json(self.server.state.recent_payload(limit))
                return
            match = re.fullmatch(r"/clip/(\d+)\.wav", parsed.path)
            if match:
                self._send_clip(int(match.group(1)))
                return
            if parsed.path == "/favicon.ico":
                self.send_response(204)
                self.end_headers()
                return
            self.send_error(404)
        except (BrokenPipeError, ConnectionResetError):
            pass
        except (ValueError, TypeError) as exc:
            self._send_json({"error": str(exc)}, status=400)
        except Exception as exc:  # pragma: no cover - defensive
            self._send_json({"error": str(exc)}, status=500)

    def _client_ip(self) -> str:
        real_ip = _header_text(self.headers.get("X-Real-IP", ""), 64)
        if real_ip:
            return real_ip
        forwarded = self.headers.get("X-Forwarded-For", "").split(",", 1)[0].strip()
        if forwarded:
            return _header_text(forwarded, 64)
        try:
            return str(self.client_address[0])[:64]
        except (IndexError, TypeError):
            return ""

    def _app_meta(self, body: dict | None = None) -> dict:
        body = body or {}
        device = _header_text(self.headers.get("X-Hlog2-Device", ""), 64)
        if not device:
            device = _header_text(body.get("deviceId", ""), 64)
        return {
            "source": "app",
            "device": _public_metadata(device, 64, r"A-Za-z0-9._:\-") or "unknown",
            "deviceModel": _public_metadata(
                self.headers.get("X-Hlog2-Device-Model", ""),
                120,
                r"A-Za-z0-9 ._()+\-",
            ),
            "android": _public_metadata(
                self.headers.get("X-Hlog2-Android", ""),
                64,
                r"A-Za-z0-9._\-",
            ),
            "appVersion": _public_metadata(
                self.headers.get("X-Hlog2-App-Version", ""),
                32,
                r"A-Za-z0-9._/\-",
            ),
            "ip": self._client_ip(),
            "requestId": _public_metadata(
                body.get("requestId", ""), 80, r"A-Za-z0-9._:\-"
            ),
        }

    def do_POST(self) -> None:  # noqa: N802 - base API
        parsed = urlparse(self.path)
        try:
            if parsed.path == "/api/upload":
                self._handle_upload(parsed)
                return
            body = self._read_json()
            if parsed.path == "/api/label":
                index = int(body.get("i", -1))
                status = str(body.get("status", ""))
                text = str(body.get("callsign", ""))
                language = _language(body.get("language"), DEFAULT_LANGUAGE)
                self._send_json(
                    self.server.state.save(
                        index,
                        status,
                        text,
                        language,
                        {
                            "source": "web",
                            "ip": self._client_ip(),
                        },
                    )
                )
                return
            if parsed.path == "/api/app/label":
                try:
                    cid = int(body.get("clipId", body.get("id")))
                except (TypeError, ValueError) as exc:
                    raise ValueError("неверный номер клипа") from exc
                index = self.server.state.index_of.get(cid)
                if index is None:
                    raise ValueError("неверный номер клипа")
                status = str(body.get("status", ""))
                text = str(body.get("callsign", ""))
                language = _language(body.get("language"), DEFAULT_LANGUAGE)
                self._send_json(
                    self.server.state.save(
                        index,
                        status,
                        text,
                        language,
                        self._app_meta(body),
                    )
                )
                return
            if parsed.path == "/api/parse":
                language = _language(body.get("language"), DEFAULT_LANGUAGE)
                try:
                    callsigns, tokens = vocab.parse_labels(str(body.get("text", "")))
                    self._send_json(
                        {
                            "ok": True,
                            "callsign": ",".join(callsigns),
                            "callsigns": callsigns,
                            "tokens": tokens,
                            "language": language,
                        }
                    )
                except vocab.LabelError as exc:
                    self._send_json(
                        {
                            "ok": False,
                            "error": _localize_label_error(str(exc), language),
                        }
                    )
                return
            self.send_error(404)
        except vocab.LabelError as exc:
            self._send_json({"error": str(exc)}, status=400)
        except (ValueError, TypeError) as exc:
            self._send_json({"error": str(exc)}, status=400)
        except (BrokenPipeError, ConnectionResetError):
            pass
        except Exception as exc:  # pragma: no cover - defensive
            self._send_json({"error": str(exc)}, status=500)

    def _read_json(self) -> dict:
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0:
            return {}
        if length > 1_000_000:
            raise ValueError("слишком большой запрос")
        data = self.rfile.read(length)
        try:
            value = json.loads(data.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise ValueError("некорректный JSON") from exc
        return value if isinstance(value, dict) else {}

    def _handle_upload(self, parsed) -> None:
        query = parse_qs(parsed.query)
        name = _upload_name(query.get("name", [""])[0] or "")
        try:
            language = _optional_language(
                query.get("language", [""])[0]
                or self.headers.get("X-Hlog2-Language", "")
            )
        except ValueError as exc:
            self.close_connection = True
            self._send_json({"error": str(exc)}, status=400)
            return
        recorder_callsign = _optional_recorder_callsign(
            query.get("recorderCallsign", [""])[0]
            or self.headers.get("X-Hlog2-Recorder-Callsign", "")
        )
        if name is None or vocab.is_offensive(name):
            self.close_connection = True
            self._send_json(
                {"error": "поддерживается только WAV (16 кГц моно PCM16)"},
                status=400,
            )
            return

        content_type = (self.headers.get("Content-Type") or "").split(";", 1)[0].strip().lower()
        if content_type not in _UPLOAD_CONTENT_TYPES:
            self.close_connection = True
            self._send_json(
                {"error": "поддерживается только WAV (Content-Type: audio/wav)"},
                status=400,
            )
            return

        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0:
            self.close_connection = True
            self._send_json({"error": "пустой файл"}, status=400)
            return
        if length > MAX_UPLOAD_BYTES:
            self.close_connection = True
            self._send_json(
                {
                    "error": (
                        f"файл больше {MAX_UPLOAD_BYTES // (1024 * 1024)} МБ"
                    )
                },
                status=413,
            )
            return

        workdir = Path(tempfile.mkdtemp(prefix="hlog2-upload-"))
        try:
            target = workdir / name
            remaining = length
            with target.open("wb") as destination:
                while remaining > 0:
                    chunk = self.rfile.read(min(UPLOAD_CHUNK, remaining))
                    if not chunk:
                        raise ValueError("неполная загрузка")
                    destination.write(chunk)
                    remaining -= len(chunk)
            if not _looks_like_wav(target):
                self._send_json({"error": "файл не является WAV"}, status=400)
                return
            try:
                wavlib.inspect_mono_pcm16(target)
            except wavlib.WavError as exc:
                self._send_json({"error": f"неподходящий WAV: {exc}"}, status=400)
                return
            sidecar = {}
            if language is not None:
                sidecar["language"] = language
            if recorder_callsign:
                sidecar["recorderCallsign"] = recorder_callsign
            if sidecar:
                target.with_suffix(".json").write_text(
                    json.dumps(sidecar),
                    encoding="utf-8",
                )
            result = self.server.state.add_upload(target)
            self._send_json({"ok": True, **result})
        except (ValueError, OSError) as exc:
            self._send_json({"error": str(exc)}, status=400)
        finally:
            shutil.rmtree(workdir, ignore_errors=True)

    def _send_json(self, payload: dict, status: int = 200) -> None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _send_file(self, path: Path, content_type: str) -> None:
        data = path.read_bytes()
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _send_clip(self, cid: int) -> None:
        state: LabelerState = self.server.state
        candidate = state.by_id.get(cid)
        if candidate is None:
            self.send_error(404)
            return
        path = state.dataset / str(candidate.get("clip", ""))
        if not path.exists():
            self.send_error(404)
            return
        data = path.read_bytes()
        total = len(data)
        content_type = "audio/wav"
        range_header = self.headers.get("Range")
        if range_header:
            match = re.fullmatch(r"bytes=(\d*)-(\d*)", range_header.strip())
            if match:
                start = int(match.group(1)) if match.group(1) else 0
                end = int(match.group(2)) if match.group(2) else total - 1
                start = max(0, min(start, total - 1))
                end = max(start, min(end, total - 1))
                chunk = data[start:end + 1]
                self.send_response(206)
                self.send_header("Content-Type", content_type)
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Range", f"bytes {start}-{end}/{total}")
                self.send_header("Content-Length", str(len(chunk)))
                self.end_headers()
                self.wfile.write(chunk)
                return
        self.send_response(200)
        self.send_header("Content-Type", content_type)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(total))
        self.end_headers()
        self.wfile.write(data)


def create_server(
    dataset: Path, host: str = "127.0.0.1", port: int = 8765
) -> LabelerServer:
    dataset = dataset.expanduser().resolve()
    dataset.mkdir(parents=True, exist_ok=True)
    prepare.ensure_layout(dataset)
    state = LabelerState(dataset)
    return LabelerServer((host, port), state)


def serve(dataset: Path, host: str = "127.0.0.1", port: int = 8765, open_browser: bool = True) -> None:
    server = create_server(dataset, host, port)
    state = server.state
    display_host = "127.0.0.1" if host in ("0.0.0.0", "::") else host
    url = f"http://{display_host}:{port}/"
    counts = state.counts()
    print(f"Разметчик: {url}")
    print(
        f"Клипов: {counts['total']}, обработано: {counts['processed']}, "
        f"осталось: {counts['remaining']}"
    )
    if counts["total"] == 0:
        print("Клипов пока нет — загрузите WAV прямо на странице.")
    print("Ctrl+C — остановить.")
    if open_browser:
        threading.Timer(0.4, lambda: webbrowser.open(url)).start()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nОстановлено.")
    finally:
        server.server_close()
