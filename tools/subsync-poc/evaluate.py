#!/usr/bin/env python3
"""
Runs the scorer over a dataset and reports accuracy and runtime.

  python evaluate.py DATA_DIR [--vads silero,webrtc,energy] [--partials 300,600] [--out results.json]

DATA_DIR/manifest.json lists movies: {"movies": [{"slug", "video", "audio_language", "subtitles": [{"file", "language", "release", "source"}...]}]}
(subtitle paths relative to DATA_DIR/<slug>/subs/ or absolute).

For each movie it measures:
  * every candidate as downloaded: as-is score, corrected score, offset, frame-rate factor, verdict;
  * known-truth accuracy: the best candidate (or the official one) is shifted/rescaled by known amounts and
    the scorer has to undo it; the error is reported in seconds;
  * negatives: the best candidate of every *other* movie, which must come out as "no-match";
  * partial audio: the same with only the first N seconds, as a torrent stream would have;
  * timings: decode, VAD, and per-candidate scoring.
"""
import argparse
import dataclasses
import json
import random
import sys
import tempfile
import time
from pathlib import Path

import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
import subsync as S  # noqa: E402

PARTIAL_MAX_SHIFT = 120.0  # a stream that just started: search +-2 min, not +-10
PERTURB = [(7.3, 1.0), (-23.6, 1.0), (1.2, 1.0), (0.0, 25 / 23.976), (2.5, 23.976 / 25), (-4.0, 24 / 23.976)]


def sub_path(data: Path, movie: dict, sub: dict) -> str:
    p = Path(sub["file"])
    if p.is_absolute():
        return str(p)
    for cand in (data / movie["slug"] / "subs" / p, data / movie["slug"] / p, data / p):
        if cand.exists():
            return str(cand)
    return str(data / movie["slug"] / "subs" / p)


def perturbed(cues, shift, scale, tmp: Path, name: str) -> str:
    """A copy of `cues` that needs (scale, shift) to be back in sync: video = sub*scale + shift."""
    out = tmp / name
    S.write_srt(cues, str(out), 1 / scale, -shift / scale)
    return str(out)


def video_ok(v: str) -> bool:
    return Path(v).exists() or ":" in v.split("/")[0] and not Path(v).drive  # ffmpeg URL (concat:, subfile,...)


