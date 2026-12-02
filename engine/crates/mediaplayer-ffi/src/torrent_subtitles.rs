//! Subtitle files inside a torrent: which belong to a video, and their text as the player
//! reads it (SRT or VTT, UTF-8).

use std::fmt::Write as _;
use std::io::{self, Cursor};
use std::sync::Arc;

use futures_util::future::BoxFuture;
use torrentplayer_stream::{MediaReader, MediaSource};

use crate::stream::TorrentFile;

/// Largest subtitle file read; a whole season's worth of text is far smaller.
pub(crate) const MAX_SUBTITLE_BYTES: u64 = 4 * 1024 * 1024;

/// A subtitle file of a torrent that belongs to one of its videos.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TorrentSubtitle {
    /// The file's index in the torrent.
    pub index: u32,
    /// Path inside the torrent, `/`-separated.
    pub path: String,
    /// A BCP 47 code such as `en` or `pt-BR`, when the name gives one.
    pub language: Option<String>,
    /// Holds only the foreign-language parts.
    pub forced: bool,
    /// Made for the deaf and hard of hearing.
    pub sdh: bool,
}

/// A subtitle file served on the loopback server.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SubtitleStream {
    /// Holds a secret token: don't log it.
    pub url: String,
    /// VTT; SRT otherwise.
    pub vtt: bool,
}

/// The subtitle files among `files` that belong to `video`, in the matcher's order.
pub(crate) fn video_subtitles(video: &TorrentFile, files: &[TorrentFile]) -> Vec<TorrentSubtitle> {
    // A sample clip beside the movie would make the matcher think the torrent holds two videos.
    let videos = files
        .iter()
        .filter(|f| f.video && !is_sample(&f.path))
        .count();
    torrentplayer_media::subtitle_files(
        &video.path,
        videos.max(1),
        files.iter().map(|f| (f.index as usize, f.path.as_str())),
    )
    .into_iter()
    .filter(|s| s.matched)
    .map(|s| TorrentSubtitle {
        index: u32::try_from(s.index).unwrap_or(u32::MAX),
        path: s.path,
        language: s.language.map(|l| l.code.to_owned()),
        forced: s.forced,
        sdh: s.sdh,
    })
    .collect()
}

fn is_sample(path: &str) -> bool {
    path.to_lowercase()
        .split(|c: char| !c.is_alphanumeric())
        .any(|w| w == "sample" || w == "samples")
}

/// The file's text for the player: SRT and VTT as they are, ASS and SSA turned into SRT so
/// they look like every other subtitle. `None` when nothing in it can show.
pub(crate) fn player_text(path: &str, bytes: &[u8]) -> Option<(String, bool)> {
    let text = decode(bytes);
    let ext = path.rsplit_once('.').map(|(_, e)| e.to_ascii_lowercase());
    match ext.as_deref() {
        Some("vtt") => Some((text, true)),
        Some("ass" | "ssa") => ass_to_srt(&text).map(|t| (t, false)),
        _ => Some((text, false)),
    }
}

/// UTF-8 or UTF-16 with a byte order mark, else UTF-8, else Latin-1, as older subtitle files are.
fn decode(bytes: &[u8]) -> String {
    if let Some(rest) = bytes.strip_prefix(b"\xEF\xBB\xBF") {
        return String::from_utf8_lossy(rest).into_owned();
    }
    let utf16 = |rest: &[u8], le: bool| {
        let units: Vec<u16> = rest
            .chunks_exact(2)
            .map(|c| {
                if le {
                    u16::from_le_bytes([c[0], c[1]])
                } else {
                    u16::from_be_bytes([c[0], c[1]])
                }
            })
            .collect();
        String::from_utf16_lossy(&units)
    };
    if let Some(rest) = bytes.strip_prefix(b"\xFF\xFE") {
        return utf16(rest, true);
    }
    if let Some(rest) = bytes.strip_prefix(b"\xFE\xFF") {
        return utf16(rest, false);
    }
    match std::str::from_utf8(bytes) {
        Ok(text) => text.to_owned(),
        Err(_) => bytes.iter().map(|b| char::from(*b)).collect(),
    }
}

