import unittest

from hlog2train.ctc import (
    character_error_rate,
    edit_distance,
    exact_match_rate,
    greedy_decode,
    ids_to_text,
)


class GreedyDecodeTest(unittest.TestCase):
    def test_collapses_repeats(self) -> None:
        self.assertEqual(greedy_decode([1, 1, 1, 2]), [1, 2])

    def test_blank_splits_repeats(self) -> None:
        self.assertEqual(greedy_decode([1, 0, 1]), [1, 1])

    def test_all_blank(self) -> None:
        self.assertEqual(greedy_decode([0, 0, 0]), [])

    def test_custom_blank(self) -> None:
        self.assertEqual(greedy_decode([2, 2, 1, 2, 1], blank=2), [1, 1])

    def test_empty_path(self) -> None:
        self.assertEqual(greedy_decode([]), [])


class EditDistanceTest(unittest.TestCase):
    def test_equal(self) -> None:
        self.assertEqual(edit_distance([1, 2, 3], [1, 2, 3]), 0)

    def test_substitution(self) -> None:
        self.assertEqual(edit_distance([1, 2, 3], [1, 9, 3]), 1)

    def test_insertion_and_deletion(self) -> None:
        self.assertEqual(edit_distance([1, 2, 3], [1, 2]), 1)
        self.assertEqual(edit_distance([1, 2], [1, 2, 3]), 1)

    def test_completely_different(self) -> None:
        self.assertEqual(edit_distance([1, 2], [3, 4]), 2)

    def test_empty(self) -> None:
        self.assertEqual(edit_distance([], [1, 2]), 2)
        self.assertEqual(edit_distance([1, 2], []), 2)


class CharacterErrorRateTest(unittest.TestCase):
    def test_perfect(self) -> None:
        self.assertEqual(character_error_rate([[1, 2]], [[1, 2]]), 0.0)

    def test_aggregate(self) -> None:
        references = [[1, 2, 3, 4], [5, 6]]
        hypotheses = [[1, 2, 9, 4], [5, 7]]
        # 2 errors over 6 reference tokens.
        self.assertAlmostEqual(character_error_rate(references, hypotheses), 200 / 6)

    def test_empty_reference(self) -> None:
        self.assertEqual(character_error_rate([[]], [[]]), 0.0)
        self.assertEqual(character_error_rate([[]], [[1]]), 100.0)

    def test_exact_match(self) -> None:
        self.assertEqual(exact_match_rate([[1], [2]], [[1], [1]]), 50.0)
        self.assertEqual(exact_match_rate([], []), 0.0)


class IdsToTextTest(unittest.TestCase):
    def test_join(self) -> None:
        self.assertEqual(ids_to_text([1, 2, 3], ["<blank>", "R", "2", "Z"]), "R2Z")

    def test_skip_out_of_range(self) -> None:
        self.assertEqual(ids_to_text([0, 5], ["<blank>", "A"]), "<blank>")


if __name__ == "__main__":
    unittest.main()
