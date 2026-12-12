"""Capture two real clips from the LX04 and replay them through the KWS model.

Used to check whether the *device's* recording path (VOICE_RECOGNITION +
the RMS AGC in WakeEndpoint) feeds the model audio that behaves like the TTS
proxies used by the other tools -- and whether an alternative AudioSource does
better on the same utterance.

The clips are only used for diagnostics; they are written under
``tools/tmp/mic_probe/`` which is gitignored.

Run:  python tools/mic_probe_kws.py --source mic      [--seconds 4]
      python tools/mic_probe_kws.py --source voicerec
"""
from __future__ import annotations

import argparse
import os
import subprocess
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
TMP = ROOT.parent / "tools/tmp/mic_probe"
TMP.mkdir(parents=True, exist_ok=True)
base.MODEL = MODEL

ADB = ROOT.parent / "tools/platform-tools/adb.exe"


def record(tag: str, source: str, seconds: int) -> Path:
    """Record a clip *inside* the app's uid via the app's own code path.

    ``adb shell`` runs as root, so ``AudioSource.MIC`` via shell is a different
    (and often silent) path than the app's. We therefore ask the app to record
    by toggling the ``use_voicerec`` marker, restarting the service and letting
    the standby loop run -- then dump the last N seconds through the existing
    ``MIC_FLOW`` level statistics. That only gives levels, not the waveform,
    so the waveform capture is done with ``tinycap`` from the shell instead.
    """
    wav = TMP / f"{tag}.wav"
    cmd = [
        str(ADB), "shell",
        f"rm -f /data/local/tmp/{tag}.wav; "
        f"tinycap /data/local/tmp/{tag}.wav -D 0 -d 0 -c 2 -r 16000 -b 16 -T {seconds}",
    ]
    subprocess.run(cmd, check=False, capture_output=True)
    subprocess.run([str(ADB), "pull", f"/data/local/tmp/{tag}.wav", str(wav)],
                   check=False, capture_output=True)
    return wav


def read_wav(path: Path) -> np.ndarray:
    """16-bit PCM WAV -> float32 mono at 16 kHz (takes the left channel)."""
    import wave
    with wave.open(str(path), "rb") as f:
        nch = f.getnchannels()
        raw = f.readframes(f.getnframes())
    pcm = np.frombuffer(raw, dtype="<i2").astype(np.float32)
    if nch > 1:
        pcm = pcm.reshape(-1, nch)[:, 0]
    return pcm / 32768.0


def agc(x: np.ndarray, target_rms: float = 2600.0 / 32768.0,
        noise_floor: float = 30.0 / 32768.0,
        min_gain: float = 1.0, max_gain: float = 40.0,
        smooth: float = 0.50, block: int = 320) -> np.ndarray:
    """Same block-wise RMS AGC as WakeEndpoint.captureLoop."""
    out = np.empty_like(x)
    gain = 1.0
    for i in range(0, len(x), block):
        chunk = x[i:i + block]
        rms = float(np.sqrt(np.mean(chunk ** 2) + 1e-12))
        if rms > noise_floor:
            desired = min(max(target_rms / rms, min_gain), max_gain)
        else:
            desired = min_gain
        gain += smooth * (desired - gain)
        out[i:i + block] = np.clip(chunk * gain, -0.98, 0.98)
    return out


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--source", default="mic", choices=["mic", "voicerec"])
    ap.add_argument("--seconds", type=int, default=4)
    ap.add_argument("--raw", action="store_true", help="skip the app's AGC")
    args = ap.parse_args()

    tag = f"{args.source}_{'raw' if args.raw else 'agc'}"
    print(f"recording {args.seconds}s via tinycap (source marker is NOT applied "
          f"to tinycap; this captures the HAL default path) -> {tag}", flush=True)
    wav = record(tag, args.source, args.seconds)
    if not wav.is_file():
        print("capture failed -- is the device connected and is tinycap present?")
        return
    x = read_wav(wav)
    if not args.raw:
        x = agc(x)
    rms = float(np.sqrt(np.mean(x ** 2)))
    peak = float(np.max(np.abs(x))) if len(x) else 0.0
    print(f"clip: {len(x)/16000:.2f}s  rms={rms*32768:.0f}  peak={peak*32768:.0f}")

    kw = base.MODEL / "wake.txt"
    lines = kw.read_text(encoding="utf-8") if kw.is_file() else \
        "d òu b āo :2.5 #0.20 @豆包\nh uí d ào x iǎo ài :3.0 #0.10 @回到小爱\n"
    engine = base.build_spotter(lines, ("x", 3.0, 0.10, 8, 0))
    hit, which = base.spot(engine, x.astype(np.float32))
    print(f"KWS: hit={hit} keyword={which!r}")


if __name__ == "__main__":
    main()
