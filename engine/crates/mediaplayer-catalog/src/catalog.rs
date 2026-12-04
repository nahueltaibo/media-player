//! The music catalog: artists, albums and tracks from `MusicBrainz`, covers from the Cover Art
//! Archive.
//!
//! `MusicBrainz` asks clients for at most one request a second and a descriptive user agent;
//! [`Catalog`] keeps to both. Responses are untrusted: sizes are capped and every field is
//! optional.

// UniFFI hands exported functions owned strings.
#![allow(clippy::needless_pass_by_value)]

use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime};

use serde::Deserialize;

use crate::catalog_cache::DiskCache;

const API: &str = "https://musicbrainz.org/ws/2";
const COVERS: &str = "https://coverartarchive.org/release-group";
const USER_AGENT: &str = concat!("MediaPlayer/", env!("CARGO_PKG_VERSION"));
const MAX_RESPONSE_BYTES: usize = 4 * 1024 * 1024;
const SPACING: Duration = Duration::from_millis(1100);
const RETRIES: u32 = 3;
const TIMEOUT: Duration = Duration::from_secs(45);
const DAY: Duration = Duration::from_secs(24 * 60 * 60);
// How long a cached answer is used without asking again; an older one still serves when
// the catalog fails.
const SEARCH_FRESH: Duration = DAY;
const ALBUMS_FRESH: Duration = Duration::from_secs(7 * 24 * 60 * 60);
const ALBUM_FRESH: Duration = Duration::from_secs(30 * 24 * 60 * 60);

/// Why a catalog call failed. Every message is safe to show.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error, uniffi::Error)]
pub enum CatalogError {
    /// The id or query isn't one the catalog accepts.
    #[error("{reason}")]
    Refused {
        /// A sentence the app can show.
        reason: String,
    },
    /// The catalog is unreachable, slow or sent something unreadable.
    #[error("{reason}")]
    Failed {
        /// A sentence the app can show.
        reason: String,
    },
    /// A newer search replaced this one before it was answered; nothing to show.
    #[error("A newer search replaced this one.")]
    Superseded,
    /// The catalog doesn't know the item; asking again won't help.
    #[error("{reason}")]
    NotFound {
        /// A sentence the app can show.
        reason: String,
    },
    /// The service refused the key, or there is none.
    #[error("{reason}")]
    KeyRefused {
        /// A sentence the app can show.
        reason: String,
    },
}

fn failed(reason: &str) -> CatalogError {
    CatalogError::Failed {
        reason: reason.to_owned(),
    }
}

/// An artist.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct CatalogArtist {
    /// `MusicBrainz` artist id.
    pub id: String,
    /// Display name.
    pub name: String,
    /// What tells two artists of the same name apart, such as "UK rock band".
    pub disambiguation: Option<String>,
    /// ISO country code.
    pub country: Option<String>,
}

/// An album, EP or single: a `MusicBrainz` release group.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct CatalogAlbum {
    /// `MusicBrainz` release group id.
    pub id: String,
    /// Title.
    pub title: String,
    /// Year of first release.
    pub year: Option<i32>,
    /// `Album`, `EP` or `Single`.
    pub kind: String,
    /// Front cover, 250 px; absent covers answer 404.
    pub cover_url: String,
}

/// A track of an album.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct CatalogTrack {
    /// `MusicBrainz` recording id.
    pub id: String,
    /// Title.
    pub title: String,
    /// Disc number, from 1.
    pub disc: u32,
    /// Track number on its disc, from 1.
    pub number: u32,
    /// Length.
    pub duration_ms: Option<u64>,
    /// The track's credited artist.
    pub artist: String,
}

