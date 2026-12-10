"""Offline sweep for the LX04 wake word speed sensitivity.

Generates "豆包豆包" at several speaking rates with edge-tts, decodes to 16 kHz
mono PCM, then runs the exact sherpa-onnx KWS model shipped in the APK against
several (keywords_score, keywords_threshold, max_active_paths,
num_trailing_blanks) configurations and several keywords_file variants.

Also runs negative samples (unrelated speech) so that loosening the threshold
can be judged against the false-alarm cost instead of recall alone.

Run:  python run/kws_speedtest.py [--regen]
"""
from __future__ import annotations

import asyncio
import itertools
import sys
import wave
from pathlib import Path

import numpy as np

ROOT = Path(__file__).resolve().parent.parent
MODEL = ROOT / "vendor/kws-extract/sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01-mobile"
TMP = ROOT.parent / "tools/tmp/kws"
TMP.mkdir(parents=True, exist_ok=True)

VOICE = "zh-CN-XiaoxiaoNeural"

# (tag, text, rate) -- rate is edge-tts speech rate, not post-hoc resampling.
# The spaced text makes the TTS insert inter-syllable pauses, approximating the
# "one character at a time" cadence the user says is required today.
POSITIVES = [
    ("slow50", "豆包豆包", "-50%"),
    ("slow30", "豆包豆包", "-30%"),
    ("slow10", "豆包豆包", "-10%"),
    ("normal", "豆包豆包", "+0%"),
    ("fast20", "豆包豆包", "+20%"),
    ("fast40", "豆包豆包", "+40%"),
    ("fast60", "豆包豆包", "+60%"),
    ("spaced", "豆 包 豆 包", "+0%"),
    ("spacedslow", "豆 包 豆 包", "-25%"),
    ("short", "豆包", "+0%"),
    ("shortslow", "豆包", "-30%"),
]
NEGATIVES = [
    ("neg_weather", "今天天气怎么样", "+0%"),
    ("neg_story", "给我讲一个故事吧", "+0%"),
    ("neg_xiaoai", "小爱同学", "+0%"),
    ("neg_doubao1", "豆包是什么", "+0%"),
    ("neg_numbers", "一二三四五六七", "+0%"),
]

# Candidate keywords_file contents. The official KWS docs confirm that
# ":score" and "#threshold" on each line override the global defaults.
BASIC = (
    "d òu b āo d òu b āo @豆包豆包\n"
    "d òu b āo d òu d òu @豆包豆豆\n"
)
PERWORD = (
    "d òu b āo d òu b āo :4.5 #0.05 @豆包豆包\n"
    "d òu b āo d òu d òu :4.0 #0.08 @豆包豆豆\n"
    "d òu b āo :2.0 #0.35 @豆包\n"
    "x iǎo d òu b āo :3.0 #0.20 @小豆包\n"
)
# Note: this model's tokens.txt has no tone-less "ao", so a轻声 variant is not
# expressible -- every syllable must map to a token present in tokens.txt.
VARIANTS = (
    "d òu b āo d òu b āo :5.0 #0.03 @豆包豆包\n"
    "d òu b āo d òu d òu :4.5 #0.05 @豆包豆豆\n"
    "d òu b āo :2.5 #0.30 @豆包\n"
    "x iǎo d òu b āo :3.5 #0.15 @小豆包\n"
)
KEYWORD_SETS = {"basic": BASIC, "perword": PERWORD, "variants": VARIANTS}

# (tag, score, threshold, max_active_paths, num_trailing_blanks)
CONFIGS = [
    ("device", 3.0, 0.10, 8, 0),
    ("official", 1.0, 0.25, 4, 1),
    ("loose", 4.5, 0.05, 16, 0),
    ("loose_t1", 5.0, 0.04, 16, 1),
    ("mid", 4.0, 0.08, 12, 1),
]


async def tts(text: str, rate: str, out: Path) -> None:
    import edge_tts
    await edge_tts.Communicate(text, VOICE, rate=rate).save(str(out))


def decode_mp3(path: Path) -> np.ndarray:
    import miniaudio
    dec = miniaudio.decode_file(
        str(path),
        output_format=miniaudio.SampleFormat.SIGNED16,
        nchannels=1,
        sample_rate=16000,
    )
    pcm = np.frombuffer(dec.samples, dtype="<i2").astype(np.float32) / 32768.0
    return pcm


