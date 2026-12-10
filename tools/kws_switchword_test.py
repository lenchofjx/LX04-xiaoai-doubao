"""Offline validation of the voice-switch keyword 「回到小爱」.

The voice-switch runs in a SECOND, INDEPENDENT KeywordSpotter so it cannot
steal beam from the main wake word (`d òu b āo`). This script checks:

  1. recall across speaking rates / connected-speech distortions
  2. false alarms on everyday speech, especially phrases containing 小爱 / 回到
  3. **cross-talk**: saying 豆包 must NOT trigger the switch spotter, and
     saying 回到小爱 must NOT trigger the main spotter

Run: python run/kws_switchword_test.py [--regen]
"""
from __future__ import annotations

import asyncio
import sys
import time
from pathlib import Path

import numpy as np

import kws_speedtest as base

TMP = base.TMP
TMP.mkdir(parents=True, exist_ok=True)

# (tag, text, rate). Positive = things the user might actually say to switch.
SWITCH_POS = [
    ("sw_normal", "回到小爱", "+0%"),
    ("sw_slow30", "回到小爱", "-30%"),
    ("sw_slow50", "回到小爱", "-50%"),
    ("sw_fast20", "回到小爱", "+20%"),
    ("sw_fast40", "回到小爱", "+40%"),
    ("sw_spaced", "回 到 小 爱", "+0%"),
    ("sw_spacedslow", "回 到 小 爱", "-25%"),
    ("sw_short", "回小爱", "+0%"),          # connected speech drops 到
    ("sw_qiedao", "切到小爱", "+0%"),       # alternative phrasing
    ("sw_xiaoai", "小爱", "+0%"),           # short, only useful as a variant
]

# Negatives: normal conversation + deliberately confusable phrases.
SWITCH_NEG = [
    ("ng_weather", "今天天气怎么样", "+0%"),
    ("ng_story", "给我讲一个故事吧", "+0%"),
    ("ng_numbers", "一二三四五六七", "+0%"),
    ("ng_doubao", "豆包", "+0%"),                    # CRITICAL cross-talk
    ("ng_doubao2", "豆包豆包", "+0%"),               # CRITICAL cross-talk
    ("ng_doubao_q", "豆包是什么", "+0%"),
    ("ng_xiaoai_tongxue", "小爱同学", "+0%"),        # CRITICAL: firmware wake word
    ("ng_xiaoai_q", "小爱同学今天天气怎么样", "+0%"),
    ("ng_hui", "回到家里去", "+0%"),
    ("ng_hui2", "我想回到刚才那一页", "+0%"),
    ("ng_xiaoai_sent", "小爱你能帮我吗", "+0%"),
    ("ng_qie", "切换一下这首歌", "+0%"),
    ("ng_back", "返回上一页", "+0%"),
    ("ng_english", "hello how are you", "+0%"),
]

# (name, keywords_file content). Per-line :score / #threshold override globals.
CANDIDATES = {
    "full_025": "h uí d ào x iǎo ài :2.0 #0.25 @回到小爱\n",
    "full_035": "h uí d ào x iǎo ài :2.0 #0.35 @回到小爱\n",
    "full_015": "h uí d ào x iào ài :3.0 #0.15 @回到小爱\n".replace("x iào", "x iǎo"),
    "full_010": "h uí d ào x iǎo ài :3.0 #0.10 @回到小爱\n",
    "full+short": (
        "h uí d ào x iǎo ài :2.0 #0.25 @回到小爱\n"
        "h uí x iǎo ài :2.0 #0.30 @回小爱\n"
    ),
    "full+xiaoai": (
        "h uí d ào x iǎo ài :2.0 #0.25 @回到小爱\n"
        "x iǎo ài :2.0 #0.40 @小爱\n"
    ),
    "all3": (
        "h uí d ào x iǎo ài :2.0 #0.25 @回到小爱\n"
        "h uí x iǎo ài :2.0 #0.30 @回小爱\n"
        "x iǎo ài :2.0 #0.40 @小爱\n"
    ),
}

DEVICE_CFG = ("device", 3.0, 0.10, 8, 0)


def ensure_samples(regen: bool) -> dict[str, np.ndarray]:
    jobs = SWITCH_POS + SWITCH_NEG
    for tag, text, rate in jobs:
        mp3 = TMP / f"{tag}.mp3"
        if regen or not mp3.is_file() or mp3.stat().st_size < 1000:
            # edge-tts occasionally times out on the websocket handshake; retry.
            for attempt in range(3):
                try:
                    asyncio.run(base.tts(text, rate, mp3))
                    break
                except Exception:
                    if attempt == 2:
                        raise
                    time.sleep(1.5)
    out: dict[str, np.ndarray] = {}
    for tag, _, _ in jobs:
        out[tag] = base.decode_mp3(TMP / f"{tag}.mp3")
    out["silence"] = np.zeros(48000, dtype=np.float32)
    out["noise"] = (np.random.default_rng(11).standard_normal(48000) * 0.02).astype(np.float32)
    return out


def main() -> None:
    regen = "--regen" in sys.argv
    samples = ensure_samples(regen)
    pos = [t for t, _, _ in SWITCH_POS]
    neg = [t for t, _, _ in SWITCH_NEG] + ["silence", "noise"]

    print(f"positives={len(pos)} negatives={len(neg)}")
    print("=" * 96)
    for name, kw in CANDIDATES.items():
        engine = base.build_spotter(kw, DEVICE_CFG)
        # spot() creates a fresh stream per sample, so samples are independent.
        hits = {t: base.spot(engine, samples[t])[0] for t in pos + neg}
        miss = [t for t in pos if not hits[t]]
        bad = [t for t in neg if hits[t]]
        print(f"{name:14s} recall={sum(hits[t] for t in pos):2d}/{len(pos)} "
              f"fa={len(bad):2d}/{len(neg)}  miss={miss}")
        print(f"{'':14s} false_alarms={bad}")
        del engine

    print("=" * 96)
    print("Cross-talk check with the MAIN wake word (d òu b āo :2.5 #0.20 @豆包):")
    main_engine = base.build_spotter("d òu b āo :2.5 #0.20 @豆包\n", DEVICE_CFG)
    for t in pos + ["ng_doubao", "ng_doubao2"]:
        hit, kw = base.spot(main_engine, samples[t])
        print(f"  main <- {t:22s} hit={hit} kw={kw}")
    del main_engine


if __name__ == "__main__":
    main()
