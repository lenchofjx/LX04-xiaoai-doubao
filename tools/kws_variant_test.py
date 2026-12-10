"""Variant keywords for the two real-world failures the user reported:

  1. "four characters said fast / connected" -- 豆包豆包 collapses toward
     豆包包 / 豆包 (swallowed middle syllable) because of coarticulation.
  2. "with 儿化" -- 豆包儿 is `d òu b āo ér` (pypinyin) or acoustically
     `b` + `āo` + retroflex `r` tail.

Uses sherpa_onnx.text2token to produce exact ppinyin token strings.
Checks that adding many variants does NOT crowd the main keyword out of the
beam (global max_active_paths=8) and prices the false-alarm cost.
"""
from __future__ import annotations

import asyncio
from pathlib import Path

import numpy as np

import kws_speedtest as base
import kws_robusttest as rb

T = base.MODEL / "tokens.txt"

CURRENT = (
    "d òu b āo d òu b āo @豆包豆包\n"
    "d òu b āo d òu d òu @豆包豆豆\n"
)

# All token strings below come from sherpa_onnx.text2token(..., ppinyin).
A = (
    "d òu b āo d òu b āo :4.0 #0.06 @豆包豆包\n"
    "d òu b āo d òu d òu :3.5 #0.10 @豆包豆豆\n"
    "d òu b āo :2.0 #0.40 @豆包\n"
    "d òu b āo ér :2.5 #0.30 @豆包儿\n"
)
B = (
    "d òu b āo d òu b āo :4.5 #0.05 @豆包豆包\n"
    "d òu b āo d òu d òu :4.0 #0.08 @豆包豆豆\n"
    "d òu b āo :2.0 #0.40 @豆包\n"
    "d òu b āo b āo :3.0 #0.25 @豆包包\n"
    "d òu b āo ér :2.5 #0.30 @豆包儿\n"
    "d òu b āo r :2.5 #0.30 @豆包儿卷舌\n"
)
C = (
    "d òu b āo d òu b āo :4.5 #0.05 @豆包豆包\n"
    "d òu b āo d òu d òu :4.0 #0.08 @豆包豆豆\n"
    "d òu b āo d òu b āo ér :3.5 #0.15 @豆包豆包儿\n"
    "d òu b āo :2.0 #0.40 @豆包\n"
    "d òu b āo b āo :3.0 #0.25 @豆包包\n"
    "d òu b āo d òu :3.0 #0.25 @豆包豆\n"
    "d òu b āo ér :2.5 #0.30 @豆包儿\n"
    "d òu b āo r :2.5 #0.30 @豆包儿卷舌\n"
)
SETS = {"current": CURRENT, "A(4)": A, "B(6)": B, "C(8)": C}

DEVICE = ("device", 3.0, 0.10, 8, 0)
PATHS16 = ("paths16", 3.0, 0.10, 16, 0)

ER_TEXTS = [
    ("er1", "豆包儿"),
    ("er2", "豆包儿豆包儿"),
    ("er3", "豆包豆包儿"),
    ("er1fast", "豆包儿", "+60%"),
    ("er2fast", "豆包儿豆包儿", "+50%"),
]
EXTRA_NEG = [
    ("neg_huir", "一会儿再说吧"),
    ("neg_zher", "这儿放着呢"),
    ("neg_haowanr", "真好玩儿呀"),
    ("neg_baoer", "包儿放桌上了"),
]


def resample(pcm: np.ndarray, factor: float) -> np.ndarray:
    n = max(1, int(len(pcm) / factor))
    return np.interp(np.linspace(0, len(pcm) - 1, n), np.arange(len(pcm)), pcm).astype(np.float32)


def connected_variants(normal: np.ndarray) -> dict[str, np.ndarray]:
    """Split 豆包豆包 into 4 syllable chunks and imitate coarticulation."""
    cuts = np.array_split(normal, 4)
    # drop leading/trailing silence inside each chunk, then squeeze it
    squeezed = []
    for c in cuts:
        core = c[int(len(c) * 0.08) : int(len(c) * 0.92)]
        squeezed.append(resample(core, 1.35))
    return {
        "connected": np.concatenate(squeezed),
        "swallow3": np.concatenate([squeezed[0], squeezed[1], squeezed[3]]),
        "swallow34": np.concatenate([squeezed[0], squeezed[1]]),
        "assim": np.concatenate([
            squeezed[0], resample(squeezed[1], 1.6), resample(squeezed[2], 1.6), squeezed[3]
        ]),
    }


def main() -> None:
    print("generating 儿化 TTS clips ...", flush=True)
    for item in ER_TEXTS:
        tag, text = item[0], item[1]
        rate = item[2] if len(item) > 2 else "+0%"
        mp3 = base.TMP / f"{tag}.mp3"
        if not mp3.exists():
            asyncio.run(base.tts(text, rate, mp3))
    for tag, text in EXTRA_NEG:
        mp3 = base.TMP / f"{tag}.mp3"
        if not mp3.exists():
            asyncio.run(base.tts(text, "+0%", mp3))

    normal = base.decode_mp3(base.TMP / "normal.mp3")
    pos = {"clean": normal, **connected_variants(normal)}
    for item in ER_TEXTS:
        pos[item[0]] = base.decode_mp3(base.TMP / f"{item[0]}.mp3")
    for tag, _, rate in base.POSITIVES:
        if tag in ("fast60", "spaced", "slow30"):
            pos[tag] = base.decode_mp3(base.TMP / f"{tag}.mp3")

    neg = {}
    for tag, _ in rb.EXTRA_NEG_TEXT:
        neg[tag] = base.decode_mp3(base.TMP / f"{tag}.mp3")
    for tag, _ in EXTRA_NEG:
        neg[tag] = base.decode_mp3(base.TMP / f"{tag}.mp3")
    for tag, _, _ in base.NEGATIVES:
        neg[tag] = base.decode_mp3(base.TMP / f"{tag}.mp3")
    neg["silence"] = np.zeros(16000 * 3, dtype=np.float32)
    neg["noise"] = (np.random.default_rng(7).standard_normal(16000 * 3) * 0.02).astype(np.float32)

    ptags, ntags = list(pos), list(neg)
    print(f"  {len(ptags)} positives / {len(ntags)} negatives\n", flush=True)

    rows = []
    for name, kw in SETS.items():
        for cfg in (DEVICE, PATHS16):
            engine = base.build_spotter(kw, cfg)
            p = {t: base.spot(engine, pos[t])[0] for t in ptags}
            n = {t: base.spot(engine, neg[t])[0] for t in ntags}
            rows.append((name, cfg, p, n))
            del engine
            print(f"[{name:9s} {cfg[0]:7s}] recall={sum(p.values())}/{len(p)} "
                  f"fa={sum(n.values())}/{len(n)}", flush=True)

    print("\n=== RECALL (Y=hit) ===")
    print("set".ljust(18) + "".join(t[:9].rjust(10) for t in ptags))
    for name, cfg, p, n in rows:
        print(f"{name}/{cfg[0]}".ljust(18) + "".join(
            ("Y" if p[t] else ".").rjust(10) for t in ptags))

    print("\n=== FALSE ALARMS ===")
    for name, cfg, p, n in rows:
        bad = [t for t in ntags if n[t]]
        print(f"  {name:9s} {cfg[0]:7s} {len(bad)}/{len(n)}  {', '.join(bad) if bad else '-'}")


if __name__ == "__main__":
    main()
