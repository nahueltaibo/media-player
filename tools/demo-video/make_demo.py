#!/usr/bin/env python3
"""Build a narrated demo video for a PR from QA screenshots and clips.

Usage:
    python make_demo.py storyboard.json [--out DIR]

The storyboard lists scenes in order. Each scene shows an image or a clip
while Kokoro reads its line. See README.md next to this file for the format
and for how to publish the result as a Claude artifact.
"""
from __future__ import annotations

import argparse
import html
import json
import os
import shutil
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path

W, H = 1920, 1080
BG = "#101114"
MODEL_URL = "https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0/"
MODEL_FILES = ("kokoro-v1.0.onnx", "voices-v1.0.bin")
GAP = 0.6  # seconds of quiet after each line


def model_dir() -> Path:
    d = Path(os.environ.get("KOKORO_DIR", Path.home() / ".cache" / "kokoro"))
    d.mkdir(parents=True, exist_ok=True)
    for name in MODEL_FILES:
        f = d / name
        if not f.exists():
            print(f"Downloading {name} to {d} ...", file=sys.stderr)
            tmp = f.with_suffix(".part")
            urllib.request.urlretrieve(MODEL_URL + name, tmp)
            tmp.rename(f)
    return d


def run(cmd: list[str]) -> str:
    p = subprocess.run(cmd, capture_output=True, text=True)
    if p.returncode != 0:
        sys.exit(f"Command failed: {' '.join(cmd)}\n{p.stderr[-3000:]}")
    return p.stdout


def duration(path: Path) -> float:
    out = run(["ffprobe", "-v", "error", "-show_entries", "format=duration",
               "-of", "default=nw=1:nk=1", str(path)])
    return float(out.strip())


def font(size: int, bold: bool = False):
    from PIL import ImageFont
    names = (["Inter-Bold.otf", "DejaVuSans-Bold.ttf", "arialbd.ttf"] if bold
             else ["Inter-Regular.otf", "DejaVuSans.ttf", "arial.ttf"])
    for n in names:
        try:
            return ImageFont.truetype(n, size)
        except OSError:
            pass
        for root in ("/usr/share/fonts", "C:/Windows/Fonts"):
            for p in Path(root).rglob(n) if Path(root).exists() else []:
                return ImageFont.truetype(str(p), size)
    return ImageFont.load_default(size)


def title_card(path: Path, title: str, subtitle: str) -> None:
    from PIL import Image, ImageDraw
    img = Image.new("RGB", (W, H), BG)
    d = ImageDraw.Draw(img)
    d.rectangle([0, 0, 24, H], fill="#f2a93b")
    y = 380
    for line in wrap(d, title, font(84, True), W - 320):
        d.text((160, y), line, font=font(84, True), fill="#ffffff")
        y += 104
    d.text((160, y + 30), subtitle, font=font(40), fill="#a9adb8")
    img.save(path)


def wrap(d, text: str, f, width: int) -> list[str]:
    lines, cur = [], ""
    for word in text.split():
        trial = f"{cur} {word}".strip()
        if d.textlength(trial, font=f) <= width:
            cur = trial
        else:
            lines.append(cur)
            cur = word
    return lines + [cur] if cur else lines


def tts(kokoro, text: str, voice: str, speed: float, out: Path) -> None:
    import soundfile as sf
    samples, rate = kokoro.create(text, voice=voice, speed=speed, lang="en-us")
    sf.write(out, samples, rate)


