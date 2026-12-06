# Subtitle sync scoring: proof of concept

Standalone experiment, **not wired into the app**. Question: given a video and several downloaded
subtitle candidates (e.g. from OpenSubtitles), can we tell automatically which ones are in sync, which
can be fixed with a shift or a frame-rate correction, and which belong to another cut or another movie?

**Answer: yes, on full files.** It found the exact shift and frame-rate factor on every film it was
tested on, agreed with ffsubsync, and rejected every subtitle from another movie. It is weaker on the
first few minutes of a stream (see "Partial streams").

## How it works

1. `ffmpeg` decodes the audio to 16 kHz mono. With 5.1 audio it keeps only the centre channel, where the dialogue is.
2. A voice activity detector (VAD) turns the audio into a 100 Hz "someone is talking" curve. Three were tried:
   * **silero**: Silero VAD v5, a 1.2 MB ONNX model (MIT). Run as 64 parallel streams, it handles a 2 h film in 6-8 s.
   * **energy**: no model. This is the "voice-band energy over a threshold" idea: energy at 300-3400 Hz over a rolling
     noise floor, weighted by the share of energy in that band.
   * **webrtc**: the WebRTC VAD that ffsubsync uses.
3. Every subtitle becomes an on/off curve from its cue times. Cues that are only music or sound effects, like `♪` or
   `[door slams]`, are dropped, and so are ad and credit lines.
4. An FFT cross-correlation finds the best shift for each frame-rate factor among 23.976, 24 and 25 fps
   (×1.0427, ×0.959, ×1.001 …). The shift is then refined to 10 ms on the Pearson correlation.
5. Each candidate gets:
   * `as-is`: correlation as downloaded ("is it already in sync?")
   * `fixed`: correlation after the best shift/scale ("is this the right movie and cut?")
   * `z`: how far the best shift stands out from every other shift (confidence)
   * `drift`: the film re-aligned in 5-minute windows, with a line fitted through the local offsets. A flat line means
     a constant shift; a step means a different cut, such as an extra scene or an ad break.
6. **Verdicts are set-level.** A candidate matches when `z ≥ 6`, or when `z ≥ 4.5` and its `fixed` score is at least
   60% of the best candidate's for the same video. Verdicts are `in-sync` (|offset| < 0.3 s), `fixable`, `no-match`
   or `too-few-cues`. The ranking is in-sync, then fixable, then the rest, each by `fixed` score.

```
python subsync.py MOVIE.mkv subs/*.srt --vad silero [--duration 600] [--write-fixed out/]
python evaluate.py DATA_DIR --vads silero,energy        # the benchmark below
python synth.py OUT --model kokoro.onnx --voices voices.bin   # a synthetic film with exact ground truth
```

## Test set

The test ran on homelab-p1 (i7-10750H). It used 7 films in 4 audio languages:

* **Tears of Steel**: Blender, English. 22 official subtitles are the ground truth.
* **Night of the Living Dead**, **Charade**, and **His Girl Friday** (29.97 fps): English.
* **Charade**: French dub, at PAL 25 fps speed-up.
* **M** (1931): German.
* **Rome, Open City**: Italian.

Each film also had 7 OpenSubtitles candidates in en/es/fr/pt-BR plus de/it, a mix of releases and declared frame
rates. That makes 71 real subtitle files. Two English synthetic films with exact truth were also used: Kokoro
dialogue over music and loud effects.

## Results

| | silero | energy (no model) | webrtc |
|---|---|---|---|
| Known shifts undone (7 films × 6 shifts/scales) | 42/42 within 0.04 s | 41/42 (one 0.22 s) | 35/36* |
| Tears of Steel official subs recognised as in sync | 21/21 | 21/21 | 0/21 (curve too weak) |

One more official file, TOS-CH, still doesn't parse, so it isn't counted.

| Agreement with ffsubsync, 20 real subtitles | 16/20 within 0.2 s | not compared | not compared |
| Subtitles from another movie wrongly accepted (set-level rule) | 0 | 0 | 0 |
| VAD time, 100-min film | 6-8 s | 7-9 s | 1.5-2.5 s |

\*Tears of Steel excluded: no WebRTC reference was usable there.

* **Frame-rate errors are found reliably.** These include the 25 fps French dub against 23.976 subtitles (×0.959),
  25 fps subtitles on a 23.976 film (×1.0427) and the 24/23.976 pair (×1.001). In the real downloads, most "bad"
  subtitles were not garbage. They needed a constant shift (Charade: −30.7 s on 5 of 7) or a frame-rate fix
  (Charade FR: 6 of 7). After correction they scored as well as the good ones.
