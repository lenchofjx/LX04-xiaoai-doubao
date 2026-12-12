"""Which front-end gain policy actually feeds the KWS model correctly?

We now have raw (pre-AGC) device clips under `tools/tmp/mic_probe/raw/`.
The runtime applies a **block-level RMS AGC** that converges in ~40-60 ms
(smoothing 0.5 per 20 ms block). That is a very fast compressor: the attack
boost lands inside the first syllable, flattening the amplitude envelope the
CTC model was trained on.

This script replays each clip through four policies and reports how often the
shipped keyword fires -- on the SAME audio, so the comparison is fair:

  raw      no gain at all (just /32768)
  fixed    one scalar gain, computed over the whole clip (like a user "kwsGain")
  fast     the AGC we ship today (smooth 0.50 per block)
  slow     same AGC but smooth 0.03 per block (~10x slower, ~0.5 s release)

Run: python tools/kws_frontend_compare.py
"""
from __future__ import annotations

import os
import sys
import wave
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import numpy as np

import kws_speedtest as base

ROOT = Path(__file__).resolve().parent.parent
MODEL = Path(os.environ.get(
    "KWS_MODEL",
    ROOT / "vendor/kws-extract/sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01-mobile",
))
base.MODEL = MODEL
CLIPS = sorted((ROOT.parent / "tools/tmp/mic_probe/raw").glob("*.wav"))

# Shipping keyword file (one main word; the switch word is irrelevant here).
KEYWORDS = "d òu b āo :2.5 #0.20 @豆包\nn ǐ h ǎo d òu b āo :3.0 #0.15 @你好豆包\n"

TARGET_RMS = 2600.0 / 32768.0
NOISE_FLOOR = 30.0 / 32768.0
BLOCK = 320


def load(path: Path) -> np.ndarray:
    with wave.open(str(path), "rb") as f:
        ch = f.getnchannels()
        raw = f.readframes(f.getnframes())
    pcm = np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0
    return pcm.reshape(-1, ch)[:, 0] if ch > 1 else pcm


def agc(x: np.ndarray, smooth: float, max_gain: float = 40.0) -> np.ndarray:
    out = np.empty_like(x)
    gain = 1.0
    for i in range(0, len(x), BLOCK):
        c = x[i:i + BLOCK]
        rms = float(np.sqrt(np.mean(c ** 2) + 1e-12))
        desired = min(max(TARGET_RMS / rms, 1.0), max_gain) if rms > NOISE_FLOOR else 1.0
        gain += smooth * (desired - gain)
        out[i:i + BLOCK] = np.clip(c * gain, -0.98, 0.98)
    return out


def fixed(x: np.ndarray) -> np.ndarray:
    rms = float(np.sqrt(np.mean(x ** 2) + 1e-12))
    g = min(max(TARGET_RMS / rms, 1.0), 40.0) if rms > 1e-6 else 1.0
    return np.clip(x * g, -0.98, 0.98)


POLICIES = {
    "raw": lambda x: np.clip(x, -0.98, 0.98),
    "fixed": fixed,
    "fast": lambda x: agc(x, 0.50),
    "slow": lambda x: agc(x, 0.03),
}


def speech_span(x: np.ndarray, thr: float = 0.02) -> tuple[float, float]:
    n = 800
    idx = [i for i in range(0, len(x) - n, n) if np.max(np.abs(x[i:i + n])) > thr]
    return (idx[0] * n / 16000, (idx[-1] + 1) * n / 16000) if idx else (0.0, 0.0)


def main() -> None:
    if not CLIPS:
        sys.exit("no raw clips; enable the dump_raw marker and speak once")
    engine = base.build_spotter(KEYWORDS, ("x", 3.0, 0.10, 8, 0))
    print(f"{'clip':10s}{'peak':>8s}{'rms':>8s}{'speech':>16s}   " +
          "".join(f"{k:>6s}" for k in POLICIES))
    tally = {k: 0 for k in POLICIES}
    for path in CLIPS:
        x = load(path)
        a, b = speech_span(x)
        row = f"{path.name:10s}{np.max(np.abs(x)):8.3f}{np.sqrt(np.mean(x**2)):8.4f}" \
              f"{f'{a:.2f}-{b:.2f}s':>16s}   "
        for name, fn in POLICIES.items():
            y = fn(x).astype(np.float32)
            hit, _ = base.spot(engine, y)
            row += f"{('HIT' if hit else '.'):>6s}"
            tally[name] += bool(hit)
        print(row)
    print("\nhits per policy:", tally, f"of {len(CLIPS)} clips")


if __name__ == "__main__":
    main()
