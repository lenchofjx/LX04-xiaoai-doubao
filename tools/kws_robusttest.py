"""Second offline pass: realistic distortion + false-alarm stress test.

Phase 1 (kws_speedtest.py) showed edge-tts rate changes are too regular to
reproduce the user's "must say it one character at a time" problem -- every
rate hit 9/9 even with the current config. So this script:

  * distorts a normal "豆包豆包" clip the way a human does (swallowed syllables,
    irregular pauses, non-uniform stretching, clipped tail), and
  * uses a much larger negative set (near-sounding words, daily commands,
    long speech, silence, noise) to price the false-alarm cost of loosening.

Goal: pick a wake.txt that can be pushed to /data/data/.../files/model/wake.txt
WITHOUT rebuilding the APK (VoiceService only extracts missing model files).
"""
from __future__ import annotations

import asyncio
import sys
from pathlib import Path

import numpy as np

import kws_speedtest as base

TMP = base.TMP
TMP.mkdir(parents=True, exist_ok=True)

EXTRA_NEG_TEXT = [
    ("neg_dousha", "我要吃豆沙包"),
    ("neg_baozi", "包子真好吃"),
    ("neg_shubao", "我的书包在哪里"),
    ("neg_mianbao", "早上面包烤好了"),
    ("neg_hongdou", "红豆汤煮好了"),
    ("neg_tudou", "土豆炖牛肉"),
    ("neg_command", "小爱同学帮我开灯"),
    ("neg_music", "给我放一首歌"),
    ("neg_story2", "妈妈我想听一个长长的故事"),
    ("neg_time", "现在几点了呀"),
    ("neg_hello", "你好呀见到你真高兴"),
    ("neg_long", "今天天气真不错我们一起去公园玩吧顺便买点吃的好不好"),
]

CANDIDATES = {
    "current": (
        "d òu b āo d òu b āo @豆包豆包\n"
        "d òu b āo d òu d òu @豆包豆豆\n"
    ),
    "conservative": (
        "d òu b āo d òu b āo :4.0 #0.07 @豆包豆包\n"
        "d òu b āo d òu d òu :3.5 #0.10 @豆包豆豆\n"
    ),
    "plus_short_strict": (
        "d òu b āo d òu b āo :4.5 #0.06 @豆包豆包\n"
        "d òu b āo d òu d òu :4.0 #0.10 @豆包豆豆\n"
        "d òu b āo :1.5 #0.45 @豆包\n"
    ),
    "plus_short_mid": (
        "d òu b āo d òu b āo :5.0 #0.05 @豆包豆包\n"
        "d òu b āo d òu d òu :4.5 #0.08 @豆包豆豆\n"
        "d òu b āo :2.0 #0.35 @豆包\n"
        "x iǎo d òu b āo :3.0 #0.25 @小豆包\n"
    ),
}

CONFIGS = [
    ("device", 3.0, 0.10, 8, 0),
    ("loose", 4.5, 0.05, 16, 0),
]


def resample(pcm: np.ndarray, factor: float) -> np.ndarray:
    """Linear resample by `factor` (>1 = slower/longer). Changes pitch too."""
    n = max(1, int(len(pcm) / factor))
    idx = np.linspace(0, len(pcm) - 1, n)
    return np.interp(idx, np.arange(len(pcm)), pcm).astype(np.float32)


def distortions(normal: np.ndarray) -> dict[str, np.ndarray]:
    rng = np.random.default_rng(20261209)
    out = {"clean": normal}
    out["tail70"] = normal[: int(len(normal) * 0.70)]
    out["tail50"] = normal[: int(len(normal) * 0.50)]
    # Swallow short chunks: what happens when someone says it too fast.
    for pct in (10, 20):
        block = 160  # 10 ms
        keep = []
        for i in range(0, len(normal), block):
            if rng.random() * 100 >= pct:
                keep.append(normal[i : i + block])
        out[f"swallow{pct}"] = np.concatenate(keep)
    # Irregular inter-syllable gaps: the "one character at a time" cadence.
    pieces, step = [], int(0.28 * 16000)
    for i in range(0, len(normal), step):
        pieces.append(normal[i : i + step])
        pieces.append(np.zeros(int(rng.uniform(0.08, 0.24) * 16000), dtype=np.float32))
    out["gaps"] = np.concatenate(pieces)
    # Non-uniform stretching: front dragged out, back rushed.
    a, b = int(len(normal) * 0.45), int(len(normal) * 0.45)
    out["nonuniform"] = np.concatenate([
        resample(normal[:a], 1.5), normal[a : a + b], resample(normal[a + b :], 0.7)
    ])
    out["pitchfast"] = resample(normal, 0.75)
    out["pitchslow"] = resample(normal, 1.4)
    return out


def main() -> None:
    print("generating extra negative clips ...", flush=True)
    for tag, text in EXTRA_NEG_TEXT:
        mp3 = TMP / f"{tag}.mp3"
        if not mp3.exists():
            asyncio.run(base.tts(text, "+0%", mp3))
    negatives = {tag: base.decode_mp3(TMP / f"{tag}.mp3") for tag, _ in EXTRA_NEG_TEXT}
    for tag, _, _ in base.NEGATIVES:
        negatives[tag] = base.decode_mp3(TMP / f"{tag}.mp3")
    negatives["silence"] = np.zeros(16000 * 3, dtype=np.float32)
    rng = np.random.default_rng(7)
    negatives["noise"] = (rng.standard_normal(16000 * 3) * 0.02).astype(np.float32)
    print(f"  {len(negatives)} negative clips\n", flush=True)

    positive = distortions(base.decode_mp3(TMP / "normal.mp3"))
    print(f"  distorted positives: {', '.join(positive)}\n", flush=True)

    ptags, ntags = list(positive), list(negatives)
    rows = []
    for name, kwtext in CANDIDATES.items():
        for cfg in CONFIGS:
            engine = base.build_spotter(kwtext, cfg)
            pos = {t: base.spot(engine, positive[t])[0] for t in ptags}
            neg = {t: base.spot(engine, negatives[t])[0] for t in ntags}
            rows.append((name, cfg, pos, neg))
            del engine
            print(f"[{name:18s} {cfg[0]:7s}] recall={sum(pos.values())}/{len(pos)} "
                  f"false_alarm={sum(neg.values())}/{len(neg)}", flush=True)

    print("\n=== RECALL on distorted 豆包豆包 ===")
    print("candidate".ljust(28) + "".join(t[:9].rjust(10) for t in ptags))
    for name, cfg, pos, neg in rows:
        print(f"{name}/{cfg[0]}".ljust(28) + "".join(
            ("Y" if pos[t] else ".").rjust(10) for t in ptags))

    print("\n=== FALSE ALARMS (triggered clips) ===")
    for name, cfg, pos, neg in rows:
        bad = [t for t in ntags if neg[t]]
        print(f"  {name:18s} {cfg[0]:7s}  {len(bad)}/{len(neg)}  {', '.join(bad) if bad else '-'}")

    print("\n=== VERDICT ===")
    for name, cfg, pos, neg in rows:
        print(f"  {name:18s} {cfg[0]:7s}  recall={sum(pos.values()):2d}/{len(pos)}  "
              f"fa={sum(neg.values()):2d}/{len(neg)}")


if __name__ == "__main__":
    main()
