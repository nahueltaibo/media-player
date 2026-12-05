#!/usr/bin/env python3
"""
Subtitle sync scoring, proof of concept (not wired into the app).

Given a video and one or more candidate subtitle files, this:
  1. decodes the audio (ffmpeg, 16 kHz mono, centre channel when there is one),
  2. turns it into a 100 Hz "is someone speaking" curve with a voice activity detector,
  3. turns every subtitle into a 100 Hz on/off curve from its cue times,
  4. cross-correlates the two (FFT) to find the shift, and the frame-rate factor, that line them up,
  5. scores how well each candidate matches as it is, and after that correction,
  6. checks for drift by re-aligning 5-minute windows and fitting a line through their offsets.

Same idea as ffsubsync (https://github.com/smacke/ffsubsync) and alass
(https://github.com/kaegi/alass); this one adds a confidence score meant for ranking
candidates and spotting subtitles for a different cut or a different movie.

Usage:
  python subsync.py VIDEO SUB [SUB ...] [--vad silero|webrtc|energy] [--start S] [--duration S]
                     [--write-fixed DIR] [--json]
"""
from __future__ import annotations

import argparse
import dataclasses
import html
import json
import math
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

import numpy as np

RATE = 100            # analysis frames per second (10 ms)
SR = 16000            # audio sample rate fed to the VADs

# Frame-rate conversions that subtitles commonly get wrong: sub time * factor = video time.
FPS = [23.976, 24.0, 25.0]
SCALES = sorted({round(a / b, 6) for a in FPS for b in FPS})


# --------------------------------------------------------------------------- audio

def ffmpeg_bin(name: str = "ffmpeg") -> str:
    found = shutil.which(name) or os.environ.get(name.upper())
    if not found:
        raise SystemExit(f"{name} not found on PATH")
    return found


def probe(video: str) -> dict:
    out = subprocess.run(
        [ffmpeg_bin("ffprobe"), "-v", "error", "-print_format", "json", "-show_streams", "-show_format", video],
        capture_output=True, check=True,
    ).stdout
    return json.loads(out)


def load_audio(video: str, start: float = 0.0, duration: float | None = None,
               track: int = 0, centre: bool = True) -> np.ndarray:
    """16 kHz mono float32. With 5.1 audio, keeps only the centre channel, where dialogue lives."""
    info = probe(video)
    audio = [s for s in info["streams"] if s.get("codec_type") == "audio"]
    if not audio:
        raise SystemExit(f"{video}: no audio stream")
    channels = int(audio[min(track, len(audio) - 1)].get("channels", 2))
    layout = audio[min(track, len(audio) - 1)].get("channel_layout", "")
    cmd = [ffmpeg_bin(), "-nostdin", "-v", "error"]
    if start:
        cmd += ["-ss", f"{start:.3f}"]
    if duration:
        cmd += ["-t", f"{duration:.3f}"]
    cmd += ["-i", video, "-map", f"0:a:{track}", "-vn", "-sn", "-dn"]
    if centre and channels >= 6:
        cmd += ["-af", "pan=mono|c0=FC"]
    elif centre and channels == 3 and "FC" in layout.upper():
        cmd += ["-af", "pan=mono|c0=FC"]
    cmd += ["-ac", "1", "-ar", str(SR), "-f", "s16le", "-"]
    raw = subprocess.run(cmd, capture_output=True, check=True).stdout
    return np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0


# --------------------------------------------------------------------------- VADs
# Each returns a float32 array at RATE frames/s; higher = more likely speech.

