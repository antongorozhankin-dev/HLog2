import io
import tempfile
import unittest
from pathlib import Path

from hlog2train.tokens import BLANK, TOKENS, load_tokens, token_map


class DefaultTokensTest(unittest.TestCase):
    def test_contract(self) -> None:
        self.assertEqual(len(TOKENS), 38)
        self.assertEqual(TOKENS[0], BLANK)
        self.assertIn("A", TOKENS)
        self.assertIn("Z", TOKENS)
        self.assertIn("0", TOKENS)
        self.assertIn("9", TOKENS)
        self.assertIn("/", TOKENS)
        self.assertEqual(len(set(TOKENS)), len(TOKENS))

    def test_default_used_when_file_missing(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tokens = load_tokens(Path(tmp) / "absent.txt")
        self.assertEqual(tokens, TOKENS)

    def test_empty_file_uses_default(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "tokens.txt"
            path.write_text("\n\n", encoding="utf-8")
            self.assertEqual(load_tokens(path), TOKENS)

    def test_file_order_is_preserved(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "tokens.txt"
            shuffled = [BLANK, "/", "9", "A"]
            path.write_text("\n".join(shuffled) + "\n", encoding="utf-8")
            self.assertEqual(load_tokens(path), shuffled)

    def test_token_map_follows_file_order(self) -> None:
        mapping = token_map(TOKENS)
        self.assertEqual(mapping[BLANK], 0)
        self.assertEqual(mapping["A"], 1)
        self.assertEqual(mapping["/"], 37)

    def test_blank_must_be_first(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "tokens.txt"
            path.write_text("A\n" + BLANK + "\n", encoding="utf-8")
            with self.assertRaises(ValueError):
                load_tokens(path)

    def test_duplicates_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "tokens.txt"
            path.write_text(f"{BLANK}\nA\nA\n", encoding="utf-8")
            with self.assertRaises(ValueError):
                load_tokens(path)

    def test_missing_required_token(self) -> None:
        with self.assertRaises(ValueError):
            token_map([BLANK, "A", "1", "/"])


if __name__ == "__main__":
    unittest.main()
