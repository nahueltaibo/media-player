//! Playback speed for desktop audio that keeps voices at their own pitch.
//!
//! rodio's own speed control resamples, which raises the pitch with the speed. [`Tempo`] instead
//! time-stretches with WSOLA: it cuts the input into overlapping windows, takes them further
//! apart (faster) or closer together (slower) than they are laid out, and lines each one up with
//! the audio before it so the overlaps add up without clicks or phasing. At 1x it passes the
//! samples through untouched.

use std::sync::Arc;
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};
use std::time::Duration;

use rodio::source::SeekError;
use rodio::{ChannelCount, Sample, SampleRate, Source};

/// The slowest and fastest speeds the output accepts.
pub(crate) const MIN_SPEED: f32 = 0.5;
pub(crate) const MAX_SPEED: f32 = 3.0;

/// The speed every [`Tempo`] of one output follows, changed while it plays.
#[derive(Debug)]
pub(crate) struct Speed(AtomicU32);

impl Speed {
    pub(crate) fn new() -> Arc<Self> {
        Arc::new(Self(AtomicU32::new(1.0_f32.to_bits())))
    }

    pub(crate) fn get(&self) -> f32 {
        f32::from_bits(self.0.load(Ordering::Relaxed))
    }

    pub(crate) fn set(&self, speed: f32) {
        let speed = if speed.is_finite() {
            speed.clamp(MIN_SPEED, MAX_SPEED)
        } else {
            1.0
        };
        self.0.store(speed.to_bits(), Ordering::Relaxed);
    }
}

/// Where a [`Tempo`] is in its input, which at any speed but 1x differs from how long it played.
#[derive(Debug, Default)]
pub(crate) struct Position {
    base_ms: AtomicU64,
    frames: AtomicU64,
    rate: AtomicU64,
}

impl Position {
    pub(crate) fn ms(&self) -> u64 {
        let rate = self.rate.load(Ordering::Relaxed);
        let frames = self.frames.load(Ordering::Relaxed);
        self.base_ms.load(Ordering::Relaxed) + (frames * 1000).checked_div(rate).unwrap_or(0)
    }

    fn reset(&self, at: Duration) {
        self.base_ms.store(
            u64::try_from(at.as_millis()).unwrap_or(u64::MAX),
            Ordering::Relaxed,
        );
        self.frames.store(0, Ordering::Relaxed);
    }
}

/// Window length: long enough to hold a voice's pitch period, short enough not to smear words.
const WINDOW: Duration = Duration::from_millis(40);
/// How far either side of its nominal place a window may move to line up with the one before.
const SEARCH: Duration = Duration::from_millis(12);
/// The coarse pass of the search checks every this many offsets and frames.
const COARSE: usize = 4;

/// Plays `inner` at the speed in [`Speed`], at its own pitch.
pub(crate) struct Tempo<S> {
    inner: S,
    speed: Arc<Speed>,
    position: Arc<Position>,
    channels: usize,
    rate: SampleRate,
    /// Window length in frames; two hops.
    window: usize,
    hop: usize,
    search: usize,
    /// Fades a window in over its first hop and out over its second; the two halves sum to 1.
    fade: Vec<f32>,
    /// Input frames not yet dropped, interleaved, and their mono mix for the search.
    input: Vec<Sample>,
    mono: Vec<f32>,
    /// Frames dropped from the front of `input` since the last seek.
    dropped: u64,
    inner_done: bool,
    /// Start (in `input`) of the window placed last, if stretching has begun.
    last: Option<usize>,
    /// Where in `input` the next window nominally starts.
    at: f64,
    out: Vec<Sample>,
    next: usize,
    stretching: bool,
}

