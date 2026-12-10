"""Block-level AGC simulation: does the initial gain still clip the first ~100 ms?

kws_devicechain_test.py normalised each whole utterance by its global RMS.
The actual Java code updates the gain once per 320-sample (20 ms) block with
smoothing, starting from an initial gain. If that initial gain is 12, a loud
close-talk utterance can be clipped before the gain converges.
"""
from __future__ import annotations

import math

import numpy as np

import kws_speedtest as base
from kws_devicechain_test import highpass, DEVICE, CURRENT, ALPHA

BLOCK = 320
TARGET = 2600.0
FLOOR = 30.0
MIN_G, MAX_G = 1.0, 40.0


def block_agc(pcm: np.ndarray, scale: float, init_gain: float, smooth: float):
    x = pcm * 32768.0 * scale
    y = highpass(x)
    out = np.empty_like(y)
    gain = init_gain
    clipped = 0
    for start in range(0, len(y), BLOCK):
        blk = y[start : start + BLOCK]
        rms = math.sqrt(float(np.mean(blk * blk))) + 1e-6
        if rms > FLOOR:
            desired = min(MAX_G, max(MIN_G, TARGET / rms))
            gain += smooth * (desired - gain)
        scaled = np.clip(blk * gain / 32768.0, -0.98, 0.98)
        clipped += int(np.count_nonzero(np.abs(blk * gain / 32768.0) >= 0.98))
        out[start : start + BLOCK] = scaled
    return out.astype(np.float32), clipped * 100.0 / len(y)


def main() -> None:
    clips = {
        "normal": base.decode_mp3(base.TMP / "normal.mp3"),
        "slow30": base.decode_mp3(base.TMP / "slow30.mp3"),
        "spaced": base.decode_mp3(base.TMP / "spaced.mp3"),
        "fast40": base.decode_mp3(base.TMP / "fast40.mp3"),
    }
    engine = base.build_spotter(CURRENT, DEVICE)
    for init, smooth, label in [(12.0, 0.15, "current (init=12, smooth=.15)"),
                                (1.0, 0.50, "proposed (init=1, smooth=.50)")]:
        print(f"\n=== {label} ===")
        print("scale".ljust(10) + "".join(k.rjust(10) for k in clips) + "   clipped%")
        for s in (0.10, 0.40, 0.80, 1.00):
            row, worst = [], 0.0
            for clip in clips.values():
                sig, pct = block_agc(clip, s, init, smooth)
                worst = max(worst, pct)
                row.append("Y" if base.spot(engine, sig)[0] else ".")
            print(f"{s:<10.2f}" + "".join(v.rjust(10) for v in row) + f"   {worst:5.2f}%")


if __name__ == "__main__":
    main()
