//! Subtitle timing against the audio, for the app: it decodes a video's audio itself (mpv on the
//! desktop, `MediaCodec` on Android) and feeds the samples to a [`SpeechTrack`], which then says
//! whether a subtitle file is in sync and how to fix it. See `torrentplayer_media::align`.

// UniFFI passes arguments by value.
#![allow(clippy::needless_pass_by_value)]

use std::sync::{Arc, Mutex, PoisonError};

use torrentplayer_media::{
    SpeechCurve, SpeechDetector, SyncVerdict, align, parse_subtitles, retime_srt,
};

/// What a check concluded about a subtitle's timing.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum SubtitleTiming {
    /// In sync already.
    InSync,
    /// In sync once shifted and scaled by the result's numbers.
    Fixable,
    /// Doesn't match this video, or not enough of its audio was heard to tell.
    NoMatch,
    /// Fits part of the video but not the rest: made for another cut.
    OtherCut,
    /// Too few lines of dialogue to judge.
    TooFewLines,
}

/// How a subtitle lines up with a video's speech.
#[derive(Debug, Clone, Copy, PartialEq, uniffi::Record)]
pub struct SubtitleSyncResult {
    /// The verdict.
    pub timing: SubtitleTiming,
    /// Seconds to add after scaling: video time = subtitle time × `scale` + `offset_seconds`.
    pub offset_seconds: f64,
    /// The frame-rate factor; 1 when the subtitle's frame rate is right.
    pub scale: f64,
    /// How well the subtitle fits the speech as it is (−1 to 1).
    pub score_as_is: f64,
    /// How well it fits after the fix (−1 to 1).
    pub score_fixed: f64,
    /// How clearly the best fit beats every other shift; 6 or more is certain.
    pub confidence: f64,
}

/// Why a subtitle couldn't be checked or re-timed.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error, uniffi::Error)]
pub enum SubtitleSyncError {
    /// The file couldn't be read, parsed, or written.
    #[error("{reason}")]
    Failed {
        /// A sentence the app can show.
        reason: String,
    },
}

fn failed(reason: impl Into<String>) -> SubtitleSyncError {
    SubtitleSyncError::Failed {
        reason: reason.into(),
    }
}

/// A video's speech, built from its decoded audio. Thread-safe; samples go in order.
#[derive(Debug, uniffi::Object)]
pub struct SpeechTrack {
    detector: Mutex<SpeechDetector>,
    /// The curve as of the last check, kept until more audio arrives.
    curve: Mutex<Option<Arc<SpeechCurve>>>,
}

#[uniffi::export]
impl SpeechTrack {
    /// A track for audio at `sample_rate` Hz with `channels` interleaved channels, whose first
    /// sample is `start_seconds` into the video.
    #[uniffi::constructor]
    #[must_use]
    pub fn new(sample_rate: u32, channels: u32, start_seconds: f64) -> Arc<Self> {
        Arc::new(Self {
            detector: Mutex::new(SpeechDetector::new(sample_rate, channels, start_seconds)),
            curve: Mutex::new(None),
        })
    }

    /// Adds interleaved signed 16-bit little-endian samples, as raw bytes.
    pub fn push(&self, pcm: Vec<u8>) {
        let samples: Vec<i16> = pcm
            .chunks_exact(2)
            .map(|b| i16::from_le_bytes([b[0], b[1]]))
            .collect();
        self.detector
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .push(&samples);
        *self.curve.lock().unwrap_or_else(PoisonError::into_inner) = None;
    }

    /// Seconds of audio heard so far.
    #[must_use]
    pub fn seconds(&self) -> f64 {
        self.detector
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .seconds()
    }

