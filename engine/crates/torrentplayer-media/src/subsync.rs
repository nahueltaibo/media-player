// SPDX-License-Identifier: MIT OR Apache-2.0

//! Subtitle timing against the audio: is a subtitle file in sync with a video, and if not, what
//! shift and frame-rate factor put it back in sync?
//!
//! The app decodes the video's audio and feeds the samples to a [`SpeechDetector`], which keeps a
//! 100 Hz "someone is talking" curve: the energy in the voice band (300-3400 Hz) over a rolling
//! noise floor, weighted by the share of the frame's energy in that band. [`align`] turns a
//! subtitle's cues into an on/off curve at the same rate and slides it along the speech curve
//! (an FFT cross-correlation) for each common frame-rate mistake (23.976, 24 and 25 fps against
//! each other), then refines the best shift to 10 ms. [`retime_srt`] writes the cues back out with
//! the fix applied.
//!
//! The same method as ffsubsync; tuned and checked on 7 films in 4 languages and 71 real
//! subtitle downloads (see `tools/subsync-poc`), where it found every shift and frame-rate error
//! and accepted no subtitle made for another movie.

// Signal processing converts between sample counts, frame indexes and seconds throughout; the
// values are bounded (hours of audio at most) so these casts lose nothing that matters.
#![allow(
    clippy::cast_precision_loss,
    clippy::cast_possible_truncation,
    clippy::cast_sign_loss,
    clippy::many_single_char_names
)]

use std::fmt::Write as _;

use crate::cues::Cue;

/// Speech curve frames per second.
pub const FRAMES_PER_SECOND: u32 = 100;
const RATE: f64 = FRAMES_PER_SECOND as f64;

/// Fewer usable cues than this and a subtitle can't be judged.
pub const MIN_CUES: usize = 20;

/// Frame-rate factors tried (subtitle time × factor = video time): every pair of 23.976, 24 and 25.
const SCALES: [f64; 7] = [
    1.0,
    24.0 / 23.976,
    23.976 / 24.0,
    25.0 / 24.0,
    24.0 / 25.0,
    25.0 / 23.976,
    23.976 / 25.0,
];

/// How far apart subtitle and audio may be, in seconds.
pub const MAX_SHIFT_SECONDS: f64 = 600.0;

// --- Speech ------------------------------------------------------------------------------------

/// Turns decoded audio into a speech curve. Feed it interleaved 16-bit samples in order with
/// [`push`](Self::push), then read [`curve`](Self::curve). Memory is a few bytes per 10 ms frame.
#[derive(Debug)]
pub struct SpeechDetector {
    channels: usize,
    /// Which channel to keep: the centre of 5.1 and 7.1, where dialogue is; otherwise all mixed.
    centre: Option<usize>,
    hop: usize,
    window: Vec<f32>,
    fft_len: usize,
    band: (usize, usize),
    pending: Vec<f32>,
    log_band: Vec<f32>,
    ratio: Vec<f32>,
    start_seconds: f64,
}

impl SpeechDetector {
    /// A detector for audio at `sample_rate` with `channels` interleaved channels, whose first
    /// sample is at `start_seconds` into the video.
    #[must_use]
    pub fn new(sample_rate: u32, channels: u32, start_seconds: f64) -> Self {
        let rate = sample_rate.clamp(4_000, 384_000) as usize;
        let channels = (channels.max(1) as usize).min(16);
        let hop = rate / FRAMES_PER_SECOND as usize;
        let win = rate * 25 / 1000;
        let fft_len = win.next_power_of_two();
        let bin = |hz: usize| hz * fft_len / rate;
        let window = (0..win)
            .map(|i| {
                let x = std::f32::consts::TAU * i as f32 / (win - 1) as f32;
                0.5 - 0.5 * x.cos()
            })
            .collect();
        Self {
            channels,
            centre: (channels >= 6).then_some(2),
            hop,
            window,
            fft_len,
            band: (bin(300).max(1), bin(3400).min(fft_len / 2)),
            pending: Vec::new(),
            log_band: Vec::new(),
            ratio: Vec::new(),
            start_seconds: start_seconds.max(0.0),
        }
    }

