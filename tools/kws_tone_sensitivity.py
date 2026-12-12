"""Can the model tell a real tone-4 `òu` from a tone-less `ou`?

Motivation
----------
The community Android XiaoZhi client ships a keyword file in which each wake
word is spelled four ways, differing only in tone marks::

    x iǎo zh ì x iǎo zh ì @小智小智
    x iǎo zh x iǎo zh     @小智小智
    x iǎo z ì x iǎo z ì   @小智小智
    x iǎo z x iǎo z       @小智小智

If a *tone-swallowed* spelling were a useful extra alignment, adding it would
raise recall on under-articulated speech. But this model's tokens.txt only has
toned finals for most vowels (`òu`, `āo`, `ǎo` exist; `ou`/`ao` exist only as
the odd leftovers), so the variants are mostly NOT expressible here.

The variants are only worth anything if the acoustics actually differ. This
script measures, for the same syllables, which token the decoder scores higher
when the audio is genuinely toned vs. genuinely neutral -- by forcing the
decoder to choose between the two spellings of the same phrase.

A cheaper, decisive check is done here instead: for one phrase, compare the
best score the spotter can reach with (a) the toned spelling, (b) the toneless
spelling, on audio spoken with the tone and on audio spoken flat. If (b) never
beats (a) on either, the extra spelling is pure beam noise and should not be
added.

Run: python tools/kws_tone_sensitivity.py
"""
from __future__ import annotations

import asyncio
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import numpy as np

import kws_speedtest as base

ROOT = Path(__file__).resolve().parent.parent
MODEL = Path(os.environ.get(
    "KWS_MODEL",
    ROOT / "vendor/kws-extract/sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01-mobile",
))
TMP = ROOT.parent / "tools/tmp/kws_tone"
TMP.mkdir(parents=True, exist_ok=True)
base.MODEL = MODEL

# (tag, text, rate). "flat" clips are the same characters spoken with edge-tts
# at a slow rate, which is as close to a neutral-tone rendition as TTS gets.
CLIPS = [
    ("doubao_toned", "豆包", "+0%"),
    ("doubao_slow", "豆包", "-40%"),
    ("doubao_spaced", "豆 包", "+0%"),
    ("doubao_sentence", "豆包，你好", "+0%"),
]

# Spillings to compare. A spelling is only testable if every unit is in
# tokens.txt; the script reports which ones the engine dropped.
SPELLINGS = [
    ("toned", "d òu b āo"),
    ("ou_light", "d ou b āo"),
]

TOKEN_UNITS = {
    line.split()[0]
    for line in (MODEL / "tokens.txt").read_text(encoding="utf-8").splitlines()
    if line.split()
}
SPELLINGS = [(n, t) for n, t in SPELLINGS if all(u in TOKEN_UNITS for u in t.split())]


def ensure() -> None:
    for tag, text, rate in CLIPS:
        mp3 = TMP / f"{tag}.mp3"
        if mp3.exists() and mp3.stat().st_size > 1000:
            continue
        for _ in range(4):
            try:
                asyncio.run(base.tts(text, rate, mp3))
                break
            except Exception:  # noqa: BLE001
                if mp3.exists():
                    mp3.unlink()


def main() -> None:
    ensure()
    print(f"{'clip':16s}" + "".join(f"{n:>14s}" for n, _ in SPELLINGS))
    for tag, _, _ in CLIPS:
        pcm = base.decode_mp3(TMP / f"{tag}.mp3")
        row = f"{tag:16s}"
        for name, toks in SPELLINGS:
            try:
                engine = base.build_spotter(f"{toks} :3.0 #0.10 @x\n",
                                            ("x", 3.0, 0.10, 8, 0))
            except Exception:  # noqa: BLE001 - OOV spelling
                row += f"{'OOV':>14s}"
                continue
            hit, _ = base.spot(engine, pcm)
            del engine
            row += f"{('HIT' if hit else 'miss'):>14s}"
        print(row)

    print("\nReading: if a light spelling never HITs while the toned one does,")
    print("the extra line adds beam paths without adding acoustic coverage.")


if __name__ == "__main__":
    main()
