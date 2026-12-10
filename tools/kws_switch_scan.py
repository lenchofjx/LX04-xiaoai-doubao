"""Fine sweep of per-line boost/threshold for the standalone switch spotter.

Only ONE keyword is present, so the beam is not contended. The risk of loosening
is false alarms on 豆包 / 小爱同学 (which would silently switch modes), so the
sweep reports recall AND the exact false-alarm list for every candidate.

Run: python run/kws_switch_scan.py
"""
from __future__ import annotations

import kws_speedtest as base
import kws_switchword_test as sw


def main() -> None:
    samples = sw.ensure_samples(False)
    pos = [t for t, _, _ in sw.SWITCH_POS]
    neg = [t for t, _, _ in sw.SWITCH_NEG] + ["silence", "noise"]
    rows = []
    for score in (2, 3, 4, 5, 6):
        for thr in (0.10, 0.08, 0.06, 0.04, 0.02):
            kw = f"h uí d ào x iǎo ài :{score}.0 #{thr} @回到小爱\n"
            engine = base.build_spotter(kw, sw.DEVICE_CFG)
            hits = {t: base.spot(engine, samples[t])[0] for t in pos + neg}
            recall = sum(hits[t] for t in pos)
            bad = [t for t in neg if hits[t]]
            miss = [t for t in pos if not hits[t]]
            rows.append((recall, len(bad), score, thr, miss, bad))
            del engine
    rows.sort(key=lambda r: (-r[0], r[1], -r[2]))
    print(f"positives={len(pos)} negatives={len(neg)}")
    print(f"{'score':>5} {'thr':>6} {'recall':>7} {'fa':>4}  miss / false_alarms")
    print("-" * 100)
    for recall, fa, score, thr, miss, bad in rows:
        flag = "  <== SAFE BEST" if fa == 0 and recall >= 7 else ""
        print(f"{score:5} {thr:6.2f} {recall:4d}/{len(pos):2d} {fa:4d}  "
              f"miss={miss} fa={bad}{flag}")


if __name__ == "__main__":
    main()