    /// Adds interleaved samples; a trailing partial frame (fewer than `channels` samples) is dropped.
    pub fn push(&mut self, samples: &[i16]) {
        let scale = 1.0 / 32768.0;
        for frame in samples.chunks_exact(self.channels) {
            let v = match self.centre {
                Some(c) => f32::from(frame[c]),
                None if self.channels == 1 => f32::from(frame[0]),
                None => (f32::from(frame[0]) + f32::from(frame[1])) * 0.5,
            };
            self.pending.push(v * scale);
        }
        self.analyse();
    }

    fn analyse(&mut self) {
        let win = self.window.len();
        let mut used = 0;
        let mut buf = vec![Complex::default(); self.fft_len];
        while used + win <= self.pending.len() {
            for (i, slot) in buf.iter_mut().enumerate() {
                *slot = if i < win {
                    Complex::new(self.pending[used + i] * self.window[i], 0.0)
                } else {
                    Complex::default()
                };
            }
            fft(&mut buf, false);
            let mut all = 1e-10_f64;
            let mut band = 1e-10_f64;
            for (k, c) in buf.iter().take(self.fft_len / 2 + 1).enumerate() {
                let p = f64::from(c.re * c.re + c.im * c.im);
                all += p;
                if k >= self.band.0 && k <= self.band.1 {
                    band += p;
                }
            }
            self.log_band.push((10.0 * band.log10()) as f32);
            self.ratio.push((band / all) as f32);
            used += self.hop;
        }
        self.pending.drain(..used.min(self.pending.len()));
    }

    /// Seconds of audio analysed so far.
    #[must_use]
    pub fn seconds(&self) -> f64 {
        self.log_band.len() as f64 / RATE
    }

    /// The speech curve so far: values from 0 (no voice) to 1, one per 10 ms.
    #[must_use]
    pub fn curve(&self) -> SpeechCurve {
        let n = self.log_band.len();
        let block = 20 * FRAMES_PER_SECOND as usize;
        // A rolling noise floor: the 10th percentile of each 20 s, every 10 s, interpolated.
        let mut centres = Vec::new();
        let mut floors = Vec::new();
        let mut b = 0;
        while b < n {
            let seg = &self.log_band[b..(b + block).min(n)];
            let mut sorted = seg.to_vec();
            sorted.sort_by(f32::total_cmp);
            centres.push(b as f32 + seg.len() as f32 / 2.0);
            floors.push(sorted[sorted.len() / 10]);
            b += block / 2;
        }
        let raw: Vec<f32> = (0..n)
            .map(|i| {
                let floor = interpolate(&centres, &floors, i as f32);
                let above = ((self.log_band[i] - floor - 6.0) / 12.0).clamp(0.0, 1.0);
                above * ((self.ratio[i] - 0.3) / 0.5).clamp(0.0, 1.0)
            })
            .collect();
        // Syllables flicker; smooth over 100 ms.
        let mut frames = vec![0.0; n];
        let mut sum = 0.0;
        for i in 0..n + 5 {
            if i < n {
                sum += raw[i];
            }
            if i >= 10 {
                sum -= raw[i - 10];
            }
            if i >= 5 && i - 5 < n {
                frames[i - 5] = sum / 10.0;
            }
        }
        SpeechCurve {
            start_seconds: self.start_seconds,
            frames,
        }
    }
}

fn interpolate(xs: &[f32], ys: &[f32], x: f32) -> f32 {
    match xs.iter().position(|&c| c >= x) {
        None => ys.last().copied().unwrap_or(0.0),
        Some(0) => ys[0],
        Some(i) => {
            let t = (x - xs[i - 1]) / (xs[i] - xs[i - 1]);
            ys[i - 1] + t * (ys[i] - ys[i - 1])
        }
    }
}

/// How likely someone is talking, every 10 ms, from `start_seconds` into the video.
#[derive(Debug, Clone, PartialEq)]
pub struct SpeechCurve {
    /// Where the first frame is in the video.
    pub start_seconds: f64,
    /// From 0 (no voice) to 1.
    pub frames: Vec<f32>,
}

// --- Alignment ---------------------------------------------------------------------------------