    /// Checks the subtitle file at `path` against the speech heard so far.
    ///
    /// # Errors
    ///
    /// [`SubtitleSyncError::Failed`] when the file can't be read or isn't a subtitle file.
    pub fn check(&self, path: String) -> Result<SubtitleSyncResult, SubtitleSyncError> {
        let bytes =
            std::fs::read(&path).map_err(|_| failed("The subtitle file couldn't be read."))?;
        let subtitles = parse_subtitles(&bytes).map_err(|e| failed(e.to_string()))?;
        let curve = {
            let mut cached = self.curve.lock().unwrap_or_else(PoisonError::into_inner);
            cached
                .get_or_insert_with(|| {
                    Arc::new(
                        self.detector
                            .lock()
                            .unwrap_or_else(PoisonError::into_inner)
                            .curve(),
                    )
                })
                .clone()
        };
        let fit = align(&curve, &subtitles.cues);
        Ok(SubtitleSyncResult {
            timing: match fit.verdict {
                SyncVerdict::InSync => SubtitleTiming::InSync,
                SyncVerdict::Fixable => SubtitleTiming::Fixable,
                SyncVerdict::NoMatch => SubtitleTiming::NoMatch,
                SyncVerdict::OtherCut => SubtitleTiming::OtherCut,
                SyncVerdict::TooFewCues => SubtitleTiming::TooFewLines,
            },
            offset_seconds: fit.offset_seconds,
            scale: fit.scale,
            score_as_is: fit.as_is,
            score_fixed: fit.fixed,
            confidence: fit.confidence,
        })
    }
}

/// Writes the subtitle file at `source` to `dest` as SRT, with every time `t` moved to
/// `t × scale + offset_seconds`. `dest` is replaced whole, so a reader never sees half a file.
///
/// # Errors
///
/// [`SubtitleSyncError::Failed`] when `source` can't be read or parsed, or `dest` can't be written.
#[uniffi::export]
pub fn retime_subtitle(
    source: String,
    dest: String,
    scale: f64,
    offset_seconds: f64,
) -> Result<(), SubtitleSyncError> {
    if !(scale.is_finite() && offset_seconds.is_finite() && (0.5..=2.0).contains(&scale)) {
        return Err(failed("That timing fix is out of range."));
    }
    let bytes =
        std::fs::read(&source).map_err(|_| failed("The subtitle file couldn't be read."))?;
    let subtitles = parse_subtitles(&bytes).map_err(|e| failed(e.to_string()))?;
    let text = retime_srt(&subtitles.cues, scale, offset_seconds);
    let tmp = format!("{dest}.tmp");
    std::fs::write(&tmp, text).map_err(|_| failed("The fixed subtitle couldn't be saved."))?;
    std::fs::rename(&tmp, &dest).map_err(|_| {
        let _ = std::fs::remove_file(&tmp);
        failed("The fixed subtitle couldn't be saved.")
    })
}

#[cfg(test)]
mod tests {
    use std::fmt::Write as _;

    use super::*;

    #[test]
    fn retiming_writes_a_shifted_srt() {
        let dir = tempfile::tempdir().unwrap();
        let src = dir.path().join("a.srt");
        std::fs::write(
            &src,
            "1\n00:00:01,000 --> 00:00:02,000\nHello\n\n2\n00:00:05,000 --> 00:00:06,500\nWorld\n",
        )
        .unwrap();
        let dest = dir.path().join("b.srt");
        retime_subtitle(
            src.display().to_string(),
            dest.display().to_string(),
            1.0,
            2.5,
        )
        .unwrap();
        let out = std::fs::read_to_string(&dest).unwrap();
        assert!(out.starts_with(
            "1\n00:00:03,500 --> 00:00:04,500\nHello\n\n2\n00:00:07,500 --> 00:00:09,000\nWorld"
        ));
        assert!(
            retime_subtitle(
                src.display().to_string(),
                dest.display().to_string(),
                9.0,
                0.0
            )
            .is_err()
        );
    }

    #[test]
    fn a_short_track_gives_no_match_and_a_bad_file_an_error() {
        let dir = tempfile::tempdir().unwrap();
        let src = dir.path().join("a.srt");
        let mut srt = String::new();
        for i in 0..30 {
            let _ = write!(
                srt,
                "{}\n00:00:{i:02},000 --> 00:00:{i:02},500\nLine {i}\n\n",
                i + 1
            );
        }
        std::fs::write(&src, srt).unwrap();
        let track = SpeechTrack::new(16_000, 1, 0.0);
        track.push(vec![0; 16_000 * 2 * 5]);
        assert!((track.seconds() - 5.0).abs() < 0.05);
        let result = track.check(src.display().to_string()).unwrap();
        assert_eq!(result.timing, SubtitleTiming::NoMatch);
        assert!(
            track
                .check(dir.path().join("missing.srt").display().to_string())
                .is_err()
        );
    }
}
