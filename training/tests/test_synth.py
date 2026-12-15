import random
import unittest

import numpy as np

from hlog2train.synth import (
    TOKENS,
    equalize_ssb,
    make_dialogue,
    simulate_ssb_channel,
)


class DialogueTest(unittest.TestCase):
    def test_dialogue_labels_and_text_are_consistent(self) -> None:
        rng = random.Random(17)
        statuses = set()
        for index in range(300):
            alphabet = "ru" if index % 3 else "en"
            text, callsigns, status = make_dialogue(rng, alphabet)
            statuses.add(status)
            self.assertTrue(text.strip())
            if status == "noise":
                self.assertEqual(callsigns, [])
                continue
            self.assertEqual(status, "labeled")
            self.assertTrue(callsigns)
            for callsign in callsigns:
                self.assertTrue(callsign)
                for token in callsign:
                    self.assertIn(token, TOKENS)
        self.assertEqual(statuses, {"labeled", "noise"})

        tokens = "".join(
            token
            for _ in range(50)
            for token in "".join(make_dialogue(rng, "ru")[1])
        )
        self.assertGreater(len(tokens), 50)

    def test_callsign_order_matches_spoken_order(self) -> None:
        from hlog2train.synth import NATO_WORDS, RU_WORD_VARIANTS

        rng = random.Random(23)
        for _ in range(200):
            alphabet = "en"
            text, callsigns, status = make_dialogue(rng, alphabet)
            if status != "labeled":
                continue
            # Find NATO words in the text preserving order: the label must be
            # a subsequence of the spoken phonetic words in order.
            residue = text
            for callsign in callsigns:
                phrase = " ".join(NATO_WORDS[token] for token in callsign)
                # Words may have variants only for Russian, English is fixed,
                # so the exact phrase must appear in order.
                position = residue.find(phrase)
                self.assertGreaterEqual(position, 0, (callsign, text))
                residue = residue[position + len(phrase):]
            self.assertTrue(
                any(variant in text for variant in RU_WORD_VARIANTS["A"])
                or " " in text
            )


class ChannelTest(unittest.TestCase):
    def test_ssb_channel_preserves_length_and_range(self) -> None:
        rng = np.random.default_rng(4)
        audio = (0.2 * np.sin(np.linspace(0, 400, 16000))).astype(np.float32)
        eq = equalize_ssb(audio)
        self.assertEqual(eq.shape, audio.shape)
        out = simulate_ssb_channel(audio, rng)
        self.assertEqual(out.shape, audio.shape)
        self.assertTrue(np.isfinite(out).all())
        self.assertLessEqual(float(np.max(np.abs(out))), 1.0)
        self.assertGreater(float(np.max(np.abs(out))), 0.1)


if __name__ == "__main__":
    unittest.main()
