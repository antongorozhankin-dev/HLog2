"""Tooling for building the Hlog2 callsign dataset.

Modules:
    vocab    -- model token set and phonetic/Latin input parsing;
    wavlib   -- strict mono PCM16 WAV reading/writing helpers;
    vad      -- energy segmentation of long recordings into clips;
    prepare  -- importing recordings, deduplication, clip extraction;
    labeler  -- local web interface that writes ``manifest.jsonl``;
    export   -- leakage-free train/validation split and dataset statistics.

Run ``python3 -m tools.hlogdata --help``.
"""

from __future__ import annotations

__all__ = ["vocab", "wavlib", "vad", "prepare", "labeler", "export"]
