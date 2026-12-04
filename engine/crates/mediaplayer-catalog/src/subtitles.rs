//! Subtitles from OpenSubtitles: a search by file hash, `IMDb` id or title, and downloads.
//!
//! Every download counts against the API key's daily quota; running out is
//! [`SubtitleError::QuotaExhausted`], which the app shows as a message. Responses are
//! untrusted: sizes are capped and the download link must be HTTPS.

// UniFFI hands exported functions owned values.
#![allow(clippy::needless_pass_by_value)]

use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

use serde::Deserialize;

const API: &str = "https://api.opensubtitles.com/api/v1";
// OpenSubtitles refuses requests without an application name and version.
const USER_AGENT: &str = concat!("MediaPlayer v", env!("CARGO_PKG_VERSION"));
const HASH_CHUNK: usize = 64 * 1024;
const MAX_RESPONSE_BYTES: usize = 2 * 1024 * 1024;
const MAX_SUBTITLE_BYTES: usize = 5 * 1024 * 1024;
// OpenSubtitles allows 5 requests a second.
const SPACING: Duration = Duration::from_millis(250);
const TIMEOUT: Duration = Duration::from_secs(20);
const RETRIES: u32 = 2;
const MAX_HITS: usize = 60;

/// Why a subtitle search or download didn't work.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error, uniffi::Error)]
pub enum SubtitleError {
    /// The query or file id isn't one to send.
    #[error("{reason}")]
    Refused {
        /// A sentence the app can show.
        reason: String,
    },
    /// OpenSubtitles is unreachable, slow or sent something unreadable.
    #[error("{reason}")]
    Failed {
        /// A sentence the app can show.
        reason: String,
    },
    /// OpenSubtitles refused the API key, or there is none.
    #[error("{reason}")]
    KeyRefused {
        /// A sentence the app can show.
        reason: String,
    },
    /// Today's downloads are used up.
    #[error("{reason}")]
    QuotaExhausted {
        /// A sentence the app can show.
        reason: String,
        /// When downloads start again, as `7 hours and 23 minutes`, if OpenSubtitles said.
        reset_time: Option<String>,
    },
}

/// What to look subtitles up by. Each part that is present is tried, the file hash first.
#[derive(Debug, Clone, Default, PartialEq, Eq, uniffi::Record)]
pub struct SubtitleQuery {
    /// The file's OpenSubtitles hash, from [`opensubtitles_hash`].
    pub file_hash: Option<String>,
    /// The movie's `IMDb` id, or the show's for an episode, as `tt0133093`.
    pub imdb_id: Option<String>,
    /// Season number, for an episode.
    pub season: Option<u32>,
    /// Episode number within the season.
    pub episode: Option<u32>,
    /// The movie's or show's name, searched only when nothing else finds a subtitle.
    pub title: Option<String>,
    /// Year of release, to narrow a title search.
    pub year: Option<i32>,
    /// Language codes such as `en` or `pt-br`, preferred first; empty means any.
    pub languages: Vec<String>,
}

/// One subtitle file found.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SubtitleHit {
    /// The id [`OpenSubtitles::download`] takes.
    pub file_id: u64,
    /// Language code, such as `en`.
    pub language: String,
    /// The release it was made for, such as `The.Matrix.1999.1080p.BluRay`.
    pub release: String,
    /// How often it was downloaded.
    pub download_count: u64,
    /// Made for a file with the same hash, so it is in sync.
    pub hash_match: bool,
    /// Describes sounds as well as speech.
    pub hearing_impaired: bool,
    /// Translated by a machine.
    pub machine_translated: bool,
}

/// What a download left of the quota.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SubtitleDownload {
    /// Downloads left today.
    pub remaining: i32,
    /// When the quota resets, as `22 hours and 11 minutes`.
    pub reset_time: Option<String>,
}

/// The OpenSubtitles hash of a file of `size` bytes, from its first and last 64 KiB: the size
/// plus every little-endian 64-bit word of both, wrapping. None for a file under 64 KiB.
#[uniffi::export]
#[must_use]
pub fn opensubtitles_hash(size: u64, head: Vec<u8>, tail: Vec<u8>) -> Option<String> {
    if size < HASH_CHUNK as u64 || head.len() != HASH_CHUNK || tail.len() != HASH_CHUNK {
        return None;
    }
    let sum = |bytes: &[u8]| {
        bytes.chunks_exact(8).fold(0u64, |s, w| {
            let mut word = [0; 8];
            word.copy_from_slice(w);
            s.wrapping_add(u64::from_le_bytes(word))
        })
    };
    Some(format!(
        "{:016x}",
        size.wrapping_add(sum(&head)).wrapping_add(sum(&tail))
    ))
}

