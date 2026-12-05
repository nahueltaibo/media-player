#!/usr/bin/env python3
"""
Builds a synthetic "film" with known ground truth, for checking the scorer without real movies:
Kokoro TTS dialogue at random times over music and loud non-speech effects, plus its exact .srt.

  python synth.py OUT_DIR --model kokoro.onnx --voices voices.bin [--minutes 10] [--seed 1]

Writes OUT_DIR/film.mkv (stereo, 48 kHz) and OUT_DIR/truth.srt.
"""
import argparse
import random
import subprocess
from pathlib import Path

import numpy as np

SR = 24000
LINES = [
    "We have to leave before the storm reaches the valley.", "I told you already, the bridge is out.",
    "Where were you last night?", "That's not what the captain said.", "Run!", "Keep your voice down.",
    "Do you really think they'll come back for us?", "Give me the map.", "No. Absolutely not.",
    "The signal is getting weaker every hour.", "Then we wait until morning.", "Look at me. Look at me.",
    "It's been three years since anyone came through here.", "Hand me that rope.",
    "If we don't fix the engine, nobody gets home.", "You were supposed to stay with her.",
    "I can hear something moving down there.", "Okay. On three.", "Is anybody out there?",
    "Fine, but I'm driving.", "Tell them everything you saw.", "She knew. She always knew.",
]
SPANISH = [
    "Tenemos que irnos antes de que llegue la tormenta.", "¿Dónde estabas anoche?", "Dame el mapa.",
    "No, de ninguna manera.", "La señal se debilita cada hora.", "Esperamos hasta mañana.",
]


def fmt(t):
    ms = int(round(t * 1000))
    return f"{ms // 3600000:02d}:{ms // 60000 % 60:02d}:{ms // 1000 % 60:02d},{ms % 1000:03d}"


def main():
    p = argparse.ArgumentParser()
    p.add_argument("out")
    p.add_argument("--model", required=True)
    p.add_argument("--voices", required=True)
    p.add_argument("--minutes", type=float, default=10)
    p.add_argument("--seed", type=int, default=1)
    p.add_argument("--spanish", action="store_true")
    a = p.parse_args()
    from kokoro_onnx import Kokoro
    k = Kokoro(a.model, a.voices)
    rng = random.Random(a.seed)
    nrng = np.random.default_rng(a.seed)
    total = int(a.minutes * 60 * SR)
    mix = np.zeros(total, np.float32)

    # bed: slow chord pads + low rumble, around -26 dBFS, with louder swells
    t = np.arange(total) / SR
    pad = sum(np.sin(2 * np.pi * f * t) for f in (110, 164.8, 220, 277.2)) / 4
    swell = 0.5 + 0.5 * np.sin(2 * np.pi * t / 47.0)
    mix += 0.05 * pad * (0.4 + swell)
    mix += 0.01 * nrng.standard_normal(total).astype(np.float32)

    # loud effects: band-limited noise bursts (doors, gunshots, engines)
    for _ in range(int(a.minutes * 4)):
        at = rng.uniform(0, total / SR - 3)
        dur = rng.uniform(0.2, 2.5)
        n = int(dur * SR)
        burst = nrng.standard_normal(n).astype(np.float32) * np.exp(-np.linspace(0, 4, n)).astype(np.float32)
        s = int(at * SR)
        mix[s:s + n] += 0.4 * burst[:len(mix[s:s + n])]

    cues = []
    lines = SPANISH if a.spanish else LINES
    voices = ["ef_dora", "em_alex"] if a.spanish else ["af_heart", "am_michael", "bf_emma", "am_adam"]
    lang = "es" if a.spanish else "en-us"
    cursor = rng.uniform(5, 20)
    while cursor < total / SR - 10:
        text = rng.choice(lines)
        audio, sr = k.create(text, voice=rng.choice(voices), speed=rng.uniform(0.9, 1.2), lang=lang)
        audio = np.asarray(audio, np.float32)
        # trim TTS lead/tail silence so the truth is exact
        loud = np.where(np.abs(audio) > 0.02)[0]
        audio = audio[loud[0]:loud[-1] + 1]
        s = int(cursor * SR)
        e = min(s + len(audio), total)
        mix[s:e] += 0.6 * audio[:e - s]
        # subtitle cue like a human subber would time it: a bit of lead-in and linger
        cues.append((cursor - rng.uniform(0.0, 0.3), e / SR + rng.uniform(0.2, 0.8), text))
        # dialogue comes in bursts with long gaps
        cursor = e / SR + (rng.uniform(0.3, 2.0) if rng.random() < 0.7 else rng.uniform(8, 40))

    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    with open(out / "truth.srt", "w", encoding="utf-8") as f:
        for i, (s, e, tx) in enumerate(cues, 1):
            f.write(f"{i}\n{fmt(max(s, 0))} --> {fmt(e)}\n{tx}\n\n")
    pcm = (np.clip(mix, -1, 1) * 32767).astype(np.int16)
    stereo = np.repeat(pcm[:, None], 2, axis=1)
    subprocess.run(["ffmpeg", "-y", "-v", "error", "-f", "s16le", "-ar", str(SR), "-ac", "2", "-i", "-",
                    "-f", "lavfi", "-i", f"color=c=black:s=320x180:r=24:d={a.minutes * 60}",
                    "-shortest", "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac", "-ar", "48000",
                    str(out / "film.mkv")], input=stereo.tobytes(), check=True)
    print(f"{len(cues)} cues -> {out}")


if __name__ == "__main__":
    main()
