"""Model token set shared by training, export and the Android decoder.

The acoustic model emits exactly these symbols.  Phonetic words (Russian
alphabet, NATO, letter names) never reach the model: the labeller already maps
them to canonical characters.
"""

from __future__ import annotations

from pathlib import Path

BLANK = "<blank>"
LETTERS = list("ABCDEFGHIJKLMNOPQRSTUVWXYZ")
DIGITS = list("0123456789")
SEPARATORS = ["/"]

#: CTC blank is index 0.
TOKENS: list[str] = [BLANK] + LETTERS + DIGITS + SEPARATORS


def load_tokens(path: Path) -> list[str]:
    """Loads ``tokens.txt`` from the dataset split and validates its contract."""
    if not path.exists():
        return list(TOKENS)
    tokens = [line.strip() for line in path.read_text(encoding="utf-8").splitlines()]
    tokens = [token for token in tokens if token]
    if not tokens:
        return list(TOKENS)
    if tokens[0] != BLANK:
        raise ValueError(f"{path}: первый токен должен быть {BLANK!r}")
    if len(tokens) != len(set(tokens)):
        raise ValueError(f"{path}: токены повторяются")
    return tokens


def token_map(tokens: list[str]) -> dict[str, int]:
    mapping = {token: index for index, token in enumerate(tokens)}
    missing = [token for token in TOKENS if token not in mapping]
    if missing:
        raise ValueError(f"в словаре нет токенов: {' '.join(missing)}")
    return mapping