/// What [`align`] concluded about a subtitle.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SyncVerdict {
    /// Already in sync.
    InSync,
    /// Matches this video once shifted by `offset_seconds` and scaled by `scale`.
    Fixable,
    /// Doesn't match: made for another movie, or not enough speech heard yet.
    NoMatch,
    /// Fits part of the video but drifts away elsewhere: made for another cut, with scenes
    /// added or removed, so no single shift fixes it.
    OtherCut,
    /// Too few lines of dialogue to judge.
    TooFewCues,
}

/// How a subtitle lines up with a video's speech.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct SyncFit {
    /// The verdict.
    pub verdict: SyncVerdict,
    /// Seconds to add after scaling: video time = subtitle time × `scale` + `offset_seconds`.
    pub offset_seconds: f64,
    /// The frame-rate factor; 1 when the subtitle's frame rate is right.
    pub scale: f64,
    /// Correlation of the subtitle, as it is, with the speech (−1 to 1).
    pub as_is: f64,
    /// Correlation after the fix (−1 to 1).
    pub fixed: f64,
    /// How far the best shift stands out from all the others (a robust z-score).
    pub confidence: f64,
}

impl SyncFit {
    fn none(verdict: SyncVerdict) -> Self {
        Self {
            verdict,
            offset_seconds: 0.0,
            scale: 1.0,
            as_is: 0.0,
            fixed: 0.0,
            confidence: 0.0,
        }
    }
}

/// Whether a cue is speech: cues of only music notes or sound effects such as `[door slams]`,
/// and credit lines, say nothing about when people talk.
fn is_speech(cue: &Cue) -> bool {
    let text = cue.text.trim();
    let lower = text.to_lowercase();
    if text.is_empty() || cue.end_ms <= cue.start_ms || cue.end_ms - cue.start_ms > 15_000 {
        return false;
    }
    if [
        "opensubtitles",
        "subtitles by",
        "addic7ed",
        "www.",
        ".com",
        ".org",
        "synced",
        "sync by",
    ]
    .iter()
    .any(|s| lower.contains(s))
    {
        return false;
    }
    let only_sound = text.lines().all(|l| {
        let l = l.trim().trim_start_matches('-').trim();
        l.is_empty()
            || (l.starts_with('[') && l.ends_with(']'))
            || (l.starts_with('(') && l.ends_with(')'))
            || l.chars()
                .all(|c| matches!(c, '♪' | '♫' | '#' | '*' | ' ' | '-'))
            || (l.starts_with('♪') || l.starts_with('♫'))
    });
    !only_sound
}

/// The cues as an on/off curve of `len` frames: frame i is video time `origin` + i / 100 s.
fn cue_curve(cues: &[Cue], len: usize, scale: f64, offset: f64, origin: f64) -> Vec<f32> {
    let mut out = vec![0.0; len];
    for c in cues {
        let a = ((c.start_ms as f64 / 1000.0 * scale + offset - origin) * RATE).round();
        let b = ((c.end_ms as f64 / 1000.0 * scale + offset - origin) * RATE).round();
        let a = a.max(0.0) as usize;
        let b = (b.max(0.0) as usize).min(len);
        if b > a {
            out[a..b].fill(1.0);
        }
    }
    out
}

fn pearson(a: &[f32], b: &[f32]) -> f64 {
    let n = a.len().min(b.len());
    if n == 0 {
        return 0.0;
    }
    let (mut sa, mut sb, mut saa, mut sbb, mut sab) = (0.0, 0.0, 0.0, 0.0, 0.0);
    for i in 0..n {
        let (x, y) = (f64::from(a[i]), f64::from(b[i]));
        sa += x;
        sb += y;
        saa += x * x;
        sbb += y * y;
        sab += x * y;
    }
    let n = n as f64;
    let cov = sab - sa * sb / n;
    let va = saa - sa * sa / n;
    let vb = sbb - sb * sb / n;
    if va <= 1e-12 || vb <= 1e-12 {
        return 0.0;
    }
    cov / (va * vb).sqrt()
}