/// An album with its tracks.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct CatalogAlbumDetail {
    /// `MusicBrainz` release group id.
    pub id: String,
    /// Title.
    pub title: String,
    /// The first credited artist's id.
    pub artist_id: Option<String>,
    /// The credited artists as printed.
    pub artist_name: String,
    /// Year of the release the tracks come from.
    pub year: Option<i32>,
    /// Front cover, 250 px.
    pub cover_url: String,
    /// Tracks in disc and track order.
    pub tracks: Vec<CatalogTrack>,
}

#[derive(Deserialize)]
struct ArtistList {
    #[serde(default)]
    artists: Vec<ArtistJson>,
}

#[derive(Deserialize)]
struct ArtistJson {
    id: String,
    name: String,
    disambiguation: Option<String>,
    country: Option<String>,
}

#[derive(Deserialize)]
struct GroupList {
    #[serde(default, rename = "release-groups")]
    groups: Vec<GroupJson>,
}

#[derive(Deserialize)]
struct GroupJson {
    id: String,
    title: String,
    #[serde(rename = "first-release-date")]
    first_release: Option<String>,
    #[serde(rename = "primary-type")]
    primary: Option<String>,
    #[serde(default, rename = "secondary-types")]
    secondary: Vec<String>,
}

#[derive(Deserialize)]
struct ReleaseList {
    #[serde(default)]
    releases: Vec<ReleaseJson>,
}

#[derive(Deserialize)]
struct ReleaseJson {
    title: String,
    date: Option<String>,
    #[serde(default)]
    media: Vec<MediumJson>,
    #[serde(default, rename = "artist-credit")]
    credit: Vec<CreditJson>,
}

#[derive(Deserialize)]
struct MediumJson {
    position: Option<u32>,
    #[serde(default)]
    tracks: Vec<TrackJson>,
}

#[derive(Deserialize)]
struct TrackJson {
    position: Option<u32>,
    title: String,
    length: Option<u64>,
    recording: Option<RecordingJson>,
    #[serde(default, rename = "artist-credit")]
    credit: Vec<CreditJson>,
}

#[derive(Deserialize)]
struct RecordingJson {
    id: String,
}

#[derive(Deserialize)]
struct CreditJson {
    name: String,
    joinphrase: Option<String>,
    artist: Option<CreditArtistJson>,
}

#[derive(Deserialize)]
struct CreditArtistJson {
    id: String,
}

fn credited(credit: &[CreditJson]) -> String {
    let mut name = String::new();
    for c in credit {
        name.push_str(&c.name);
        name.push_str(c.joinphrase.as_deref().unwrap_or(""));
    }
    name.trim().to_owned()
}

fn year(date: Option<&str>) -> Option<i32> {
    date.and_then(|d| d.get(..4)).and_then(|y| y.parse().ok())
}

/// `MusicBrainz` ids are UUIDs; anything else never reaches a URL.
pub(crate) fn check_id(id: &str) -> Result<&str, CatalogError> {
    let ok = id.len() == 36
        && id.chars().enumerate().all(|(i, c)| {
            if matches!(i, 8 | 13 | 18 | 23) {
                c == '-'
            } else {
                c.is_ascii_hexdigit()
            }
        });
    if ok {
        Ok(id)
    } else {
        Err(CatalogError::Refused {
            reason: "That isn't a catalog id.".to_owned(),
        })
    }
}

fn cover(group: &str) -> String {
    format!("{COVERS}/{group}/front-250")
}

/// Studio albums first, then EPs and singles, then compilations, live albums and the rest,
/// each newest first.
fn albums(groups: Vec<GroupJson>) -> Vec<CatalogAlbum> {
    let mut ranked: Vec<(u8, CatalogAlbum)> = groups
        .into_iter()
        .map(|g| {
            let kind = g.primary.unwrap_or_else(|| "Other".to_owned());
            let rank = match (kind.as_str(), g.secondary.is_empty()) {
                ("Album", true) => 0,
                ("EP" | "Single", true) => 1,
                _ => 2,
            };
            (
                rank,
                CatalogAlbum {
                    cover_url: cover(&g.id),
                    year: year(g.first_release.as_deref()),
                    id: g.id,
                    title: g.title,
                    kind,
                },
            )
        })
        .collect();
    ranked.sort_by(|(ra, a), (rb, b)| ra.cmp(rb).then(b.year.cmp(&a.year)));
    ranked.into_iter().map(|(_, a)| a).collect()
}