def vad_energy(audio: np.ndarray) -> np.ndarray:
    """The no-model approach: energy in the voice band (300-3400 Hz), against a rolling noise floor,
    weighted by how much of the frame's energy sits in that band. Soft output, no fixed threshold."""
    hop = SR // RATE                 # 160 samples
    win = 400                        # 25 ms
    n = max(0, (len(audio) - win) // hop + 1)
    if n == 0:
        return np.zeros(0, np.float32)
    freqs = np.fft.rfftfreq(512, 1 / SR)
    band = (freqs >= 300) & (freqs <= 3400)
    window = np.hanning(win).astype(np.float32)
    e_band = np.empty(n, np.float64)
    e_all = np.empty(n, np.float64)
    for c0 in range(0, n, 20000):                       # 200 s at a time keeps memory flat
        c1 = min(c0 + 20000, n)
        idx = np.arange(win)[None, :] + hop * np.arange(c0, c1)[:, None]
        spec = np.abs(np.fft.rfft(audio[idx] * window, n=512)) ** 2
        e_band[c0:c1] = spec[:, band].sum(1) + 1e-10
        e_all[c0:c1] = spec.sum(1) + 1e-10
    log_band = 10 * np.log10(e_band)
    ratio = e_band / e_all
    # rolling floor: 10th percentile over ~20 s blocks, interpolated
    block = 20 * RATE
    centres, floors = [], []
    for b in range(0, n, block // 2):
        seg = log_band[b:b + block]
        centres.append(b + len(seg) / 2)
        floors.append(np.percentile(seg, 10))
    floor = np.interp(np.arange(n), centres, floors)
    above = np.clip((log_band - floor - 6.0) / 12.0, 0, 1)   # 6 dB over floor starts counting, 18 dB = full
    score = above * np.clip((ratio - 0.3) / 0.5, 0, 1)
    # speech syllables flicker; smooth over 100 ms
    k = np.ones(10, np.float32) / 10
    return np.convolve(score, k, mode="same").astype(np.float32)


def vad_webrtc(audio: np.ndarray, mode: int = 3) -> np.ndarray:
    import webrtcvad
    vad = webrtcvad.Vad(mode)
    pcm = (np.clip(audio, -1, 1) * 32767).astype(np.int16).tobytes()
    step = SR // RATE * 2  # bytes per 10 ms
    out = np.fromiter((vad.is_speech(pcm[i:i + step], SR) for i in range(0, len(pcm) - step + 1, step)),
                      dtype=np.float32)
    return out


_SILERO = None


def silero_model_path() -> str:
    env = os.environ.get("SILERO_ONNX")
    if env and Path(env).exists():
        return env
    cache = Path(os.environ.get("SUBSYNC_CACHE", Path.home() / ".cache" / "subsync-poc"))
    target = cache / "silero_vad_16k_op15.onnx"
    if target.exists():
        return str(target)
    cache.mkdir(parents=True, exist_ok=True)
    # The model ships inside the silero-vad wheel (MIT); fetch the wheel and pull it out.
    subprocess.run([sys.executable, "-m", "pip", "download", "-q", "--no-deps", "silero-vad", "-d", str(cache)],
                   check=True)
    import zipfile
    wheel = next(cache.glob("silero_vad-*.whl"))
    with zipfile.ZipFile(wheel) as z:
        target.write_bytes(z.read("silero_vad/data/silero_vad_16k_op15.onnx"))
    return str(target)


def vad_silero(audio: np.ndarray, streams: int = 64) -> np.ndarray:
    """Silero VAD v5 (ONNX). The audio is cut into `streams` pieces run as one batch, so a 2 h film
    takes seconds; each piece starts with a fresh state, which costs a few frames of accuracy at 64 joins."""
    global _SILERO
    import onnxruntime as ort
    if _SILERO is None:
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = max(1, (os.cpu_count() or 2) // 2)
        _SILERO = ort.InferenceSession(silero_model_path(), sess_options=opts, providers=["CPUExecutionProvider"])
    chunk, ctx = 512, 64                          # 32 ms windows, 64 samples of context
    n_chunks = math.ceil(len(audio) / chunk)
    per = math.ceil(n_chunks / streams)
    padded = np.zeros(per * streams * chunk, np.float32)
    padded[:len(audio)] = audio
    x = padded.reshape(streams, per, chunk)
    state = np.zeros((2, streams, 128), np.float32)
    context = np.zeros((streams, ctx), np.float32)
    probs = np.zeros((streams, per), np.float32)
    sr = np.array(SR, dtype=np.int64)
    for i in range(per):
        inp = np.concatenate([context, x[:, i]], axis=1)
        out, state = _SILERO.run(None, {"input": inp, "state": state, "sr": sr})
        probs[:, i] = out[:, 0]
        context = inp[:, -ctx:]
    p = probs.reshape(-1)[:n_chunks]
    # 32 ms -> 10 ms frames
    t = np.arange(int(len(audio) / SR * RATE)) / RATE
    return np.interp(t, (np.arange(n_chunks) + 0.5) * chunk / SR, p).astype(np.float32)


VADS = {"silero": vad_silero, "webrtc": vad_webrtc, "energy": vad_energy}


# --------------------------------------------------------------------------- subtitles

@dataclasses.dataclass
class Cue:
    start: float
    end: float
    text: str


def read_text(path: str) -> str:
    raw = Path(path).read_bytes()
    for enc in ("utf-8-sig", "utf-16"):
        try:
            txt = raw.decode(enc)
            if enc == "utf-16" and not raw[:2] in (b"\xff\xfe", b"\xfe\xff"):
                raise UnicodeError
            return txt
        except UnicodeError:
            pass
    return raw.decode("cp1252", errors="replace")


_TS = re.compile(r"(\d+):(\d{1,2}):(\d{1,2})[,.](\d{1,3})")
_TS_SHORT = re.compile(r"(\d{1,2}):(\d{1,2})[,.](\d{1,3})")


def _ts(s: str) -> float:
    m = _TS.search(s)
    if m:
        h, mi, se, ms = m.groups()
        return int(h) * 3600 + int(mi) * 60 + int(se) + int(ms.ljust(3, "0")) / 1000
    m = _TS_SHORT.search(s)
    if m:
        mi, se, ms = m.groups()
        return int(mi) * 60 + int(se) + int(ms.ljust(3, "0")) / 1000
    raise ValueError(s)


def parse_subs(path: str) -> list[Cue]:
    text = read_text(path).replace("\r\n", "\n").replace("\r", "\n")
    cues: list[Cue] = []
    if "[Events]" in text and "Dialogue:" in text:          # ASS / SSA
        fmt = None
        for line in text.split("\n"):
            if line.startswith("Format:") and fmt is None and "Start" in line and "Text" in line:
                fmt = [f.strip() for f in line[7:].split(",")]
            elif line.startswith("Dialogue:") and fmt:
                parts = line[9:].split(",", len(fmt) - 1)
                d = dict(zip(fmt, parts))
                t = re.sub(r"\{[^}]*\}", "", d.get("Text", "")).replace("\\N", " ")
                cues.append(Cue(_ts("0" + d["Start"].strip() + "0"), _ts("0" + d["End"].strip() + "0"), t))
    else:                                                     # SRT / VTT, line by line: copes with
        cur = None                                            # missing indexes and missing blank lines
        for line in text.split("\n"):
            if "-->" in line:
                a, b = line.split("-->", 1)
                try:
                    cur = Cue(_ts(a), _ts(b), "")
                    cues.append(cur)
                except ValueError:
                    cur = None
            elif not line.strip():
                cur = None
            elif cur is not None and not line.strip().isdigit():
                cur.text = (cur.text + " " + line.strip()).strip()
    return clean(cues)


_ONLY_SOUND = re.compile(r"^[\s\-]*(\[[^\]]*\]|\([^)]*\)|♪[^♪]*♪?|#.*#|\*.*\*)[\s\-]*$")


def clean(cues: list[Cue]) -> list[Cue]:
    """Drop cues that aren't speech (music notes, [door slams]) and ad/credit lines."""
    out = []
    for c in cues:
        t = html.unescape(re.sub(r"<[^>]+>", "", c.text)).strip()
        if not t or c.end <= c.start or c.end - c.start > 15:
            continue
        if _ONLY_SOUND.match(t) or set(t) <= set("♪♫ -#*"):
            continue
        if re.search(r"opensubtitles|subtitles by|sync(ed)? (and|&) correct|addic7ed|www\.|\.com|\.org", t, re.I):
            continue
        out.append(Cue(c.start, c.end, t))
    out.sort(key=lambda c: c.start)
    return out


def cue_signal(cues: list[Cue], n: int, scale: float = 1.0, offset: float = 0.0) -> np.ndarray:
    s = np.zeros(n, np.float32)
    for c in cues:
        a = int(round((c.start * scale + offset) * RATE))
        b = int(round((c.end * scale + offset) * RATE))
        a, b = max(a, 0), min(b, n)
        if b > a:
            s[a:b] = 1.0
    return s


def write_srt(cues: list[Cue], path: str, scale: float, offset: float) -> None:
    def fmt(t: float) -> str:
        t = max(t, 0)
        ms = int(round(t * 1000))
        return f"{ms // 3600000:02d}:{ms // 60000 % 60:02d}:{ms // 1000 % 60:02d},{ms % 1000:03d}"
    with open(path, "w", encoding="utf-8") as f:
        for i, c in enumerate(cues, 1):
            f.write(f"{i}\n{fmt(c.start * scale + offset)} --> {fmt(c.end * scale + offset)}\n{c.text}\n\n")


# --------------------------------------------------------------------------- alignment

def xcorr(a: np.ndarray, b: np.ndarray) -> np.ndarray:
    """c[k] = sum_t a[t] * b[t - k] for k in [-(len(b)-1), len(a)-1], via FFT."""
    n = len(a) + len(b) - 1
    size = 1 << (n - 1).bit_length()
    fa = np.fft.rfft(a, size)
    fb = np.fft.rfft(b[::-1], size)
    return np.fft.irfft(fa * fb, size)[:n]


def pearson_at(v: np.ndarray, s: np.ndarray) -> float:
    m = (s > 0) | True
    vs, ss = v[m], s[m]
    if ss.std() == 0 or vs.std() == 0:
        return 0.0
    return float(np.corrcoef(vs, ss)[0, 1])


@dataclasses.dataclass
class Fit:
    scale: float
    offset: float           # seconds to add after scaling (sub time * scale + offset = video time)
    corr: float             # Pearson after correction
    z: float                # how far the peak stands above the other shifts (robust z-score)
    peak_ratio: float       # peak / best peak more than 2 s away


def best_shift(v: np.ndarray, cues: list[Cue], scale: float, window_start: float,
               max_shift: float) -> tuple[float, float, float, float]:
    """Best offset for one scale. v covers [window_start, window_start + len(v)/RATE) of the video."""
    n = len(v)
    # The subtitle curve over the full subtitle timeline (scaled), indexed from video time 0.
    span = int((max((c.end for c in cues), default=0) * scale + 5) * RATE)
    s = cue_signal(cues, span, scale)
    vz = (v - v.mean()) / (v.std() + 1e-9)
    sz = s - s.mean()
    c = xcorr(vz, sz)                      # lag k: s shifted by k frames relative to video window
    lags = np.arange(-(len(sz) - 1), n)    # c[i] -> lag lags[i]
    # convert to offset in seconds: video_time = sub_time*scale + offset
    # s index j (video time j/RATE w/o offset) aligns with v index j + k -> video time window_start + (j+k)/RATE
    offsets = window_start + lags / RATE
    ok = np.abs(offsets) <= max_shift
    c, offsets = c[ok], offsets[ok]
    i = int(np.argmax(c))
    med = np.median(c)
    mad = np.median(np.abs(c - med)) * 1.4826 + 1e-9
    z = (c[i] - med) / mad
    far = np.abs(offsets - offsets[i]) > 2.0
    second = c[far].max() if far.any() else med
    ratio = float((c[i] - med) / (second - med + 1e-9))
    return float(offsets[i]), float(c[i]), float(z), ratio


def window_corr(v: np.ndarray, cues: list[Cue], scale: float, offset: float, window_start: float) -> float:
    s = cue_signal(cues, len(v), scale, offset - window_start)
    if s.sum() == 0:
        return 0.0
    return pearson_at(v, s)


def align(v: np.ndarray, cues: list[Cue], window_start: float = 0.0, max_shift: float = 600.0,
          scales: list[float] | None = None) -> Fit:
    best = None
    for sc in sorted(scales or SCALES, key=lambda x: abs(x - 1)):
        off, raw, z, ratio = best_shift(v, cues, sc, window_start, max_shift)
        cand = Fit(sc, off, window_corr(v, cues, sc, off, window_start), z, ratio)
        # prefer the simpler fix: a frame-rate factor must clearly beat no factor (or a smaller one);
        # 24 vs 23.976 fps is only 0.1%, which a short window can't tell apart
        if best is None or cand.corr > best.corr + (0.005 if abs(sc - 1) > abs(best.scale - 1) else -0.005):
            best = cand
    # the raw cross-correlation peak is broad with smooth VADs; refine on Pearson at 10 ms steps
    best.corr, best.offset = max((window_corr(v, cues, best.scale, best.offset + d, window_start), best.offset + d)
                                 for d in np.arange(-0.5, 0.501, 0.01))
    return best


def drift(v: np.ndarray, cues: list[Cue], fit: Fit, window_start: float, win: float = 300.0,
          search: float = 8.0) -> dict:
    """Re-align each `win`-second stretch of the film within +-search s of the global fit and fit a line
    through those local offsets. A clean line = constant shift (+ the frame-rate factor already found);
    a step = a different cut (an extra/removed scene or an ad break)."""
    dur = len(v) / RATE
    points = []
    for a in np.arange(0, dur, win):
        b = min(a + win, dur)
        if b - a < win / 2:
            continue
        seg = v[int(a * RATE):int(b * RATE)]
        local = [c for c in cues if window_start + a <= c.start * fit.scale + fit.offset < window_start + b]
        if len(local) < 8:
            continue
        # local search: correlate seg with the subtitle curve over a slightly larger range
        best_o, best_r = None, -2.0
        for d in np.arange(-search, search + 1e-9, 0.05):
            r = window_corr(seg, local, fit.scale, fit.offset + d, window_start + a)
            if r > best_r:
                best_o, best_r = d, r
        points.append((window_start + (a + b) / 2, fit.offset + best_o, best_r))
    if len(points) < 3:
        return {"windows": points, "slope_ppm": None, "residual_s": None, "steps": []}
    t = np.array([p[0] for p in points])
    o = np.array([p[1] for p in points])
    A = np.vstack([t, np.ones_like(t)]).T
    (slope, icpt), *_ = np.linalg.lstsq(A, o, rcond=None)
    res = o - (slope * t + icpt)
    steps = [float(o[i + 1] - o[i]) for i in range(len(o) - 1) if abs(o[i + 1] - o[i]) > 0.5]
    return {"windows": [(round(a, 1), round(b, 2), round(r, 3)) for a, b, r in points],
            "slope_ppm": float(slope * 1e6), "residual_s": float(np.sqrt(np.mean(res ** 2))),
            "steps": steps}


# --------------------------------------------------------------------------- scoring

@dataclasses.dataclass
class Result:
    subtitle: str
    cues: int
    as_is: float            # Pearson with no correction: "how good is this file as downloaded"
    corr: float             # Pearson after the best shift/scale: "is this the right movie and cut"
    offset: float
    scale: float
    z: float
    peak_ratio: float
    verdict: str
    drift: dict | None = None
    seconds: float = 0.0


def verdict(as_is: float, fit: Fit, cues: int, best_corr: float | None = None) -> str:
    """Match rules, tuned on 7 films x 3 VADs (126 other-movie checks: z <= 5.2 for all of them).
    best_corr: the best corrected score among all candidates for this video, when ranking a set."""
    if cues < 20:
        return "too-few-cues"
    rel = fit.corr / best_corr if best_corr else 1.0
    if not (fit.z >= 6.0 or (fit.z >= 4.5 and rel >= 0.6 and fit.corr >= 0.1)):
        return "no-match"          # another movie, a very different cut, or garbage
    if abs(fit.offset) < 0.3 and abs(fit.scale - 1) < 1e-4:
        return "in-sync"
    return "fixable"


def rank(results: list["Result"]) -> list["Result"]:
    """Final verdicts for a set of candidates for one video, best first: things that match before
    things that don't, then in-sync before needing a fix, then by corrected score."""
    best = max((r.corr for r in results if r.cues >= 20), default=0.0)
    for r in results:
        f = Fit(r.scale, r.offset, r.corr, r.z, r.peak_ratio)
        r.verdict = verdict(r.as_is, f, r.cues, best)
    order = {"in-sync": 0, "fixable": 1, "no-match": 2, "too-few-cues": 3}
    return sorted(results, key=lambda r: (order[r.verdict], -r.corr))


def score(v: np.ndarray, sub: str, window_start: float = 0.0, with_drift: bool = True,
          max_shift: float = 600.0) -> Result:
    t0 = time.perf_counter()
    cues = parse_subs(sub)
    as_is = window_corr(v, cues, 1.0, 0.0, window_start)
    fit = align(v, cues, window_start, max_shift)
    d = drift(v, cues, fit, window_start) if with_drift and fit.corr > 0.1 else None
    return Result(Path(sub).name, len(cues), round(as_is, 4), round(fit.corr, 4), round(fit.offset, 2),
                  fit.scale, round(fit.z, 1), round(fit.peak_ratio, 2), verdict(as_is, fit, len(cues)),
                  d, round(time.perf_counter() - t0, 2))


def speech_curve(video: str, vad: str = "silero", start: float = 0.0, duration: float | None = None,
                 track: int = 0) -> tuple[np.ndarray, dict]:
    t0 = time.perf_counter()
    audio = load_audio(video, start, duration, track)
    t1 = time.perf_counter()
    v = VADS[vad](audio)
    t2 = time.perf_counter()
    return v, {"decode_s": round(t1 - t0, 2), "vad_s": round(t2 - t1, 2), "audio_s": round(len(audio) / SR, 1)}


def main(argv=None) -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("video")
    p.add_argument("subs", nargs="+")
    p.add_argument("--vad", choices=list(VADS), default="silero")
    p.add_argument("--start", type=float, default=0.0, help="analyse audio from here (s)")
    p.add_argument("--duration", type=float, help="analyse only this much audio (s), e.g. a partial download")
    p.add_argument("--track", type=int, default=0, help="audio track index")
    p.add_argument("--max-shift", type=float, default=600.0)
    p.add_argument("--no-drift", action="store_true")
    p.add_argument("--write-fixed", metavar="DIR", help="write a corrected .srt for each fixable candidate")
    p.add_argument("--json", action="store_true")
    a = p.parse_args(argv)

    v, timing = speech_curve(a.video, a.vad, a.start, a.duration, a.track)
    results = [score(v, s, a.start, not a.no_drift, a.max_shift) for s in a.subs]
    results = rank(results)
    if a.write_fixed:
        Path(a.write_fixed).mkdir(parents=True, exist_ok=True)
        for r, s in zip(results, [next(x for x in a.subs if Path(x).name == r.subtitle) for r in results]):
            if r.verdict == "fixable":
                write_srt(parse_subs(s), str(Path(a.write_fixed) / r.subtitle), r.scale, r.offset)
    if a.json:
        print(json.dumps({"timing": timing, "results": [dataclasses.asdict(r) for r in results]}, indent=1))
        return
    print(f"audio {timing['audio_s']}s  decode {timing['decode_s']}s  vad({a.vad}) {timing['vad_s']}s")
    print(f"{'subtitle':48} {'as-is':>6} {'fixed':>6} {'offset':>8} {'scale':>8} {'z':>6} {'peak':>5}  verdict")
    for r in results:
        print(f"{r.subtitle[:48]:48} {r.as_is:6.3f} {r.corr:6.3f} {r.offset:8.2f} {r.scale:8.5f} {r.z:6.1f} "
              f"{r.peak_ratio:5.2f}  {r.verdict}"
              + (f"  drift {r.drift['slope_ppm']:.0f}ppm res {r.drift['residual_s']:.2f}s"
                 if r.drift and r.drift.get("slope_ppm") is not None else ""))


if __name__ == "__main__":
    main()
