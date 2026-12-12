"""Sweep decoder settings on ONE real device clip (`probe.wav`).

This is the loop the "测试唤醒词" panel will eventually run on-device. Here it
answers a narrower question: on audio the LX04 actually captured, which
(keyword spelling, score, threshold, max_active_paths) makes it fire?

Run: python tools/kws_real_clip_sweep.py
"""
from __future__ import annotations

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
base.MODEL = MODEL
CLIP = ROOT.parent / "tools/tmp/mic_probe/probe.wav"

KEYWORDS = [
    ("豆包", "d òu b āo"),
    ("你好豆包", "n ǐ h ǎo d òu b āo"),
    ("豆包豆包", "d òu b āo d òu b āo"),
]
CFGS = [
    ("ship", 3.0, 0.10, 8),
    ("loose", 4.5, 0.05, 8),
    ("looser", 6.0, 0.03, 8),
    ("paths16", 4.5, 0.05, 16),
]


def load(path: Path) -> np.ndarray:
    import wave
    with wave.open(str(path), "rb") as f:
        ch = f.getnchannels()
        raw = f.readframes(f.getnframes())
    pcm = np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0
    if ch > 1:
        pcm = pcm.reshape(-1, ch)[:, 0]
    return pcm


def main() -> None:
    if not CLIP.is_file():
        sys.exit(f"missing {CLIP}; run tools/mic_probe_report.py first")
    x = load(CLIP)
    print(f"clip {CLIP.name}: {len(x)/16000:.2f}s peak={np.max(np.abs(x)):.3f}")

    # Where is the speech? 50 ms frames above -40 dBFS.
    n = 800
    env = [float(np.max(np.abs(x[i:i + n]))) for i in range(0, len(x) - n, n)]
    loud = [i for i, v in enumerate(env) if v > 0.02]
    if loud:
        print(f"speech frames: {loud[0]*0.05:.2f}s .. {loud[-1]*0.05:.2f}s "
              f"({len(loud)} x 50ms)")

    head = "cfg / keyword".ljust(24)
    print("\n" + head + "hit  fired")
    for name, toks in KEYWORDS:
        for cfgname, score, thr, paths in CFGS:
            engine = base.build_spotter(f"{toks} :{score:.1f} #{thr:.2f} @{name}\n",
                                        ("x", score, thr, paths, 0))
            hit, kw = base.spot(engine, x)
            del engine
            print(f"{cfgname+' / '+name:24s}{'Y' if hit else '.':3s}  {kw}")


if __name__ == "__main__":
    main()