/// Correlation of the speech with the cues placed at (`scale`, `offset`).
fn score_at(speech: &SpeechCurve, cues: &[Cue], scale: f64, offset: f64) -> f64 {
    let s = cue_curve(
        cues,
        speech.frames.len(),
        scale,
        offset,
        speech.start_seconds,
    );
    pearson(&speech.frames, &s)
}

/// Best offset for one scale: (offset, robust z-score of the peak).
fn best_shift(
    speech: &SpeechCurve,
    cues: &[Cue],
    scale: f64,
    max_shift: f64,
) -> Option<(f64, f64)> {
    let n = speech.frames.len();
    let end = cues.iter().map(|c| c.end_ms).max().unwrap_or(0) as f64 / 1000.0;
    let span = ((end * scale + 5.0) * RATE) as usize;
    if n == 0 || span == 0 || n + span > 1 << 24 {
        return None;
    }
    let s = cue_curve(cues, span, scale, 0.0, 0.0);
    let mean_v = speech.frames.iter().map(|&x| f64::from(x)).sum::<f64>() / n as f64;
    let var_v = speech
        .frames
        .iter()
        .map(|&x| (f64::from(x) - mean_v).powi(2))
        .sum::<f64>()
        / n as f64;
    let mean_s = s.iter().map(|&x| f64::from(x)).sum::<f64>() / span as f64;
    let sd_v = var_v.sqrt().max(1e-9);
    let size = (n + span - 1).next_power_of_two();
    let mut fa = vec![Complex::default(); size];
    let mut fb = vec![Complex::default(); size];
    for (i, &x) in speech.frames.iter().enumerate() {
        fa[i] = Complex::new(((f64::from(x) - mean_v) / sd_v) as f32, 0.0);
    }
    // Reversed, so the product's inverse is the cross-correlation.
    for (i, &x) in s.iter().rev().enumerate() {
        fb[i] = Complex::new((f64::from(x) - mean_s) as f32, 0.0);
    }
    fft(&mut fa, false);
    fft(&mut fb, false);
    for (a, b) in fa.iter_mut().zip(&fb) {
        *a = a.mul(*b);
    }
    fft(&mut fa, true);
    // Index i holds lag i - (span - 1): the cues shifted by that many frames against the speech.
    let mut values = Vec::new();
    let mut best: Option<(f64, f32)> = None;
    for (i, c) in fa.iter().take(n + span - 1).enumerate() {
        let lag = i as f64 - (span as f64 - 1.0);
        let offset = speech.start_seconds + lag / RATE;
        if offset.abs() > max_shift {
            continue;
        }
        values.push(c.re);
        if best.is_none_or(|(_, v)| c.re > v) {
            best = Some((offset, c.re));
        }
    }
    let (offset, peak) = best?;
    let median = median(&mut values.clone());
    let mut dev: Vec<f32> = values.iter().map(|v| (v - median).abs()).collect();
    let mad = f64::from(self::median(&mut dev)) * 1.4826 + 1e-9;
    Some((offset, f64::from(peak - median) / mad))
}

fn median(values: &mut [f32]) -> f32 {
    if values.is_empty() {
        return 0.0;
    }
    let mid = values.len() / 2;
    *values.select_nth_unstable_by(mid, f32::total_cmp).1
}

