"""Find a short-word :score/#threshold pair that recovers a clipped "豆包"
without introducing false alarms on near-sounding daily speech.

Only wake.txt changes are considered -- the global KWS constants inside
liblx04-kws.so stay untouched, so this can be deployed by pushing one text
file to the device (VoiceService does not overwrite existing model files).
"""
from __future__ import annotations

import numpy as np

import kws_speedtest as base
import kws_robusttest as rb

LONG = (
    "d òu b āo d òu b āo :4.5 #0.06 @豆包豆包\n"
    "d òu b āo d òu d òu :4.0 #0.10 @豆包豆豆\n"
)
DEVICE = ("device", 3.0, 0.10, 8, 0)


def main() -> None:
    normal = base.decode_mp3(base.TMP / "normal.mp3")
    pos = rb.distortions(normal)
    targets = ["clean", "tail70", "tail50", "gaps", "nonuniform", "pitchfast", "pitchslow"]

    negatives = {}
    for tag, _ in rb.EXTRA_NEG_TEXT:
        negatives[tag] = base.decode_mp3(base.TMP / f"{tag}.mp3")
    for tag, _, _ in base.NEGATIVES:
        negatives[tag] = base.decode_mp3(base.TMP / f"{tag}.mp3")
    negatives["silence"] = np.zeros(16000 * 3, dtype=np.float32)
    negatives["noise"] = (np.random.default_rng(7).standard_normal(16000 * 3) * 0.02).astype(np.float32)

    print(f"scanning {5 * 6} combos over {len(targets)} positives / {len(negatives)} negatives\n",
          flush=True)
    results = []
    for score in (1.5, 2.0, 2.5, 3.0, 3.5):
        for thr in (0.25, 0.30, 0.35, 0.40, 0.45, 0.50):
            kw = LONG + f"d òu b āo :{score} #{thr} @豆包\n"
            engine = base.build_spotter(kw, DEVICE)
            recall = sum(base.spot(engine, pos[t])[0] for t in targets)
            bad = [t for t in negatives if base.spot(engine, negatives[t])[0]]
            results.append((score, thr, recall, len(bad), bad))
            del engine
            print(f"  score={score:<4} thr={thr:<5} recall={recall}/{len(targets)} "
                  f"fa={len(bad)}/{len(negatives)}  {','.join(bad) if bad else '-'}", flush=True)

    print("\n=== tail50 recovered AND zero false alarms ===")
    good = [r for r in results if r[2] == len(targets) and r[3] == 0]
    if good:
        for r in good:
            print(f"  score={r[0]} thr={r[1]}")
    else:
        print("  (none) -- best trade-offs:")
        for r in sorted(results, key=lambda x: (-x[2], x[3]))[:6]:
            print(f"  score={r[0]} thr={r[1]} recall={r[2]}/{len(targets)} fa={r[3]} "
                  f"{','.join(r[4]) if r[4] else '-'}")


if __name__ == "__main__":
    main()
