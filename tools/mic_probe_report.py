"""Pull `probe.wav` off the device and judge whether the mic path carries speech.

The device-side probe dumps a rolling 15 s buffer whenever a 5 s window contains a
peak above ~-40 dBFS, so any utterance that reached `WakeEndpoint` is on disk.

This script answers, offline and unambiguously:
  * is there speech at all (peak / RMS / active-frame ratio)?
  * does the KWS model fire on it (i.e. would the device have woken)?

Run: python tools/mic_probe_report.py
"""
from __future__ import annotations

import os
import subprocess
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
ADB = ROOT.parent / "tools/platform-tools/adb.exe"
REMOTE = "/sdcard/Android/data/local.lx04.doubao.screen/files/probe.wav"
LOCAL = ROOT.parent / "tools/tmp/mic_probe/probe.wav"


def pull() -> bool:
    LOCAL.parent.mkdir(parents=True, exist_ok=True)
    r = subprocess.run([str(ADB), "pull", REMOTE, str(LOCAL)],
                       capture_output=True, text=True)
    return r.returncode == 0 and LOCAL.is_file()


def load(path: Path) -> np.ndarray:
    with wave.open(str(path), "rb") as f:
        ch = f.getnchannels()
        raw = f.readframes(f.getnframes())
    pcm = np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0
    if ch > 1:
        pcm = pcm.reshape(-1, ch)[:, 0]
    return pcm


def main() -> None:
    if not pull():
        print(f"no {REMOTE} on device -- nothing above the -40 dBFS gate was ever seen.")
        print("That means either nobody spoke, or the capture path delivers silence.")
        sys.exit(0)

    x = load(LOCAL)
    peak = float(np.max(np.abs(x))) if len(x) else 0.0
    rms = float(np.sqrt(np.mean(x ** 2))) if len(x) else 0.0
    # 20 ms frames above -35 dBFS
    n = 320
    frames = [x[i:i + n] for i in range(0, len(x) - n, n)]
    loud = sum(1 for f in frames if np.max(np.abs(f)) > 0.018)
    print(f"file   : {LOCAL}  {len(x)/16000:.2f}s @16k")
    print(f"peak   : {peak:.4f} ({20*np.log10(max(peak,1e-9)):.1f} dBFS)")
    print(f"rms    : {rms:.5f} ({20*np.log10(max(rms,1e-9)):.1f} dBFS)")
    print(f"active : {loud}/{len(frames)} frames above -35 dBFS")
    if peak < 0.02:
        print("\n=> essentially silence: the mic path is not delivering audio.")
        return

    kw = ROOT / "box/model/wake.txt"
    lines = kw.read_text(encoding="utf-8") if kw.is_file() else \
        "d òu b āo :2.5 #0.20 @豆包\nh uí d ào x iǎo ài :3.0 #0.10 @回到小爱\n"
    engine = base.build_spotter(lines, ("x", 3.0, 0.10, 8, 0))
    hit, which = base.spot(engine, x.astype(np.float32))
    print(f"\nKWS on this clip: hit={hit} keyword={which!r}")


if __name__ == "__main__":
    main()