impl<S: Source> Tempo<S> {
    pub(crate) fn new(inner: S, speed: Arc<Speed>, position: Arc<Position>) -> Self {
        let channels = usize::from(inner.channels().get());
        let rate = inner.sample_rate();
        #[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
        let frames = |d: Duration| (f64::from(rate.get()) * d.as_secs_f64()) as usize;
        let hop = (frames(WINDOW) / 2).max(16);
        let window = hop * 2;
        #[allow(clippy::cast_precision_loss)]
        let fade = (0..window)
            .map(|i| {
                let phase = std::f32::consts::TAU * i as f32 / window as f32;
                0.5 - 0.5 * phase.cos()
            })
            .collect();
        position
            .rate
            .store(u64::from(rate.get()), Ordering::Relaxed);
        Self {
            inner,
            speed,
            position,
            channels,
            rate,
            window,
            hop,
            search: frames(SEARCH).max(COARSE),
            fade,
            input: Vec::new(),
            mono: Vec::new(),
            dropped: 0,
            inner_done: false,
            last: None,
            at: 0.0,
            out: Vec::new(),
            next: 0,
            stretching: false,
        }
    }

    fn frames(&self) -> usize {
        self.mono.len()
    }

    /// Reads input until it holds `frames` frames or the inner source ends.
    fn fill(&mut self, frames: usize) {
        while self.frames() < frames && !self.inner_done {
            let mut sum = 0.0;
            for _ in 0..self.channels {
                let Some(sample) = self.inner.next() else {
                    self.inner_done = true;
                    // A partial frame at the very end is dropped.
                    self.input.truncate(self.mono.len() * self.channels);
                    return;
                };
                self.input.push(sample);
                sum += sample;
            }
            #[allow(clippy::cast_precision_loss)]
            self.mono.push(sum / self.channels as f32);
        }
    }

    fn publish_position(&self) {
        // `at` is never negative and stays well inside u64.
        #[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
        let frames = self.dropped + self.at as u64;
        self.position.frames.store(frames, Ordering::Relaxed);
    }

    /// Similarity of the hop starting at `candidate` with the one starting at `reference`.
    fn similarity(&self, candidate: usize, reference: usize, step: usize) -> f32 {
        let (mut dot, mut energy) = (0.0_f32, 0.0_f32);
        for i in (0..self.hop).step_by(step) {
            let c = self.mono[candidate + i];
            dot += c * self.mono[reference + i];
            energy += c * c;
        }
        if energy <= f32::EPSILON {
            dot
        } else {
            dot / energy.sqrt()
        }
    }

    /// The start near `target`, within `lo..=hi`, that best continues the window placed last.
    fn best_start(&self, natural: usize, lo: usize, hi: usize) -> usize {
        let mut best = (lo, f32::NEG_INFINITY);
        for k in (lo..=hi).step_by(COARSE) {
            let s = self.similarity(k, natural, COARSE);
            if s > best.1 {
                best = (k, s);
            }
        }
        let (from, to) = (
            best.0.saturating_sub(COARSE).max(lo),
            (best.0 + COARSE).min(hi),
        );
        let mut fine = (best.0, f32::NEG_INFINITY);
        for k in from..=to {
            let s = self.similarity(k, natural, 1);
            if s > fine.1 {
                fine = (k, s);
            }
        }
        fine.0
    }

    /// Places one more window and queues one hop of output. False once the input ran out.
    fn stretch(&mut self, speed: f32) -> bool {
        #[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
        let target = self.at.round() as usize;
        self.fill(target + self.search + self.window);
        let available = self.frames();
        let start = match self.last {
            None if target + self.window <= available => target,
            None => return false,
            Some(last) => {
                let natural = last + self.hop;
                let lo = target.saturating_sub(self.search);
                let hi = (target + self.search).min(available.saturating_sub(self.window));
                if hi < lo || natural + self.hop > available {
                    return false;
                }
                self.best_start(natural, lo, hi)
            }
        };
        self.out.clear();
        self.next = 0;
        let ch = self.channels;
        for i in 0..self.hop {
            for c in 0..ch {
                let fresh = self.input[(start + i) * ch + c] * self.fade[i];
                let tail = self.last.map_or(0.0, |last| {
                    self.input[(last + self.hop + i) * ch + c] * self.fade[self.hop + i]
                });
                self.out.push(fresh + tail);
            }
        }
        self.last = Some(start);
        #[allow(clippy::cast_precision_loss)]
        let hop = self.hop as f64;
        self.at += hop * f64::from(speed);
        self.drop_consumed();
        self.publish_position();
        true
    }