#[derive(Deserialize)]
struct SearchJson {
    #[serde(default)]
    data: Vec<EntryJson>,
}

#[derive(Deserialize)]
struct EntryJson {
    attributes: AttributesJson,
}

// Mirrors the response's flags.
#[allow(clippy::struct_excessive_bools)]
#[derive(Deserialize)]
struct AttributesJson {
    language: Option<String>,
    release: Option<String>,
    download_count: Option<u64>,
    #[serde(default)]
    hearing_impaired: bool,
    #[serde(default)]
    machine_translated: bool,
    #[serde(default)]
    ai_translated: bool,
    #[serde(default)]
    moviehash_match: bool,
    feature_details: Option<FeatureJson>,
    #[serde(default)]
    files: Vec<FileJson>,
}

#[derive(Deserialize)]
struct FeatureJson {
    imdb_id: Option<u64>,
    parent_imdb_id: Option<u64>,
}

#[derive(Deserialize)]
struct FileJson {
    file_id: u64,
    file_name: Option<String>,
}

#[derive(Deserialize)]
struct DownloadJson {
    link: Option<String>,
    remaining: Option<i32>,
    reset_time: Option<String>,
}

fn failed(reason: &str) -> SubtitleError {
    SubtitleError::Failed {
        reason: reason.to_owned(),
    }
}

fn refused(reason: &str) -> SubtitleError {
    SubtitleError::Refused {
        reason: reason.to_owned(),
    }
}

fn bad_key(reason: &str) -> SubtitleError {
    SubtitleError::KeyRefused {
        reason: reason.to_owned(),
    }
}

fn quota_out(reset_time: Option<String>) -> SubtitleError {
    let reason = match &reset_time {
        Some(at) => format!("Today's subtitle downloads are used up. More in {at}."),
        None => "Today's subtitle downloads are used up. Try again tomorrow.".to_owned(),
    };
    SubtitleError::QuotaExhausted { reason, reset_time }
}

fn text(value: Option<String>) -> Option<String> {
    value
        .map(|v| v.trim().to_owned())
        .filter(|v| !v.is_empty() && v.chars().count() <= 300)
}

/// `IMDb` ids go as digits without the `tt`.
fn imdb_digits(id: &str) -> Option<u64> {
    let digits = id.trim().strip_prefix("tt").unwrap_or(id.trim());
    if digits.is_empty() || digits.len() > 12 || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    digits.parse().ok().filter(|n| *n > 0)
}

fn check_hash(hash: &str) -> Option<String> {
    let hash = hash.trim().to_ascii_lowercase();
    (hash.len() == 16 && hash.bytes().all(|b| b.is_ascii_hexdigit())).then_some(hash)
}

/// Codes as OpenSubtitles writes them, such as `en` and `pt-br`, in the caller's order.
fn check_languages(languages: &[String]) -> Vec<String> {
    let mut clean: Vec<String> = Vec::new();
    for code in languages.iter().filter_map(|c| check_language(c)) {
        if !clean.contains(&code) {
            clean.push(code);
        }
    }
    clean
}

/// One code such as `en` or `pt-br`, lowercased; None for anything else. The app names files
/// after it, so nothing else may pass.
fn check_language(code: &str) -> Option<String> {
    let code = code.trim().to_ascii_lowercase();
    let (base, region) = code.split_once('-').unwrap_or((&code, ""));
    let ok = (2..=3).contains(&base.len())
        && base.bytes().all(|b| b.is_ascii_lowercase())
        && (region.is_empty()
            || ((2..=4).contains(&region.len()) && region.bytes().all(|b| b.is_ascii_lowercase())));
    ok.then_some(code)
}

fn check_title(title: Option<&str>) -> Option<String> {
    let title = title?
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_lowercase();
    (!title.is_empty() && title.chars().count() <= 200 && !title.chars().any(char::is_control))
        .then_some(title)
}

/// A query string with its parameters in alphabetical order and commas left plain, as
/// OpenSubtitles asks, so it answers without a redirect. Only the title needs escaping.
fn query_string(mut params: Vec<(&str, String)>) -> String {
    params.sort_by(|a, b| a.0.cmp(b.0));
    params
        .iter()
        .map(|(k, v)| {
            if *k == "query" {
                format!(
                    "{k}={}",
                    url::form_urlencoded::byte_serialize(v.as_bytes()).collect::<String>()
                )
            } else {
                format!("{k}={v}")
            }
        })
        .collect::<Vec<_>>()
        .join("&")
}

