"""Offline test: does a *family of pinyin variants* of one wake word rescale the
recall/speed trade-off the way the Android XiaoZhi client does it?

Motivation
----------
The community Android XiaoZhi client (`com.huihongcloud.xiaozhi`, v1.8) ships a
keyword file in which each wake word appears **four times**, spelled with
different tone treatments of the same syllables::

    x iǎo zh ì x iǎo zh ì @小智小智      (both syllables toned)
    x iǎo zh x iǎo zh     @小智小智      (second syllable tone-less)
    x iǎo z ì x iǎo z ì   @小智小智      (z / zì instead of zh / zhì)
    x iǎo z x iǎo z       @小智小智
    ... (the same four for 你好小智)

(the tone-less forms only exist because this model's tokens.txt carries a few
untoned units such as ``zh``/``ou``/``ao``; most are toned only)

Why this could help: the decoder triggers when the *acoustic* probability of the
whole token sequence clears a threshold. A speaker who slurs, rushes or
under-articulates a tone (very common for tone-2/tone-4 syllables in fast
Chinese) produces a sequence that matches ONE spelling better than the others.
Extra spellings are alternative alignments of the same audio, so recall can go
up "for free" -- while false alarms only rise if an unrelated utterance happens
to satisfy one of the added spellings.

The cost is beam contention: every added line competes for `max_active_paths`.

This script measures, for a fixed word set, a matrix of
  {single spelling} vs {tone-swallowed variant} vs {both} vs {four-way family}
  x {threshold} x {max_active_paths}
on generated positives across speaking rates plus a negative set.

Run: python tools/kws_variant_family_test.py
"""
from __future__ import annotations

import asyncio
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
TMP = Path(os.environ.get("KWS_TMP", ROOT.parent / "tools/tmp/kws_family"))
TMP.mkdir(parents=True, exist_ok=True)
base.MODEL = MODEL

TOKENS = MODEL / "tokens.txt"


def units() -> set[str]:
    out = set()
    for line in TOKENS.read_text(encoding="utf-8").splitlines():
        parts = line.split()
        if parts:
            out.add(parts[0])
    return out


TOKEN_UNITS = units()

# --- words under test ------------------------------------------------------
# tokens are the APK spelling (tone-2 health check below), variants are the
# alternative spellings we try to add. A variant is only legal if every unit
# is present in tokens.txt, otherwise the engine silently drops the line.
WORDS = {
    "doubao": {
        "zh": "豆包",
        "main": "d òu b āo",
        "variants": [
            ("neh", "d òu b ao"),        # 包 read tone-less (轻声)
            ("neu", "d ou b āo"),        # 豆 read tone-less
            ("both", "d ou b ao"),       # both tone-less
        ],
    },
    "nihaodoubao": {
        "zh": "你好豆包",
        "main": "n ǐ h ǎo d òu b āo",
        "variants": [
            ("hao_light", "n ǐ h ao d òu b āo"),       # 好 → 轻声
            ("bao_light", "n ǐ h ǎo d òu b ao"),       # 包 → 轻声
            ("both_light", "n ǐ h ao d òu b ao"),
        ],
    },
}

RATES = [("slow30", "-30%"), ("normal", "+0%"), ("fast20", "+20%"), ("fast60", "+60%")]

NEG = [
    ("neg_weather", "今天天气怎么样"),
    ("neg_story", "给我讲一个故事吧"),
    ("neg_xiaoai", "小爱同学"),
    ("neg_numbers", "一二三四五六七"),
    ("neg_music", "放一首音乐"),
    ("neg_time", "现在几点了"),
    ("neg_hello", "喂你好"),
    ("neg_bao", "书包"),
    ("neg_tudou", "土豆"),
    ("neg_hongdou", "红豆"),
    ("neg_baozi", "包子"),
    ("neg_doubao1", "豆包是什么"),
    ("neg_xiaodou", "小豆是谁"),
    ("neg_doubaoshu", "豆包树"),
    ("neg_doufubao", "豆腐包"),
    ("neg_haobao", "好饱"),
]

