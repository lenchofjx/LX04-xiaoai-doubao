"""Stress-test candidate wake words the way the user actually speaks.

The user reported (2026-12-11) that among the shipped candidates, only
「你好豆包」 wakes reliably; the rest require deliberate, standardised
pronunciation. It is also reported from real use that 小智 / 小爱 handle fast
speech, distance and loudness much better.

This script quantifies the gap on the dimensions the user named:

  1. speaking rate   (-30% / +0% / +20% / +60%)
  2. loudness/距离   (full-scale vs attenuated to simulate far-field)
  3. prefix effect   (「你好X」 vs 「X同学」 vs 「X小X」)

Attenuation is a crude far-field proxy: real distance also adds reverberation
and noise, which this does NOT model. Use it to rank candidates against each
other, not as an absolute field measurement.

Run: python tools/kws_stress_test.py [--with-baseline]
"""
from __future__ import annotations

import asyncio
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import numpy as np

import kws_speedtest as base

if os.environ.get("KWS_MODEL"):
    base.MODEL = Path(os.environ["KWS_MODEL"])

TMP = Path(os.environ.get("KWS_TMP", base.ROOT.parent / "tools/tmp/kws_stress"))
TMP.mkdir(parents=True, exist_ok=True)

# Words to compare. Every token string is ppinyin-expressible in this model's
# tokens.txt (verified with sherpa_onnx.text2token, tokens_type='ppinyin').
CANDIDATES = [
    ("nihaodoubao", "你好豆包", "n ǐ h ǎo d òu b āo", ":3.0", "#0.15"),
    ("doubao", "豆包", "d òu b āo", ":2.5", "#0.20"),
    ("doubaodoubao", "豆包豆包", "d òu b āo d òu b āo", ":3.0", "#0.15"),
    ("nihaoxiaodou", "你好小豆", "n ǐ h ǎo x iǎo d òu", ":3.0", "#0.15"),
    ("doubaotongxue", "豆包同学", "d òu b āo t óng x ué", ":3.0", "#0.15"),
]

RATES = [("slow30", "-30%"), ("normal", "+0%"), ("fast20", "+20%"), ("fast60", "+60%")]

# Far-field proxy: scale the waveform down. -20 dB ~ 10x distance, -30 dB ~ 32x.
ATTENUATIONS = [("1.00", 1.0), ("0.30", 0.30), ("0.10", 0.10), ("0.03", 0.03)]

DEVICE = ("device", 3.0, 0.10, 8, 0)
CHUNK8 = ("chunk8", 3.0, 0.10, 8, 0)


def ensure_samples() -> None:
    for alias, text, _, _, _ in CANDIDATES:
        for tag, rate in RATES:
            mp3 = TMP / f"{alias}_{tag}.mp3"
            if not mp3.exists():
                asyncio.run(base.tts(text, rate, mp3))


def kw_line(tokens: str, score: str, thr: str, zh: str) -> str:
    return f"{tokens} {score} {thr} @{zh}\n"


def spot_at(engine, pcm: np.ndarray, gain: float) -> bool:
    """Re-run one clip at a given attenuation, both engines reset between."""
    return base.spot(engine, (pcm * gain).astype(np.float32))[0]


def main() -> None:
    ensure_samples()
    print("=" * 104)
    print("RECALL vs SPEAKING RATE (full level, device config paths=8)")
    print("=" * 104)
    print(f"{'candidate':12s} " + "".join(f"{t:>10s}" for t, _ in RATES) + "   total")
    for alias, zh, tokens, score, thr in CANDIDATES:
        engine = base.build_spotter(kw_line(tokens, score, thr, zh), DEVICE)
        marks, hits = [], 0
        for tag, _ in RATES:
            pcm = base.decode_mp3(TMP / f"{alias}_{tag}.mp3")
            ok = spot_at(engine, pcm, 1.0)
            marks.append("Y" if ok else ".")
            hits += 1 if ok else 0
        del engine
        print(f"{zh:12s} " + "".join(f"{m:>10s}" for m in marks) + f"   {hits}/4")

    print()
    print("=" * 104)
    print("RECALL vs ATTENUATION (normal rate; crude far-field proxy, NO reverb/noise)")
    print("=" * 104)
    print(f"{'candidate':12s} " + "".join(f"{a:>10s}" for a, _ in ATTENUATIONS) + "   total")
    for alias, zh, tokens, score, thr in CANDIDATES:
        engine = base.build_spotter(kw_line(tokens, score, thr, zh), DEVICE)
        pcm = base.decode_mp3(TMP / f"{alias}_normal.mp3")
        marks, hits = [], 0
        for _, gain in ATTENUATIONS:
            ok = spot_at(engine, pcm, gain)
            marks.append("Y" if ok else ".")
            hits += 1 if ok else 0
        del engine
        print(f"{zh:12s} " + "".join(f"{m:>10s}" for m in marks) + f"   {hits}/4")

    print()
    print("=" * 104)
    print("THRESHOLD SWEEP on the best-practice word 你好豆包 (does loosening help?)")
    print("=" * 104)
    tokens, zh = "n ǐ h ǎo d òu b āo", "你好豆包"
    for thr in ("#0.15", "#0.10", "#0.06", "#0.04"):
        for score in (":3.0", ":4.5"):
            engine = base.build_spotter(kw_line(tokens, score, thr, zh), DEVICE)
            rate_marks = ""
            for tag, _ in RATES:
                pcm = base.decode_mp3(TMP / f"nihaodoubao_{tag}.mp3")
                rate_marks += "Y" if spot_at(engine, pcm, 1.0) else "."
            far_marks = ""
            pcm = base.decode_mp3(TMP / "nihaodoubao_normal.mp3")
            for _, gain in ATTENUATIONS:
                far_marks += "Y" if spot_at(engine, pcm, gain) else "."
            del engine
            print(f"  score={score} thr={thr}  rate={rate_marks}  far={far_marks}")

    print()
    print("=" * 104)
    print("FALSE ALARMS on everyday speech (device config) — must stay near zero")
    print("=" * 104)
    neg_texts = [
        ("neg_weather", "今天天气怎么样"), ("neg_story", "给我讲一个故事吧"),
        ("neg_xiaoai", "小爱同学"), ("neg_numbers", "一二三四五六七"),
        ("neg_music", "放一首音乐"), ("neg_hello", "喂你好"),
        ("neg_nihaox", "你好呀"), ("neg_tongxue", "同学你好"),
        ("neg_doubao1", "豆包是什么"), ("neg_shuxue", "数学题"),
    ]
    for tag, text in neg_texts:
        mp3 = TMP / f"{tag}.mp3"
        if not mp3.exists():
            asyncio.run(base.tts(text, "+0%", mp3))
    for alias, zh, tokens, score, thr in CANDIDATES:
        engine = base.build_spotter(kw_line(tokens, score, thr, zh), DEVICE)
        fired = []
        for tag, _ in neg_texts:
            pcm = base.decode_mp3(TMP / f"{tag}.mp3")
            if base.spot(engine, pcm)[0]:
                fired.append(tag)
        del engine
        print(f"  {zh:10s} {len(fired)}/{len(neg_texts)}  {fired if fired else '-'}")


if __name__ == "__main__":
    main()