/// The release a group's tracks come from: the earliest dated official one.
fn album_detail(group: &str, list: ReleaseList) -> Option<CatalogAlbumDetail> {
    let release = list
        .releases
        .into_iter()
        .filter(|r| r.media.iter().any(|m| !m.tracks.is_empty()))
        .min_by_key(|r| (r.date.is_none(), r.date.clone()))?;
    let artist_name = credited(&release.credit);
    let mut tracks = Vec::new();
    for (m, medium) in release.media.iter().enumerate() {
        let disc = medium.position.unwrap_or(u32::try_from(m + 1).unwrap_or(1));
        for (t, track) in medium.tracks.iter().enumerate() {
            let Some(recording) = &track.recording else {
                continue;
            };
            let artist = if track.credit.is_empty() {
                artist_name.clone()
            } else {
                credited(&track.credit)
            };
            tracks.push(CatalogTrack {
                id: recording.id.clone(),
                title: track.title.clone(),
                disc,
                number: track.position.unwrap_or(u32::try_from(t + 1).unwrap_or(1)),
                duration_ms: track.length,
                artist,
            });
        }
    }
    Some(CatalogAlbumDetail {
        id: group.to_owned(),
        title: release.title,
        artist_id: release
            .credit
            .first()
            .and_then(|c| c.artist.as_ref())
            .map(|a| a.id.clone()),
        artist_name,
        year: year(release.date.as_deref()),
        cover_url: cover(group),
        tracks,
    })
}

/// A `MusicBrainz` client that keeps to its rate limit.
#[derive(uniffi::Object)]
pub struct Catalog {
    runtime: tokio::runtime::Runtime,
    client: reqwest::Client,
    api: String,
    spacing: Duration,
    last: tokio::sync::Mutex<Option<Instant>>,
    /// Bumped by every search: a search holding an older number gives up its place.
    searches: tokio::sync::watch::Sender<u64>,
    cache: Option<DiskCache>,
}

impl std::fmt::Debug for Catalog {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Catalog").finish_non_exhaustive()
    }
}

#[uniffi::export]
impl Catalog {
    /// A client with its own small runtime, keeping answers under `cache_dir` when given.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Failed`] if the HTTP client can't start.
    #[uniffi::constructor]
    pub fn new(cache_dir: Option<String>) -> Result<Arc<Self>, CatalogError> {
        Self::build(
            API.to_owned(),
            SPACING,
            TIMEOUT,
            cache_dir.map(PathBuf::from),
        )
    }

    /// Drops any search still queued or waiting for an answer.
    pub fn cancel_search(&self) {
        self.searches.send_modify(|g| *g += 1);
    }

    /// Artists whose name matches `query`, best match first.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Refused`] for an empty query, [`CatalogError::Failed`] when the catalog
    /// doesn't answer, [`CatalogError::Superseded`] when a later search or
    /// [`Catalog::cancel_search`] replaced this one first.
    pub fn search_artists(&self, query: String) -> Result<Vec<CatalogArtist>, CatalogError> {
        let mut mine = 0;
        self.searches.send_modify(|g| {
            *g += 1;
            mine = *g;
        });
        self.artists(&query, Some(mine))
    }

    /// Like [`Catalog::search_artists`], for lookups in the background: it neither replaces
    /// the user's search nor is replaced by one.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Refused`] for an empty query, [`CatalogError::Failed`] when the catalog
    /// doesn't answer.
    pub fn lookup_artists(&self, query: String) -> Result<Vec<CatalogArtist>, CatalogError> {
        self.artists(&query, None)
    }