/// Lines `cues` up with `speech`: the shift and frame-rate factor that fit best, and whether the
/// subtitle belongs to this video at all.
#[must_use]
pub fn align(speech: &SpeechCurve, cues: &[Cue]) -> SyncFit {
    let cues: Vec<Cue> = cues.iter().filter(|c| is_speech(c)).cloned().collect();
    if cues.len() < MIN_CUES {
        return SyncFit::none(SyncVerdict::TooFewCues);
    }
    if speech.frames.len() < 60 * FRAMES_PER_SECOND as usize {
        return SyncFit::none(SyncVerdict::NoMatch);
    }
    let as_is = score_at(speech, &cues, 1.0, 0.0);
    // Nearest-to-1 factors first; a factor must clearly beat a simpler one, since 24 against
    // 23.976 fps is only 0.1% and a short stretch of audio can't tell them apart.
    let mut best: Option<(f64, f64, f64, f64)> = None; // scale, offset, score, z
    for &scale in &SCALES {
        let Some((offset, z)) = best_shift(speech, &cues, scale, MAX_SHIFT_SECONDS) else {
            continue;
        };
        let score = score_at(speech, &cues, scale, offset);
        if best.is_none_or(|(_, _, s, _)| score > s + 0.005) {
            best = Some((scale, offset, score, z));
        }
    }
    let Some((scale, coarse, _, z)) = best else {
        return SyncFit::none(SyncVerdict::NoMatch);
    };
    // The cross-correlation peak is broad; refine on the correlation itself, 10 ms at a time.
    let (mut offset, mut fixed) = (coarse, f64::MIN);
    for step in -50..=50 {
        let o = coarse + f64::from(step) / RATE;
        let s = score_at(speech, &cues, scale, o);
        if s > fixed {
            (offset, fixed) = (o, s);
        }
    }
    let matches = z >= 6.0 || (z >= 4.5 && fixed >= 0.3);
    let verdict = if !matches {
        SyncVerdict::NoMatch
    } else if another_cut(speech, &cues, scale, offset) {
        SyncVerdict::OtherCut
    } else if offset.abs() < IN_SYNC_SECONDS && (scale - 1.0).abs() < 1e-6 {
        SyncVerdict::InSync
    } else {
        SyncVerdict::Fixable
    };
    SyncFit {
        verdict,
        offset_seconds: offset,
        scale,
        as_is,
        fixed,
        confidence: z,
    }
}

/// Closer than this counts as in sync: nobody sees a third of a second, and the speech
/// detector's own error is about a tenth.
const IN_SYNC_SECONDS: f64 = 0.5;

/// Whether the cues, placed by the global fit, drift away from the speech somewhere: each
/// five-minute stretch is re-aligned within ±15 s, and two stretches that clearly fit better
/// elsewhere (by more than a second) mean a different cut of the film.
fn another_cut(speech: &SpeechCurve, cues: &[Cue], scale: f64, offset: f64) -> bool {
    const WINDOW: usize = 300 * FRAMES_PER_SECOND as usize;
    let mut off = 0;
    let mut a = 0;
    while a + WINDOW / 2 <= speech.frames.len() {
        let b = (a + WINDOW).min(speech.frames.len());
        let seg = &speech.frames[a..b];
        let origin = speech.start_seconds + a as f64 / RATE;
        let end = speech.start_seconds + b as f64 / RATE;
        let local: Vec<Cue> = cues
            .iter()
            .filter(|c| {
                let t = c.start_ms as f64 / 1000.0 * scale + offset;
                t >= origin && t < end
            })
            .cloned()
            .collect();
        if local.len() >= 10 {
            let at = |d: f64| {
                pearson(
                    seg,
                    &cue_curve(&local, seg.len(), scale, offset + d, origin),
                )
            };
            let here = at(0.0);
            let (best_d, best) = (-150..=150)
                .map(|step| f64::from(step) / 10.0)
                .map(|d| (d, at(d)))
                .fold((0.0, f64::MIN), |acc, x| if x.1 > acc.1 { x } else { acc });
            if best_d.abs() > 1.0 && best > 0.15 && best - here > 0.08 {
                off += 1;
            }
        }
        a += WINDOW;
    }
    off >= 2
}

/// `cues` as an SRT file with every time `t` moved to `t × scale + offset_seconds`. Cues that would
/// end before the video starts are dropped; one that starts before it starts at zero.
#[must_use]
pub fn retime_srt(cues: &[Cue], scale: f64, offset_seconds: f64) -> String {
    let mut out = String::new();
    let mut n = 0;
    for c in cues {
        let at = |ms: u64| ms as f64 * scale + offset_seconds * 1000.0;
        let (start, end) = (at(c.start_ms), at(c.end_ms));
        if end <= 0.0 {
            continue;
        }
        n += 1;
        let _ = write!(
            out,
            "{n}\n{} --> {}\n{}\n\n",
            srt_time(start.max(0.0)),
            srt_time(end),
            c.text
        );
    }
    out
}

fn srt_time(ms: f64) -> String {
    let ms = ms.round() as u64;
    format!(
        "{:02}:{:02}:{:02},{:03}",
        ms / 3_600_000,
        ms / 60_000 % 60,
        ms / 1000 % 60,
        ms % 1000
    )
}