/// Hits in the order to offer them: in sync first, then by preferred language, then by
/// downloads. An entry lists one file per CD; only single-file entries are kept.
fn hits(json: SearchJson, imdb: Option<u64>) -> Vec<SubtitleHit> {
    json.data
        .into_iter()
        .filter_map(|entry| {
            let a = entry.attributes;
            let [file] = <[FileJson; 1]>::try_from(a.files).ok()?;
            // A hash shared by unrelated uploads would bring another title's subtitles.
            if a.moviehash_match
                && let (Some(want), Some(f)) = (imdb, &a.feature_details)
                && f.imdb_id != Some(want)
                && f.parent_imdb_id != Some(want)
            {
                return None;
            }
            let language = check_language(a.language.as_deref()?)?;
            Some(SubtitleHit {
                file_id: file.file_id,
                release: text(a.release)
                    .or_else(|| text(file.file_name))
                    .unwrap_or_else(|| language.clone()),
                language,
                download_count: a.download_count.unwrap_or(0),
                hash_match: a.moviehash_match,
                hearing_impaired: a.hearing_impaired,
                machine_translated: a.machine_translated || a.ai_translated,
            })
        })
        .collect()
}

fn rank(found: &mut Vec<SubtitleHit>, languages: &[String]) {
    let mut seen = std::collections::HashSet::new();
    found.retain(|h| seen.insert(h.file_id));
    let place = |h: &SubtitleHit| {
        languages
            .iter()
            .position(|l| *l == h.language)
            .unwrap_or(languages.len())
    };
    found.sort_by(|a, b| {
        b.hash_match
            .cmp(&a.hash_match)
            .then(place(a).cmp(&place(b)))
            .then(a.machine_translated.cmp(&b.machine_translated))
            .then(b.download_count.cmp(&a.download_count))
    });
    found.truncate(MAX_HITS);
}

/// Why one request got no answer.
enum Miss {
    /// A 429: turned away before it counted.
    Limited,
    /// A 502 to 504, which may have reached OpenSubtitles first.
    Busy,
    /// No connection, so nothing was sent.
    Unreachable,
    /// Sent but unanswered in time, so it may have counted.
    Slow,
    Final(SubtitleError),
}

impl Miss {
    fn of(e: &reqwest::Error) -> Self {
        if e.is_connect() {
            Self::Unreachable
        } else if e.is_timeout() {
            Self::Slow
        } else {
            Self::Final(failed("OpenSubtitles hung up. Try again in a moment."))
        }
    }

    fn into_error(self) -> SubtitleError {
        match self {
            Self::Limited | Self::Busy => failed("OpenSubtitles is busy. Try again in a moment."),
            Self::Unreachable | Self::Slow => {
                failed("OpenSubtitles didn't answer. Check the connection.")
            }
            Self::Final(e) => e,
        }
    }
}

async fn read_body(mut response: reqwest::Response, cap: usize) -> Result<Vec<u8>, Miss> {
    let mut body = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|e| Miss::of(&e))? {
        body.extend_from_slice(&chunk);
        if body.len() > cap {
            return Err(Miss::Final(failed("OpenSubtitles sent too much.")));
        }
    }
    Ok(body)
}

/// Plain HTTP only in tests, so neither a link nor a redirect takes a download off HTTPS.
fn safe_scheme(url: &url::Url, allow_http: bool) -> bool {
    url.scheme() == "https" || (allow_http && url.scheme() == "http")
}

fn parse<T: serde::de::DeserializeOwned>(body: &[u8]) -> Result<T, SubtitleError> {
    serde_json::from_slice(body).map_err(|_| failed("OpenSubtitles sent something unreadable."))
}

/// Writes through a temporary file, so a failed download never leaves half a subtitle.
fn save(dest: &Path, body: &[u8]) -> Result<(), SubtitleError> {
    let cant = |_| failed("The subtitle couldn't be saved.");
    if let Some(dir) = dest.parent() {
        std::fs::create_dir_all(dir).map_err(cant)?;
    }
    let part = dest.with_extension("part");
    std::fs::write(&part, body).map_err(cant)?;
    std::fs::rename(&part, dest).map_err(|e| {
        let _ = std::fs::remove_file(&part);
        cant(e)
    })
}

/// One API request: a search's address, or a download's JSON body.
enum Call {
    Search(String),
    Download(String),
}

/// An OpenSubtitles client that keeps to its rate limit. Calls block.
#[derive(uniffi::Object)]
pub struct OpenSubtitles {
    runtime: tokio::runtime::Runtime,
    client: reqwest::Client,
    api: String,
    key: String,
    spacing: Duration,
    /// Tests serve download links over plain HTTP.
    allow_http: bool,
    last: tokio::sync::Mutex<Option<Instant>>,
}