def vtt_time(t: float) -> str:
    h, rem = divmod(t, 3600)
    m, s = divmod(rem, 60)
    return f"{int(h):02d}:{int(m):02d}:{s:06.3f}"


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("storyboard")
    ap.add_argument("--out", help="output folder (default: <storyboard dir>/out)")
    args = ap.parse_args()

    sb_path = Path(args.storyboard).resolve()
    sb = json.loads(sb_path.read_text(encoding="utf-8"))
    base = sb_path.parent
    out = Path(args.out).resolve() if args.out else base / "out"
    out.mkdir(parents=True, exist_ok=True)
    voice = sb.get("voice", "af_heart")
    speed = float(sb.get("speed", 1.0))

    if not shutil.which("ffmpeg"):
        sys.exit("ffmpeg is not on PATH")
    from kokoro_onnx import Kokoro
    md = model_dir()
    kokoro = Kokoro(str(md / MODEL_FILES[0]), str(md / MODEL_FILES[1]))

    work = Path(tempfile.mkdtemp(prefix="demo-"))
    scenes = list(sb["scenes"])
    if sb.get("title"):
        card = work / "title.png"
        title_card(card, sb["title"], sb.get("subtitle", ""))
        scenes.insert(0, {"image": str(card), "say": sb.get("intro", sb["title"])})

    fit = (f"scale={W}:{H}:force_original_aspect_ratio=decrease,"
           f"pad={W}:{H}:(ow-iw)/2:(oh-ih)/2:color={BG},setsar=1,fps=30,format=yuv420p")
    parts, cues, t = [], [], 0.0
    for i, sc in enumerate(scenes):
        wav = work / f"{i:02d}.wav"
        tts(kokoro, sc["say"], sc.get("voice", voice), speed, wav)
        speech = duration(wav)
        length = max(speech + GAP, float(sc.get("min_seconds", 0)))
        # A sound to hear after the line, such as playback at another speed.
        sound = sc.get("audio")
        if sound:
            sound = (base / sound).resolve() if not Path(sound).is_absolute() else Path(sound)
            if not sound.exists():
                sys.exit(f"Scene {i}: {sound} not found")
            length = max(length, speech + 0.4 + duration(sound) + GAP)
        media = sc.get("image") or sc.get("clip")
        src = (base / media).resolve() if not Path(media).is_absolute() else Path(media)
        if not src.exists():
            sys.exit(f"Scene {i}: {src} not found")
        if sc.get("clip"):
            length = max(length, min(duration(src), float(sc.get("max_seconds", 60))))
            vin = ["-i", str(src)]
            vf = f"{fit},tpad=stop_mode=clone:stop_duration={length}"
        else:
            vin = ["-loop", "1", "-framerate", "30", "-i", str(src)]
            vf = fit
        part = work / f"{i:02d}.mp4"
        ain, af = ["-i", str(wav)], "[1:a]aresample=48000,apad[a]"
        if sound:
            ain += ["-i", str(sound)]
            af = ("[1:a]aresample=48000,aformat=channel_layouts=mono,apad=pad_dur=0.4[s];"
                  "[2:a]aresample=48000,aformat=channel_layouts=mono[x];[s][x]concat=n=2:v=0:a=1,apad[a]")
        run(["ffmpeg", "-y", "-v", "error", *vin, *ain,
             "-filter_complex", f"[0:v]{vf}[v];{af}",
             "-map", "[v]", "-map", "[a]", "-t", f"{length:.3f}",
             "-c:v", "libx264", "-preset", "medium", "-crf", "26", "-tune", "stillimage" if not sc.get("clip") else "film",
             "-c:a", "aac", "-b:a", "128k", "-ac", "1", str(part)])
        parts.append(part)
        cues.append((t, t + speech, sc["say"]))
        t += length
        print(f"scene {i + 1}/{len(scenes)}: {length:.1f}s  {media}", file=sys.stderr)

    lst = work / "list.txt"
    lst.write_text("".join(f"file '{p.as_posix()}'\n" for p in parts))
    video = out / "demo.mp4"
    run(["ffmpeg", "-y", "-v", "error", "-f", "concat", "-safe", "0", "-i", str(lst),
         "-c", "copy", "-movflags", "+faststart", str(video)])

    (out / "demo.vtt").write_text(
        "WEBVTT\n\n" + "\n".join(f"{vtt_time(a)} --> {vtt_time(b)}\n{txt}\n" for a, b, txt in cues),
        encoding="utf-8")
    write_page(out, sb, cues)
    shutil.rmtree(work, ignore_errors=True)
    size = video.stat().st_size / 1e6
    print(f"Wrote {video} ({t:.0f} s, {size:.1f} MB), demo.vtt and index.html")
    if size > 30:
        print("Warning: over 30 MB; artifacts take at most 32 MiB per file. Raise -crf or trim scenes.")


def write_page(out: Path, sb: dict, cues: list) -> None:
    esc = html.escape
    title = sb.get("title") or "QA demo"
    pr = sb.get("pr_url", "")
    pr_link = f'<a href="{esc(pr)}">{esc(pr.rsplit("/", 2)[-2] + " " + pr.rsplit("/", 1)[-1]) if pr else ""}</a>' if pr else ""
    rows = "".join(
        f'<li><button data-t="{a:.2f}">{vtt_time(a)[3:8]}</button><span>{esc(txt)}</span></li>'
        for a, _, txt in cues)
    notes = esc(sb.get("notes", ""))
    page = f"""<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>{esc(title)}</title>
<style>
/* VOICE plain QA record. IDEA a screening-room card. PICTURE the video itself.
   COLOUR near-black ground, amber accent. TYPE system sans. LAYOUT video, then transcript. */
:root{{color-scheme:light dark;--bg:light-dark(#f6f6f4,#101114);--ink:light-dark(#16171a,#eceef2);--mute:light-dark(#5d616b,#a9adb8);--acc:#f2a93b;--line:light-dark(#dcdcd8,#2a2c31)}}
:root[data-theme=light]{{color-scheme:light}}:root[data-theme=dark]{{color-scheme:dark}}
*{{box-sizing:border-box;min-width:0}}
body{{margin:0;background:var(--bg);color:var(--ink);font:16px/1.55 system-ui,"Segoe UI",Inter,sans-serif}}
main{{max-width:1240px;margin:auto;padding:clamp(16px,3vw,40px)}}
h1{{font-size:clamp(26px,3.4vw,40px);line-height:1.1;margin:0 0 6px;text-wrap:balance}}
.meta{{color:var(--mute);margin:0 0 20px}}.meta a{{color:inherit}}
video{{width:100%;aspect-ratio:16/9;background:#000;border-radius:10px;display:block}}
ol{{list-style:none;padding:0;margin:24px 0 0;border-top:1px solid var(--line)}}
li{{display:flex;gap:14px;padding:10px 0;border-bottom:1px solid var(--line)}}
button{{font:600 14px/1 ui-monospace,monospace;color:var(--ink);background:none;border:1px solid var(--line);border-radius:6px;padding:8px 10px;min-height:36px;cursor:pointer;flex:none}}
button:hover,button:focus-visible{{border-color:var(--acc);outline:none}}
.notes{{color:var(--mute);margin-top:20px;white-space:pre-wrap}}
</style></head><body><main>
<h1>{esc(title)}</h1>
<p class="meta">{esc(sb.get("subtitle", ""))}{" · " if pr_link and sb.get("subtitle") else ""}{pr_link}</p>
<video id="v" controls preload="metadata" src="demo.mp4"><track kind="captions" src="demo.vtt" srclang="en" label="English" default></video>
<ol>{rows}</ol>
<p class="notes">{notes}</p>
</main><script>{{const v=document.getElementById('v');for(const b of document.querySelectorAll('[data-t]'))b.addEventListener('click',()=>{{v.currentTime=+b.dataset.t;v.play().catch(()=>{{}})}})}}</script>
</body></html>
"""
    (out / "index.html").write_text(page, encoding="utf-8")


if __name__ == "__main__":
    main()
