from __future__ import annotations

import unittest

from tools.hlogdata import vad


def levels(segments: list[tuple[float, int]], total_frames: int) -> list[float]:
    """Builds a level track: ``(dB, frame_count)`` chunks padded to total."""
    track: list[float] = []
    for value, count in segments:
        track.extend([value] * count)
    if len(track) < total_frames:
        track.extend([-90.0] * (total_frames - len(track)))
    return track[:total_frames]


class DetectSegmentsTest(unittest.TestCase):
    def test_empty_input(self) -> None:
        self.assertEqual(vad.detect_segments([], total_ms=1000), [])

    def test_silence_only(self) -> None:
        track = levels([(-90.0, 500)], 500)
        self.assertEqual(vad.detect_segments(track, total_ms=10_000), [])

    def test_single_burst(self) -> None:
        # 0.4 s floor, 1 s speech, 2 s floor at 20 ms frames.
        track = levels([(-90.0, 20), (-20.0, 50), (-90.0, 100)], 170)
        clips = vad.detect_segments(track, total_ms=3400)
        self.assertEqual(len(clips), 1)
        start, end = clips[0]
        self.assertLessEqual(start, 400)
        self.assertGreaterEqual(end, 1400)

    def test_short_click_dropped(self) -> None:
        track = levels([(-90.0, 20), (-20.0, 5), (-90.0, 100)], 125)
        self.assertEqual(vad.detect_segments(track, total_ms=2500), [])

    def test_close_bursts_merged(self) -> None:
        track = levels(
            [(-90.0, 10), (-20.0, 30), (-90.0, 10), (-20.0, 30), (-90.0, 60)],
            140,
        )
        clips = vad.detect_segments(track, total_ms=2800, min_gap_ms=600)
        self.assertEqual(len(clips), 1)

    def test_phrase_pause_kept_in_one_clip(self) -> None:
        # Two phrases separated by a 0.7 s pause are still one clip.
        track = levels(
            [(-90.0, 20), (-20.0, 40), (-90.0, 35), (-20.0, 40), (-90.0, 60)],
            195,
        )
        clips = vad.detect_segments(track, total_ms=3900)
        self.assertEqual(len(clips), 1)

    def test_separate_transmissions_stay_split(self) -> None:
        # Two transmissions with a 2 s gap stay separate.
        track = levels(
            [(-90.0, 10), (-20.0, 40), (-90.0, 100), (-20.0, 40), (-90.0, 60)],
            250,
        )
        clips = vad.detect_segments(track, total_ms=5000)
        self.assertEqual(len(clips), 2)

    def test_long_speech_split(self) -> None:
        # Long uninterrupted speech: 1.5 s bursts separated by 0.4 s pauses.
        track = levels([(-90.0, 10)], 10)
        for _ in range(30):
            track.extend([-20.0] * 75)
            track.extend([-90.0] * 20)
        track.extend([-90.0] * 50)
        clips = vad.detect_segments(track, total_ms=len(track) * 20, max_clip_ms=20_000)
        self.assertGreaterEqual(len(clips), 3)
        for start, end in clips:
            self.assertLessEqual(end - start, 20_000)

    def test_adaptive_threshold_ignores_hiss(self) -> None:
        # Loud constant hiss at -45 dB with a real burst at -12 dB.
        track = levels([(-45.0, 400)], 500)
        for index in range(200, 250):
            track[index] = -12.0
        clips = vad.detect_segments(track, total_ms=10_000)
        self.assertEqual(len(clips), 1)

    def test_clips_do_not_overlap(self) -> None:
        track = levels(
            [(-90.0, 10), (-20.0, 40), (-90.0, 5), (-20.0, 40), (-90.0, 200)],
            295,
        )
        clips = vad.detect_segments(track, total_ms=5900)
        for previous, current in zip(clips, clips[1:]):
            self.assertLessEqual(previous[1], current[0])

    def test_respects_total_duration(self) -> None:
        track = levels([(-20.0, 100)], 100)
        for _, end in vad.detect_segments(track, total_ms=2000):
            self.assertLessEqual(end, 2000)

    def test_cut_lands_in_pause(self) -> None:
        # 30 s of speech with short 0.5 s pauses; the 20 s limit must snap to
        # a pause inside the search window instead of cutting blindly.
        track: list[float] = []
        for _ in range(15):
            track.extend([-20.0] * 75)
            track.extend([-90.0] * 25)
        clips = vad.detect_segments(track, total_ms=30_000, max_clip_ms=20_000)
        self.assertEqual(len(clips), 2)
        self.assertLessEqual(clips[0][1], 20_400)
        self.assertGreaterEqual(clips[0][1], 19_000)
        cut_frame = (clips[0][1] - 400) // 20
        self.assertLessEqual(track[cut_frame], -80.0)
        self.assertAlmostEqual(clips[1][0], clips[0][1], delta=1)


if __name__ == "__main__":
    unittest.main()