# (paths, threshold). score stays at the shipping value.
CFGS = [(8, 0.15), (8, 0.10), (12, 0.10), (16, 0.10)]


def legal(tokens: str) -> bool:
    return all(u in TOKEN_UNITS for u in tokens.split())


def ensure_samples() -> None:
    jobs = []
    for key, spec in WORDS.items():
        for tag, rate in RATES:
            jobs.append((f"{key}_{tag}", spec["zh"], rate))
    for tag, text in NEG:
        jobs.append((tag, text, "+0%"))
    for tag, text, rate in jobs:
        mp3 = TMP / f"{tag}.mp3"
        if mp3.exists() and mp3.stat().st_size > 1000:
            continue
        for attempt in range(4):
            try:
                asyncio.run(base.tts(text, rate, mp3))
                break
            except Exception as exc:  # noqa: BLE001 - network flake, retry
                print(f"  tts retry {tag} ({type(exc).__name__})", flush=True)
                if mp3.exists():
                    mp3.unlink()
    missing = [t for t, _, _ in jobs if not (TMP / f"{t}.mp3").exists()]
    if missing:
        print(f"  !! missing samples: {missing}")
        sys.exit(1)


def pcm(tag: str) -> np.ndarray:
    return base.decode_mp3(TMP / f"{tag}.mp3")


def evaluate(kw_lines: list[str], paths: int, thr: float,
             pos: list[str], neg: list[str]) -> tuple[dict[str, bool], list[str]]:
    text = "".join(kw_lines)
    engine = base.build_spotter(text, ("x", 3.0, thr, paths, 0))
    hits = {t: base.spot(engine, pcm(t))[0] for t in pos}
    fa = [t for t in neg if base.spot(engine, pcm(t))[0]]
    del engine
    return hits, fa


def line_for(tokens: str, zh: str, thr: float | None = None) -> str:
    suffix = f"#{thr:.2f}" if thr is not None else ""
    return f"{tokens} :3.0 {suffix} @{zh}\n".replace("  ", " ")


def main() -> None:
    print("preparing samples ...", flush=True)
    ensure_samples()

    for key, spec in WORDS.items():
        print("\n" + "=" * 92)
        print(f"WORD {spec['zh']}   main='{spec['main']}'")
        print("=" * 92)
        usable, skipped = [], []
        for name, toks in spec["variants"]:
            (usable if legal(toks) else skipped).append((name, toks))
            print(f"  variant {name:12s} '{toks}'  {'OK' if legal(toks) else 'OOV -> unusable'}")

        pos = [f"{key}_{t}" for t, _ in RATES]
        files = {
            "single": [line_for(spec["main"], spec["zh"])],
            "main+1": [line_for(spec["main"], spec["zh"])]
                      + [line_for(t, spec["zh"]) for _, t in usable[:1]],
            "main+all": [line_for(spec["main"], spec["zh"])]
                        + [line_for(t, spec["zh"]) for _, t in usable],
        }
        for cfg_paths, thr in CFGS:
            print(f"\n-- max_active_paths={cfg_paths} threshold={thr:.2f} "
                  f"score=3.0 (per-line thresholds removed) --")
            print(f"{'file':10s} {'recall':>8s}   {'false alarms':>13s}   misses")
            for name, lines in files.items():
                hits, fa = evaluate(lines, cfg_paths, thr, pos, list(t for t, _ in NEG))
                n = sum(hits.values())
                miss = [t.split("_", 1)[1] for t, v in hits.items() if not v]
                print(f"{name:10s} {n:4d}/{len(pos):<4d}  {len(fa):11d}/{len(NEG):<4d}   {miss}")
                if fa:
                    print(f"{'':10s} {'':8s}   FA: {fa}")


if __name__ == "__main__":
    main()