    /// The artist's albums, EPs and singles.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Refused`] for a malformed id, [`CatalogError::Failed`] when the catalog
    /// doesn't answer.
    pub fn artist_albums(&self, artist_id: String) -> Result<Vec<CatalogAlbum>, CatalogError> {
        let id = check_id(&artist_id)?;
        let list: GroupList = self.get(
            "release-group",
            &[
                ("artist", id),
                ("type", "album|ep|single"),
                ("limit", "100"),
            ],
            None,
            ALBUMS_FRESH,
        )?;
        Ok(albums(list.groups))
    }

    /// An album's tracks, from its earliest official release.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Refused`] for a malformed id, [`CatalogError::Failed`] when the catalog
    /// doesn't answer or the album has no tracks.
    pub fn album(&self, album_id: String) -> Result<CatalogAlbumDetail, CatalogError> {
        let id = check_id(&album_id)?;
        let list: ReleaseList = self.get(
            "release",
            &[
                ("release-group", id),
                ("inc", "recordings artist-credits"),
                ("status", "official"),
                ("limit", "25"),
            ],
            None,
            ALBUM_FRESH,
        )?;
        album_detail(id, list).ok_or_else(|| failed("The catalog lists no tracks for this album."))
    }
}

/// Why one request got no answer.
enum Miss {
    Busy,
    Slow,
    Unreachable,
    Dropped,
    Final(CatalogError),
}

impl Miss {
    fn of(e: &reqwest::Error) -> Self {
        // A connect timeout means no route to the catalog, not a slow catalog.
        if e.is_connect() {
            Self::Unreachable
        } else if e.is_timeout() {
            Self::Slow
        } else {
            Self::Dropped
        }
    }

    fn into_error(self) -> CatalogError {
        match self {
            Self::Busy => failed("The music catalog is busy. Try again in a moment."),
            Self::Slow => failed("The music catalog is too slow right now. Try again in a moment."),
            Self::Unreachable => failed("The music catalog didn't answer. Check the connection."),
            Self::Dropped => failed("The music catalog hung up. Try again in a moment."),
            Self::Final(e) => e,
        }
    }
}

async fn read_body(mut response: reqwest::Response) -> Result<Vec<u8>, Miss> {
    let mut body = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|e| Miss::of(&e))? {
        body.extend_from_slice(&chunk);
        if body.len() > MAX_RESPONSE_BYTES {
            return Err(Miss::Final(failed("The music catalog sent too much.")));
        }
    }
    Ok(body)
}

fn parse<T: serde::de::DeserializeOwned>(body: &[u8]) -> Result<T, CatalogError> {
    serde_json::from_slice(body).map_err(|_| failed("The music catalog sent something unreadable."))
}