/// The dialogue of an `.ass` or `.ssa` file as SRT, sorted by start time, without styling.
fn ass_to_srt(text: &str) -> Option<String> {
    let mut in_events = false;
    let mut format: Option<Vec<String>> = None;
    let mut cues: Vec<(u64, u64, String)> = Vec::new();
    for line in text.lines() {
        let line = line.trim();
        if line.starts_with('[') {
            in_events = line.eq_ignore_ascii_case("[events]");
            continue;
        }
        if !in_events {
            continue;
        }
        if let Some(fields) = line.strip_prefix("Format:") {
            format = Some(
                fields
                    .split(',')
                    .map(|f| f.trim().to_ascii_lowercase())
                    .collect(),
            );
            continue;
        }
        let (Some(dialogue), Some(format)) = (line.strip_prefix("Dialogue:"), &format) else {
            continue;
        };
        let values: Vec<&str> = dialogue.splitn(format.len(), ',').collect();
        let field = |name: &str| {
            format
                .iter()
                .position(|f| f == name)
                .and_then(|i| values.get(i))
                .map(|v| v.trim())
        };
        let (Some(start), Some(end), Some(raw)) = (
            field("start").and_then(ass_time),
            field("end").and_then(ass_time),
            field("text"),
        ) else {
            continue;
        };
        if let Some(cue) = ass_text(raw).filter(|_| end > start) {
            cues.push((start, end, cue));
        }
    }
    if cues.is_empty() {
        return None;
    }
    cues.sort_by_key(|c| c.0);
    let mut srt = String::new();
    for (n, (start, end, cue)) in cues.iter().enumerate() {
        let _ = write!(
            srt,
            "{}\n{} --> {}\n{cue}\n\n",
            n + 1,
            srt_time(*start),
            srt_time(*end)
        );
    }
    Some(srt)
}

/// `H:MM:SS.cc` in milliseconds.
fn ass_time(value: &str) -> Option<u64> {
    let mut parts = value.split(':');
    let (h, m, s) = (parts.next()?, parts.next()?, parts.next()?);
    let (secs, centis) = s.split_once('.').unwrap_or((s, "0"));
    let centis: u64 = format!("{centis:0<2}").get(..2)?.parse().ok()?;
    let total =
        h.parse::<u64>().ok()? * 3_600 + m.parse::<u64>().ok()? * 60 + secs.parse::<u64>().ok()?;
    Some(total * 1_000 + centis * 10)
}

fn srt_time(ms: u64) -> String {
    format!(
        "{:02}:{:02}:{:02},{:03}",
        ms / 3_600_000,
        ms / 60_000 % 60,
        ms / 1_000 % 60,
        ms % 1_000
    )
}

/// A dialogue line's text without override tags; `None` for drawings and empty lines.
fn ass_text(raw: &str) -> Option<String> {
    let mut out = String::new();
    let mut rest = raw;
    while let Some(open) = rest.find('{') {
        out.push_str(&rest[..open]);
        let Some(close) = rest[open..].find('}') else {
            rest = "";
            break;
        };
        let tags = &rest[open + 1..open + close];
        // `\p1` and up draw shapes; their "text" is vector commands.
        if tags.split('\\').any(|t| {
            t.strip_prefix('p')
                .is_some_and(|n| n.parse::<u32>().is_ok_and(|n| n > 0))
        }) {
            return None;
        }
        rest = &rest[open + close + 1..];
    }
    out.push_str(rest);
    let text = out
        .replace("\\N", "\n")
        .replace("\\n", "\n")
        .replace("\\h", " ");
    let text = text
        .lines()
        .map(str::trim)
        .filter(|l| !l.is_empty())
        .collect::<Vec<_>>()
        .join("\n");
    (!text.is_empty()).then_some(text)
}

/// A subtitle's text, served from memory.
pub(crate) struct SubtitleText {
    pub(crate) bytes: Arc<Vec<u8>>,
    pub(crate) vtt: bool,
}

impl MediaSource for SubtitleText {
    fn byte_len(&self) -> u64 {
        self.bytes.len() as u64
    }

    fn content_type(&self) -> &str {
        if self.vtt {
            "text/vtt; charset=utf-8"
        } else {
            "application/x-subrip; charset=utf-8"
        }
    }

    fn open(&self) -> BoxFuture<'static, io::Result<Box<dyn MediaReader>>> {
        let bytes = Arc::clone(&self.bytes);
        Box::pin(async move { Ok(Box::new(Cursor::new(bytes.to_vec())) as Box<dyn MediaReader>) })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn file(index: u32, path: &str) -> TorrentFile {
        let video = path.ends_with("mkv");
        TorrentFile {
            index,
            path: path.to_owned(),
            size_bytes: 1,
            audio: false,
            video,
        }
    }