    /// Forgets input that no later window can reach.
    fn drop_consumed(&mut self) {
        #[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
        let reachable = (self.at as usize).saturating_sub(self.search);
        let keep_from = self.last.map_or(reachable, |last| last.min(reachable));
        if keep_from < self.window * 4 {
            return;
        }
        self.input.drain(..keep_from * self.channels);
        self.mono.drain(..keep_from);
        self.dropped += keep_from as u64;
        self.last = self.last.map(|last| last - keep_from);
        #[allow(clippy::cast_precision_loss)]
        let kept = keep_from as f64;
        self.at -= kept;
    }

    /// Back to 1x: queues the input after the last window, which continues it seamlessly.
    fn stop_stretching(&mut self) {
        let from = self
            .last
            .map_or(0, |last| last + self.hop)
            .min(self.frames());
        self.out = self.input.split_off(from * self.channels);
        self.next = 0;
        self.dropped += from as u64;
        self.input.clear();
        self.mono.clear();
        self.last = None;
        self.at = 0.0;
        self.stretching = false;
    }

    fn reset(&mut self) {
        self.input.clear();
        self.mono.clear();
        self.out.clear();
        self.next = 0;
        self.dropped = 0;
        self.last = None;
        self.at = 0.0;
        self.inner_done = false;
        self.stretching = false;
    }
}

impl<S: Source> Iterator for Tempo<S> {
    type Item = Sample;

    fn next(&mut self) -> Option<Sample> {
        loop {
            if let Some(sample) = self.out.get(self.next).copied() {
                self.next += 1;
                if !self.stretching && self.next.is_multiple_of(self.channels) {
                    self.dropped += 1;
                    self.position.frames.store(self.dropped, Ordering::Relaxed);
                }
                return Some(sample);
            }
            let speed = self.speed.get();
            let stretch = (speed - 1.0).abs() > 0.01;
            if stretch {
                self.stretching = true;
                if self.stretch(speed) {
                    continue;
                }
                // The input ran out: play what's left after the last window as it is.
                self.stop_stretching();
                self.inner_done = true;
                if self.out.is_empty() {
                    return None;
                }
                continue;
            }
            if self.stretching {
                self.stop_stretching();
                continue;
            }
            // 1x: one frame at a time, straight from the input.
            self.out.clear();
            self.next = 0;
            for _ in 0..self.channels {
                self.out.push(self.inner.next()?);
            }
        }
    }
}

impl<S: Source> Source for Tempo<S> {
    fn current_span_len(&self) -> Option<usize> {
        None
    }

    fn channels(&self) -> ChannelCount {
        ChannelCount::new(u16::try_from(self.channels).unwrap_or(1)).unwrap_or(ChannelCount::MIN)
    }

    fn sample_rate(&self) -> SampleRate {
        self.rate
    }

    fn total_duration(&self) -> Option<Duration> {
        self.inner.total_duration()
    }

    fn try_seek(&mut self, pos: Duration) -> Result<(), SeekError> {
        self.inner.try_seek(pos)?;
        self.reset();
        self.position.reset(pos);
        Ok(())
    }
}

#[cfg(test)]
#[allow(clippy::cast_precision_loss)]
mod tests {
    use super::*;
    use rodio::buffer::SamplesBuffer;

    const RATE: u32 = 16_000;

    fn tone(seconds: f32, channels: u16) -> SamplesBuffer {
        #[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
        let frames = (seconds * RATE as f32) as usize;
        #[allow(clippy::cast_precision_loss)]
        let samples: Vec<f32> = (0..frames)
            .flat_map(|i| {
                let v = (std::f32::consts::TAU * 220.0 * i as f32 / RATE as f32).sin() * 0.5;
                std::iter::repeat_n(v, usize::from(channels))
            })
            .collect();
        SamplesBuffer::new(
            ChannelCount::new(channels).unwrap(),
            SampleRate::new(RATE).unwrap(),
            samples,
        )
    }