// --- FFT ---------------------------------------------------------------------------------------

#[derive(Debug, Clone, Copy, Default)]
struct Complex {
    re: f32,
    im: f32,
}

impl Complex {
    const fn new(re: f32, im: f32) -> Self {
        Self { re, im }
    }

    fn mul(self, o: Self) -> Self {
        Self::new(
            self.re * o.re - self.im * o.im,
            self.re * o.im + self.im * o.re,
        )
    }
}

/// In-place radix-2 FFT; `data.len()` must be a power of two. The inverse is scaled by 1/n.
fn fft(data: &mut [Complex], inverse: bool) {
    let n = data.len();
    if n < 2 {
        return;
    }
    let mut j = 0;
    for i in 1..n {
        let mut bit = n >> 1;
        while j & bit != 0 {
            j ^= bit;
            bit >>= 1;
        }
        j |= bit;
        if i < j {
            data.swap(i, j);
        }
    }
    let sign = if inverse { 1.0 } else { -1.0 };
    let mut len = 2;
    while len <= n {
        let angle = sign * std::f64::consts::TAU / len as f64;
        // Twiddles in f64, so long transforms keep their precision.
        let twiddles: Vec<Complex> = (0..len / 2)
            .map(|k| {
                let a = angle * k as f64;
                Complex::new(a.cos() as f32, a.sin() as f32)
            })
            .collect();
        for chunk in data.chunks_exact_mut(len) {
            let (lo, hi) = chunk.split_at_mut(len / 2);
            for ((a, b), w) in lo.iter_mut().zip(hi.iter_mut()).zip(&twiddles) {
                let t = b.mul(*w);
                *b = Complex::new(a.re - t.re, a.im - t.im);
                *a = Complex::new(a.re + t.re, a.im + t.im);
            }
        }
        len <<= 1;
    }
    if inverse {
        let k = 1.0 / n as f32;
        for c in data {
            c.re *= k;
            c.im *= k;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A deterministic pseudo-random sequence, so tests need no dependency.
    struct Lcg(u64);
    impl Lcg {
        fn next(&mut self) -> f64 {
            self.0 = self
                .0
                .wrapping_mul(6_364_136_223_846_793_005)
                .wrapping_add(1_442_695_040_888_963_407);
            (self.0 >> 11) as f64 / (1u64 << 53) as f64
        }
    }

    /// Dialogue lines at random times over `seconds`, as cues in video time.
    fn dialogue(seconds: f64, seed: u64) -> Vec<Cue> {
        let mut r = Lcg(seed);
        let mut t = 5.0;
        let mut cues = Vec::new();
        while t < seconds - 10.0 {
            let len = 0.8 + r.next() * 3.0;
            cues.push(Cue {
                start_ms: (t * 1000.0) as u64,
                end_ms: ((t + len) * 1000.0) as u64,
                text: format!("line {}", cues.len()),
            });
            t += len
                + if r.next() < 0.7 {
                    0.3 + r.next() * 2.0
                } else {
                    5.0 + r.next() * 30.0
                };
        }
        cues
    }

    /// Mono 16 kHz audio: voice-band tones during `cues`, low rumble and loud broadband bursts
    /// (explosions, doors) at random times otherwise.
    fn audio(cues: &[Cue], seconds: f64, seed: u64) -> Vec<i16> {
        let rate = 16_000.0;
        let n = (seconds * rate) as usize;
        let mut r = Lcg(seed);
        let mut out = vec![0f64; n];
        for (i, s) in out.iter_mut().enumerate() {
            let t = i as f64 / rate;
            *s = 0.02 * (std::f64::consts::TAU * 60.0 * t).sin() + 0.005 * (r.next() - 0.5);
        }
        for c in cues {
            let a = (c.start_ms as f64 / 1000.0 * rate) as usize;
            let b = ((c.end_ms as f64 / 1000.0 * rate) as usize).min(n);
            for (i, s) in out.iter_mut().enumerate().take(b).skip(a) {
                let t = i as f64 / rate;
                // Syllables: a 4 Hz envelope over a few formant-like tones.
                let env = 0.5 + 0.5 * (std::f64::consts::TAU * 4.0 * t).sin();
                *s += env
                    * 0.2
                    * ((std::f64::consts::TAU * 700.0 * t).sin()
                        + (std::f64::consts::TAU * 1400.0 * t).sin());
            }
        }
        let mut t = 3.0;
        while t < seconds - 3.0 {
            let a = (t * rate) as usize;
            let len = (rate * (0.2 + r.next())) as usize;
            for s in out.iter_mut().skip(a).take(len) {
                *s += 0.5 * (r.next() - 0.5);
            }
            t += 5.0 + r.next() * 20.0;
        }
        out.iter()
            .map(|&s| (s.clamp(-1.0, 1.0) * 32767.0) as i16)
            .collect()
    }

    fn speech_for(cues: &[Cue], seconds: f64) -> SpeechCurve {
        let mut d = SpeechDetector::new(16_000, 1, 0.0);
        for chunk in audio(cues, seconds, 7).chunks(16_000) {
            d.push(chunk);
        }
        d.curve()
    }

    /// The cues as a subtitle would carry them if it needed (scale, offset) to be in sync.
    fn misplaced(cues: &[Cue], scale: f64, offset: f64) -> Vec<Cue> {
        cues.iter()
            .map(|c| {
                let back =
                    |ms: u64| (((ms as f64 / 1000.0 - offset) / scale) * 1000.0).max(0.0) as u64;
                Cue {
                    start_ms: back(c.start_ms),
                    end_ms: back(c.end_ms),
                    text: c.text.clone(),
                }
            })
            .collect()
    }

    #[test]
    fn the_fft_round_trips() {
        let mut data: Vec<Complex> = (0..64).map(|i| Complex::new(i as f32, 0.0)).collect();
        fft(&mut data, false);
        fft(&mut data, true);
        for (i, c) in data.iter().enumerate() {
            assert!((c.re - i as f32).abs() < 1e-3 && c.im.abs() < 1e-3);
        }
    }

    #[test]
    fn a_subtitle_in_sync_is_recognized() {
        let cues = dialogue(600.0, 1);
        let fit = align(&speech_for(&cues, 600.0), &cues);
        assert_eq!(fit.verdict, SyncVerdict::InSync, "{fit:?}");
        assert!(fit.as_is > 0.5);
    }

    #[test]
    fn shifts_and_frame_rate_errors_are_found() {
        let cues = dialogue(900.0, 2);
        let speech = speech_for(&cues, 900.0);
        for (scale, offset) in [
            (1.0, 7.3),
            (1.0, -23.6),
            (25.0 / 23.976, 0.0),
            (23.976 / 25.0, 2.5),
            (24.0 / 23.976, -4.0),
        ] {
            let fit = align(&speech, &misplaced(&cues, scale, offset));
            assert_eq!(
                fit.verdict,
                SyncVerdict::Fixable,
                "{scale} {offset}: {fit:?}"
            );
            assert!(
                (fit.scale - scale).abs() < 1e-6,
                "{scale} {offset}: {fit:?}"
            );
            assert!(
                (fit.offset_seconds - offset).abs() < 0.1,
                "{scale} {offset}: {fit:?}"
            );
            assert!(fit.fixed > fit.as_is);
        }
    }

    #[test]
    fn another_movies_subtitle_does_not_match() {
        let cues = dialogue(900.0, 3);
        let speech = speech_for(&cues, 900.0);
        for seed in 10..14 {
            let fit = align(&speech, &dialogue(900.0, seed));
            assert_eq!(fit.verdict, SyncVerdict::NoMatch, "seed {seed}: {fit:?}");
        }
    }

    #[test]
    fn a_partial_curve_from_later_in_the_video_aligns() {
        let cues = dialogue(1200.0, 4);
        let all = speech_for(&cues, 1200.0);
        // Audio from 300 s to 900 s only.
        let part = SpeechCurve {
            start_seconds: 300.0,
            frames: all.frames[30_000..90_000].to_vec(),
        };
        let fit = align(&part, &misplaced(&cues, 1.0, 12.0));
        assert_eq!(fit.verdict, SyncVerdict::Fixable, "{fit:?}");
        assert!((fit.offset_seconds - 12.0).abs() < 0.1, "{fit:?}");
    }

    #[test]
    fn a_subtitle_for_another_cut_is_not_fixed() {
        // The video has 9 s more than the subtitle's cut from 10 minutes in.
        let cues = dialogue(1800.0, 6);
        let speech = speech_for(&cues, 1800.0);
        let other: Vec<Cue> = cues
            .iter()
            .map(|c| {
                let back = |ms: u64| if ms >= 600_000 { ms - 9_000 } else { ms };
                Cue {
                    start_ms: back(c.start_ms),
                    end_ms: back(c.end_ms),
                    text: c.text.clone(),
                }
            })
            .collect();
        let fit = align(&speech, &other);
        assert_eq!(fit.verdict, SyncVerdict::OtherCut, "{fit:?}");
        // The same subtitle with one constant shift is still fixable.
        let fit = align(&speech, &misplaced(&cues, 1.0, 9.0));
        assert_eq!(fit.verdict, SyncVerdict::Fixable, "{fit:?}");
    }

    #[test]
    fn a_fraction_of_a_second_counts_as_in_sync() {
        let cues = dialogue(600.0, 8);
        let fit = align(&speech_for(&cues, 600.0), &misplaced(&cues, 1.0, 0.3));
        assert_eq!(fit.verdict, SyncVerdict::InSync, "{fit:?}");
    }

    #[test]
    fn few_cues_or_little_audio_give_no_verdict() {
        let cues = dialogue(600.0, 5);
        let speech = speech_for(&cues, 600.0);
        assert_eq!(align(&speech, &cues[..5]).verdict, SyncVerdict::TooFewCues);
        let short = SpeechCurve {
            start_seconds: 0.0,
            frames: speech.frames[..3000].to_vec(),
        };
        assert_eq!(align(&short, &cues).verdict, SyncVerdict::NoMatch);
    }

    #[test]
    fn the_centre_channel_is_used_for_surround() {
        let mut d = SpeechDetector::new(48_000, 6, 0.0);
        // Loud music on the fronts, silence in the centre: no speech.
        let samples: Vec<i16> = (0..48_000 * 6)
            .map(|i| {
                if i % 6 == 2 {
                    0
                } else {
                    ((i * 37) % 20_000) as i16
                }
            })
            .collect();
        d.push(&samples);
        assert!((d.seconds() - 1.0).abs() < 0.05);
        assert!(d.curve().frames.iter().all(|&v| v < 0.01));
    }

    #[test]
    fn sound_only_cues_are_ignored() {
        let cue = |t: &str| Cue {
            start_ms: 0,
            end_ms: 1000,
            text: t.to_owned(),
        };
        assert!(!is_speech(&cue("[door slams]")));
        assert!(!is_speech(&cue("♪ la la ♪")));
        assert!(!is_speech(&cue("- (laughs)\n- [sighs]")));
        assert!(!is_speech(&cue("Subtitles by www.example.com")));
        assert!(is_speech(&cue("Where were you last night?")));
        assert!(is_speech(&cue("[John] Where were you?")));
    }

    #[test]
    fn retiming_moves_and_scales_every_cue() {
        let cues = vec![
            Cue {
                start_ms: 1000,
                end_ms: 2000,
                text: "a".into(),
            },
            Cue {
                start_ms: 10_000,
                end_ms: 12_500,
                text: "b\nc".into(),
            },
        ];
        // The first cue now starts before the video does, so it starts at zero.
        let srt = retime_srt(&cues, 2.0, -3.0);
        assert_eq!(
            srt,
            "1\n00:00:00,000 --> 00:00:01,000\na\n\n2\n00:00:17,000 --> 00:00:22,000\nb\nc\n\n"
        );
        // Gone entirely when it ends before the start.
        assert!(retime_srt(&cues, 1.0, -2.5).starts_with("1\n00:00:07,500"));
        let srt = retime_srt(&cues, 1.0, 1.5);
        assert!(srt.starts_with("1\n00:00:02,500 --> 00:00:03,500\na\n\n2\n00:00:11,500"));
    }
}
