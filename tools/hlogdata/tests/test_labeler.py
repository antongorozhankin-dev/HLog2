from __future__ import annotations

import json
import tempfile
import threading
import unittest
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from array import array
from pathlib import Path
from tempfile import TemporaryDirectory

from tools.hlogdata import labeler, prepare, wavlib


def make_clip(samples: int = 3200, amplitude: int = 7000) -> array:
    return array("h", [amplitude if i % 2 else -amplitude for i in range(samples)])


def tone_clip(seconds: float = 2.0, amplitude: int = 9000) -> array:
    samples = array("h")
    burst = int(wavlib.SAMPLE_RATE * 0.6)
    gap = int(wavlib.SAMPLE_RATE * 0.4)
    samples.extend([amplitude] * burst)
    samples.extend([0] * gap)
    samples.extend([-amplitude] * burst)
    tail = max(0, int(wavlib.SAMPLE_RATE * seconds) - len(samples))
    samples.extend([0] * tail)
    return samples


def wav_bytes(samples: array) -> bytes:
    with TemporaryDirectory() as tmp:
        path = Path(tmp) / "upload.wav"
        wavlib.write_mono_pcm16(path, samples)
        return path.read_bytes()


class LabelerServerTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = TemporaryDirectory()
        self.dataset = Path(self._tmp.name) / "dataset"
        prepare.ensure_layout(self.dataset)
        rows = []
        for cid in (1, 2):
            name = f"{cid:06d}.wav"
            wavlib.write_mono_pcm16(self.dataset / prepare.CLIPS_DIR / name, make_clip())
            rows.append(
                {
                    "id": cid,
                    "clip": f"{prepare.CLIPS_DIR}/{name}",
                    "source": f"{prepare.AUDIO_DIR}/part{cid}.wav",
                    "startMs": 1000 * cid,
                    "endMs": 1000 * cid + 200,
                    "durationMs": 200,
                    "clipStartUtcMs": 1_766_000_000_000 + cid,
                    "deviceModel": "Pixel",
                    "recorderCallsign": "R2ZJT",
                }
            )
        prepare.write_jsonl_atomic(self.dataset / prepare.CANDIDATES_FILE, rows)

        self.state = labeler.LabelerState(self.dataset)
        self.server = labeler.LabelerServer(("127.0.0.1", 0), self.state)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        host, port = self.server.server_address[:2]
        self.base = f"http://{host}:{port}"

    def tearDown(self) -> None:
        self.server.shutdown()
        self.server.server_close()
        self._tmp.cleanup()

    def _get(self, path: str, headers: dict | None = None) -> tuple[int, bytes, dict]:
        request = urllib.request.Request(self.base + path, headers=headers or {})
        with urllib.request.urlopen(request, timeout=5) as response:
            return response.status, response.read(), dict(response.headers)

    def _post(
        self, path: str, payload: dict, headers: dict | None = None
    ) -> tuple[int, dict]:
        request_headers = {"Content-Type": "application/json"}
        if headers:
            request_headers.update(headers)
        request = urllib.request.Request(
            self.base + path,
            data=json.dumps(payload).encode("utf-8"),
            headers=request_headers,
            method="POST",
        )
        try:
            with urllib.request.urlopen(request, timeout=5) as response:
                return response.status, json.loads(response.read())
        except urllib.error.HTTPError as exc:
            return exc.code, json.loads(exc.read())

    def _upload(
        self,
        name: str,
        data: bytes,
        content_type: str = "audio/wav",
        language: str | None = None,
        recorder_callsign: str | None = None,
    ) -> tuple[int, dict]:
        query = {"name": name}
        if language is not None:
            query["language"] = language
        if recorder_callsign is not None:
            query["recorderCallsign"] = recorder_callsign
        request = urllib.request.Request(
            self.base + "/api/upload?" + urllib.parse.urlencode(query),
            data=data,
            headers={"Content-Type": content_type},
            method="POST",
        )
        try:
            with urllib.request.urlopen(request, timeout=30) as response:
                return response.status, json.loads(response.read())
        except urllib.error.HTTPError as exc:
            return exc.code, json.loads(exc.read())

    def test_serves_ui(self) -> None:
        status, body, headers = self._get("/")
        self.assertEqual(status, 200)
        page = body.decode("utf-8")
        self.assertIn("разметка", page)
        self.assertIn("Если не уверены — не жмите ничего", page)
        self.assertNotIn("Подсказка текущей модели", page)
        self.assertNotIn('id="modelHint"', page)
        self.assertNotIn('id="modelHintCopy"', page)
        self.assertIn('id="langTrack"', page)
        self.assertIn("EN — English", page)
        self.assertIn("callsign labeling", page)
        self.assertTrue(headers["Content-Type"].startswith("text/html"))

    def test_state_contains_waveform(self) -> None:
        status, body, _ = self._get("/api/state?i=0")
        self.assertEqual(status, 200)
        payload = json.loads(body)
        self.assertEqual(payload["i"], 0)
        self.assertEqual(payload["clip"]["id"], 1)
        self.assertEqual(payload["clip"]["recorderCallsign"], "R2ZJT")
        self.assertTrue(payload["clip"]["waveform"])
        self.assertEqual(payload["counts"]["total"], 2)
        self.assertEqual(payload["counts"]["remaining"], 2)
        self.assertEqual(payload["counts"]["durationMs"], 400)
        self.assertEqual(payload["counts"]["labeledDurationMs"], 0)

    def test_hints_are_not_exposed_or_saved(self) -> None:
        prepare.write_jsonl_atomic(
            self.dataset / "hints.jsonl",
            [
                {
                    "id": 1,
                    "callsign": "R2ZIH",
                    "callsigns": ["R2ZIH"],
                    "raw": "R2ZIHX",
                    "confidence": 0.75,
                },
            ],
        )
        self.state.reload()

        _, body, _ = self._get("/api/state?i=0")
        clip = json.loads(body)["clip"]
        self.assertNotIn("hint", clip)

        _, body, _ = self._get("/api/app/next", {"X-Hlog2-Device": "dev-hint"})
        self.assertNotIn("hint", json.loads(body)["clip"])

        self._post(
            "/api/label", {"i": 0, "status": "labeled", "callsign": "UT7FA"}
        )
        rows = prepare.read_jsonl(self.dataset / prepare.MANIFEST_FILE)
        self.assertEqual(rows[0]["callsign"], "UT7FA")
        self.assertNotIn("hint", rows[0])
        self.assertNotIn("modelSuggestion", rows[0])
        self.assertNotIn("R2ZIH", json.dumps(rows[0], ensure_ascii=False))

    def test_save_label_tracks_language(self) -> None:
        status, payload = self._post(
            "/api/label",
            {"i": 0, "status": "labeled", "callsign": "R2ZIH", "language": "en"},
        )
        self.assertEqual(status, 200)
        self.assertEqual(payload["language"], "en")
        rows = prepare.read_jsonl(self.dataset / prepare.MANIFEST_FILE)
        self.assertEqual(rows[0]["language"], "en")

        _, body, _ = self._get("/api/state?i=0")
        self.assertEqual(json.loads(body)["clip"]["language"], "en")

        status, payload = self._post(
            "/api/label",
            {"i": 0, "status": "noise", "language": "de"},
        )
        self.assertEqual(status, 400)
        self.assertIn("язык", payload["error"])

    def test_parse_error_in_english_track(self) -> None:
        status, payload = self._post(
            "/api/parse",
            {"text": "непонятно", "language": "en"},
        )
        self.assertEqual(status, 200)
        self.assertFalse(payload["ok"])
        self.assertEqual(payload["error"], 'unknown word "непонятно"')

    def test_state_clamps_index(self) -> None:
        _, body, _ = self._get("/api/state?i=99")
        self.assertEqual(json.loads(body)["i"], 1)

    def test_clip_served_with_ranges(self) -> None:
        status, body, headers = self._get("/clip/1.wav")
        self.assertEqual(status, 200)
        self.assertEqual(headers["Accept-Ranges"], "bytes")
        self.assertGreater(len(body), 44)

        request = urllib.request.Request(
            self.base + "/clip/1.wav", headers={"Range": "bytes=0-9"}
        )
        with urllib.request.urlopen(request, timeout=5) as response:
            self.assertEqual(response.status, 206)
            self.assertEqual(len(response.read()), 10)
            self.assertTrue(response.headers["Content-Range"].startswith("bytes 0-9/"))

    def test_missing_clip(self) -> None:
        with self.assertRaises(urllib.error.HTTPError) as ctx:
            self._get("/clip/999.wav")
        self.assertEqual(ctx.exception.code, 404)

    def test_parse_endpoint(self) -> None:
        status, payload = self._post("/api/parse", {"text": "Роман два Зинаида Иван Харитон"})
        self.assertEqual(status, 200)
        self.assertEqual(payload["callsign"], "R2ZIH")
        self.assertEqual(payload["tokens"], list("R2ZIH"))

        status, payload = self._post("/api/parse", {"text": "непонятно"})
        self.assertEqual(status, 200)
        self.assertFalse(payload["ok"])

    def test_save_label_writes_manifest(self) -> None:
        status, payload = self._post(
            "/api/label", {"i": 0, "status": "labeled", "callsign": "r2zih"}
        )
        self.assertEqual(status, 200)
        self.assertEqual(payload["callsign"], "R2ZIH")
        self.assertEqual(payload["counts"]["labeled"], 1)
        self.assertEqual(payload["counts"]["durationMs"], 400)
        self.assertEqual(payload["counts"]["labeledDurationMs"], 200)
        self.assertEqual(payload["nextIndex"], 1)
        self.assertEqual(payload["language"], "ru")

        rows = prepare.read_jsonl(self.dataset / prepare.MANIFEST_FILE)
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["tokens"], list("R2ZIH"))
        self.assertEqual(rows[0]["language"], "ru")
        self.assertEqual(rows[0]["recorderCallsign"], "R2ZJT")
        self.assertEqual(rows[0]["source"], f"{prepare.AUDIO_DIR}/part1.wav")
        self.assertIn("labeledAt", rows[0])

    def test_save_noise_and_skip(self) -> None:
        self._post("/api/label", {"i": 0, "status": "noise", "callsign": ""})
        self._post("/api/label", {"i": 1, "status": "skip", "callsign": "ignored"})
        rows = prepare.read_jsonl(self.dataset / prepare.MANIFEST_FILE)
        self.assertEqual([row["status"] for row in rows], ["noise", "skip"])
        self.assertEqual(rows[0]["tokens"], [])
        self.assertEqual(rows[1]["callsign"], "")

        _, body, _ = self._get("/api/state")
        counts = json.loads(body)["counts"]
        self.assertEqual(counts["remaining"], 0)
        self.assertEqual(counts["processed"], 2)

    def test_save_multiple_callsigns(self) -> None:
        status, payload = self._post(
            "/api/label",
            {
                "i": 0,
                "status": "labeled",
                "callsign": "UA3ABC, Роман два Зинаида Иван Харитон",
            },
        )
        self.assertEqual(status, 200)
        self.assertEqual(payload["callsigns"], ["UA3ABC", "R2ZIH"])
        self.assertEqual(payload["callsign"], "UA3ABC,R2ZIH")
        self.assertEqual(payload["tokens"], list("UA3ABCR2ZIH"))

        rows = prepare.read_jsonl(self.dataset / prepare.MANIFEST_FILE)
        self.assertEqual(rows[0]["callsigns"], ["UA3ABC", "R2ZIH"])
        self.assertEqual(rows[0]["tokens"], list("UA3ABCR2ZIH"))

    def test_parse_multiple_callsigns(self) -> None:
        status, payload = self._post(
            "/api/parse", {"text": "UA3ABC; Romeo Two Zulu India Hotel"}
        )
        self.assertEqual(status, 200)
        self.assertEqual(payload["callsigns"], ["UA3ABC", "R2ZIH"])
        self.assertEqual(payload["callsign"], "UA3ABC,R2ZIH")

    def test_save_requires_callsign(self) -> None:
        status, payload = self._post(
            "/api/label", {"i": 0, "status": "labeled", "callsign": ""}
        )
        self.assertEqual(status, 400)
        self.assertIn("позывной", payload["error"])
        self.assertEqual(prepare.read_jsonl(self.dataset / prepare.MANIFEST_FILE), [])

    def test_save_rejects_profanity_and_arbitrary_text(self) -> None:
        for bad in ("хуй", "XYU", "H1UI", "привет", "hello world", "R2@ZIH"):
            status, payload = self._post(
                "/api/label", {"i": 0, "status": "labeled", "callsign": bad}
            )
            self.assertEqual(status, 400, bad)
            self.assertTrue(payload["error"], bad)
        self.assertEqual(prepare.read_jsonl(self.dataset / prepare.MANIFEST_FILE), [])
        self.assertEqual(
            prepare.read_jsonl(self.dataset / labeler.HISTORY_FILE), []
        )

    def test_save_rejects_valid_looking_multi_callsign_overflow(self) -> None:
        status, payload = self._post(
            "/api/label",
            {
                "i": 0,
                "status": "labeled",
                "callsign": "R2ZIH, UA3ABC, UT7FA, UR5FT, R1AN",
            },
        )
        self.assertEqual(status, 400)
        self.assertIn("позывных", payload["error"])
        self.assertEqual(prepare.read_jsonl(self.dataset / prepare.MANIFEST_FILE), [])

    def test_parse_rejects_profanity_in_english(self) -> None:
        status, payload = self._post(
            "/api/parse", {"text": "хуй", "language": "en"}
        )
        self.assertEqual(status, 200)
        self.assertFalse(payload["ok"])
        self.assertTrue(payload["error"])

    def test_save_unknown_status(self) -> None:
        status, _ = self._post("/api/label", {"i": 0, "status": "wat", "callsign": "R2ZIH"})
        self.assertEqual(status, 400)

    def test_save_bad_index(self) -> None:
        status, _ = self._post("/api/label", {"i": 42, "status": "noise"})
        self.assertEqual(status, 400)

    def test_label_is_overwritten(self) -> None:
        self._post("/api/label", {"i": 0, "status": "noise"})
        self._post("/api/label", {"i": 0, "status": "labeled", "callsign": "U1ABC"})
        rows = prepare.read_jsonl(self.dataset / prepare.MANIFEST_FILE)
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["callsign"], "U1ABC")

    def test_recent_and_progress(self) -> None:
        self._post("/api/label", {"i": 0, "status": "labeled", "callsign": "R2ZIH"})
        _, body, _ = self._get("/api/state?i=1")
        payload = json.loads(body)
        self.assertEqual(payload["recent"][0]["callsign"], "R2ZIH")
        self.assertEqual(payload["recent"][0]["i"], 0)
        self.assertEqual(payload["clip"]["id"], 2)

    def test_upload_wav_adds_clip(self) -> None:
        name = "s_20261213T120000Z_r_2000ms_test.wav"
        status, payload = self._upload(name, wav_bytes(tone_clip()))
        self.assertEqual(status, 200)
        self.assertTrue(payload["ok"])
        self.assertEqual(payload["imported"], 1)
        self.assertEqual(payload["clips"], 1)
        self.assertEqual(payload["total"], 3)
        self.assertTrue((self.dataset / prepare.AUDIO_DIR / name).exists())

        _, body, _ = self._get("/api/state?i=2")
        state = json.loads(body)
        self.assertEqual(state["counts"]["total"], 3)
        self.assertEqual(state["clip"]["source"], name)
        self.assertTrue(state["clip"]["waveform"])

    def test_upload_with_language_marks_source(self) -> None:
        name = "s_20261213T125000Z_r_2000ms_test.wav"
        status, payload = self._upload(
            name,
            wav_bytes(tone_clip()),
            language="en",
        )
        self.assertEqual(status, 200)
        self.assertTrue(payload["ok"])
        sidecar = self.dataset / prepare.AUDIO_DIR / name.replace(".wav", ".json")
        self.assertTrue(sidecar.exists())
        self.assertEqual(
            json.loads(sidecar.read_text(encoding="utf-8"))["language"],
            "en",
        )
        _, body, _ = self._get("/api/state?i=2")
        self.assertEqual(json.loads(body)["clip"]["language"], "en")

    def test_upload_with_recorder_callsign_marks_source(self) -> None:
        name = "s_20261213T125200Z_r_2000ms_test.wav"
        status, payload = self._upload(
            name,
            wav_bytes(tone_clip()),
            language="ru",
            recorder_callsign=" R2ZJT ",
        )
        self.assertEqual(status, 200)
        self.assertTrue(payload["ok"])
        sidecar = self.dataset / prepare.AUDIO_DIR / name.replace(".wav", ".json")
        self.assertTrue(sidecar.exists())
        sidecar_data = json.loads(sidecar.read_text(encoding="utf-8"))
        self.assertEqual(sidecar_data["language"], "ru")
        self.assertEqual(sidecar_data["recorderCallsign"], "R2ZJT")
        _, body, _ = self._get("/api/state?i=2")
        self.assertEqual(json.loads(body)["clip"]["recorderCallsign"], "R2ZJT")
        candidates = prepare.read_jsonl(self.dataset / prepare.CANDIDATES_FILE)
        self.assertEqual(candidates[-1]["recorderCallsign"], "R2ZJT")

    def test_upload_drops_invalid_recorder_callsign(self) -> None:
        name = "s_20261213T125100Z_r_2000ms_test.wav"
        status, payload = self._upload(
            name,
            wav_bytes(tone_clip()),
            language="ru",
            recorder_callsign="хуй",
        )
        self.assertEqual(status, 200)
        self.assertTrue(payload["ok"])
        sidecar = self.dataset / prepare.AUDIO_DIR / name.replace(".wav", ".json")
        sidecar_data = json.loads(sidecar.read_text(encoding="utf-8"))
        self.assertNotIn("recorderCallsign", sidecar_data)

    def test_upload_rejects_offensive_name(self) -> None:
        status, payload = self._upload("хуй.wav", wav_bytes(tone_clip()))
        self.assertEqual(status, 400)
        self.assertIn("WAV", payload["error"])

    def test_upload_rejects_unknown_language(self) -> None:
        name = "s_20261213T125500Z_r_2000ms_test.wav"
        status, payload = self._upload(
            name,
            wav_bytes(tone_clip()),
            language="de",
        )
        self.assertEqual(status, 400)
        self.assertIn("язык", payload["error"])
        self.assertFalse((self.dataset / prepare.AUDIO_DIR / name).exists())

    def test_upload_rejects_zip(self) -> None:
        name = "s_20261213T130000Z_r_2000ms_pixel.wav"
        with TemporaryDirectory() as tmp:
            archive = Path(tmp) / "app-export.zip"
            with zipfile.ZipFile(archive, "w") as bundle:
                bundle.writestr(name, wav_bytes(tone_clip()))
            data = archive.read_bytes()

        status, payload = self._upload("app-export.zip", data)
        self.assertEqual(status, 400)
        self.assertIn("WAV", payload["error"])
        self.assertEqual(len(prepare.read_jsonl(self.dataset / prepare.CANDIDATES_FILE)), 2)
        self.assertFalse((self.dataset / prepare.AUDIO_DIR / name).exists())

    def test_upload_rejects_wrong_content_type(self) -> None:
        name = "s_20261213T130000Z_r_2000ms_pixel.wav"
        status, payload = self._upload(
            name,
            wav_bytes(tone_clip()),
            content_type="application/zip",
        )
        self.assertEqual(status, 400)
        self.assertIn("WAV", payload["error"])
        rows = prepare.read_jsonl(self.dataset / prepare.INDEX_FILE)
        self.assertEqual(rows, [])
        self.assertEqual(len(prepare.read_jsonl(self.dataset / prepare.CANDIDATES_FILE)), 2)

    def test_upload_rejects_fake_wav(self) -> None:
        status, payload = self._upload("notes.wav", b"not a wav file")
        self.assertEqual(status, 400)
        self.assertIn("WAV", payload["error"])
        rows = prepare.read_jsonl(self.dataset / prepare.INDEX_FILE)
        self.assertEqual(rows, [])
        self.assertFalse((self.dataset / prepare.AUDIO_DIR / "notes.wav").exists())

    def test_upload_rejects_wrong_format_wav(self) -> None:
        with TemporaryDirectory() as tmp:
            path = Path(tmp) / "s_20261213T133000Z_r_2000ms_pixel.wav"
            wavlib.write_mono_pcm16(path, tone_clip(), rate=8000)
            data = path.read_bytes()
        status, payload = self._upload("s_20261213T133000Z_r_2000ms_pixel.wav", data)
        self.assertEqual(status, 400)
        self.assertIn("WAV", payload["error"])
        self.assertEqual(prepare.read_jsonl(self.dataset / prepare.INDEX_FILE), [])
        self.assertEqual(len(prepare.read_jsonl(self.dataset / prepare.CANDIDATES_FILE)), 2)

    def test_upload_rejects_unsafe_name(self) -> None:
        data = wav_bytes(tone_clip())
        for bad in ("../evil.wav", "dir/evil.wav", ".hidden.wav", "notes.txt"):
            status, payload = self._upload(bad, data)
            self.assertEqual(status, 400, bad)
            self.assertIn("WAV", payload["error"])
        rows = prepare.read_jsonl(self.dataset / prepare.INDEX_FILE)
        self.assertEqual(rows, [])
        self.assertFalse((self.dataset / prepare.AUDIO_DIR / "evil.wav").exists())

    def test_upload_duplicate_is_counted(self) -> None:
        name = "s_20261213T140000Z_r_2000ms_test.wav"
        data = wav_bytes(tone_clip())
        status, first = self._upload(name, data)
        self.assertEqual(status, 200)
        self.assertEqual(first["imported"], 1)

        status, second = self._upload(name, data)
        self.assertEqual(status, 200)
        self.assertEqual(second["imported"], 0)
        self.assertEqual(second["duplicates"], 1)
        self.assertEqual(second["clips"], 0)
        self.assertEqual(second["total"], first["total"])

    def test_upload_rejects_foreign_file(self) -> None:
        status, payload = self._upload("notes.txt", b"hello")
        self.assertEqual(status, 400)
        self.assertIn("WAV", payload["error"])


    def test_app_next_leases_clips_between_devices(self) -> None:
        status, body, _ = self._get(
            "/api/app/next", {"X-Hlog2-Device": "device-a"}
        )
        self.assertEqual(status, 200)
        payload = json.loads(body)
        self.assertEqual(payload["clip"]["id"], 1)
        self.assertEqual(payload["counts"]["remaining"], 2)
        self.assertTrue(payload["clip"]["waveform"])
        self.assertNotIn("hint", payload["clip"])

        _, body, _ = self._get(
            "/api/app/next", {"X-Hlog2-Device": "device-b"}
        )
        self.assertEqual(json.loads(body)["clip"]["id"], 2)

    def test_app_next_same_device_keeps_lease(self) -> None:
        _, first, _ = self._get("/api/app/next", {"X-Hlog2-Device": "device-a"})
        _, second, _ = self._get("/api/app/next", {"X-Hlog2-Device": "device-a"})
        self.assertEqual(
            json.loads(first)["clip"]["id"], json.loads(second)["clip"]["id"]
        )

    def test_app_next_busy_when_all_leased(self) -> None:
        self._get("/api/app/next", {"X-Hlog2-Device": "device-a"})
        self._get("/api/app/next", {"X-Hlog2-Device": "device-b"})
        status, body, _ = self._get(
            "/api/app/next", {"X-Hlog2-Device": "device-c"}
        )
        self.assertEqual(status, 200)
        payload = json.loads(body)
        self.assertIsNone(payload["clip"])
        self.assertTrue(payload["busy"])

    def test_app_next_none_when_all_labeled(self) -> None:
        self._post(
            "/api/app/label",
            {"clipId": 1, "status": "noise", "callsign": "", "language": "ru"},
            {"X-Hlog2-Device": "device-a"},
        )
        self._post(
            "/api/app/label",
            {"clipId": 2, "status": "noise", "callsign": "", "language": "ru"},
            {"X-Hlog2-Device": "device-a"},
        )
        _, body, _ = self._get("/api/app/next", {"X-Hlog2-Device": "device-a"})
        payload = json.loads(body)
        self.assertIsNone(payload["clip"])
        self.assertFalse(payload["busy"])
        self.assertEqual(payload["counts"]["remaining"], 0)

    def test_app_label_saves_and_writes_audit_event(self) -> None:
        headers = {
            "X-Hlog2-Device": "install-uuid-1",
            "X-Hlog2-Device-Model": "Xiaomi 22101316UCP",
            "X-Hlog2-Android": "14",
            "X-Hlog2-App-Version": "0.8.12/28",
            "X-Real-IP": "203.0.113.5",
        }
        status, payload = self._post(
            "/api/app/label",
            {
                "clipId": 1,
                "status": "labeled",
                "callsign": "R2ZIH",
                "language": "ru",
                "requestId": "req-1",
            },
            headers,
        )
        self.assertEqual(status, 200)
        self.assertTrue(payload["ok"])
        self.assertEqual(payload["clipId"], 1)
        self.assertEqual(payload["callsign"], "R2ZIH")
        self.assertFalse(payload["replaced"])
        self.assertEqual(payload["counts"]["labeled"], 1)

        rows = prepare.read_jsonl(self.dataset / prepare.MANIFEST_FILE)
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["id"], 1)
        self.assertEqual(rows[0]["callsign"], "R2ZIH")
        self.assertEqual(rows[0]["tokens"], list("R2ZIH"))

        history = prepare.read_jsonl(self.dataset / labeler.HISTORY_FILE)
        self.assertEqual(len(history), 1)
        event = history[0]
        self.assertEqual(event["source"], "app")
        self.assertEqual(event["id"], 1)
        self.assertEqual(event["device"], "install-uuid-1")
        self.assertEqual(event["deviceModel"], "Xiaomi 22101316UCP")
        self.assertEqual(event["android"], "14")
        self.assertEqual(event["appVersion"], "0.8.12/28")
        self.assertEqual(event["ip"], "203.0.113.5")
        self.assertEqual(event["requestId"], "req-1")
        self.assertIsNone(event["previous"])
        self.assertEqual(event["row"]["callsign"], "R2ZIH")

    def test_app_relabel_overwrites_and_records_previous(self) -> None:
        headers = {"X-Hlog2-Device": "device-a"}
        self._post(
            "/api/app/label",
            {"clipId": 1, "status": "noise", "callsign": "", "language": "ru"},
            headers,
        )
        status, payload = self._post(
            "/api/app/label",
            {
                "clipId": 1,
                "status": "labeled",
                "callsign": "ua3abc",
                "language": "en",
            },
            headers,
        )
        self.assertEqual(status, 200)
        self.assertTrue(payload["replaced"])
        self.assertEqual(payload["callsign"], "UA3ABC")
        self.assertEqual(payload["counts"]["labeled"], 1)
        self.assertEqual(payload["counts"]["noise"], 0)

        rows = prepare.read_jsonl(self.dataset / prepare.MANIFEST_FILE)
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["callsign"], "UA3ABC")
        self.assertEqual(rows[0]["language"], "en")

        history = prepare.read_jsonl(self.dataset / labeler.HISTORY_FILE)
        self.assertEqual(len(history), 2)
        self.assertEqual(history[1]["previous"]["status"], "noise")
        self.assertEqual(history[1]["row"]["callsign"], "UA3ABC")

    def test_app_label_is_idempotent_by_request_id(self) -> None:
        headers = {"X-Hlog2-Device": "device-a"}
        body = {
            "clipId": 1,
            "status": "labeled",
            "callsign": "R2ZIH",
            "language": "ru",
            "requestId": "same-request",
        }
        first = self._post("/api/app/label", body, headers)
        second = self._post("/api/app/label", body, headers)
        self.assertEqual(first[0], 200)
        self.assertEqual(second[0], 200)
        self.assertEqual(first[1]["callsign"], second[1]["callsign"])
        history = prepare.read_jsonl(self.dataset / labeler.HISTORY_FILE)
        self.assertEqual(len(history), 1)

    def test_app_clip_and_recent_support_relabel(self) -> None:
        headers = {"X-Hlog2-Device": "device-a"}
        self._post(
            "/api/app/label",
            {
                "clipId": 1,
                "status": "labeled",
                "callsign": "R2ZIH",
                "language": "ru",
            },
            headers,
        )
        status, body, _ = self._get("/api/app/clip?id=1", headers)
        self.assertEqual(status, 200)
        clip = json.loads(body)["clip"]
        self.assertEqual(clip["id"], 1)
        self.assertEqual(clip["callsign"], "R2ZIH")
        self.assertEqual(clip["status"], "labeled")
        self.assertTrue(clip["waveform"])

        status, body, _ = self._get("/api/app/recent?limit=5", headers)
        self.assertEqual(status, 200)
        recent = json.loads(body)["recent"]
        self.assertEqual(recent[0]["id"], 1)
        self.assertEqual(recent[0]["callsign"], "R2ZIH")

    def test_app_unknown_clip_rejected(self) -> None:
        status, payload = self._post(
            "/api/app/label",
            {"clipId": 42, "status": "noise"},
            {"X-Hlog2-Device": "device-a"},
        )
        self.assertEqual(status, 400)
        self.assertIn("клип", payload["error"])

        with self.assertRaises(urllib.error.HTTPError) as ctx:
            self._get("/api/app/clip?id=42")
        self.assertEqual(ctx.exception.code, 400)

    def test_app_label_rejects_invalid_callsign_and_status(self) -> None:
        headers = {"X-Hlog2-Device": "device-a"}
        status, payload = self._post(
            "/api/app/label",
            {"clipId": 1, "status": "labeled", "callsign": ""},
            headers,
        )
        self.assertEqual(status, 400)
        self.assertIn("позывн", payload["error"])

        for bad in ("хуй", "R2XYU", "some arbitrary text"):
            status, payload = self._post(
                "/api/app/label",
                {
                    "clipId": 1,
                    "status": "labeled",
                    "callsign": bad,
                    "language": "en",
                },
                headers,
            )
            self.assertEqual(status, 400, bad)
            self.assertTrue(payload["error"], bad)

        status, _ = self._post(
            "/api/app/label",
            {"clipId": 1, "status": "unknown"},
            headers,
        )
        self.assertEqual(status, 400)

        self.assertEqual(
            prepare.read_jsonl(self.dataset / prepare.MANIFEST_FILE), []
        )
        self.assertEqual(
            prepare.read_jsonl(self.dataset / labeler.HISTORY_FILE), []
        )

    def test_web_save_writes_audit_event(self) -> None:
        self._post("/api/label", {"i": 0, "status": "noise"})
        history = prepare.read_jsonl(self.dataset / labeler.HISTORY_FILE)
        self.assertEqual(len(history), 1)
        self.assertEqual(history[0]["source"], "web")
        self.assertEqual(history[0]["id"], 1)


class EmptyDatasetTest(unittest.TestCase):
    def test_server_starts_without_clips(self) -> None:
        with TemporaryDirectory() as tmp:
            server = labeler.create_server(Path(tmp) / "dataset", port=0)
            try:
                self.assertEqual(server.state.total, 0)
                payload = server.state.state_payload(None)
                self.assertIsNone(payload["clip"])
                self.assertEqual(payload["counts"]["total"], 0)
            finally:
                server.server_close()

    def test_add_upload_creates_first_clip(self) -> None:
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            state = labeler.LabelerState(root / "dataset")
            self.assertEqual(state.total, 0)
            source = root / "s_20261213T150000Z_r_2000ms_test.wav"
            wavlib.write_mono_pcm16(source, tone_clip())
            result = state.add_upload(source)
            self.assertEqual(result["imported"], 1)
            self.assertEqual(result["clips"], 1)
            self.assertEqual(state.total, 1)
            self.assertEqual(state.state_payload(None)["clip"]["source"], source.name)


if __name__ == "__main__":
    unittest.main()
