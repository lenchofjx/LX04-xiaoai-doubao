"""Offline evaluation for the fixed candidate wake-word set.

The user wants a *pick one from a fixed list* wake word (option C): the app
offers 「豆包」「豆包豆包」「你好小豆」「豆包同学」「小豆小豆」「小豆同学」 and the
chosen one becomes the single main keyword.

Two things must be measured before that can ship:

  1. Per-word recall. Each candidate must be recognised across speaking rates,
     not just at the nominal pace. A four-syllable word at +60% is the hard case.
  2. False alarms. A candidate that fires on unrelated speech is useless.

The interesting risk is beam contention. The runtime uses max_active_paths=8
(DEVICE config). Every extra keyword eats decoder paths, and a previous
experiment showed that adding `豆包`-prefixed variants *lowered* main-word recall
(8/13 -> 7/13). So this script also measures the shipping configuration
(one keyword only) against a "all candidates at once" configuration.

Run: python tools/kws_candidate_test.py
"""
from __future__ import annotations

import asyncio
import os
import sys
from pathlib import Path

# The embedded Windows Python in tools/python312 ships a python312._pth that
# hard-isolates sys.path, so PYTHONPATH is ignored and sibling modules are not
# importable. Put this script's own directory on the path explicitly.
sys.path.insert(0, str(Path(__file__).resolve().parent))

import numpy as np

import kws_speedtest as base
import kws_robusttest as rb

ROOT = Path(__file__).resolve().parent.parent
# Model dir is NOT in the repo (vendor/ is gitignored: ~100 MB of ONNX). Point
# KWS_MODEL at an existing extract, or run this from the workspace where
# vendor/kws-extract/... lives.
MODEL = Path(os.environ.get(
    "KWS_MODEL",
    ROOT / "vendor/kws-extract/sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01-mobile",
))
TMP = Path(os.environ.get("KWS_TMP", ROOT.parent / "tools/tmp/kws_cand"))
TMP.mkdir(parents=True, exist_ok=True)

# kws_speedtest resolves its own model path at import time; override it so a
# relocated model (KWS_MODEL) is honoured by build_spotter().
base.MODEL = MODEL

VOICE = "zh-CN-XiaoxiaoNeural"

# (alias, chinese text, token string) -- token strings verified against
# sherpa_onnx.text2token(..., tokens_type='ppinyin') with sherpa-onnx 1.13.5,
# the exact version shipped in the APK.
CANDIDATES = [
    ("doubao", "豆包", "d òu b āo"),
    ("doubaodoubao", "豆包豆包", "d òu b āo d òu b āo"),
    ("nihaoxiaodou", "你好小豆", "n ǐ h ǎo x iǎo d òu"),
    ("doubaotongxue", "豆包同学", "d òu b āo t óng x ué"),
    ("xiaodouxiaodou", "小豆小豆", "x iǎo d òu x iǎo d òu"),
    ("xiaodoutongxue", "小豆同学", "x iǎo d òu t óng x ué"),
]

# Per-word score/threshold. The runtime main word is `d òu b āo :2.5 #0.20`.
# Longer words need a different operating point: more syllables means more
# forced-alignment positions, so the same threshold behaves differently.
WORD_CFGS = {
    "doubao": (":2.5", "#0.20"),
    "doubaodoubao": (":3.0", "#0.15"),
    "nihaoxiaodou": (":3.0", "#0.15"),
    "doubaotongxue": (":3.0", "#0.15"),
    "xiaodouxiaodou": (":3.0", "#0.15"),
    "xiaodoutongxue": (":3.0", "#0.15"),
}

# Speaking rates per candidate. "+60%" on a 4-syllable word is brutal.
RATES = [("slow30", "-30%"), ("normal", "+0%"), ("fast20", "+20%"), ("fast60", "+60%")]

# Negative samples: unrelated speech plus phonetically close words that must
# NOT trigger. `neg_xiaoai` (小爱同学) is the important one -- it shares the
# `...同学` suffix with two candidates.
NEG_TEXTS = [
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
    ("neg_tongxue1", "同学你好"),
    ("neg_xiaodou", "小豆是谁"),
    ("neg_nihaoxiaodou", "你好小肚"),
    ("neg_shuxue", "数学题"),
]

DEVICE = ("device", 3.0, 0.10, 8, 0)
PATHS16 = ("paths16", 3.0, 0.10, 16, 0)


def ensure_samples() -> None:
    for alias, text, _ in CANDIDATES:
        for tag, rate in RATES:
            mp3 = TMP / f"{alias}_{tag}.mp3"
            if not mp3.exists():
                asyncio.run(base.tts(text, rate, mp3))
    for tag, text in NEG_TEXTS:
        mp3 = TMP / f"{tag}.mp3"
        if not mp3.exists():
            asyncio.run(base.tts(text, "+0%", mp3))


