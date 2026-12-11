"""Shipping-configuration check for the candidate wake words.

The offline sweep (kws_candidate_test.py) measured each candidate in
isolation. But the shipping wake.txt is NOT one keyword: it also carries the
switch word 「回到小爱」, because the runtime spotter must be able to hear it
and then hand the utterance to the discriminator.

So the real question is: does a 4-syllable candidate (你好小豆 / 豆包同学 /
小豆小豆 / 小豆同学) coexist with 「回到小爱」 in ONE keyword file without
either of them losing recall?

This script measures exactly the shipping file per candidate:

    <candidate tokens> :S #T @<name>
    h uí d ào x iǎo ài :3.0 #0.10 @回到小爱

and reports, for the candidate and for the switch word:
  - recall across speaking rates
  - false alarms on everyday speech
  - cross-talk (does saying one trigger the other?)

Run: python run/kws_ship_config_test.py
"""
from __future__ import annotations

import asyncio
import os
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import numpy as np

import kws_speedtest as base
import kws_switchword_test as sw

# The model is not shipped in the repo (vendor/ is gitignored). KWS_MODEL
# relocates it; otherwise the default under vendor/kws-extract/... is used.
if os.environ.get("KWS_MODEL"):
    base.MODEL = Path(os.environ["KWS_MODEL"])

TMP = base.TMP
TMP.mkdir(parents=True, exist_ok=True)

SWITCH_LINE = "h uí d ào x iǎo ài :3.0 #0.10 @回到小爱\n"

CANDIDATES = [
    ("doubao", "豆包", "d òu b āo", ":2.5", "#0.20"),
    ("doubaodoubao", "豆包豆包", "d òu b āo d òu b āo", ":3.0", "#0.15"),
    ("nihaoxiaodou", "你好小豆", "n ǐ h ǎo x iǎo d òu", ":3.0", "#0.15"),
    ("doubaotongxue", "豆包同学", "d òu b āo t óng x ué", ":3.0", "#0.15"),
    ("xiaodouxiaodou", "小豆小豆", "x iǎo d òu x iǎo d òu", ":3.0", "#0.15"),
    ("xiaodoutongxue", "小豆同学", "x iǎo d òu t óng x ué", ":3.0", "#0.15"),
]

RATES = [("slow30", "-30%"), ("normal", "+0%"), ("fast20", "+20%"), ("fast60", "+60%")]

# Same everyday-speech negatives as the sweep, plus the switch-word negatives
# because the switch word now shares the file.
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
    ("neg_shuxue", "数学题"),
    ("neg_haowanr", "真好玩儿呀"),
    ("neg_huir", "一会儿再说吧"),
]

DEVICE = ("device", 3.0, 0.10, 8, 0)


def ensure_samples() -> None:
    for alias, text, _, _, _ in CANDIDATES:
        for tag, rate in RATES:
            mp3 = TMP / f"ship_{alias}_{tag}.mp3"
            if not mp3.exists():
                asyncio.run(base.tts(text, rate, mp3))
    for tag, text in NEG_TEXTS:
        mp3 = TMP / f"ship_{tag}.mp3"
        if not mp3.exists():
            asyncio.run(base.tts(text, "+0%", mp3))


def main() -> None:
    print("generating shipping samples ...", flush=True)
    ensure_samples()
    sw_samples = sw.ensure_samples(False)
    # The 7 canonical switch phrasings the discriminator relies on.
    sw_pos = [t for t, _, _ in sw.SWITCH_POS[:7]]

    print("\n" + "=" * 104)
    print("SHIPPING FILE = <candidate> + 回到小爱   (device config: score=3.0 thr=0.10 paths=8)")
    print("=" * 104)
    print(f"{'candidate':14s} {'cand recall':>14s} {'sw recall':>12s} {'false alarms':>13s}   misses")
    for alias, zh, tokens, score, thr in CANDIDATES:
        kw = f"{tokens} {score} {thr} @{zh}\n" + SWITCH_LINE
        engine = base.build_spotter(kw, DEVICE)

        cand_hits = {}
        for tag, _ in RATES:
            hit, k = base.spot(engine, base.decode_mp3(TMP / f"ship_{alias}_{tag}.mp3"))
            cand_hits[tag] = hit and (zh in k)
        sw_hits = {}
        for tag in sw_pos:
            hit, k = base.spot(engine, sw_samples[tag])
            sw_hits[tag] = hit and ("回到小爱" in k)
        fa = {}
        for tag, _ in NEG_TEXTS:
            hit, k = base.spot(engine, base.decode_mp3(TMP / f"ship_{tag}.mp3"))
            if hit:
                fa[tag] = k
        del engine

        c_miss = [t for t, v in cand_hits.items() if not v]
        s_miss = [t for t, v in sw_hits.items() if not v]
        print(f"{zh:14s} {sum(cand_hits.values()):8d}/{len(cand_hits):<5d} "
              f"{sum(sw_hits.values()):6d}/{len(sw_hits):<5d} {len(fa):8d}/{len(NEG_TEXTS):<4d}   "
              f"cand={c_miss} sw={s_miss}")
        if fa:
            print(f"{'':14s} FA detail: {fa}")

    print("\n" + "=" * 104)
    print("CROSS-TALK: with candidate installed, does the OTHER keyword get triggered?")
    print("=" * 104)
    for alias, zh, tokens, score, thr in CANDIDATES:
        kw = f"{tokens} {score} {thr} @{zh}\n" + SWITCH_LINE
        engine = base.build_spotter(kw, DEVICE)
        # Saying the candidate must not report 回到小爱, and vice versa.
        cand_kw, sw_kw = {}, {}
        for tag, _ in RATES:
            hit, k = base.spot(engine, base.decode_mp3(TMP / f"ship_{alias}_{tag}.mp3"))
            cand_kw[tag] = k if hit else "-"
        for tag in sw_pos[:3]:
            hit, k = base.spot(engine, sw_samples[tag])
            sw_kw[tag] = k if hit else "-"
        del engine
        bad_c = {t: k for t, k in cand_kw.items() if k not in (zh, "-")}
        bad_s = {t: k for t, k in sw_kw.items() if k not in ("回到小爱", "-")}
        status = "OK" if not bad_c and not bad_s else "CROSS-TALK"
        print(f"{status:11s} {zh:10s} cand-> {set(cand_kw.values())}  sw-> {set(sw_kw.values())}")
        if bad_c:
            print(f"{'':11s}   candidate clip reported: {bad_c}")
        if bad_s:
            print(f"{'':11s}   switch clip reported: {bad_s}")


if __name__ == "__main__":
    main()
