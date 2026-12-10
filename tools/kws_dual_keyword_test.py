"""Can ONE spotter carry both the main wake word and the switch word?

Earlier experiments showed that adding *豆包-prefixed* variants to wake.txt
steals beam from the main word (recall 8/13 -> 7/13). But those variants share
the `d òu b āo` prefix. 「回到小爱」 has completely different phonemes, so it
may coexist without contention.

If it does, we can change the JNI bridge to return the matched keyword name
(instead of a bool) and use ONE spotter -> CPU back to the original single-engine
level. Python's get_result() already exposes the keyword alias, so this script
simulates exactly that behaviour.

Run: python run/kws_dual_keyword_test.py
"""
from __future__ import annotations

import numpy as np

import kws_robusttest as rb
import kws_speedtest as base
import kws_switchword_test as sw
import kws_variant_test as vt

MAIN = "d òu b āo :2.5 #0.20 @豆包\n"
SWITCH = "h uí d ào x iǎo ài :3.0 #0.10 @回到小爱\n"

CASES = {
    "main-only": MAIN,
    "main+switch": MAIN + SWITCH,
    "main+switch(.25)": MAIN + "h uí d ào x iǎo ài :3.0 #0.25 @回到小爱\n",
    "main+switch(loose)": MAIN + "h uí d ào x iǎo ài :5.0 #0.06 @回到小爱\n",
}


def build_samples():
    normal = base.decode_mp3(base.TMP / "normal.mp3")
    pos = {"clean": normal, **vt.connected_variants(normal)}
    for it in vt.ER_TEXTS:
        pos[it[0]] = base.decode_mp3(base.TMP / f"{it[0]}.mp3")
    for t in ("fast60", "spaced", "slow30"):
        pos[t] = base.decode_mp3(base.TMP / f"{t}.mp3")
    neg = {}
    for t, _ in rb.EXTRA_NEG_TEXT:
        neg[t] = base.decode_mp3(base.TMP / f"{t}.mp3")
    for t, _ in vt.EXTRA_NEG:
        neg[t] = base.decode_mp3(base.TMP / f"{t}.mp3")
    for t, _, _ in base.NEGATIVES:
        neg[t] = base.decode_mp3(base.TMP / f"{t}.mp3")
    neg["silence"] = np.zeros(48000, dtype=np.float32)
    neg["noise"] = (np.random.default_rng(7).standard_normal(48000) * 0.02).astype(np.float32)
    return pos, neg


def main() -> None:
    pos, neg = build_samples()
    sw_samples = sw.ensure_samples(False)
    sw_pos = [t for t, _, _ in sw.SWITCH_POS[:7]]  # 「回到小爱」的 7 种说法
    print(f"main positives={len(pos)} negatives={len(neg)} switch positives={len(sw_pos)}")
    print("=" * 105)
    for name, kw in CASES.items():
        e = base.build_spotter(kw, sw.DEVICE_CFG)
        main_hit = {}
        for t, pcm in pos.items():
            hit, k = base.spot(e, pcm)
            main_hit[t] = hit and ("豆包" in k)
        false_main, false_switch = {}, {}
        for t, pcm in neg.items():
            hit, k = base.spot(e, pcm)
            if hit and "豆包" in k:
                false_main[t] = k
            if hit and "回到小爱" in k:
                false_switch[t] = k
        sw_hit = {}
        for t in sw_pos:
            hit, k = base.spot(e, sw_samples[t])
            sw_hit[t] = hit and ("回到小爱" in k)
        print(f"{name:22s} main={sum(main_hit.values()):2d}/{len(pos)}  "
              f"mainFA={len(false_main)}  switchFA={len(false_switch)}  "
              f"switch={sum(sw_hit.values())}/{len(sw_pos)}")
        print(f"{'':22s} main_miss={[t for t,v in main_hit.items() if not v]}")
        print(f"{'':22s} main_fa={list(false_main)} switch_fa={list(false_switch)}")
        print(f"{'':22s} switch_miss={[t for t,v in sw_hit.items() if not v]}")
        del e


if __name__ == "__main__":
    main()