* **Where ffsubsync and this disagree, the subtitle is weak or for another cut.** There are four such cases:
  * Charade `os-en-224363` and Rome `os-en-121791` come out `no-match` here, while ffsubsync still outputs a
    (different) shift. Telling the user "doesn't match this version" is better than a confident wrong shift.
  * Rome `os-it-1951975524` differs by 4 s. Rome is a messy restoration, and its subtitles disagree with each other
    about the speed (×1.0 vs ×1.001).
  * M `pt-BR` differs by 0.7 s, and it was the weakest M candidate.
* **No other-movie subtitle was accepted.** There were 84 cross-film checks for silero and energy. The only
  matches were Charade EN against its own French dub, which is correct. On a single subtitle with no other
  candidates, the energy VAD accepted one wrong-movie subtitle at z 4.9. The set-level 60% rule rejects it, so the
  app should always score candidates as a set.
* **Speed.** Decoding the audio and running the VAD takes about 15-20 s per film, once. After that each candidate
  takes 5-7 s, and most of that is Python loops that would be milliseconds in Rust. ffsubsync takes 15-26 s per
  candidate because it re-decodes each time. Peak memory is 1.4 GB in this Python version. The bulk is the decoded
  audio, which a streaming implementation wouldn't keep.

### Partial streams (torrent playback)

The test used only the first 180 / 300 / 600 s of audio, searching ±2 min:

* **Silero**:
  * Tears of Steel and Night of the Living Dead lock on within 3 min.
  * His Girl Friday and Rome lock on within 5 min.
  * M locks on within 10 min.
  * **Charade (EN and FR) never does within 10 min.** It opens with long music and credits, and has little early
    dialogue.
* **Energy**: needs about 10 min on most films.
* Even when confidence is low, the shift found is usually right (Charade at 300 s: +7.45 s found for +7.3 s). The
  confidence score is the limit, not the alignment.

The early minutes can't settle the frame-rate question. A 0.1% speed difference (×1.001) shows up as only about 0.5 s
after 10 minutes. ×1.0427 is obvious within a minute or two of dialogue.

## Recommendation for the app

1. **Do it in the Rust engine.** The steps are: decode audio, then VAD, then cross-correlation over cue curves. All of
   them are small and portable, and the same code serves Android and Windows. The engine already demuxes and decodes
   with FFmpeg.
   * **VAD**: Silero via `ort` (ONNX Runtime). Crates like
     [`voice_activity_detector`](https://github.com/oai-bn/voice_activity_detector) wrap it, and the model is 1.2 MB.
     The energy VAD is a fallback with no dependency: about 40 lines, fine on full files.
   * **Cut changes**: [alass](https://github.com/kaegi/alass) (Rust, `alass-core`) handles split alignment, for
     subtitles that need different shifts in different parts. It could be a second step for subtitles that come
     out `no-match` but have a strong local peak.
2. **Score progressively while it plays.** Keep the VAD curve as playback goes, since it costs almost nothing per
   minute. Re-rank the candidates every minute or so, and apply the shift once a candidate passes the confidence
   rule. For a local file, or a torrent that's fully downloaded, score the whole thing up front. That takes about
   20 s for a 2 h film on a laptop CPU, and probably 1-2 min on a phone, in the background.
3. **Show it in the UI.** Rank candidates by `in-sync`, then `fixable`, then `no-match`. Apply the shift and scale
   automatically, and keep the manual delay control as an override. A candidate's `as-is` score says whether a file
   was already in sync, which is useful as a hint for other users.

## Prior art

* [ffsubsync](https://github.com/smacke/ffsubsync): WebRTC/auditok VAD plus FFT cross-correlation, and a frame-rate
  ratio search. This prototype uses the same core idea.
* [alass](https://github.com/kaegi/alass): Rust. Aligns against a reference subtitle or VAD, and handles splits
  (different cuts, ad breaks).
* [subsync](https://github.com/sc0ty/subsync): speech recognition based, heavier.
* Netflix's patent on detecting subtitle sync against the audio track (US 11776559).

## Files

* `subsync.py`: the scorer, as a library and CLI.
* `evaluate.py`: the benchmark harness, covering known shifts, other-movie negatives and partial audio.
* `synth.py`: a synthetic film generator with exact truth.

The dataset (3.9 GB) and the raw logs stay on homelab-p1 under `~/workspace/subsync`. They are not in git.
