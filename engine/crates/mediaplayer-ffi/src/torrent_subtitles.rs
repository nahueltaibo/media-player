//! Subtitle files inside a torrent: which belong to a video, and their text as the player
//! reads it (SRT or VTT, UTF-8).

use std::collections::{HashMap, VecDeque};
use std::fmt::Write as _;
use std::io::{self, Cursor};
use std::sync::Arc;

use futures_util::future::BoxFuture;
use tokio_util::sync::CancellationToken;
use torrentplayer_stream::{MediaReader, MediaSource};

use crate::stream::TorrentFile;

/// Largest subtitle file read; a whole season's worth of text is far smaller.
pub(crate) const MAX_SUBTITLE_BYTES: u64 = 4 * 1024 * 1024;

/// Subtitle files read at once; more would slow the video they belong to.
pub(crate) const SUBTITLE_DOWNLOADS: usize = 3;

/// Cancelled requests remembered, so a call that starts after its request's cancel fails at once.
const CANCELLED_KEPT: usize = 256;

/// Subtitle downloads in progress, by the app's request id, and requests cancelled lately.
#[derive(Default)]
pub(crate) struct SubtitleRequests {
    active: HashMap<u64, (CancellationToken, usize)>,
    cancelled: VecDeque<u64>,
}

impl SubtitleRequests {
    /// A call of `request` begins; `None` once the request is cancelled.
    pub(crate) fn start(&mut self, request: u64) -> Option<CancellationToken> {
        if self.cancelled.contains(&request) {
            return None;
        }
        let (token, calls) = self.active.entry(request).or_default();
        *calls += 1;
        Some(token.clone())
    }

    /// A call of `request` ended; the request is forgotten with its last call.
    pub(crate) fn finish(&mut self, request: u64) {
        if let Some((_, calls)) = self.active.get_mut(&request) {
            *calls -= 1;
            if *calls == 0 {
                self.active.remove(&request);
            }
        }
    }

    /// Stops the request's calls now and refuses its later ones.
    pub(crate) fn cancel(&mut self, request: u64) {
        if let Some((token, _)) = self.active.remove(&request) {
            token.cancel();
        }
        if !self.cancelled.contains(&request) {
            if self.cancelled.len() == CANCELLED_KEPT {
                self.cancelled.pop_front();
            }
            self.cancelled.push_back(request);
        }
    }

    /// Whether no call is in progress.
    #[cfg(test)]
    pub(crate) fn is_idle(&self) -> bool {
        self.active.is_empty()
    }
}

/// Whether the file has an extension of a subtitle format the player can show.
pub(crate) fn is_subtitle_path(path: &str) -> bool {
    path.rsplit_once('.').is_some_and(|(_, ext)| {
        torrentplayer_media::SUBTITLE_EXTENSIONS.contains(&ext.to_ascii_lowercase().as_str())
    })
}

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

/// UTF-8 or UTF-16, with or without a byte order mark, else Windows-1252, as older subtitle
/// files are.
fn decode(bytes: &[u8]) -> String {
    if let Some((encoding, bom)) = encoding_rs::Encoding::for_bom(bytes) {
        return encoding
            .decode_without_bom_handling(&bytes[bom..])
            .0
            .into_owned();
    }
    if let Some(encoding) = bomless_utf16(bytes) {
        return encoding.decode_without_bom_handling(bytes).0.into_owned();
    }
    match std::str::from_utf8(bytes) {
        Ok(text) => text.to_owned(),
        Err(_) => encoding_rs::WINDOWS_1252.decode(bytes).0.into_owned(),
    }
}

/// UTF-16 without a byte order mark: text in Latin script leaves every other byte zero.
fn bomless_utf16(bytes: &[u8]) -> Option<&'static encoding_rs::Encoding> {
    let sample = &bytes[..bytes.len().min(4096) & !1];
    if sample.len() < 4 {
        return None;
    }
    let pairs = sample.len() / 2;
    let zeros = |offset: usize| {
        sample
            .iter()
            .skip(offset)
            .step_by(2)
            .filter(|b| **b == 0)
            .count()
    };
    let (even, odd) = (zeros(0), zeros(1));
    if odd * 10 >= pairs * 4 && even * 10 < pairs {
        Some(encoding_rs::UTF_16LE)
    } else if even * 10 >= pairs * 4 && odd * 10 < pairs {
        Some(encoding_rs::UTF_16BE)
    } else {
        None
    }
}

/// The event fields of ASS and SSA files that leave out their `Format:` line.
const DEFAULT_FORMAT: &str =
    "Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text";

