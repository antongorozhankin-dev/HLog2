"""CTC helpers: greedy decoding and character error rate.

No torch import here so the metric can be unit-tested and used in reports on
machines without PyTorch.
"""

from __future__ import annotations

from collections.abc import Iterable, Sequence


def greedy_decode(sequence: Iterable[int], blank: int = 0) -> list[int]:
    """Collapses a frame-level CTC path into token ids."""
    decoded: list[int] = []
    previous = blank
    for token in sequence:
        if token != blank and token != previous:
            decoded.append(int(token))
        previous = int(token)
    return decoded


def edit_distance(reference: Sequence[int], hypothesis: Sequence[int]) -> int:
    """Levenshtein distance with insertion / deletion / substitution."""
    if len(reference) < len(hypothesis):
        reference, hypothesis = hypothesis, reference
    previous = list(range(len(hypothesis) + 1))
    for i, ref_item in enumerate(reference, start=1):
        current = [i]
        for j, hyp_item in enumerate(hypothesis, start=1):
            current.append(
                min(
                    previous[j] + 1,
                    current[j - 1] + 1,
                    previous[j - 1] + (ref_item != hyp_item),
                )
            )
        previous = current
    return previous[-1]


def character_error_rate(
    references: Sequence[Sequence[int]], hypotheses: Sequence[Sequence[int]]
) -> float:
    """Summed edit distance over summed reference length, in percent."""
    total_distance = 0
    total_length = 0
    for reference, hypothesis in zip(references, hypotheses):
        total_distance += edit_distance(reference, hypothesis)
        total_length += len(reference)
    if total_length == 0:
        return 0.0 if total_distance == 0 else 100.0
    return 100.0 * total_distance / total_length


def exact_match_rate(
    references: Sequence[Sequence[int]], hypotheses: Sequence[Sequence[int]]
) -> float:
    if not references:
        return 0.0
    matches = sum(1 for ref, hyp in zip(references, hypotheses) if list(ref) == list(hyp))
    return 100.0 * matches / len(references)


def ids_to_text(ids: Iterable[int], tokens: Sequence[str]) -> str:
    return "".join(tokens[index] for index in ids if 0 <= index < len(tokens))
