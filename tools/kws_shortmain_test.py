"""Last low-cost option: make 豆包 (2 syllables / 4 tokens) the PRIMARY keyword.

A 4-token keyword only needs the first two syllables to line up; trailing
retroflex/connected material becomes irrelevant. This should recover fast
connected speech and 儿化, at the price of false alarms on 豆沙包/书包/etc.
Prices that trade-off explicitly against the existing 4-character keyword.
"""
from __future__ import annotations

import asyncio

import numpy as np

import kws_speedtest as base
import kws_robusttest as rb
import kws_variant_test as vt

DEVICE = ("device", 3.0, 0.10, 8, 0)


def make(score, thr, extra=""):
    return f"d òu b āo :{score} #{thr} @豆包\n" + extra


LONG_BACKUP = "d òu b āo d òu b āo :3.0 #0.20 @豆包豆包\n"
ER_BACKUP = "d òu b āo ér :2.0 #0.30 @豆包儿\n"


def main() -> None:
    normal = base.decode_mp3(base.TMP / "normal.mp3")
    pos = {"clean": normal, **vt.connected_variants(normal)}
    for item in vt.ER_TEXTS:
        pos[item[0]] = base.decode_mp3(base.TMP / f"{item[0]}.mp3")
    for tag in ("fast60", "spaced", "slow30"):
        pos[tag] = base.decode_mp3(base.TMP / f"{tag}.mp3")

    neg = {}
    for tag, _ in rb.EXTRA_NEG_TEXT:
        neg[tag] = base.decode_mp3(base.TMP / f"{tag}.mp3")
    for tag, _ in vt.EXTRA_NEG:
        neg[tag] = base.decode_mp3(base.TMP / f"{tag}.mp3")
    for tag, _, _ in base.NEGATIVES:
        neg[tag] = base.decode_mp3(base.TMP / f"{tag}.mp3")
    neg["silence"] = np.zeros(16000 * 3, dtype=np.float32)
    neg["noise"] = (np.random.default_rng(7).standard_normal(16000 * 3) * 0.02).astype(np.float32)

    ptags, ntags = list(pos), list(neg)
    print(f"{len(ptags)} positives / {len(ntags)} negatives\n", flush=True)

    cases = []
    cases.append(("baseline(4char)", vt.CURRENT))
    for score in (1.5, 2.5, 3.5):
        for thr in (0.20, 0.30, 0.40, 0.50):
            cases.append((f"short s{score}/t{thr}", make(score, thr)))
    cases.append(("short+long s2.5/t0.35", make(2.5, 0.35, LONG_BACKUP)))
    cases.append(("short+er s2.5/t0.35", make(2.5, 0.35, ER_BACKUP)))

    rows = []
    for name, kw in cases:
        engine = base.build_spotter(kw, DEVICE)
        p = {t: base.spot(engine, pos[t])[0] for t in ptags}
        n = {t: base.spot(engine, neg[t])[0] for t in ntags}
        rows.append((name, p, n))
        del engine
        print(f"[{name:22s}] recall={sum(p.values()):2d}/{len(p)} fa={sum(n.values()):2d}/{len(n)}",
              flush=True)

    print("\n=== RECALL ===")
    print("case".ljust(24) + "".join(t[:9].rjust(10) for t in ptags))
    for name, p, n in rows:
        print(name.ljust(24) + "".join(("Y" if p[t] else ".").rjust(10) for t in ptags))

    print("\n=== FALSE ALARMS ===")
    for name, p, n in rows:
        bad = [t for t in ntags if n[t]]
        print(f"  {name:22s} {len(bad):2d}/{len(n)}  {', '.join(bad) if bad else '-'}")


if __name__ == "__main__":
    main()