/// The dialogue of an `.ass` or `.ssa` file as SRT, sorted by start time, without styling.
fn ass_to_srt(text: &str) -> Option<String> {
    let fields = |line: &str| -> Vec<String> {
        line.split(',')
            .map(|f| f.trim().to_ascii_lowercase())
            .collect()
    };
    let mut section = String::new();
    let mut wrap_style = 0;
    let mut format = fields(DEFAULT_FORMAT);
    let mut cues: Vec<(u64, u64, String)> = Vec::new();
    for line in text.lines() {
        let line = line.trim();
        if line.starts_with('[') {
            section = line.to_ascii_lowercase();
            continue;
        }
        if section == "[script info]" {
            if let Some(style) = line.strip_prefix("WrapStyle:") {
                wrap_style = style.trim().parse().unwrap_or(0);
            }
            continue;
        }
        if section != "[events]" {
            continue;
        }
        if let Some(names) = line.strip_prefix("Format:") {
            format = fields(names);
            continue;
        }
        let Some(dialogue) = line.strip_prefix("Dialogue:") else {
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
        if let Some(cue) = ass_text(raw, wrap_style == 2).filter(|_| end > start) {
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

/// `H:MM:SS.cc` in milliseconds; the fraction may have any number of digits.
fn ass_time(value: &str) -> Option<u64> {
    let mut parts = value.split(':');
    let (h, m, s) = (parts.next()?, parts.next()?, parts.next()?);
    let (secs, fraction) = s.split_once('.').unwrap_or((s, ""));
    if !fraction.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let millis: u64 = format!("{fraction:0<3}").get(..3)?.parse().ok()?;
    let total =
        h.parse::<u64>().ok()? * 3_600 + m.parse::<u64>().ok()? * 60 + secs.parse::<u64>().ok()?;
    Some(total * 1_000 + millis)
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

/// A dialogue line's text without override tags; `None` for drawings and empty lines. `\n`
/// breaks the line only when `hard_breaks` (wrap style 2). An unclosed `{` is kept as text.
fn ass_text(raw: &str, hard_breaks: bool) -> Option<String> {
    let mut out = String::new();
    let mut rest = raw;
    while let Some(open) = rest.find('{') {
        let Some(close) = rest[open..].find('}') else {
            break;
        };
        out.push_str(&rest[..open]);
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
    // The SRT parser reads `<`, `>` and `&` as HTML.
    let text = out
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace("\\N", "\n")
        .replace("\\n", if hard_breaks { "\n" } else { " " })
        .replace("\\h", "\u{a0}");
    let text = text
        .lines()
        .map(|l| l.trim_matches(' '))
        .filter(|l| !l.trim().is_empty())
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
        // Windows-1252, as many older SRT files are: `’` is 0x92 there, not in Latin-1.
        assert_eq!(player_text("a.srt", b"caf\xE9 \x92").unwrap().0, "café ’");
        assert_eq!(player_text("a.srt", b"\xFF\xFEh\0i\0").unwrap().0, "hi");
        assert_eq!(player_text("a.srt", b"h\0i\0!\0\n\0").unwrap().0, "hi!\n");
        assert_eq!(player_text("a.srt", b"\0h\0i\0!\0\n").unwrap().0, "hi!\n");
    }

    #[test]
    fn a_cancelled_request_refuses_later_calls_and_is_forgotten_when_done() {
        let mut requests = SubtitleRequests::default();
        let token = requests.start(1).unwrap();
        requests.start(1).unwrap();
        requests.finish(1);
        assert!(!requests.is_idle());
        requests.finish(1);
        assert!(requests.is_idle(), "the last call forgets the request");
        assert!(!token.is_cancelled());

        let running = requests.start(2).unwrap();
        requests.cancel(2);
        assert!(running.is_cancelled());
        assert!(requests.start(2).is_none(), "a late call fails at once");
        requests.finish(2);
        assert!(requests.is_idle());

        for id in 100..100 + CANCELLED_KEPT as u64 {
            requests.cancel(id);
        }
        assert!(requests.start(2).is_some(), "old cancels are forgotten");
    }

    #[test]
    fn subtitle_paths_are_known_formats_only() {
        assert!(is_subtitle_path("Subs/2_English.SRT"));
        assert!(is_subtitle_path("a.ass"));
        assert!(!is_subtitle_path("Show.mkv"));
        assert!(!is_subtitle_path("movie.sub"));
        assert!(!is_subtitle_path("srt"));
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
        assert_eq!(srt_time(3_723_400), "01:02:03,400");
    }

    #[test]
    fn ass_times_take_any_number_of_fraction_digits() {
        assert_eq!(ass_time("1:02:03.4"), Some(3_723_400));
        assert_eq!(ass_time("0:00:01.25"), Some(1_250));
        assert_eq!(ass_time("0:00:01.234"), Some(1_234));
        assert_eq!(ass_time("0:00:01"), Some(1_000));
        assert_eq!(ass_time("0:00:01.x"), None);
        assert_eq!(ass_time("bad"), None);
    }

    #[test]
    fn ass_without_a_format_line_uses_the_standard_fields() {
        let ass = "[Events]\r\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Hi\r\n";
        assert_eq!(
            player_text("a.ass", ass.as_bytes()).unwrap().0,
            "1\n00:00:01,000 --> 00:00:02,000\nHi\n\n"
        );
    }

    #[test]
    fn ass_breaks_spaces_and_markup() {
        let line = |text: &str| ass_text(text, false).unwrap();
        assert_eq!(line("soft\\nbreak\\Nhard"), "soft break\nhard");
        assert_eq!(ass_text("soft\\nbreak", true).unwrap(), "soft\nbreak");
        assert_eq!(line("a\\hb"), "a\u{a0}b");
        assert_eq!(line("<i>&</i>"), "&lt;i&gt;&amp;&lt;/i&gt;");
        assert_eq!(line("open {brace"), "open {brace");
        assert_eq!(line("{\\b1}bold{\\b0} {unclosed"), "bold {unclosed");
        assert_eq!(ass_text("{\\an8}  ", false), None);
        let wrapped = "[Script Info]\nWrapStyle: 2\n[Events]\n\
            Dialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,a\\nb\n";
        assert!(
            player_text("a.ass", wrapped.as_bytes())
                .unwrap()
                .0
                .contains("a\nb")
        );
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