def run(data: Path, vads: list[str], partials: list[int], out: Path, limit_movies=None, manifest_name="manifest.json"):
    manifest = json.loads((data / manifest_name).read_text(encoding="utf-8"))
    movies = [m for m in manifest["movies"] if video_ok(m["video"])]
    if limit_movies:
        movies = [m for m in movies if m["slug"] in limit_movies]
    report = {"movies": []}
    tmp = Path(tempfile.mkdtemp(prefix="subsync-eval-"))
    best_sub = {}

    for vad in vads:
        for m in movies:
            print(f"\n=== {m['slug']} [{vad}]", flush=True)
            v, timing = S.speech_curve(m["video"], vad)
            print(f"    audio {timing['audio_s']}s decode {timing['decode_s']}s vad {timing['vad_s']}s", flush=True)
            entry = {"slug": m["slug"], "vad": vad, "timing": timing, "candidates": [], "truth": [],
                     "negatives": [], "partial": []}
            for sub in m.get("subtitles", []):
                path = sub_path(data, m, sub)
                if not Path(path).exists():
                    continue
                try:
                    r = S.score(v, path)
                except Exception as e:  # noqa: BLE001
                    entry["candidates"].append({"subtitle": Path(path).name, "error": str(e)})
                    continue
                d = dataclasses.asdict(r)
                d.update({"language": sub.get("language"), "release": sub.get("release"), "source": sub.get("source"),
                          "path": path})
                entry["candidates"].append(d)
                print(f"    {r.subtitle[:50]:50} as-is {r.as_is:.3f} fixed {r.corr:.3f} off {r.offset:7.2f} "
                      f"x{r.scale:.5f} z {r.z:5.1f} {r.verdict} ({r.seconds}s)", flush=True)
            scored = [c for c in entry["candidates"] if "error" not in c]
            res = S.rank([S.Result(**{k: c[k] for k in S.Result.__dataclass_fields__}) for c in scored])
            final = {r.subtitle: r.verdict for r in res}
            for c in scored:
                c["verdict_single"] = c["verdict"]
                c["verdict"] = final[c["subtitle"]]
                print(f"    rank {c['subtitle'][:50]:50} {c['verdict_single']:>12} -> {c['verdict']}", flush=True)
            ok = [c for c in scored if c["verdict"] in ("in-sync", "fixable")]
            official = [c for c in ok if c.get("source") in ("official", "blender", "embedded")]
            ref = (official or sorted(ok, key=lambda c: -c["corr"]) or [None])[0]
            if ref:
                best_sub[m["slug"]] = ref
                cues = S.parse_subs(ref["path"])
                # put the reference in sync first, then perturb by known amounts
                synced = [S.Cue(c.start * ref["scale"] + ref["offset"], c.end * ref["scale"] + ref["offset"], c.text)
                          for c in cues]
                for shift, scale in PERTURB:
                    pth = perturbed(synced, shift, scale, tmp, f"{m['slug']}_{shift}_{scale:.4f}.srt")
                    t0 = time.perf_counter()
                    fit = S.align(v, S.parse_subs(pth))
                    entry["truth"].append({"shift": shift, "scale": scale, "found_offset": round(fit.offset, 3),
                                           "found_scale": fit.scale, "corr": round(fit.corr, 3),
                                           "offset_error": round(fit.offset - shift, 3),
                                           "scale_ok": abs(fit.scale - scale) < 1e-4,
                                           "seconds": round(time.perf_counter() - t0, 2)})
                    print(f"    truth {shift:+6.1f}s x{scale:.4f} -> {fit.offset:+7.2f}s x{fit.scale:.4f} "
                          f"err {fit.offset - shift:+.2f}s", flush=True)
                # partial audio: first N seconds only
                for n in partials:
                    if n >= len(v) / S.RATE:
                        continue
                    part = v[: n * S.RATE]
                    for shift, scale in PERTURB[:3]:
                        pth = perturbed(synced, shift, scale, tmp, f"{m['slug']}_p_{shift}.srt")
                        fit = S.align(part, S.parse_subs(pth), max_shift=PARTIAL_MAX_SHIFT)
                        res = S.Result("", 0, 0, fit.corr, fit.offset, fit.scale, fit.z, fit.peak_ratio,
                                       S.verdict(0, fit, 100, fit.corr))
                        entry["partial"].append({"seconds": n, "shift": shift, "found": round(fit.offset, 2),
                                                 "error": round(fit.offset - shift, 2), "z": round(fit.z, 1),
                                                 "corr": round(fit.corr, 3), "verdict": res.verdict})
                        print(f"    first {n}s: {shift:+.1f} -> {fit.offset:+.2f} z {fit.z:.1f} {res.verdict}", flush=True)
            entry["_curve"] = v
            report["movies"].append(entry)

        # negatives: each movie's reference subtitle against every other movie's audio
        for e in [x for x in report["movies"] if x["vad"] == vad]:
            for slug, ref in best_sub.items():
                if slug == e["slug"]:
                    continue
                r = S.score(e["_curve"], ref["path"], with_drift=False)
                e["negatives"].append({"subtitle_of": slug, "corr": r.corr, "z": r.z, "peak_ratio": r.peak_ratio,
                                       "verdict": r.verdict})
                print(f"    NEG {e['slug']} <- {slug}: fixed {r.corr:.3f} z {r.z:.1f} peak {r.peak_ratio} {r.verdict}",
                      flush=True)
        best_sub.clear()

    for e in report["movies"]:
        e.pop("_curve", None)
    out.write_text(json.dumps(report, indent=1, default=float), encoding="utf-8")
    print(f"\nwrote {out}")


def main():
    p = argparse.ArgumentParser()
    p.add_argument("data")
    p.add_argument("--vads", default="silero,webrtc,energy")
    p.add_argument("--partials", default="180,300,600")
    p.add_argument("--movies", help="comma-separated slugs")
    p.add_argument("--out", default="results.json")
    p.add_argument("--manifest", default="manifest.json")
    a = p.parse_args()
    run(Path(a.data), a.vads.split(","), [int(x) for x in a.partials.split(",") if x],
        Path(a.out), a.movies.split(",") if a.movies else None, a.manifest)


if __name__ == "__main__":
    main()