    fn played(seconds: f32, channels: u16, speed: f32) -> (Vec<f32>, Arc<Position>) {
        let s = Speed::new();
        s.set(speed);
        let position = Arc::new(Position::default());
        let tempo = Tempo::new(tone(seconds, channels), s, Arc::clone(&position));
        (tempo.collect(), position)
    }

    #[allow(clippy::cast_precision_loss)]
    fn seconds(samples: usize, channels: u16) -> f32 {
        samples as f32 / f32::from(channels) / RATE as f32
    }

    #[test]
    fn one_x_passes_samples_through() {
        let (out, position) = played(1.0, 2, 1.0);
        let input: Vec<f32> = tone(1.0, 2).collect();
        assert_eq!(out, input);
        assert_eq!(position.ms(), 1_000);
    }

    #[test]
    fn faster_and_slower_change_the_length_by_the_speed() {
        for (speed, expected) in [(2.0, 2.0), (1.5, 8.0 / 3.0), (0.5, 8.0), (3.0, 4.0 / 3.0)] {
            let (out, position) = played(4.0, 2, speed);
            let got = seconds(out.len(), 2);
            assert!(
                (got - expected).abs() < 0.1,
                "{speed}x: {got} s, expected {expected} s"
            );
            assert!(
                position.ms() >= 3_900,
                "{speed}x ended at {} ms",
                position.ms()
            );
            assert_eq!(out.len() % 2, 0);
        }
    }

    #[test]
    fn the_pitch_stays_the_same() {
        // Zero crossings per second of a 220 Hz tone: 440 at any speed.
        let (out, _) = played(2.0, 1, 2.0);
        let crossings = out
            .windows(2)
            .filter(|w| (w[0] < 0.0) != (w[1] < 0.0))
            .count();
        let per_second = crossings as f32 / seconds(out.len(), 1);
        assert!(
            (per_second - 440.0).abs() < 25.0,
            "{per_second} crossings a second"
        );
    }

    #[test]
    fn the_output_has_no_clicks() {
        // A smooth sine at 220 Hz moves at most 2*pi*220/16000*0.5 ~ 0.043 per sample.
        let (out, _) = played(2.0, 1, 1.75);
        let jump = out
            .windows(2)
            .map(|w| (w[1] - w[0]).abs())
            .fold(0.0, f32::max);
        assert!(jump < 0.08, "largest step {jump}");
    }

    #[test]
    fn the_speed_can_change_while_playing() {
        let speed = Speed::new();
        let position = Arc::new(Position::default());
        let mut tempo = Tempo::new(tone(4.0, 2), Arc::clone(&speed), Arc::clone(&position));
        let first: Vec<f32> = tempo.by_ref().take(RATE as usize * 2).collect();
        assert_eq!(position.ms(), 1_000);
        speed.set(2.0);
        let _ = tempo.by_ref().take(RATE as usize * 2).count();
        // One more second of output at 2x covers two of the file.
        assert!(
            (2_900..=3_100).contains(&position.ms()),
            "{} ms",
            position.ms()
        );
        speed.set(1.0);
        let rest = tempo.count();
        assert_eq!(first.len(), RATE as usize * 2);
        let total = seconds(RATE as usize * 4 + rest, 2);
        assert!((total - 3.0).abs() < 0.1, "{total} s");
    }

    #[test]
    fn speeds_are_kept_in_range() {
        let speed = Speed::new();
        speed.set(10.0);
        assert!((speed.get() - MAX_SPEED).abs() < f32::EPSILON);
        speed.set(0.1);
        assert!((speed.get() - MIN_SPEED).abs() < f32::EPSILON);
        speed.set(f32::NAN);
        assert!((speed.get() - 1.0).abs() < f32::EPSILON);
    }
}