def keyword_line(alias: str, override: tuple[str, str] | None = None) -> str:
    score, thr = override or WORD_CFGS[alias]
    tokens = dict((a, t) for a, _, t in CANDIDATES)[alias]
    zh = dict((a, t) for a, t, _ in CANDIDATES)[alias]
    return f"{tokens} {score} {thr} @{zh}\n"


def decode(tag: str) -> np.ndarray:
    return base.decode_mp3(TMP / f"{tag}.mp3")


def evaluate(kw_text: str, cfg, pos_tags: dict[str, str], neg_tags: list[str],
             expect_alias: str | None) -> dict:
    """Run one keyword file. Returns recall / false-alarm detail."""
    engine = base.build_spotter(kw_text, cfg)
    zh = dict((a, t) for a, t, _ in CANDIDATES)
    hits = {}
    for tag in pos_tags:
        hit, kw = base.spot(engine, decode(tag))
        if expect_alias is None:
            hits[tag] = hit
        else:
            hits[tag] = hit and (zh[expect_alias] in kw)
    fa = {}
    for tag in neg_tags:
        hit, kw = base.spot(engine, decode(tag))
        if hit:
            fa[tag] = kw
    del engine
    return {"hits": hits, "fa": fa}


def main() -> None:
    print("generating candidate samples (edge-tts) ...", flush=True)
    ensure_samples()

    print("\n" + "=" * 96)
    print("PART 1 -- each candidate alone (shipping config: one keyword, max_active_paths=8)")
    print("=" * 96)
    print(f"{'candidate':16s} {'cfg':9s} {'recall':>12s}   {'false alarms':>14s}   misses")
    single_results = {}
    for alias, zh, _ in CANDIDATES:
        for cfg in (DEVICE, PATHS16):
            pos_tags = {f"{alias}_{t}": alias for t, _ in RATES}
            r = evaluate(keyword_line(alias), cfg, pos_tags, [t for t, _ in NEG_TEXTS], alias)
            n_hit = sum(r["hits"].values())
            n_all = len(r["hits"])
            miss = [t.split("_", 1)[1] for t, v in r["hits"].items() if not v]
            fa = list(r["fa"])
            single_results[(alias, cfg[0])] = (n_hit, n_all, fa)
            print(f"{zh:16s} {cfg[0]:9s} {n_hit:5d}/{n_all:<6d} {len(fa):9d}/{len(NEG_TEXTS):<4d}   {miss}")
            if fa:
                print(f"{'':16s} {'':9s} FA detail: {fa}")

    print("\n" + "=" * 96)
    print("PART 2 -- all six candidates in ONE keyword file (beam contention check)")
    print("=" * 96)
    all_kw = "".join(keyword_line(a) for a, _, _ in CANDIDATES)
    for cfg in (DEVICE, PATHS16):
        # Each candidate must still be recognised, and must be recognised as
        # ITSELF (not as a neighbour that shares a prefix).
        print(f"\n--- config {cfg[0]} (max_active_paths={cfg[3]}) ---")
        print(f"{'candidate':16s} {'recall':>12s}   misses")
        for alias, zh, _ in CANDIDATES:
            pos_tags = {f"{alias}_{t}": alias for t, _ in RATES}
            r = evaluate(all_kw, cfg, pos_tags, [t for t, _ in NEG_TEXTS], alias)
            n_hit = sum(r["hits"].values())
            miss = [t.split("_", 1)[1] for t, v in r["hits"].items() if not v]
            print(f"{zh:16s} {n_hit:5d}/{len(r['hits']):<6d}   {miss}")
            if r["fa"]:
                print(f"{'':16s} FA: {r['fa']}")

    print("\n" + "=" * 96)
    print("PART 3 -- best pairings: 豆包 alone vs 豆包 + one extra candidate")
    print("=" * 96)
    for alias, zh, _ in CANDIDATES:
        if alias == "doubao":
            continue
        kw = keyword_line("doubao") + keyword_line(alias)
        for cfg in (DEVICE,):
            pos_tags = {f"doubao_{t}": "doubao" for t, _ in RATES}
            pos_tags.update({f"{alias}_{t}": alias for t, _ in RATES})
            r = evaluate(kw, cfg, pos_tags, [t for t, _ in NEG_TEXTS], None)
            # Which keyword fired for each clip?
            engine = base.build_spotter(kw, cfg)
            detail = {}
            for tag in pos_tags:
                hit, k = base.spot(engine, decode(tag))
                detail[tag] = k if hit else "-"
            del engine
            zhmap = dict((a, t) for a, t, _ in CANDIDATES)
            ok = sum(1 for tag, k in detail.items() if k == zhmap[pos_tags[tag]])
            wrong = {t: k for t, k in detail.items() if k != "-" and k != zhmap[pos_tags[tag]]}
            print(f"豆包+{zh:10s} correct={ok:2d}/{len(detail)}  "
                  f"{'wrong-keyword: '+str(wrong) if wrong else ''}")
            if r["fa"]:
                print(f"{'':14s} FA: {r['fa']}")


if __name__ == "__main__":
    main()