impl std::fmt::Debug for OpenSubtitles {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("OpenSubtitles").finish_non_exhaustive()
    }
}

#[uniffi::export]
impl OpenSubtitles {
    /// A client asking with `api_key`.
    ///
    /// # Errors
    ///
    /// [`SubtitleError::KeyRefused`] for an empty or malformed key, [`SubtitleError::Failed`]
    /// if the HTTP client can't start.
    #[uniffi::constructor]
    pub fn new(api_key: String) -> Result<Arc<Self>, SubtitleError> {
        Self::build(API.to_owned(), &api_key, SPACING, TIMEOUT, false)
    }

    /// Subtitles for `query`: those made for the file's hash, then those for its `IMDb` id, and
    /// by title only when neither finds any. In sync first, then by preferred language.
    ///
    /// # Errors
    ///
    /// [`SubtitleError::Refused`] when the query has nothing to search by,
    /// [`SubtitleError::KeyRefused`] when OpenSubtitles refuses the key,
    /// [`SubtitleError::Failed`] when it doesn't answer.
    pub fn search(&self, query: SubtitleQuery) -> Result<Vec<SubtitleHit>, SubtitleError> {
        let languages = check_languages(&query.languages);
        let mut sorted = languages.clone();
        sorted.sort();
        let mut common = Vec::new();
        if !sorted.is_empty() {
            common.push(("languages", sorted.join(",")));
        }
        let hash = query.file_hash.as_deref().and_then(check_hash);
        let imdb = query.imdb_id.as_deref().and_then(imdb_digits);
        let numbered = query.season.zip(query.episode);
        let title = check_title(query.title.as_deref());
        if hash.is_none() && imdb.is_none() && title.is_none() {
            return Err(refused("There's nothing to search subtitles by."));
        }
        let mut found = Vec::new();
        if let Some(hash) = hash {
            let mut params = common.clone();
            params.push(("moviehash", hash));
            found.extend(hits(self.get(&params)?, imdb));
        }
        if let Some(id) = imdb {
            let mut params = common.clone();
            match numbered {
                Some((season, episode)) => {
                    params.push(("parent_imdb_id", id.to_string()));
                    params.push(("season_number", season.to_string()));
                    params.push(("episode_number", episode.to_string()));
                }
                None => params.push(("imdb_id", id.to_string())),
            }
            found.extend(hits(self.get(&params)?, imdb));
        }
        if found.is_empty()
            && let Some(title) = title
        {
            let mut params = common;
            params.push(("query", title));
            if let Some((season, episode)) = numbered {
                params.push(("season_number", season.to_string()));
                params.push(("episode_number", episode.to_string()));
            } else if let Some(year) = query.year.filter(|y| (1870..=2200).contains(y)) {
                params.push(("year", year.to_string()));
            }
            found.extend(hits(self.get(&params)?, None));
        }
        rank(&mut found, &languages);
        Ok(found)
    }

    /// Downloads subtitle file `file_id` to `dest`, replacing what is there. It counts
    /// against today's quota.
    ///
    /// # Errors
    ///
    /// [`SubtitleError::QuotaExhausted`] when today's downloads are used up,
    /// [`SubtitleError::KeyRefused`] when OpenSubtitles refuses the key,
    /// [`SubtitleError::Failed`] when it doesn't answer or the file can't be saved.
    pub fn download(&self, file_id: u64, dest: String) -> Result<SubtitleDownload, SubtitleError> {
        if file_id == 0 {
            return Err(refused("That isn't a subtitle."));
        }
        let dest = PathBuf::from(dest);
        let answer: DownloadJson = self.runtime.block_on(async {
            let body = format!(r#"{{"file_id":{file_id}}}"#);
            parse(&self.send(Call::Download(body)).await?)
        })?;
        let remaining = answer.remaining.unwrap_or(0);
        let reset_time = text(answer.reset_time);
        let Some(link) = answer.link.as_deref().and_then(|l| self.check_link(l)) else {
            return Err(if remaining <= 0 {
                quota_out(reset_time)
            } else {
                failed("OpenSubtitles sent no file.")
            });
        };
        let body = self.runtime.block_on(async {
            let response = self
                .client
                .get(link)
                .send()
                .await
                .map_err(|e| Miss::of(&e).into_error())?;
            if !response.status().is_success() {
                return Err(failed("OpenSubtitles didn't send the file."));
            }
            read_body(response, MAX_SUBTITLE_BYTES)
                .await
                .map_err(Miss::into_error)
        })?;
        if body.is_empty() {
            return Err(failed("OpenSubtitles sent an empty file."));
        }
        save(&dest, &body)?;
        Ok(SubtitleDownload {
            remaining,
            reset_time,
        })
    }
}

impl OpenSubtitles {
    fn build(
        api: String,
        api_key: &str,
        spacing: Duration,
        timeout: Duration,
        allow_http: bool,
    ) -> Result<Arc<Self>, SubtitleError> {
        let key = api_key.trim();
        if key.is_empty() {
            return Err(bad_key("There's no OpenSubtitles key."));
        }
        if key.len() > 256 || !key.bytes().all(|b| b.is_ascii_alphanumeric()) {
            return Err(bad_key("That isn't an OpenSubtitles key."));
        }
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|_| failed("The subtitle client didn't start."))?;
        let redirects = reqwest::redirect::Policy::custom(move |attempt| {
            if attempt.previous().len() >= 10 {
                attempt.error("too many redirects")
            } else if safe_scheme(attempt.url(), allow_http) {
                attempt.follow()
            } else {
                attempt.error("a redirect off HTTPS")
            }
        });
        let client = reqwest::Client::builder()
            .user_agent(USER_AGENT)
            .redirect(redirects)
            .connect_timeout((timeout / 2).min(Duration::from_secs(10)))
            .timeout(timeout)
            .build()
            .map_err(|_| failed("The subtitle client didn't start."))?;
        Ok(Arc::new(Self {
            runtime,
            client,
            api,
            key: key.to_owned(),
            spacing,
            allow_http,
            last: tokio::sync::Mutex::new(None),
        }))
    }

