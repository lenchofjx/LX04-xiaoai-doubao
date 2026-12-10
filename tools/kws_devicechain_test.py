"""Does the device's fixed x12 gain + hard clip explain the wake-word problem?

WakeEndpoint.java feeds the KWS engine with:

    y[n] = alpha*(y[n-1] + x[n] - x[n-1])          # 60 Hz high-pass
    out  = clamp(y*12, -32768, 32767) / 32768      # FIXED gain, HARD clip

If the mic signal is quiet it works; as soon as the speaker is close/loud the
*12 multiplication saturates and the waveform turns into a square wave. This
script replays clean "豆包豆包" through that exact chain at several input
levels and measures KWS recall, against a properly normalising front end.
"""
from __future__ import annotations

import math

import numpy as np

import kws_speedtest as base

ALPHA = math.exp(-2 * math.pi * 60 / 16000)
DEVICE = ("device", 3.0, 0.10, 8, 0)
CURRENT = (
    "d òu b āo d òu b āo @豆包豆包\n"
    "d òu b āo d òu d òu @豆包豆豆\n"
)


def highpass(x: np.ndarray) -> np.ndarray:
    """Exact recursion used in WakeEndpoint.captureLoop (state across blocks)."""
    y = np.empty_like(x)
    prev_in = 0.0
    prev_out = 0.0
    for i, v in enumerate(x):
        f = ALPHA * (prev_out + v - prev_in)
        prev_in = v
        prev_out = f
        y[i] = f
    return y


def device_chain(pcm: np.ndarray, scale: float, gain: float = 12.0) -> np.ndarray:
    """pcm is float [-1,1]; scale simulates mic level / speaking distance."""
    x = pcm * 32768.0 * scale
    y = highpass(x)
    clipped = np.clip(y * gain, -32768, 32767)
    return (clipped / 32768.0).astype(np.float32)


def agc_chain(pcm: np.ndarray, scale: float, target_rms: float = 0.08) -> np.ndarray:
    """Proposed alternative: high-pass, then normalise by measured RMS, no clip."""
    x = pcm * 32768.0 * scale
    y = highpass(x)
    rms = float(np.sqrt(np.mean(y * y))) + 1e-6
    g = target_rms * 32768.0 / rms
    out = np.clip(y * g / 32768.0, -0.98, 0.98)
    return out.astype(np.float32)


def main() -> None:
    clean = base.decode_mp3(base.TMP / "normal.mp3")
    slow = base.decode_mp3(base.TMP / "slow30.mp3")
    fast = base.decode_mp3(base.TMP / "fast40.mp3")
    spaced = base.decode_mp3(base.TMP / "spaced.mp3")
    clips = {"normal": clean, "slow30": slow, "fast40": fast, "spaced": spaced}

    scales = [0.01, 0.02, 0.05, 0.10, 0.20, 0.40, 0.80, 1.00]
    engine = base.build_spotter(CURRENT, DEVICE)

    print("=== CURRENT DEVICE CHAIN (fixed x12 + hard clip) ===")
    print("scale".ljust(10) + "".join(k.rjust(10) for k in clips) + "   clipped%")
    for s in scales:
        row, clipped_pct = [], 0.0
        for name, clip in clips.items():
            x = clip * 32768.0 * s
            y = highpass(x)
            saturated = float(np.mean(np.abs(y * 12) >= 32767)) * 100
            clipped_pct = max(clipped_pct, saturated)
            row.append("Y" if base.spot(engine, device_chain(clip, s))[0] else ".")
        print(f"{s:<10.2f}" + "".join(v.rjust(10) for v in row) + f"   {clipped_pct:5.1f}%")

    print("\n=== RMS-NORMALISED FRONT END (no fixed gain, no saturation) ===")
    print("scale".ljust(10) + "".join(k.rjust(10) for k in clips))
    for s in scales:
        row = ["Y" if base.spot(engine, agc_chain(clip, s))[0] else "." for clip in clips.values()]
        print(f"{s:<10.2f}" + "".join(v.rjust(10) for v in row))

    print("\n=== GAIN SWEEP at a realistic quiet mic level (scale=0.05) ===")
    print("gain".ljust(10) + "".join(k.rjust(10) for k in clips) + "   clipped%")
    for g in (1, 2, 4, 8, 12, 20, 40, 80):
        row, clipped_pct = [], 0.0
        for clip in clips.values():
            x = clip * 32768.0 * 0.05
            y = highpass(x)
            clipped_pct = max(clipped_pct, float(np.mean(np.abs(y * g) >= 32767)) * 100)
            row.append("Y" if base.spot(engine, device_chain(clip, 0.05, g))[0] else ".")
        print(f"{g:<10d}" + "".join(v.rjust(10) for v in row) + f"   {clipped_pct:5.1f}%")


if __name__ == "__main__":
    main()