def ensure_samples(regen: bool) -> dict[str, np.ndarray]:
    jobs = POSITIVES + NEGATIVES
    for tag, text, rate in jobs:
        mp3 = TMP / f"{tag}.mp3"
        if regen or not mp3.exists():
            asyncio.run(tts(text, rate, mp3))
    out = {}
    for tag, _, _ in jobs:
        out[tag] = decode_mp3(TMP / f"{tag}.mp3")
    return out


def build_spotter(kw_text: str, cfg):
    import sherpa_onnx
    import tempfile

    _, score, thr, paths, trailing = cfg
    with tempfile.NamedTemporaryFile("w", suffix=".txt", delete=False, encoding="utf-8") as f:
        f.write(kw_text)
        kwfile = f.name
    spotter = sherpa_onnx.KeywordSpotter(
        tokens=str(MODEL / "tokens.txt"),
        encoder=str(MODEL / "encoder-epoch-12-avg-2-chunk-16-left-64.onnx"),
        decoder=str(MODEL / "decoder-epoch-12-avg-2-chunk-16-left-64.onnx"),
        joiner=str(MODEL / "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"),
        keywords_file=kwfile,
        num_threads=2,
        max_active_paths=paths,
        keywords_score=score,
        keywords_threshold=thr,
        num_trailing_blanks=trailing,
        provider="cpu",
    )
    Path(kwfile).unlink(missing_ok=True)
    return spotter


def spot(spotter, pcm: np.ndarray) -> tuple[bool, str]:
    stream = spotter.create_stream()
    # Mirror the APK: 320 samples (20 ms) per read.
    hit, kw = False, ""
    for i in range(0, len(pcm), 320):
        stream.accept_waveform(16000, pcm[i : i + 320])
        while spotter.is_ready(stream):
            spotter.decode_stream(stream)
        r = spotter.get_result(stream)
        name = getattr(r, "keyword", None) or (r if isinstance(r, str) else "")
        if name:
            hit, kw = True, name
            spotter.reset_stream(stream)
    return hit, kw


def main() -> None:
    regen = "--regen" in sys.argv
    print("preparing samples (edge-tts + miniaudio) ...", flush=True)
    samples = ensure_samples(regen)
    print(f"  {len(samples)} clips, "
          f"positive durations: " + ", ".join(
              f"{t}={len(samples[t])/16000:.2f}s" for t, _, _ in POSITIVES) + "\n", flush=True)

    pos = [t for t, _, _ in POSITIVES]
    neg = [t for t, _, _ in NEGATIVES]
    rows = []
    for setname, kwtext in KEYWORD_SETS.items():
        for cfg in CONFIGS:
            engine = build_spotter(kwtext, cfg)
            hits = {}
            for tag in pos + neg:
                hits[tag] = spot(engine, samples[tag])
            rows.append((setname, cfg, hits))
            del engine
            print(f"[{setname:8s} {cfg[0]:9s}] done", flush=True)

    print("\n=== RECALL on 豆包豆包 @ different rates (1=hit) ===")
    header = "set / cfg".ljust(22) + "".join(t[:9].rjust(10) for t in pos)
    print(header)
    for setname, cfg, hits in rows:
        line = f"{setname}/{cfg[0]}".ljust(22) + "".join(
            ("Y" if hits[t][0] else ".").rjust(10) for t in pos)
        print(line)

    print("\n=== FALSE ALARMS on unrelated speech (should be all .) ===")
    print("set / cfg".ljust(22) + "".join(t[:9].rjust(10) for t in neg))
    for setname, cfg, hits in rows:
        line = f"{setname}/{cfg[0]}".ljust(22) + "".join(
            ("Y" if hits[t][0] else ".").rjust(10) for t in neg)
        print(line)

    print("\n=== SUMMARY: recall / false alarms ===")
    for setname, cfg, hits in rows:
        r = sum(hits[t][0] for t in pos[:9])  # exclude the two short-word clips
        fa = sum(hits[t][0] for t in neg)
        print(f"  {setname:8s} {cfg[0]:9s}  recall={r}/9  false_alarm={fa}/{len(neg)}"
              f"  (global score={cfg[1]} thr={cfg[2]} paths={cfg[3]} trailing={cfg[4]})")


if __name__ == "__main__":
    main()