    #[test]
    fn an_episode_owns_its_subs_folder() {
        let files = [
            file(0, "Show.S01E02.1080p/Show.S01E02.1080p.mkv"),
            file(1, "Show.S01E02.1080p/Sample/sample.mkv"),
            file(2, "Show.S01E02.1080p/Subs/2_English.srt"),
            file(3, "Show.S01E02.1080p/Subs/3_English.forced.srt"),
            file(4, "Show.S01E02.1080p/Subs/4_Spanish.SDH.ass"),
            file(5, "Show.S01E02.1080p/info.nfo"),
        ];
        let subs = video_subtitles(&files[0], &files);
        let got: Vec<_> = subs
            .iter()
            .map(|s| (s.index, s.language.as_deref(), s.forced, s.sdh))
            .collect();
        assert_eq!(
            got,
            [
                (2, Some("en"), false, false),
                (3, Some("en"), true, false),
                (4, Some("es"), false, true),
            ]
        );
        assert_eq!(subs[0].path, "Show.S01E02.1080p/Subs/2_English.srt");
    }

    #[test]
    fn a_pack_keeps_each_episodes_subtitles_apart() {
        let files = [
            file(0, "Pack/Show.S01E01.mkv"),
            file(1, "Pack/Show.S01E02.mkv"),
            file(2, "Pack/Subs/Show.S01E01/2_English.srt"),
            file(3, "Pack/Subs/Show.S01E02/2_English.srt"),
            file(4, "Pack/Show.S01E02.pt-BR.srt"),
        ];
        let indexes = |video: usize| -> Vec<u32> {
            video_subtitles(&files[video], &files)
                .iter()
                .map(|s| s.index)
                .collect()
        };
        assert_eq!(indexes(0), [2]);
        assert_eq!(indexes(1), [3, 4]);
        assert_eq!(
            video_subtitles(&files[1], &files)[1].language.as_deref(),
            Some("pt-BR")
        );
    }

    #[test]
    fn srt_and_vtt_pass_through_as_utf8() {
        let srt = b"1\n00:00:01,000 --> 00:00:02,000\nHi\n";
        assert_eq!(
            player_text("a.srt", srt),
            Some((String::from_utf8(srt.to_vec()).unwrap(), false))
        );
        let (vtt, is_vtt) = player_text("a.VTT", b"\xEF\xBB\xBFWEBVTT\n").unwrap();
        assert_eq!((vtt.as_str(), is_vtt), ("WEBVTT\n", true));
        // Latin-1, as many older SubRip files are.
        assert_eq!(player_text("a.srt", b"caf\xE9").unwrap().0, "café");
        assert_eq!(player_text("a.srt", b"\xFF\xFEh\0i\0").unwrap().0, "hi");
    }

    #[test]
    fn ass_turns_into_srt_without_styling_or_drawings() {
        let ass = "[Script Info]\nTitle: x\n\n[V4+ Styles]\nFormat: Name, Fontsize\nStyle: Default,20\n\n\
            [Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n\
            Dialogue: 0,0:00:05.50,0:00:07.00,Default,,0,0,0,,Second, {\\i1}line{\\i0}\n\
            Comment: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,not shown\n\
            Dialogue: 0,0:00:01.00,0:00:02.25,Default,,0,0,0,,{\\an8}First\\Nline\n\
            Dialogue: 0,0:00:03.00,0:00:04.00,Sign,,0,0,0,,{\\p1}m 0 0 l 10 10{\\p0}\n";
        let (srt, vtt) = player_text("Show/Subs/3_French.ass", ass.as_bytes()).unwrap();
        assert!(!vtt);
        assert_eq!(
            srt,
            "1\n00:00:01,000 --> 00:00:02,250\nFirst\nline\n\n\
             2\n00:00:05,500 --> 00:00:07,000\nSecond, line\n\n"
        );
    }

    #[test]
    fn ass_without_dialogue_has_nothing_to_show() {
        assert_eq!(player_text("a.ssa", b"[Script Info]\nTitle: x\n"), None);
        assert_eq!(ass_time("1:02:03.4"), Some(3_723_400));
        assert_eq!(ass_time("bad"), None);
        assert_eq!(srt_time(3_723_400), "01:02:03,400");
    }

    #[test]
    fn the_loopback_server_serves_the_text() {
        let runtime = tokio::runtime::Runtime::new().unwrap();
        let server = runtime
            .block_on(torrentplayer_stream::StreamServer::start(
                torrentplayer_stream::ServerConfig::default(),
            ))
            .unwrap();
        let published = server.publish(Arc::new(SubtitleText {
            bytes: Arc::new(
                b"1
00:00:01,000 --> 00:00:02,000
Hi
"
                .to_vec(),
            ),
            vtt: false,
        }));
        let url = published.url.clone();
        let response = std::thread::spawn(move || reqwest::blocking::get(url).unwrap())
            .join()
            .unwrap();
        assert_eq!(
            response.headers()["content-type"],
            "application/x-subrip; charset=utf-8"
        );
        assert!(response.text().unwrap().ends_with(
            "Hi
"
        ));
    }
}
