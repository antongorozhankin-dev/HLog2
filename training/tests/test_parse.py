import unittest

from hlog2train.parse import is_valid_callsign, parse_callsigns


class ParseTest(unittest.TestCase):
    def test_accepts_valid_callsigns(self) -> None:
        for callsign in ("R2ZIH", "UT7FA", "UA1ACO/1", "RZ1AL/P"):
            self.assertTrue(is_valid_callsign(callsign), callsign)
        self.assertEqual(parse_callsigns("R2ZIH"), ["R2ZIH"])
        self.assertEqual(parse_callsigns("R1IH"), ["R1IH"])

    def test_rejects_noise_fragments(self) -> None:
        for callsign in ("U", "UA", "A1A", "UFF"):
            self.assertFalse(is_valid_callsign(callsign), callsign)
        for raw in ("U", "R", "UA", "A1A", "123456"):
            self.assertEqual(parse_callsigns(raw), [], raw)

    def test_extracts_callsign_from_extra_letters(self) -> None:
        self.assertEqual(parse_callsigns("UUT7FA"), ["UT7FA"])
        self.assertEqual(parse_callsigns("JUR5FN"), ["UR5FN"])

    def test_collapses_repeated_transmission(self) -> None:
        self.assertEqual(parse_callsigns("UR5FTUR5FT"), ["UR5FT"])
        self.assertEqual(parse_callsigns("UB1WBTUB1WBT"), ["UB1WBT"])

    def test_splits_concatenated_callsigns(self) -> None:
        self.assertEqual(parse_callsigns("UR5FIUR5FBU"), ["UR5FI", "UR5FBU"])
        self.assertEqual(parse_callsigns("R2ZIHR2ZJT"), ["R2ZIH", "R2ZJT"])
        self.assertEqual(parse_callsigns("UT7FAUR5FRG"), ["UT7FA", "UR5FRG"])
        self.assertEqual(parse_callsigns("R2ZJTR2ZIH"), ["R2ZJT", "R2ZIH"])
        self.assertEqual(parse_callsigns("R2ZJT"), ["R2ZJT"])

    def test_collapses_stuttered_j(self) -> None:
        self.assertEqual(parse_callsigns("R2ZJJT"), ["R2ZJT"])
        self.assertEqual(parse_callsigns("R2ZIHR2ZJJT"), ["R2ZIH", "R2ZJT"])
        self.assertEqual(parse_callsigns("R2ZJJJT"), ["R2ZJT"])

    def test_ignores_spaces_and_non_tokens(self) -> None:
        self.assertEqual(parse_callsigns(" ra1alh "), ["RA1ALH"])
        self.assertEqual(parse_callsigns("R-V1AQ"), ["RV1AQ"])


if __name__ == "__main__":
    unittest.main()