    fn check_link(&self, link: &str) -> Option<url::Url> {
        let url = url::Url::parse(link).ok()?;
        (safe_scheme(&url, self.allow_http) && url.host_str().is_some()).then_some(url)
    }

    fn get(&self, params: &[(&str, String)]) -> Result<SearchJson, SubtitleError> {
        let path = format!("subtitles?{}", query_string(params.to_vec()));
        self.runtime
            .block_on(self.send(Call::Search(path)))
            .and_then(|body| parse(&body))
    }

    async fn send(&self, call: Call) -> Result<Vec<u8>, SubtitleError> {
        let mut last = self.last.lock().await;
        let mut wait = self.spacing;
        let mut tries = 0;
        loop {
            if let Some(at) = *last {
                tokio::time::sleep(wait.saturating_sub(at.elapsed())).await;
            }
            *last = Some(Instant::now());
            let miss = match self.attempt(&call).await {
                Ok(body) => return Ok(body),
                Err(miss) => miss,
            };
            // A download that may have reached OpenSubtitles isn't asked for again: it could count twice.
            let again = match miss {
                Miss::Limited | Miss::Unreachable => true,
                Miss::Busy | Miss::Slow => matches!(call, Call::Search(_)),
                Miss::Final(_) => false,
            };
            if !again || tries >= RETRIES {
                return Err(miss.into_error());
            }
            tries += 1;
            wait = (wait * 4).min(Duration::from_secs(5));
        }
    }

