import unittest

from tools.qso_pool import MAX_CLIP_SECONDS, MIN_CLIP_SECONDS, plan_cuts


class PlanCutsTest(unittest.TestCase):
    def test_long_audio_splits_evenly_without_silence(self):
        spans = plan_cuts(300.0, [])
        self.assertEqual(len(spans), 3)
        self.assertEqual(spans[0], (0.0, 120.0))
        self.assertEqual(spans[1], (120.0, 240.0))
        self.assertAlmostEqual(spans[2][1], 300.0)

    def test_cut_prefers_silence_near_target(self):
        spans = plan_cuts(300.0, [(100.0, 102.0), (250.0, 252.0)])
        self.assertAlmostEqual(spans[0][1], 101.0)
        self.assertAlmostEqual(spans[1][0], 101.0)

    def test_no_clip_longer_than_two_minutes(self):
        spans = plan_cuts(599.0, [(200.0, 205.0)])
        for start, end in spans:
            self.assertLessEqual(end - start, MAX_CLIP_SECONDS + 1e-9)
            self.assertGreaterEqual(end - start, MIN_CLIP_SECONDS - 1e-9)

    def test_short_tail_is_not_dropped(self):
        spans = plan_cuts(121.0, [])
        self.assertAlmostEqual(spans[-1][1], 121.0)
        self.assertGreaterEqual(spans[-1][1] - spans[-1][0], MIN_CLIP_SECONDS)

    def test_short_recording_is_one_clip(self):
        self.assertEqual(plan_cuts(7.0, []), [(0.0, 7.0)])

    def test_empty_recording(self):
        self.assertEqual(plan_cuts(0.0, []), [])


if __name__ == "__main__":
    unittest.main()
