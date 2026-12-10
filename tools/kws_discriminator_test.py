"""Offline validation of the POST-HIT DISCRIMINATOR (voice switch 「回到小爱」).

Unlike the streaming wake spotter, the device discriminator is reset and then fed
a *chunk of history* in one shot. Three effects can only be measured here:

  1. AGC: the device stores per-20ms-block RMS-normalised audio (gain changes
     block by block), which may distort a one-shot replay.
  2. prefix: history contains whatever was heard before the hit (silence, or
     the tail of the previous TTS answer). Does a longer window help or hurt?
  3. keyword variants / looser per-line thresholds, with strict cross-talk
     checks against 豆包 / 豆包豆包 / 小爱同学.

Run: python run/kws_discriminator_test.py
"""
from __future__ import annotations

import numpy as np

import kws_speedtest as base
import kws_switchword_test as sw

CFG = sw.DEVICE_CFG

CANDIDATES = {
    "current":       "h uí d ào x iǎo ài :3.0 #0.10 @回到小爱\n",
    "loose05":       "h uí d ào x iǎo ài :3.0 #0.05 @回到小爱\n",
    "loose03":       "h uí d ào x iǎo ài :3.0 #0.03 @回到小爱\n",
    "dual_thr": (
        "h uí d ào x iǎo ài :3.0 #0.10 @回到小爱\n"
        "h uí d ào x iǎo ài :3.0 #0.04 @回到小爱松\n"
    ),
    "dual+short": (
        "h uí d ào x iǎo ài :3.0 #0.10 @回到小爱\n"
        "h uí d ào x iǎo ài :3.0 #0.04 @回到小爱松\n"
        "h uí x iǎo ài :2.5 #0.20 @回小爱\n"
    ),
    "dual+variants": (
        "h uí d ào x iǎo ài :3.0 #0.10 @回到小爱\n"
        "h uí d ào x iǎo ài :3.0 #0.04 @回到小爱松\n"
        "h uí x iǎo ài :2.5 #0.20 @回小爱\n"
        "q iē d ào x iǎo ài :2.5 #0.20 @切到小爱\n"
    ),
}


def agc_blocks(pcm: np.ndarray, block: int = 320, target: float = 0.08,
               smooth: float = 0.5) -> np.ndarray:
    """Mirror WakeEndpoint: per-block RMS normalisation with smoothed gain."""
    out = np.empty_like(pcm)
    gain = 1.0
    for i in range(0, len(pcm), block):
        seg = pcm[i:i + block]
        rms = float(np.sqrt(np.mean(seg * seg))) if len(seg) else 0.0
        desired = target / rms if rms > 1e-4 else 1.0
        desired = min(40.0 * target, max(target, desired))
        gain += smooth * (desired - gain)
        out[i:i + block] = np.clip(seg * gain, -0.98, 0.98)
    return out.astype(np.float32)


def with_prefix(pcm: np.ndarray, prefix: np.ndarray) -> np.ndarray:
    return np.concatenate([prefix, pcm]).astype(np.float32)


def main() -> None:
    samples = sw.ensure_samples(False)
    pos = [t for t, _, _ in sw.SWITCH_POS]
    # Only the 7 canonical 「回到小爱」 utterances count as must-recognise.
    canonical = ["sw_normal", "sw_slow30", "sw_slow50", "sw_fast20",
                 "sw_fast40", "sw_spaced", "sw_spacedslow"]
    neg = [t for t, _, _ in sw.SWITCH_NEG] + ["silence", "noise"]

    print("Part 1 - which keyword table is best (clean samples)")
    print("=" * 104)
    for name, kw in CANDIDATES.items():
        engine = base.build_spotter(kw, CFG)
        hits = {t: base.spot(engine, samples[t])[0] for t in pos + neg}
        canon = sum(hits[t] for t in canonical)
        miss = [t for t in canonical if not hits[t]]
        bad = [t for t in neg if hits[t]]
        extra = [t for t in pos if t not in canonical and hits[t]]
        print(f"{name:15s} canon={canon}/{len(canonical)} all={sum(hits[t] for t in pos):2d}/{len(pos)} "
              f"fa={len(bad):2d}/{len(neg)}  miss={miss} extra={extra}")
        print(f"{'':15s} false_alarms={bad}")
        del engine

    print()
    print("Part 2 - ONE-SHOT REPLAY effects on the current keyword table")
    print("=" * 104)
    kw = CANDIDATES["current"]
    engine = base.build_spotter(kw, CFG)
    # 2.1 AGC block normalisation vs raw
    for mode in ("raw", "agc"):
        hits = []
        for t in canonical:
            p = samples[t] if mode == "raw" else agc_blocks(samples[t])
            hits.append(base.spot(engine, p)[0])
        print(f"  {mode:4s} recall={sum(hits)}/{len(canonical)} "
              f"miss={[t for t, h in zip(canonical, hits) if not h]}")
    # 2.2 prefix length (silence) - does a longer history window help or hurt?
    rng = np.random.default_rng(3)
    for secs in (0, 0.5, 1.0, 2.0, 3.0, 4.0):
        n = int(16000 * secs)
        prefix = (rng.standard_normal(n) * 0.002).astype(np.float32) if n else np.zeros(0, np.float32)
        hits = [base.spot(engine, with_prefix(samples[t], prefix))[0] for t in canonical]
        print(f"  prefix silence {secs:4.1f}s  recall={sum(hits)}/{len(canonical)} "
              f"miss={[t for t, h in zip(canonical, hits) if not h]}")
    # 2.3 prefix = tail of previous TTS answer (the real "end conversation then speak" case)
    tail = samples["ng_story"][-32000:]
    for mode in ("raw", "agc"):
        hits = [base.spot(engine, with_prefix(samples[t], tail))[0] for t in canonical]
        print(f"  prefix=TTS tail ({mode})  recall={sum(hits)}/{len(canonical)} "
              f"miss={[t for t, h in zip(canonical, hits) if not h]}")
    del engine

    print()
    print("Part 3 - main wake word cross-talk (must stay false on all switch phrases)")
    print("=" * 104)
    main_engine = base.build_spotter("d òu b āo :2.5 #0.20 @豆包\n", CFG)
    bad = [t for t in pos if base.spot(main_engine, samples[t])[0]]
    print(f"  main <- switch phrases: {bad or 'none'}")
    print(f"  main <- 豆包: {base.spot(main_engine, samples['ng_doubao'])[0]} "
          f"豆包豆包: {base.spot(main_engine, samples['ng_doubao2'])[0]}")
    del main_engine


if __name__ == "__main__":
    main()