    async fn attempt(&self, call: &Call) -> Result<Vec<u8>, Miss> {
        let request = match call {
            Call::Search(path) => self.client.get(format!("{}/{path}", self.api)),
            Call::Download(body) => self
                .client
                .post(format!("{}/download", self.api))
                .header("Content-Type", "application/json")
                .body(body.clone()),
        };
        let request = request
            .header("Api-Key", &self.key)
            .header("Accept", "application/json");
        let response = request.send().await.map_err(|e| Miss::of(&e))?;
        match response.status().as_u16() {
            200 => read_body(response, MAX_RESPONSE_BYTES).await,
            401 | 403 => Err(Miss::Final(bad_key("OpenSubtitles refused the key."))),
            // The download quota is out; the body says when it resets.
            406 if matches!(call, Call::Download(_)) => {
                let body = read_body(response, MAX_RESPONSE_BYTES)
                    .await
                    .unwrap_or_default();
                let reset = parse::<DownloadJson>(&body)
                    .ok()
                    .and_then(|d| text(d.reset_time));
                Err(Miss::Final(quota_out(reset)))
            }
            429 => Err(Miss::Limited),
            502..=504 => Err(Miss::Busy),
            _ => Err(Miss::Final(failed("OpenSubtitles refused the request."))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const KEY: &str = "TestKey0123456789abcdefABCDEF012";

    fn recorded(name: &str) -> &'static str {
        match name {
            "search_hash" => include_str!("../testdata/opensubtitles/search_hash.json"),
            "search_imdb" => include_str!("../testdata/opensubtitles/search_imdb.json"),
            "search_episode" => include_str!("../testdata/opensubtitles/search_episode.json"),
            "search_query" => include_str!("../testdata/opensubtitles/search_query.json"),
            "download" => include_str!("../testdata/opensubtitles/download.json"),
            "download_quota" => include_str!("../testdata/opensubtitles/download_quota.json"),
            "subtitle" => include_str!("../testdata/opensubtitles/subtitle.srt"),
            _ => r#"{"total_count":0,"data":[]}"#,
        }
    }

    /// A local stand-in for OpenSubtitles. `answer` maps a request line to a status and body;
    /// the download link in recorded answers points back at the stub.
    fn stub(
        answer: impl Fn(&str) -> (u16, String) + Send + Sync + 'static,
    ) -> (String, Arc<std::sync::Mutex<Vec<String>>>) {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let seen = Arc::new(std::sync::Mutex::new(Vec::new()));
        let log = Arc::clone(&seen);
        let answer = Arc::new(answer);
        let here = base.clone();
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let mut stream = stream.unwrap();
                let mut head = Vec::new();
                let mut byte = [0];
                while !head.ends_with(b"\r\n\r\n") && stream.read(&mut byte).unwrap_or(0) == 1 {
                    head.push(byte[0]);
                }
                let head = String::from_utf8_lossy(&head).into_owned();
                let length = head
                    .lines()
                    .find_map(|l| {
                        l.to_lowercase()
                            .strip_prefix("content-length:")
                            .map(|v| v.trim().parse::<usize>().unwrap())
                    })
                    .unwrap_or(0);
                let mut body = vec![0; length];
                stream.read_exact(&mut body).unwrap();
                let line = head.lines().next().unwrap_or("").to_owned();
                log.lock()
                    .unwrap()
                    .push(format!("{head}{}", String::from_utf8_lossy(&body)));
                let (status, body) = answer(&line);
                let body = body.replace("http://127.0.0.1/", &format!("{here}/"));
                let _ = write!(
                    stream,
                    "HTTP/1.1 {status} X\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
            }
        });
        (format!("{base}/api/v1"), seen)
    }

    /// Answers as OpenSubtitles did when these responses were recorded.
    fn recordings(line: &str) -> (u16, String) {
        let target = line.split_whitespace().nth(1).unwrap_or("");
        let name = if target.starts_with("/api/v1/subtitles?") {
            if target.contains("moviehash=") {
                "search_hash"
            } else if target.contains("parent_imdb_id=") {
                "search_episode"
            } else if target.contains("imdb_id=133093") {
                "search_imdb"
            } else if target.contains("query=sintel") {
                "search_query"
            } else {
                "none"
            }
        } else if target == "/api/v1/download" {
            "download"
        } else if target.starts_with("/download/") {
            "subtitle"
        } else {
            return (404, "{}".to_owned());
        };
        (200, recorded(name).to_owned())
    }

    fn client(api: String) -> Arc<OpenSubtitles> {
        OpenSubtitles::build(
            api,
            KEY,
            Duration::from_millis(1),
            Duration::from_secs(5),
            true,
        )
        .unwrap()
    }

    fn languages(codes: &[&str]) -> Vec<String> {
        codes.iter().map(|c| (*c).to_owned()).collect()
    }

    #[test]
    fn the_hash_matches_a_reference_implementation() {
        let file: Vec<u8> = (0..200_000u32)
            .map(|i| u8::try_from((i * 7 + 3) % 256).unwrap())
            .collect();
        let size = file.len() as u64;
        let head = file[..HASH_CHUNK].to_vec();
        let tail = file[file.len() - HASH_CHUNK..].to_vec();
        assert_eq!(
            opensubtitles_hash(size, head, tail).as_deref(),
            Some("60a0df1f5fa2cd40")
        );
        // Zeros add nothing, so the hash is the size.
        assert_eq!(
            opensubtitles_hash(131_072, vec![0; HASH_CHUNK], vec![0; HASH_CHUNK]).as_deref(),
            Some("0000000000020000")
        );
        assert_eq!(opensubtitles_hash(1000, vec![0; 1000], vec![0; 1000]), None);
        assert_eq!(
            opensubtitles_hash(200_000, vec![0; 10], vec![0; HASH_CHUNK]),
            None
        );
    }

    #[test]
    fn the_hash_wraps_around() {
        let ones = vec![0xff; HASH_CHUNK];
        // 8192 words of u64::MAX in each half: -8192 each, wrapping, plus the size.
        let expected = 131_072u64.wrapping_sub(2 * 8192);
        assert_eq!(
            opensubtitles_hash(131_072, ones.clone(), ones),
            Some(format!("{expected:016x}"))
        );
    }