impl Catalog {
    fn build(
        api: String,
        spacing: Duration,
        timeout: Duration,
        cache_dir: Option<PathBuf>,
    ) -> Result<Arc<Self>, CatalogError> {
        if let Some(dir) = cache_dir.clone() {
            std::thread::spawn(move || DiskCache::prune(&dir, SystemTime::now()));
        }
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|_| failed("The catalog client didn't start."))?;
        let client = reqwest::Client::builder()
            .user_agent(USER_AGENT)
            .connect_timeout((timeout / 2).min(Duration::from_secs(10)))
            .timeout(timeout)
            .build()
            .map_err(|_| failed("The catalog client didn't start."))?;
        Ok(Arc::new(Self {
            runtime,
            client,
            api,
            spacing,
            last: tokio::sync::Mutex::new(None),
            searches: tokio::sync::watch::Sender::new(0),
            cache: cache_dir.map(DiskCache::new),
        }))
    }

    fn artists(
        &self,
        query: &str,
        search: Option<u64>,
    ) -> Result<Vec<CatalogArtist>, CatalogError> {
        // Searches ignore case and spacing, so one cache entry serves every spelling.
        let query = query
            .split_whitespace()
            .collect::<Vec<_>>()
            .join(" ")
            .to_lowercase();
        let query = query.as_str();
        if query.is_empty() || query.chars().count() > 200 || query.chars().any(char::is_control) {
            return Err(CatalogError::Refused {
                reason: "Type an artist's name.".to_owned(),
            });
        }
        let list: ArtistList = self.get(
            "artist",
            &[("query", query), ("limit", "25")],
            search,
            SEARCH_FRESH,
        )?;
        Ok(list
            .artists
            .into_iter()
            .map(|a| CatalogArtist {
                id: a.id,
                name: a.name,
                disambiguation: a.disambiguation.filter(|d| !d.is_empty()),
                country: a.country,
            })
            .collect())
    }

    fn address(&self, path: &str, params: &[(&str, &str)]) -> Result<url::Url, CatalogError> {
        url::Url::parse_with_params(
            &format!("{}/{path}", self.api),
            params.iter().copied().chain([("fmt", "json")]),
        )
        .map_err(|_| failed("bad catalog address"))
    }

    /// A cached answer younger than `fresh_for` skips the network; an older one serves when
    /// the network fails. A search passes its number so a newer search drops it, queued or in
    /// flight.
    fn get<T: serde::de::DeserializeOwned>(
        &self,
        path: &str,
        params: &[(&str, &str)],
        search: Option<u64>,
        fresh_for: Duration,
    ) -> Result<T, CatalogError> {
        let url = self.address(path, params)?;
        let cached = self
            .cache
            .as_ref()
            .and_then(|c| c.get(url.as_str(), SystemTime::now()));
        if let Some(entry) = &cached
            && entry.age < fresh_for
            && let Ok(value) = parse(&entry.body)
        {
            return Ok(value);
        }
        let answer = self.runtime.block_on(async {
            let fetch = self.fetch(&url);
            let Some(mine) = search else {
                return fetch.await;
            };
            let mut newer = self.searches.subscribe();
            tokio::select! {
                biased;
                _ = newer.wait_for(|g| *g != mine) => Err(CatalogError::Superseded),
                answer = fetch => answer,
            }
        });
        match answer {
            Ok(body) => {
                let value = parse(&body)?;
                if let Some(cache) = &self.cache {
                    cache.put(url.as_str(), &body, SystemTime::now());
                }
                Ok(value)
            }
            Err(e @ CatalogError::Failed { .. }) => {
                cached.and_then(|entry| parse(&entry.body).ok()).ok_or(e)
            }
            Err(e) => Err(e),
        }
    }

    async fn fetch(&self, url: &url::Url) -> Result<Vec<u8>, CatalogError> {
        let mut last = self.last.lock().await;
        // A busy answer (503) means slow down: wait longer each time, then give up.
        let mut wait = self.spacing;
        let mut busy = 0;
        let mut retried = false;
        loop {
            if let Some(at) = *last {
                tokio::time::sleep(wait.saturating_sub(at.elapsed())).await;
            }
            *last = Some(Instant::now());
            match self.attempt(url).await {
                Ok(body) => return Ok(body),
                Err(Miss::Busy) if busy < RETRIES => {
                    busy += 1;
                    wait *= 2;
                }
                // MusicBrainz often answers a second try that the first one timed out on.
                Err(Miss::Slow | Miss::Unreachable | Miss::Dropped) if !retried => retried = true,
                Err(miss) => return Err(miss.into_error()),
            }
        }
    }

    async fn attempt(&self, url: &url::Url) -> Result<Vec<u8>, Miss> {
        let response = self
            .client
            .get(url.clone())
            .send()
            .await
            .map_err(|e| Miss::of(&e))?;
        match response.status().as_u16() {
            200 => read_body(response).await,
            503 => Err(Miss::Busy),
            _ => Err(Miss::Final(failed(
                "The music catalog refused the request.",
            ))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ids_must_be_uuids() {
        assert!(check_id("83d91898-7763-47d7-b03b-b92132375c47").is_ok());
        assert!(check_id("83d91898-7763-47d7-b03b-b92132375c4/").is_err());
        assert!(check_id("../artist").is_err());
    }

    #[test]
    fn studio_albums_come_first_newest_first() {
        let group = |id: &str, date: &str, primary: &str, secondary: &[&str]| GroupJson {
            id: id.to_owned(),
            title: id.to_owned(),
            first_release: Some(date.to_owned()),
            primary: Some(primary.to_owned()),
            secondary: secondary.iter().map(|s| (*s).to_owned()).collect(),
        };
        let ranked = albums(vec![
            group("live", "2001", "Album", &["Live"]),
            group("old", "1973-03-01", "Album", &[]),
            group("single", "1999", "Single", &[]),
            group("new", "1979", "Album", &[]),
        ]);
        let ids: Vec<&str> = ranked.iter().map(|a| a.id.as_str()).collect();
        assert_eq!(ids, ["new", "old", "single", "live"]);
        assert_eq!(ranked[1].year, Some(1973));
    }

    #[test]
    fn album_takes_the_earliest_release_and_numbers_tracks() {
        let json = r#"{"releases":[
            {"title":"Later","date":"2011","media":[{"position":1,"tracks":[
                {"position":1,"title":"A","recording":{"id":"r1"}}]}],
             "artist-credit":[{"name":"X","artist":{"id":"a1"}}]},
            {"title":"First","date":"1973-03-01","media":[{"position":1,"tracks":[
                {"position":1,"title":"Speak to Me","length":67000,"recording":{"id":"r1"}},
                {"position":2,"title":"Breathe","recording":{"id":"r2"}}]}],
             "artist-credit":[{"name":"Pink Floyd","joinphrase":"","artist":{"id":"a1"}}]}
        ]}"#;
        let detail = album_detail("g", serde_json::from_str(json).unwrap()).unwrap();
        assert_eq!(detail.title, "First");
        assert_eq!(detail.artist_name, "Pink Floyd");
        assert_eq!(detail.year, Some(1973));
        assert_eq!(detail.tracks.len(), 2);
        assert_eq!(detail.tracks[0].duration_ms, Some(67000));
        assert_eq!(detail.tracks[1].number, 2);
        assert_eq!(detail.tracks[1].artist, "Pink Floyd");
    }

    /// A local stand-in for `MusicBrainz` that logs each request line and answers after
    /// `delay(index, line)`.
    fn stub(
        delay: impl Fn(usize, &str) -> Duration + Send + Sync + 'static,
    ) -> (String, Arc<std::sync::Mutex<Vec<String>>>) {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let api = format!("http://{}/ws/2", listener.local_addr().unwrap());
        let seen = Arc::new(std::sync::Mutex::new(Vec::new()));
        let log = Arc::clone(&seen);
        let delay = Arc::new(delay);
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let mut stream = stream.unwrap();
                let log = Arc::clone(&log);
                let delay = Arc::clone(&delay);
                std::thread::spawn(move || {
                    let mut head = Vec::new();
                    let mut byte = [0];
                    while !head.ends_with(b"\r\n\r\n") && stream.read(&mut byte).unwrap_or(0) == 1 {
                        head.push(byte[0]);
                    }
                    let line = String::from_utf8_lossy(&head)
                        .lines()
                        .next()
                        .unwrap_or("")
                        .to_owned();
                    let index = {
                        let mut log = log.lock().unwrap();
                        log.push(line.clone());
                        log.len() - 1
                    };
                    std::thread::sleep(delay(index, &line));
                    let body = r#"{"artists":[],"release-groups":[]}"#;
                    let _ = write!(
                        stream,
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                        body.len()
                    );
                });
            }
        });
        (api, seen)
    }

    fn slow(line: &str, delay: Duration) -> Duration {
        if line.contains("slow") {
            delay
        } else {
            Duration::ZERO
        }
    }

    fn quick(api: String) -> Arc<Catalog> {
        cached(api, None)
    }

    fn cached(api: String, dir: Option<PathBuf>) -> Arc<Catalog> {
        Catalog::build(
            api,
            Duration::from_millis(10),
            Duration::from_millis(300),
            dir,
        )
        .unwrap()
    }

    fn dead() -> String {
        let port = std::net::TcpListener::bind("127.0.0.1:0")
            .unwrap()
            .local_addr()
            .unwrap()
            .port();
        format!("http://127.0.0.1:{port}/ws/2")
    }

    #[test]
    fn a_fresh_cached_answer_skips_the_network() {
        let dir = tempfile::tempdir().unwrap();
        let (api, seen) = stub(|_, _| Duration::ZERO);
        let catalog = cached(api, Some(dir.path().to_owned()));
        assert!(catalog.search_artists("Ricardo  Arjona".to_owned()).is_ok());
        assert!(catalog.search_artists("ricardo arjona".to_owned()).is_ok());
        assert!(catalog.artist_albums(ARTIST.to_owned()).is_ok());
        assert!(catalog.artist_albums(ARTIST.to_owned()).is_ok());
        assert_eq!(seen.lock().unwrap().len(), 2);
    }

    #[test]
    fn an_expired_answer_serves_while_the_catalog_is_down() {
        let dir = tempfile::tempdir().unwrap();
        let catalog = cached(dead(), Some(dir.path().to_owned()));
        let url = catalog
            .address(
                "release-group",
                &[
                    ("artist", ARTIST),
                    ("type", "album|ep|single"),
                    ("limit", "100"),
                ],
            )
            .unwrap();
        let body = br#"{"release-groups":[{"id":"g","title":"Pies Descalzos"}]}"#;
        let old = SystemTime::now() - 3 * ALBUMS_FRESH;
        DiskCache::new(dir.path().to_owned()).put(url.as_str(), body, old);
        let albums = catalog.artist_albums(ARTIST.to_owned()).unwrap();
        assert_eq!(albums[0].title, "Pies Descalzos");
    }

    #[test]
    fn an_expired_answer_is_fetched_again() {
        let dir = tempfile::tempdir().unwrap();
        let (api, seen) = stub(|_, _| Duration::ZERO);
        let catalog = cached(api, Some(dir.path().to_owned()));
        let url = catalog
            .address("artist", &[("query", "arjona"), ("limit", "25")])
            .unwrap();
        let old = SystemTime::now() - 2 * SEARCH_FRESH;
        DiskCache::new(dir.path().to_owned()).put(url.as_str(), br#"{"artists":[]}"#, old);
        assert!(catalog.search_artists("arjona".to_owned()).is_ok());
        assert_eq!(seen.lock().unwrap().len(), 1);
    }

    fn reason(result: Result<Vec<CatalogArtist>, CatalogError>) -> String {
        match result {
            Err(CatalogError::Failed { reason }) => reason,
            other => panic!("expected a failure, got {other:?}"),
        }
    }

    #[test]
    fn a_dropped_connection_is_tried_once_more() {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let api = format!("http://{}/ws/2", listener.local_addr().unwrap());
        std::thread::spawn(move || {
            for (i, stream) in listener.incoming().enumerate() {
                let mut stream = stream.unwrap();
                let mut head = [0; 1024];
                let _ = stream.read(&mut head);
                // The first connection hangs up without an answer, as a loaded MusicBrainz does.
                if i > 0 {
                    let body = r#"{"artists":[]}"#;
                    let _ = write!(
                        stream,
                        "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                        body.len()
                    );
                }
            }
        });
        assert!(quick(api).search_artists("arjona".to_owned()).is_ok());
    }

    #[test]
    fn a_timed_out_request_is_tried_once_more() {
        let (api, seen) = stub(|i, _| {
            if i == 0 {
                Duration::from_secs(2)
            } else {
                Duration::ZERO
            }
        });
        assert!(quick(api).search_artists("arjona".to_owned()).is_ok());
        assert_eq!(seen.lock().unwrap().len(), 2);
    }

    #[test]
    fn two_timeouts_say_the_catalog_is_slow() {
        let (api, seen) = stub(|_, _| Duration::from_secs(2));
        let why = reason(quick(api).search_artists("arjona".to_owned()));
        assert!(why.contains("too slow"), "{why}");
        assert_eq!(seen.lock().unwrap().len(), 2);
    }

    #[test]
    fn an_unreachable_catalog_says_check_the_connection() {
        let catalog = quick(dead());
        let why = reason(catalog.search_artists("arjona".to_owned()));
        assert!(why.contains("Check the connection"), "{why}");
    }

    const ARTIST: &str = "83d91898-7763-47d7-b03b-b92132375c47";

    fn sent(seen: &std::sync::Mutex<Vec<String>>, needle: &str) -> bool {
        seen.lock().unwrap().iter().any(|l| l.contains(needle))
    }

    #[test]
    fn a_queued_search_is_dropped_unsent_when_a_newer_one_arrives() {
        let (api, seen) = stub(|_, line| slow(line, Duration::from_millis(600)));
        let catalog = Catalog::build(api, Duration::from_millis(10), TIMEOUT, None).unwrap();
        // Holds the queue: the artist id stands in for a slow artist page.
        let busy = {
            let c = Arc::clone(&catalog);
            std::thread::spawn(move || c.get::<GroupList>("slow", &[("artist", ARTIST)], None, DAY))
        };
        std::thread::sleep(Duration::from_millis(100));
        let stale = {
            let c = Arc::clone(&catalog);
            std::thread::spawn(move || c.search_artists("ricardo".to_owned()))
        };
        std::thread::sleep(Duration::from_millis(100));
        let latest = catalog.search_artists("ricardo arjona".to_owned());
        assert!(busy.join().unwrap().is_ok());
        assert_eq!(stale.join().unwrap(), Err(CatalogError::Superseded));
        assert!(latest.is_ok());
        assert!(!sent(&seen, "query=ricardo&"));
        assert!(sent(&seen, "query=ricardo+arjona"));
    }

    #[test]
    fn a_lookup_leaves_the_search_in_flight_alone() {
        let (api, seen) = stub(|_, line| slow(line, Duration::from_millis(400)));
        let catalog = Catalog::build(api, Duration::from_millis(10), TIMEOUT, None).unwrap();
        let search = {
            let c = Arc::clone(&catalog);
            std::thread::spawn(move || c.search_artists("slow".to_owned()))
        };
        std::thread::sleep(Duration::from_millis(100));
        assert!(catalog.lookup_artists("soda stereo".to_owned()).is_ok());
        assert!(search.join().unwrap().is_ok());
        assert!(sent(&seen, "query=soda+stereo"));
    }

    #[test]
    fn a_newer_search_ends_one_in_flight_and_frees_the_queue() {
        let (api, _) = stub(|_, line| slow(line, Duration::from_secs(10)));
        let catalog = Catalog::build(api, Duration::from_millis(10), TIMEOUT, None).unwrap();
        let started = Instant::now();
        let stale = {
            let c = Arc::clone(&catalog);
            std::thread::spawn(move || c.search_artists("slow".to_owned()))
        };
        std::thread::sleep(Duration::from_millis(100));
        let page = {
            let c = Arc::clone(&catalog);
            std::thread::spawn(move || c.artist_albums(ARTIST.to_owned()))
        };
        std::thread::sleep(Duration::from_millis(100));
        catalog.cancel_search();
        assert_eq!(stale.join().unwrap(), Err(CatalogError::Superseded));
        assert!(page.join().unwrap().is_ok());
        assert!(started.elapsed() < Duration::from_secs(5));
    }
}
