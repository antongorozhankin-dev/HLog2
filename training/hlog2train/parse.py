"""Callsign parsing mirroring the Android ``CallsignParser``.

The acoustic model emits only ``A-Z``, ``0-9`` and ``/``; it may insert extra
letters around a callsign or concatenate several callsigns.  This module
extracts plausible callsigns from that raw token string for labeler hints.
"""

from __future__ import annotations

import re
from functools import cmp_to_key

VALID_CALLSIGN = re.compile(r"^[A-Z]{1,2}[0-9][A-Z]{1,4}(/[A-Z0-9]{1,3})?$")
MIN_CORE_LENGTH = 4
MAX_LENGTH = 11
BEAM_WIDTH = 64
_ALLOWED = set("ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789/")


def is_valid_callsign(candidate: str) -> bool:
    if len(candidate) > MAX_LENGTH:
        return False
    if not VALID_CALLSIGN.fullmatch(candidate):
        return False
    return len(candidate.split("/", 1)[0]) >= MIN_CORE_LENGTH


def _prefix_of(piece: str) -> str:
    for index, char in enumerate(piece):
        if "0" <= char <= "9":
            return piece[:index]
    return piece


class _Partial:
    __slots__ = ("covered", "pieces", "prefix_pairs", "prefix_letters")

    def __init__(
        self,
        covered: int,
        pieces: tuple[str, ...],
        prefix_pairs: int,
        prefix_letters: int,
    ) -> None:
        self.covered = covered
        self.pieces = pieces
        self.prefix_pairs = prefix_pairs
        self.prefix_letters = prefix_letters


def _better(left: _Partial, right: _Partial) -> bool:
    if left.covered != right.covered:
        return left.covered > right.covered
    if len(left.pieces) != len(right.pieces):
        return len(left.pieces) < len(right.pieces)
    if left.prefix_pairs != right.prefix_pairs:
        return left.prefix_pairs > right.prefix_pairs
    if left.prefix_letters != right.prefix_letters:
        return left.prefix_letters > right.prefix_letters
    return False


def _best_cover(text: str) -> list[str]:
    length = len(text)
    states: list[list[_Partial]] = [[] for _ in range(length + 1)]
    states[0].append(_Partial(0, (), 0, 0))
    for index in range(length):
        current = states[index]
        if not current:
            continue
        pruned = current
        if len(pruned) > BEAM_WIDTH:
            def compare(left: _Partial, right: _Partial) -> int:
                if _better(left, right):
                    return -1
                if _better(right, left):
                    return 1
                return 0

            pruned = sorted(current, key=cmp_to_key(compare))[:BEAM_WIDTH]
            states[index] = list(pruned)
        for partial in pruned:
            states[index + 1].append(partial)
        max_end = min(length, index + MAX_LENGTH)
        for end in range(index + MIN_CORE_LENGTH, max_end + 1):
            piece = text[index:end]
            if not is_valid_callsign(piece):
                continue
            prefix = _prefix_of(piece)
            for partial in pruned:
                pairs = sum(1 for existing in partial.pieces if _prefix_of(existing) == prefix)
                states[end].append(
                    _Partial(
                        covered=partial.covered + len(piece),
                        pieces=partial.pieces + (piece,),
                        prefix_pairs=partial.prefix_pairs + pairs,
                        prefix_letters=partial.prefix_letters + len(prefix),
                    )
                )
    tail = states[length]
    if not tail:
        return []
    best = tail[0]
    for candidate in tail[1:]:
        if _better(candidate, best):
            best = candidate
    seen: set[str] = set()
    result: list[str] = []
    for piece in best.pieces:
        if piece not in seen:
            seen.add(piece)
            result.append(piece)
    return result


def parse_callsigns(raw: str) -> list[str]:
    """Extracts validated callsigns from a raw CTC transcript."""
    cleaned = "".join(char for char in raw.upper() if char in _ALLOWED).strip("/")
    normalized = re.sub(r"J{2,}", "J", cleaned) if "JJ" in cleaned else cleaned
    if len(normalized) < MIN_CORE_LENGTH:
        return []

    length = len(normalized)
    for period in range(3, length // 2 + 1):
        if length % period != 0:
            continue
        base = normalized[:period]
        if is_valid_callsign(base) and base * (length // period) == normalized:
            return [base]
    if is_valid_callsign(normalized):
        return [normalized]
    return _best_cover(normalized)
