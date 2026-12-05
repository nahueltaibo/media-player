# PR demo videos

Every PR links a short narrated video of what it changes. QA records the app while it tests, picks the moments that show the change, writes one spoken line per moment, and this tool turns that into an MP4 with Kokoro narration, captions and a small web page. The video is hosted outside the repo so it can be watched and deleted later.

## Setup (once per machine)

Needs Python 3.10+ and ffmpeg.

```bash
tools/demo-video/setup.sh
```

It makes a venv in `~/.cache/media-player-demo/venv` and downloads the Kokoro model (~350 MB) to `~/.cache/kokoro`. Set `KOKORO_DIR` to reuse a model you already have. Cloud sessions can run it too; it takes about a minute.

## 1. Capture while testing

Record the whole test session, then cut the useful parts. Stills work too.

- **Windows desktop app:** Compose draws with the GPU, so `-i title="Media Player"` records white frames. Record the window's screen rectangle instead, and don't move or resize the window while it records: `ffmpeg -f gdigrab -framerate 15 -offset_x <x> -offset_y <y> -video_size <w>x<h> -i desktop -c:v libx264 -preset ultrafast -crf 20 -pix_fmt yuv420p rec.mkv` (get the rect with PowerShell or from the window). Use `.mkv` so a killed recording still plays, and `-t <seconds>` so it stops on its own. Keep capture files out of git (`.qa-capture/` in `.git/info/exclude`). Cloud threads start the recording through a Remote Control session, drive the app with computer use while it runs, then stop that session and copy the file with the folder tools. Computer use hides other apps, so start the recording right before you drive, not minutes ahead.
- **Desktop app under Xvfb (CI, homelab-p1):** `ffmpeg -f x11grab -framerate 12 -i $DISPLAY rec.mkv`, or `import -window root shot.png` for stills.
- **Android over adb:** `adb shell screenrecord --time-limit 170 /sdcard/rec.mp4` then `adb pull`, or `adb exec-out screencap -p > shot.png` for stills. screenrecord stops at 3 minutes; start a new one for longer tests.
- **Computer-use screenshots** only reach the model, not disk, so they can't go in the video. Record on the device as above.

Cut a clip from a recording: `ffmpeg -ss 00:01:12 -to 00:01:20 -i rec.mkv -an -c:v libx264 -crf 22 clip.mp4`. Grab a still: `ffmpeg -ss 00:01:12 -i rec.mkv -frames:v 1 shot.png`.

## 2. Write a storyboard

`storyboard.json`, next to the media ([a real one](examples/pr80-storyboard.json)):

```json
{
  "title": "Lay the app out for tablets and desktop windows",
  "subtitle": "PR 80 · Windows, 1920×1080",
  "pr_url": "https://github.com/nahueltaibo/media-player/pull/80",
  "intro": "PR 80 gives the app a desktop layout. Here's what changed.",
  "voice": "af_heart",
  "scenes": [
    {"image": "home.png", "say": "On a wide window, the bottom tabs become a sidebar."},
    {"clip": "resize.mp4", "say": "Shrink the window and it switches to a navigation rail, then to phone tabs."}
  ],
  "notes": "Tested on main at 2f70d7f. Not covered: casting to a real TV."
}
```

- One scene per thing the reviewer should see. Keep each line to one or two short sentences; the whole video should be about 30 to 90 seconds.
- A still stays up as long as its line. A clip plays to its end (up to `max_seconds`, default 60) and freezes on its last frame if the line is longer.
- `title` adds a title card read with `intro`. Leave `title` out to skip it.
- `"audio": "sample.wav"` plays a sound after the line, for changes you hear rather than see (such as playback speed). The scene lasts until it ends.
- Voices: `af_heart` (default), `af_bella`, `am_michael`, `bf_emma`, `bm_george`. `speed` defaults to 1.0.
- Say what the change does, in the words a user would use. Mention anything QA found broken.

## 3. Build

```bash
~/.cache/media-player-demo/venv/bin/python tools/demo-video/make_demo.py path/to/storyboard.json
```

It writes `out/demo.mp4` (1080p, H.264 + AAC), `out/demo.vtt` (captions) and `out/index.html` (player, transcript with jump buttons, PR link, notes). Watch a frame or two before publishing: `ffmpeg -ss 5 -i out/demo.mp4 -frames:v 1 check.png`.

## 4. Host and link

**Preferred: a Claude artifact.** Publish the three files with the artifacts `publish_files` tool, `as` = `index.html`, `demo.mp4`, `demo.vtt`, title `PR <n> demo: <title>`, icon `video`. Artifacts are private to the owner, take files up to 32 MiB, and can be deleted from claude.ai once the PR is reviewed.

**Fallback (no artifact tools, e.g. the CI pipeline):** upload `demo.mp4` as an asset on the `qa-demos` prerelease, which is not part of the git tree and can be pruned any time:

```bash
gh release view qa-demos >/dev/null 2>&1 || gh release create qa-demos --prerelease --title "QA demo videos" --notes "PR demo videos. Safe to delete."
cp out/demo.mp4 pr-<n>-demo.mp4 && gh release upload qa-demos pr-<n>-demo.mp4 --clobber
```

Then add a **Demo** line near the top of the PR body: `**Demo:** [PR <n> demo video](<link>) (1 min, narrated)`.
