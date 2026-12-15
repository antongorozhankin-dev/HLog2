"""Energy-based segmentation of long recordings into labelable clips.

The app already applies a 300-2700 Hz band-pass and a soft saturator, so a
simple adaptive RMS threshold works well as a first pass.  Long uninterrupted
speech is cut at the quietest frame near the size limit, i.e. inside a pause,
so a callsign is not sliced in half.
"""

from __future__ import annotations

from .wavlib import percentile


def _split_run(
    levels_db: list[float],
    start: int,
    end: int,
    frame_ms: int,
    max_frames: int,
    min_frames: int,
    search_frames: int,
) -> list[tuple[int, int]]:
    """Cuts a long speech run at the quietest frames near the size limit."""
    pieces: list[tuple[int, int]] = []
    current = start
    while (end - current) > max_frames:
        nominal = current + max_frames
        low = max(current + min_frames, nominal - search_frames)
        best = nominal
        best_level = float("inf")
        for frame in range(low, min(nominal, end)):
            level = levels_db[frame]
            if level < best_level:
                best_level = level
                best = frame
        if best <= current:
            best = nominal
        pieces.append((current, best))
        current = best
    pieces.append((current, end))
    return pieces


def detect_segments(
    levels_db: list[float],
    total_ms: int,
    frame_ms: int = 20,
    margin_db: float = 8.0,
    floor_db: float = -60.0,
    min_gap_ms: int = 1500,
    min_speech_ms: int = 300,
    max_clip_ms: int = 20_000,
    pre_ms: int = 300,
    post_ms: int = 400,
) -> list[tuple[int, int]]:
    """Returns ``(start_ms, end_ms)`` clip ranges with context padding.

    ``levels_db`` is the per-frame level from :func:`wavlib.frame_db`.
    The threshold adapts to the noise floor (20th percentile) and never drops
    below ``floor_db``, so squelch hiss in a quiet recording is ignored.
    """
    if not levels_db or total_ms <= 0:
        return []

    threshold = max(percentile(levels_db, 20) + margin_db, floor_db)

    runs: list[tuple[int, int]] = []
    start: int | None = None
    for index, level in enumerate(levels_db):
        if level > threshold:
            if start is None:
                start = index
        elif start is not None:
            runs.append((start, index))
            start = None
    if start is not None:
        runs.append((start, len(levels_db)))

    merged: list[tuple[int, int]] = []
    for run in runs:
        if merged and (run[0] - merged[-1][1]) * frame_ms < min_gap_ms:
            merged[-1] = (merged[-1][0], run[1])
        else:
            merged.append(run)

    min_frames = max(1, min_speech_ms // frame_ms)
    max_frames = max(1, max_clip_ms // frame_ms)
    search_frames = max(1, 1500 // frame_ms)

    clips: list[tuple[int, int]] = []
    previous_end = 0
    for run_start, run_end in merged:
        if (run_end - run_start) * frame_ms < min_speech_ms:
            continue
        for piece_start, piece_end in _split_run(
            levels_db,
            run_start,
            run_end,
            frame_ms,
            max_frames,
            min_frames,
            search_frames,
        ):
            speech_start = piece_start * frame_ms
            speech_end = piece_end * frame_ms
            if speech_end - speech_start < min_speech_ms:
                continue

            clip_start = max(0, speech_start - pre_ms)
            clip_end = min(total_ms, speech_end + post_ms)
            if clip_start < previous_end:
                clip_start = previous_end
            if clip_end - clip_start < min_speech_ms:
                continue

            clips.append((clip_start, clip_end))
            previous_end = clip_end

    return clips