    #[test]
    fn a_movie_is_looked_up_by_hash_then_imdb_id_with_parameters_in_order() {
        let (api, seen) = stub(recordings);
        let found = client(api)
            .search(SubtitleQuery {
                file_hash: Some("8E245D9679D31E12".to_owned()),
                imdb_id: Some("tt0133093".to_owned()),
                languages: languages(&["es", "EN", "xx-12", "es"]),
                ..SubtitleQuery::default()
            })
            .unwrap();
        let seen = seen.lock().unwrap();
        assert_eq!(seen.len(), 2);
        assert!(
            seen[0]
                .starts_with("GET /api/v1/subtitles?languages=en,es&moviehash=8e245d9679d31e12 ")
        );
        assert!(seen[1].starts_with("GET /api/v1/subtitles?imdb_id=133093&languages=en,es "));
        assert!(seen[0].contains(&format!("api-key: {KEY}")));
        assert!(seen[0].contains("user-agent: MediaPlayer v"));
        // The recorded hash hits belong to other titles, so only the IMDb ones are left.
        assert!(found.iter().all(|h| !h.hash_match));
        assert_eq!(found[0].language, "es");
        assert_eq!(found[0].file_id, 12_672_925);
        let english: Vec<u64> = found
            .iter()
            .filter(|h| h.language == "en")
            .map(|h| h.download_count)
            .collect();
        assert_eq!(english, [431, 331, 201]);
    }

    #[test]
    fn hash_matches_come_first_when_no_imdb_id_rules_them_out() {
        let (api, _) = stub(recordings);
        let found = client(api)
            .search(SubtitleQuery {
                file_hash: Some("8e245d9679d31e12".to_owned()),
                languages: languages(&["en"]),
                ..SubtitleQuery::default()
            })
            .unwrap();
        assert_eq!(found.len(), 3);
        assert!(found.iter().all(|h| h.hash_match));
        assert_eq!(found[0].file_id, 3_166_793);
        assert_eq!(found[0].release, "Vikings.S02E01.HDTV.x264-EXCELLENCE");
        assert!(found[0].hearing_impaired);
    }

    #[test]
    fn an_episode_is_looked_up_by_its_shows_imdb_id() {
        let (api, seen) = stub(recordings);
        let found = client(api)
            .search(SubtitleQuery {
                imdb_id: Some("tt0436992".to_owned()),
                season: Some(1),
                episode: Some(1),
                languages: languages(&["en"]),
                ..SubtitleQuery::default()
            })
            .unwrap();
        assert!(seen.lock().unwrap()[0].starts_with(
            "GET /api/v1/subtitles?episode_number=1&languages=en&parent_imdb_id=436992&season_number=1 "
        ));
        assert_eq!(found.len(), 3);
        assert_eq!(found[0].download_count, 11_801);
    }

    #[test]
    fn the_title_is_searched_only_when_nothing_else_finds_a_subtitle() {
        let (api, seen) = stub(recordings);
        let found = client(api)
            .search(SubtitleQuery {
                imdb_id: Some("tt999".to_owned()),
                title: Some("  Sintel ".to_owned()),
                year: Some(2010),
                ..SubtitleQuery::default()
            })
            .unwrap();
        let seen = seen.lock().unwrap();
        assert_eq!(seen.len(), 2);
        assert!(seen[1].starts_with("GET /api/v1/subtitles?query=sintel&year=2010 "));
        assert_eq!(found.len(), 2);
    }

    #[test]
    fn a_query_without_anything_to_search_by_is_refused() {
        let found = client("http://127.0.0.1:9/api/v1".to_owned()).search(SubtitleQuery {
            file_hash: Some("not a hash".to_owned()),
            imdb_id: Some("nm123".to_owned()),
            title: Some("   ".to_owned()),
            ..SubtitleQuery::default()
        });
        assert!(matches!(found, Err(SubtitleError::Refused { .. })));
    }

