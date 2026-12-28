from __future__ import annotations

import unittest

from tools.hlogdata import vocab


class LatinInputTest(unittest.TestCase):
    def test_plain_callsign(self) -> None:
        self.assertEqual(vocab.parse_label("R2ZIH"), ("R2ZIH", list("R2ZIH")))

    def test_lowercase_and_spaces(self) -> None:
        self.assertEqual(vocab.parse_label("  r2 zih "), ("R2ZIH", list("R2ZIH")))

    def test_suffix(self) -> None:
        self.assertEqual(
            vocab.parse_label("R2ZIH/P"), ("R2ZIH/P", list("R2ZIH/P"))
        )

    def test_too_short(self) -> None:
        with self.assertRaises(vocab.LabelError):
            vocab.normalize("R2")

    def test_invalid_characters(self) -> None:
        with self.assertRaises(vocab.LabelError):
            vocab.normalize("R2@ZIH")

    def test_empty(self) -> None:
        with self.assertRaises(vocab.LabelError):
            vocab.parse_label("   ")


class PhoneticInputTest(unittest.TestCase):
    def test_russian_alphabet(self) -> None:
        callsign, tokens = vocab.parse_label("Роман два Зинаида Иван Харитон")
        self.assertEqual(callsign, "R2ZIH")
        self.assertEqual(tokens, list("R2ZIH"))

    def test_alternate_russian_words(self) -> None:
        self.assertEqual(vocab.parse_label("анна ноль борис")[0], "A0B")

    def test_nato(self) -> None:
        self.assertEqual(
            vocab.parse_label("Romeo Two Zulu India Hotel")[0], "R2ZIH"
        )

    def test_digits_english(self) -> None:
        self.assertEqual(vocab.parse_label("alpha niner bravo")[0], "A9B")

    def test_letter_names(self) -> None:
        self.assertEqual(vocab.parse_label("ар два зед")[0], "R2Z")

    def test_double_u(self) -> None:
        self.assertEqual(vocab.parse_label("дабл ю один анна")[0], "W1A")

    def test_service_words_ignored(self) -> None:
        self.assertEqual(
            vocab.parse_label("CQ de Роман два Зинаида Иван Харитон 73")[0],
            "R2ZIH",
        )

    def test_suffix_words(self) -> None:
        self.assertEqual(
            vocab.parse_label("Роман два Зинаида Иван Харитон портативный")[0],
            "R2ZIH/P",
        )

    def test_drob(self) -> None:
        self.assertEqual(
            vocab.parse_label("Роман два Зинаида Иван Харитон дробь три")[0],
            "R2ZIH/3",
        )

    def test_mixed_input_rejected(self) -> None:
        with self.assertRaises(vocab.LabelError):
            vocab.parse_label("Роман R2ZIH")

    def test_latin_chunk_with_suffix_word(self) -> None:
        self.assertEqual(vocab.parse_label("R2ZIH mobile")[0], "R2ZIH/M")

    def test_two_callsigns_rejected(self) -> None:
        with self.assertRaises(vocab.LabelError):
            vocab.parse_label("R2ZIH UA3ABC")

    def test_unknown_word(self) -> None:
        with self.assertRaises(vocab.LabelError) as ctx:
            vocab.parse_label("Роман два непонятно")
        self.assertIn("непонятно", str(ctx.exception))

    def test_cyrillic_latin_confusion(self) -> None:
        with self.assertRaises(vocab.LabelError):
            vocab.normalize("Р2ЗИН")


class ValidationTest(unittest.TestCase):
    def test_valid_callsign_shapes(self) -> None:
        for value in (
            "R2ZIH",
            "UA3ABC/P",
            "RZ1AL/P",
            "UA1ACO/1",
            "R2ZBJ/QRP/P",
            "A0B",
            "R2Z/3",
        ):
            self.assertEqual(vocab.normalize(value), value)

    def test_rejects_arbitrary_text_and_non_callsigns(self) -> None:
        for value in (
            "hello",
            "R2",
            "R2/3",
            "ZIH",
            "UA3ABC/",
            "/P",
            "R2ZIH/P/M/QRP",
            "R2_ZIH",
            "R2@ZIH",
        ):
            with self.assertRaises(vocab.LabelError, msg=value):
                vocab.normalize(value)

    def test_rejects_profanity_in_any_script(self) -> None:
        for value in ("XYU", "HUI", "H1UI", "R2XYU", "R2SUKA", "FUCK1"):
            with self.assertRaises(vocab.LabelError, msg=value):
                vocab.normalize(value)
        for value in ("хуй", "ХУЙ", "Роман два Хуй"):
            with self.assertRaises(vocab.LabelError, msg=value):
                vocab.parse_label(value)

    def test_rejects_phonetic_profanity_result(self) -> None:
        with self.assertRaises(vocab.LabelError):
            vocab.parse_label("Харитон Ульяна Иван")

    def test_rejects_unsupported_symbols(self) -> None:
        with self.assertRaises(vocab.LabelError):
            vocab.parse_labels("R2ZIH 😀")

    def test_limits_label_count_and_length(self) -> None:
        with self.assertRaises(vocab.LabelError):
            vocab.parse_labels("R2ZIH, UA3ABC, UT7FA, UR5FT, R1AN")
        with self.assertRaises(vocab.LabelError):
            vocab.parse_labels("R2ZIH " * 100)


class TokenSetTest(unittest.TestCase):
    def test_blank_is_first(self) -> None:
        self.assertEqual(vocab.TOKENS[0], vocab.BLANK_TOKEN)

    def test_unique_and_complete(self) -> None:
        self.assertEqual(len(vocab.TOKENS), len(set(vocab.TOKENS)))
        self.assertEqual(len(vocab.TOKENS), 1 + 26 + 10 + 1)

    def test_every_letter_reachable(self) -> None:
        for letter in vocab.LETTERS:
            self.assertIn(letter, vocab.RU_PHONETIC.values())
        for letter in vocab.LETTERS:
            self.assertIn(letter, vocab.NATO.values())


class MultiCallsignTest(unittest.TestCase):
    def test_two_latin_callsigns(self) -> None:
        callsigns, tokens = vocab.parse_labels("UA3ABC, R2ZIH")
        self.assertEqual(callsigns, ["UA3ABC", "R2ZIH"])
        self.assertEqual(tokens, list("UA3ABCR2ZIH"))

    def test_mixed_notation(self) -> None:
        callsigns, _ = vocab.parse_labels(
            "ua3abc; Роман два Зинаида Иван Харитон"
        )
        self.assertEqual(callsigns, ["UA3ABC", "R2ZIH"])

    def test_single_callsign(self) -> None:
        callsigns, tokens = vocab.parse_labels("R2ZIH")
        self.assertEqual(callsigns, ["R2ZIH"])
        self.assertEqual(tokens, list("R2ZIH"))

    def test_empty(self) -> None:
        with self.assertRaises(vocab.LabelError):
            vocab.parse_labels(" , ; ")

    def test_invalid_second_callsign(self) -> None:
        with self.assertRaises(vocab.LabelError):
            vocab.parse_labels("R2ZIH, непонятно")


if __name__ == "__main__":
    unittest.main()