    #[test]
    fn a_download_saves_the_file_and_reports_the_quota() {
        let dir = tempfile::tempdir().unwrap();
        let dest = dir.path().join("subs").join("65509.en.srt");
        let (api, seen) = stub(recordings);
        let done = client(api)
            .download(65_509, dest.to_string_lossy().into_owned())
            .unwrap();
        assert_eq!(done.remaining, 98);
        assert_eq!(done.reset_time.as_deref(), Some("22 hours and 11 minutes"));
        assert_eq!(
            std::fs::read_to_string(&dest).unwrap(),
            recorded("subtitle")
        );
        let seen = seen.lock().unwrap();
        assert!(seen[0].starts_with("POST /api/v1/download "));
        assert!(seen[0].ends_with(r#"{"file_id":65509}"#));
        // The link carries its own token; the key stays with the API.
        assert!(seen[1].starts_with("GET /download/TOKEN/subfile/sintel_en.srt "));
        assert!(!seen[1].to_lowercase().contains("api-key"));
    }

    #[test]
    fn an_exhausted_quota_says_when_it_resets() {
        let dir = tempfile::tempdir().unwrap();
        let dest = dir.path().join("x.srt");
        let (api, _) = stub(|_| (406, recorded("download_quota").to_owned()));
        let why = client(api)
            .download(65_509, dest.to_string_lossy().into_owned())
            .unwrap_err();
        assert_eq!(
            why,
            SubtitleError::QuotaExhausted {
                reason: "Today's subtitle downloads are used up. More in 07 hours and 23 minutes."
                    .to_owned(),
                reset_time: Some("07 hours and 23 minutes".to_owned()),
            }
        );
        assert!(!dest.exists());
    }

    #[test]
    fn an_answer_without_a_link_and_nothing_remaining_is_the_quota() {
        let (api, _) = stub(|_| (200, r#"{"remaining":0,"reset_time":"1 hour"}"#.to_owned()));
        let why = client(api)
            .download(1, "unused.srt".to_owned())
            .unwrap_err();
        assert!(matches!(why, SubtitleError::QuotaExhausted { .. }), "{why}");
    }

    #[test]
    fn a_plain_http_link_is_refused_outside_tests() {
        let strict = OpenSubtitles::build(API.to_owned(), KEY, SPACING, TIMEOUT, false).unwrap();
        assert!(strict.check_link("http://example.com/a.srt").is_none());
        let plain = url::Url::parse("http://example.com/a.srt").unwrap();
        assert!(!safe_scheme(&plain, false));
        assert!(safe_scheme(&plain, true));
        assert!(strict.check_link("file:///etc/passwd").is_none());
        assert!(
            strict
                .check_link("https://www.opensubtitles.com/download/x/a.srt")
                .is_some()
        );
    }

    #[test]
    fn a_search_answered_406_is_a_failure_not_the_quota() {
        let (api, _) = stub(|_| (406, recorded("download_quota").to_owned()));
        let why = client(api)
            .search(SubtitleQuery {
                title: Some("x".to_owned()),
                ..SubtitleQuery::default()
            })
            .unwrap_err();
        assert!(matches!(why, SubtitleError::Failed { .. }), "{why}");
    }

    #[test]
    fn a_download_is_asked_for_once_when_the_server_falters() {
        let (api, seen) = stub(|_| (503, "{}".to_owned()));
        let why = client(api)
            .download(1, "unused.srt".to_owned())
            .unwrap_err();
        assert!(matches!(why, SubtitleError::Failed { .. }), "{why}");
        assert_eq!(seen.lock().unwrap().len(), 1);
    }

    #[test]
    fn a_rate_limited_download_is_asked_for_again() {
        let (api, seen) = stub(|_| (429, "{}".to_owned()));
        client(api)
            .download(1, "unused.srt".to_owned())
            .unwrap_err();
        assert_eq!(seen.lock().unwrap().len(), 1 + RETRIES as usize);
    }

    #[test]
    fn hits_with_a_language_that_isnt_a_code_are_dropped() {
        let body = r#"{"data":[
            {"attributes":{"language":"../../files/x","files":[{"file_id":1}]}},
            {"attributes":{"language":"EN","files":[{"file_id":2}]}}
        ]}"#;
        let found = hits(parse(body.as_bytes()).unwrap(), None);
        assert_eq!(found.len(), 1);
        assert_eq!((found[0].file_id, found[0].language.as_str()), (2, "en"));
    }

    #[test]
    fn a_refused_key_says_so() {
        let (api, _) = stub(|_| (401, "{}".to_owned()));
        let why = client(api)
            .search(SubtitleQuery {
                title: Some("x".to_owned()),
                ..SubtitleQuery::default()
            })
            .unwrap_err();
        assert!(matches!(why, SubtitleError::KeyRefused { .. }), "{why}");
    }

    #[test]
    fn keys_and_languages_are_checked() {
        assert!(OpenSubtitles::new(String::new()).is_err());
        assert!(OpenSubtitles::new("a key".to_owned()).is_err());
        assert_eq!(
            check_languages(&languages(&["PT-BR", "en", "e", "english", "en"])),
            ["pt-br", "en"]
        );
        assert_eq!(imdb_digits("tt0133093"), Some(133_093));
        assert_eq!(imdb_digits("tt"), None);
        assert_eq!(imdb_digits("tt12/3"), None);
    }
}
