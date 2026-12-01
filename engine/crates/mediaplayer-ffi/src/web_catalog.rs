//! Fast music catalogs beside `MusicBrainz`: Deezer and the iTunes Search API. Both answer in
//! well under a second without a key, so the app searches them first.
//!
//! Ids are the services' own numbers; the app namespaces them. Responses are untrusted: sizes
//! are capped and every field is optional.

// UniFFI hands exported functions owned strings.
#![allow(clippy::needless_pass_by_value)]

use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime};

use serde::Deserialize;
use serde_json::Value;

use crate::catalog::{CatalogAlbum, CatalogAlbumDetail, CatalogArtist, CatalogError, CatalogTrack};
use crate::catalog_cache::DiskCache;

const USER_AGENT: &str = concat!("MediaPlayer/", env!("CARGO_PKG_VERSION"));
const MAX_RESPONSE_BYTES: usize = 4 * 1024 * 1024;
// How long a cached answer is used without asking again; an older one still serves when
// the service fails.
const SEARCH_FRESH: Duration = Duration::from_secs(24 * 60 * 60);
const ALBUMS_FRESH: Duration = Duration::from_secs(7 * 24 * 60 * 60);
const ALBUM_FRESH: Duration = Duration::from_secs(30 * 24 * 60 * 60);
const PHOTO_FRESH: Duration = Duration::from_secs(30 * 24 * 60 * 60);
// TheAudioDB's published free key; it needs no sign-up.
const THEAUDIODB: &str = "https://www.theaudiodb.com/api/v1/json/123";

/// Which service a [`WebCatalog`] asks.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum WebSource {
    /// `api.deezer.com`: 50 requests every 5 s.
    Deezer,
    /// `itunes.apple.com`: about 20 requests a minute.
    Itunes,
    /// `theaudiodb.com`, for artist photos by `MusicBrainz` id only: 30 requests a minute on
    /// the public key.
    TheAudioDb,
}

impl WebSource {
    fn spacing(self) -> Duration {
        match self {
            Self::Deezer => Duration::from_millis(120),
            Self::Itunes => Duration::from_secs(3),
            Self::TheAudioDb => Duration::from_secs(2),
        }
    }
}

fn not_a_catalog() -> CatalogError {
    refused("That isn't a catalog id.")
}

fn failed(reason: &str) -> CatalogError {
    CatalogError::Failed {
        reason: reason.to_owned(),
    }
}

fn refused(reason: &str) -> CatalogError {
    CatalogError::Refused {
        reason: reason.to_owned(),
    }
}

/// Both services number everything; anything else never reaches a URL.
fn check_id(id: &str) -> Result<&str, CatalogError> {
    if !id.is_empty() && id.len() <= 20 && id.bytes().all(|b| b.is_ascii_digit()) {
        Ok(id)
    } else {
        Err(refused("That isn't a catalog id."))
    }
}

fn check_query(query: &str) -> Result<&str, CatalogError> {
    let query = query.trim();
    if query.is_empty() || query.chars().count() > 200 || query.chars().any(char::is_control) {
        Err(refused("Type an artist's name."))
    } else {
        Ok(query)
    }
}

/// Drops a release note such as " (1989 Remastered)" or " - Remastered 2011": torrents name
/// files after the song, and the note keeps the matcher from finding them.
fn clean_title(title: &str) -> String {
    // A remix or a live take is another recording, so only notes about the same one go.
    let notes = ["remaster", "version", "mono", "stereo", "radio edit"];
    let mut title = title.trim();
    // Notes come last, so peel them off the end one at a time.
    while let Some(at) = [title.rfind(" ("), title.rfind(" ["), title.rfind(" - ")]
        .into_iter()
        .flatten()
        .max()
        .filter(|&at| at > 0 && notes.iter().any(|n| title[at..].to_lowercase().contains(n)))
    {
        title = title[..at].trim_end();
    }
    title.to_owned()
}

fn year(date: Option<&str>) -> Option<i32> {
    date.and_then(|d| d.get(..4)).and_then(|y| y.parse().ok())
}

/// Studio albums first, then EPs and singles, then the rest, each newest first. A title seen
/// twice, such as a clean and an explicit edition, is kept once.
fn ranked(albums: Vec<CatalogAlbum>) -> Vec<CatalogAlbum> {
    let mut seen = std::collections::HashSet::new();
    let mut albums: Vec<CatalogAlbum> = albums
        .into_iter()
        .filter(|a| seen.insert((a.title.to_lowercase(), a.kind.clone())))
        .collect();
    let rank = |kind: &str| match kind {
        "Album" => 0,
        "EP" | "Single" => 1,
        _ => 2,
    };
    albums.sort_by(|a, b| rank(&a.kind).cmp(&rank(&b.kind)).then(b.year.cmp(&a.year)));
    albums
}

// Deezer

#[derive(Deserialize)]
struct DzList<T> {
    #[serde(default = "Vec::new")]
    data: Vec<T>,
    error: Option<Value>,
}

#[derive(Deserialize)]
struct DzArtist {
    id: u64,
    name: String,
}

#[derive(Deserialize)]
struct DzAlbum {
    id: u64,
    title: String,
    release_date: Option<String>,
    record_type: Option<String>,
    cover_medium: Option<String>,
}

#[derive(Deserialize)]
struct DzAlbumDetail {
    id: u64,
    title: String,
    release_date: Option<String>,
    cover_medium: Option<String>,
    artist: Option<DzArtist>,
    error: Option<Value>,
}

#[derive(Deserialize)]
struct DzTrack {
    id: u64,
    title: String,
    title_short: Option<String>,
    duration: Option<u64>,
    track_position: Option<u32>,
    disk_number: Option<u32>,
    artist: Option<DzArtist>,
}

#[derive(Deserialize)]
struct DzArtistDetail {
    picture_medium: Option<String>,
    error: Option<Value>,
}

/// Deezer serves a blank placeholder, with no image hash in its path, for artists without one.
fn dz_photo(artist: DzArtistDetail) -> Option<String> {
    artist
        .picture_medium
        .filter(|u| u.starts_with("https://") && !u.contains("/artist//"))
}

fn dz_kind(record_type: Option<&str>) -> String {
    match record_type {
        Some("album") => "Album",
        Some("ep") => "EP",
        Some("single") => "Single",
        Some("compile") => "Compilation",
        _ => "Other",
    }
    .to_owned()
}

fn dz_albums(list: DzList<DzAlbum>) -> Vec<CatalogAlbum> {
    ranked(
        list.data
            .into_iter()
            .map(|a| CatalogAlbum {
                id: a.id.to_string(),
                year: year(a.release_date.as_deref()),
                kind: dz_kind(a.record_type.as_deref()),
                cover_url: a.cover_medium.unwrap_or_default(),
                title: a.title,
            })
            .collect(),
    )
}

fn dz_detail(album: DzAlbumDetail, tracks: DzList<DzTrack>) -> Option<CatalogAlbumDetail> {
    let artist_name = album
        .artist
        .as_ref()
        .map(|a| a.name.clone())
        .unwrap_or_default();
    let tracks: Vec<CatalogTrack> = tracks
        .data
        .into_iter()
        .enumerate()
        .map(|(i, t)| CatalogTrack {
            id: t.id.to_string(),
            title: clean_title(t.title_short.as_deref().unwrap_or(&t.title)),
            disc: t.disk_number.unwrap_or(1),
            number: t
                .track_position
                .unwrap_or(u32::try_from(i + 1).unwrap_or(1)),
            duration_ms: t.duration.map(|s| s * 1000),
            artist: t.artist.map_or_else(|| artist_name.clone(), |a| a.name),
        })
        .collect();
    if tracks.is_empty() {
        return None;
    }
    Some(CatalogAlbumDetail {
        id: album.id.to_string(),
        title: album.title,
        artist_id: album.artist.map(|a| a.id.to_string()),
        artist_name,
        year: year(album.release_date.as_deref()),
        cover_url: album.cover_medium.unwrap_or_default(),
        tracks,
    })
}

// iTunes

#[derive(Deserialize)]
struct ItList {
    #[serde(default)]
    results: Vec<ItItem>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ItItem {
    wrapper_type: Option<String>,
    kind: Option<String>,
    artist_id: Option<u64>,
    artist_name: Option<String>,
    primary_genre_name: Option<String>,
    collection_id: Option<u64>,
    collection_name: Option<String>,
    artwork_url100: Option<String>,
    release_date: Option<String>,
    track_id: Option<u64>,
    track_name: Option<String>,
    track_number: Option<u32>,
    disc_number: Option<u32>,
    track_time_millis: Option<u64>,
}

/// iTunes serves any square size by renaming the file.
fn it_cover(url: Option<&str>) -> String {
    url.map(|u| u.replace("100x100bb", "250x250bb"))
        .unwrap_or_default()
}

/// iTunes marks singles and EPs only in the title, as "Name - Single".
fn it_album(name: &str) -> (String, String) {
    for (suffix, kind) in [(" - Single", "Single"), (" - EP", "EP")] {
        if let Some(title) = name.strip_suffix(suffix) {
            return (title.to_owned(), kind.to_owned());
        }
    }
    (name.to_owned(), "Album".to_owned())
}

fn it_artists(list: ItList) -> Vec<CatalogArtist> {
    list.results
        .into_iter()
        .filter(|i| i.wrapper_type.as_deref() == Some("artist"))
        .filter_map(|i| {
            Some(CatalogArtist {
                id: i.artist_id?.to_string(),
                name: i.artist_name?,
                disambiguation: i.primary_genre_name,
                country: None,
            })
        })
        .collect()
}

fn it_albums(list: ItList) -> Vec<CatalogAlbum> {
    ranked(
        list.results
            .into_iter()
            .filter(|i| i.wrapper_type.as_deref() == Some("collection"))
            .filter_map(|i| {
                let (title, kind) = it_album(i.collection_name.as_deref()?);
                Some(CatalogAlbum {
                    id: i.collection_id?.to_string(),
                    title,
                    year: year(i.release_date.as_deref()),
                    kind,
                    cover_url: it_cover(i.artwork_url100.as_deref()),
                })
            })
            .collect(),
    )
}

fn it_detail(list: ItList) -> Option<CatalogAlbumDetail> {
    let mut items = list.results.into_iter();
    let album = items.find(|i| i.wrapper_type.as_deref() == Some("collection"))?;
    let artist_name = album.artist_name.clone().unwrap_or_default();
    let mut tracks: Vec<CatalogTrack> = items
        .filter(|i| i.wrapper_type.as_deref() == Some("track") && i.kind.as_deref() == Some("song"))
        .filter_map(|t| {
            Some(CatalogTrack {
                id: t.track_id?.to_string(),
                title: clean_title(&t.track_name?),
                disc: t.disc_number.unwrap_or(1),
                number: t.track_number?,
                duration_ms: t.track_time_millis,
                artist: t.artist_name.unwrap_or_else(|| artist_name.clone()),
            })
        })
        .collect();
    if tracks.is_empty() {
        return None;
    }
    tracks.sort_by_key(|t| (t.disc, t.number));
    Some(CatalogAlbumDetail {
        id: album.collection_id?.to_string(),
        title: it_album(album.collection_name.as_deref()?).0,
        artist_id: album.artist_id.map(|a| a.to_string()),
        artist_name,
        year: year(album.release_date.as_deref()),
        cover_url: it_cover(album.artwork_url100.as_deref()),
        tracks,
    })
}

// TheAudioDB

#[derive(Deserialize)]
struct AdbList {
    artists: Option<Vec<AdbArtist>>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct AdbArtist {
    str_artist_thumb: Option<String>,
}

/// The square artist thumb, in the smaller size `TheAudioDB` serves under `/small`.
fn adb_photo(list: AdbList) -> Option<String> {
    list.artists?
        .into_iter()
        .find_map(|a| a.str_artist_thumb.filter(|u| u.starts_with("https://")))
        .map(|u| format!("{u}/small"))
}

/// A Deezer, iTunes or `TheAudioDB` client that keeps to the service's rate limit.
#[derive(uniffi::Object)]
pub struct WebCatalog {
    source: WebSource,
    runtime: tokio::runtime::Runtime,
    client: reqwest::Client,
    last: tokio::sync::Mutex<Option<Instant>>,
    cache: Option<DiskCache>,
}

impl std::fmt::Debug for WebCatalog {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("WebCatalog")
            .field("source", &self.source)
            .finish_non_exhaustive()
    }
}

#[uniffi::export]
impl WebCatalog {
    /// A client for `source` with its own small runtime, keeping answers under `cache_dir`
    /// when given. It may be [`crate::Catalog`]'s directory: entries are keyed by URL.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Failed`] if the HTTP client can't start.
    #[uniffi::constructor]
    pub fn new(source: WebSource, cache_dir: Option<String>) -> Result<Arc<Self>, CatalogError> {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|_| failed("The catalog client didn't start."))?;
        let client = reqwest::Client::builder()
            .user_agent(USER_AGENT)
            .connect_timeout(Duration::from_secs(5))
            .timeout(Duration::from_secs(10))
            .build()
            .map_err(|_| failed("The catalog client didn't start."))?;
        Ok(Arc::new(Self {
            source,
            runtime,
            client,
            last: tokio::sync::Mutex::new(None),
            cache: cache_dir.map(|d| DiskCache::new(PathBuf::from(d))),
        }))
    }

    /// Artists whose name matches `query`, best match first.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Refused`] for an empty query, [`CatalogError::Failed`] when the service
    /// doesn't answer.
    pub fn search_artists(&self, query: String) -> Result<Vec<CatalogArtist>, CatalogError> {
        let query = check_query(&query)?;
        match self.source {
            WebSource::Deezer => {
                let list: DzList<DzArtist> = self.get(
                    "https://api.deezer.com/search/artist",
                    &[("q", query), ("limit", "25")],
                    SEARCH_FRESH,
                )?;
                dz_ok(list.error.as_ref())?;
                Ok(list
                    .data
                    .into_iter()
                    .map(|a| CatalogArtist {
                        id: a.id.to_string(),
                        name: a.name,
                        disambiguation: None,
                        country: None,
                    })
                    .collect())
            }
            WebSource::Itunes => Ok(it_artists(self.get(
                "https://itunes.apple.com/search",
                &[("term", query), ("entity", "musicArtist"), ("limit", "25")],
                SEARCH_FRESH,
            )?)),
            WebSource::TheAudioDb => Err(not_a_catalog()),
        }
    }

    /// The artist's albums, EPs and singles.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Refused`] for a malformed id, [`CatalogError::Failed`] when the service
    /// doesn't answer.
    pub fn artist_albums(&self, artist_id: String) -> Result<Vec<CatalogAlbum>, CatalogError> {
        let id = check_id(&artist_id)?;
        match self.source {
            WebSource::Deezer => {
                let list: DzList<DzAlbum> = self.get(
                    &format!("https://api.deezer.com/artist/{id}/albums"),
                    &[("limit", "200")],
                    ALBUMS_FRESH,
                )?;
                dz_ok(list.error.as_ref())?;
                Ok(dz_albums(list))
            }
            WebSource::Itunes => Ok(it_albums(self.get(
                "https://itunes.apple.com/lookup",
                &[("id", id), ("entity", "album"), ("limit", "200")],
                ALBUMS_FRESH,
            )?)),
            WebSource::TheAudioDb => Err(not_a_catalog()),
        }
    }

    /// An album with its tracks.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Refused`] for a malformed id, [`CatalogError::Failed`] when the service
    /// doesn't answer or lists no tracks.
    pub fn album(&self, album_id: String) -> Result<CatalogAlbumDetail, CatalogError> {
        let id = check_id(&album_id)?;
        let detail = match self.source {
            WebSource::Deezer => {
                let album: DzAlbumDetail = self.get(
                    &format!("https://api.deezer.com/album/{id}"),
                    &[],
                    ALBUM_FRESH,
                )?;
                dz_ok(album.error.as_ref())?;
                let tracks: DzList<DzTrack> = self.get(
                    &format!("https://api.deezer.com/album/{id}/tracks"),
                    &[("limit", "500")],
                    ALBUM_FRESH,
                )?;
                dz_ok(tracks.error.as_ref())?;
                dz_detail(album, tracks)
            }
            WebSource::Itunes => it_detail(self.get(
                "https://itunes.apple.com/lookup",
                &[("id", id), ("entity", "song"), ("limit", "500")],
                ALBUM_FRESH,
            )?),
            WebSource::TheAudioDb => return Err(not_a_catalog()),
        };
        detail.ok_or_else(|| failed("The catalog lists no tracks for this album."))
    }

    /// A photo of the artist, or `None` when the service has none. Deezer takes its own
    /// artist ids, `TheAudioDB` takes `MusicBrainz` ones, and iTunes has no artist photos.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Refused`] for a malformed id, [`CatalogError::Failed`] when the service
    /// doesn't answer.
    pub fn artist_photo(&self, artist_id: String) -> Result<Option<String>, CatalogError> {
        match self.source {
            WebSource::Deezer => {
                let id = check_id(&artist_id)?;
                let artist: DzArtistDetail = self.get(
                    &format!("https://api.deezer.com/artist/{id}"),
                    &[],
                    PHOTO_FRESH,
                )?;
                match dz_ok(artist.error.as_ref()) {
                    Ok(()) => Ok(dz_photo(artist)),
                    Err(_) if is_unknown(artist.error.as_ref()) => Ok(None),
                    Err(e) => Err(e),
                }
            }
            WebSource::Itunes => Ok(None),
            WebSource::TheAudioDb => {
                let id = crate::catalog::check_id(&artist_id)?;
                Ok(adb_photo(self.get(
                    &format!("{THEAUDIODB}/artist-mb.php"),
                    &[("i", id)],
                    PHOTO_FRESH,
                )?))
            }
        }
    }
}

fn is_unknown(error: Option<&Value>) -> bool {
    error.and_then(|e| e.get("code")).and_then(Value::as_u64) == Some(800)
}

/// Deezer answers 200 with an `error` object for unknown ids and quota overruns.
fn dz_ok(error: Option<&Value>) -> Result<(), CatalogError> {
    match error {
        None => Ok(()),
        Some(_) if is_unknown(error) => Err(failed("The catalog doesn't know that item.")),
        Some(_) => Err(failed("The music catalog is busy. Try again in a moment.")),
    }
}

async fn read_body(mut response: reqwest::Response) -> Result<Vec<u8>, CatalogError> {
    let mut body = Vec::new();
    while let Some(chunk) = response
        .chunk()
        .await
        .map_err(|_| failed("The music catalog's answer was cut off."))?
    {
        body.extend_from_slice(&chunk);
        if body.len() > MAX_RESPONSE_BYTES {
            return Err(failed("The music catalog sent too much."));
        }
    }
    Ok(body)
}

fn parse<T: serde::de::DeserializeOwned>(body: &[u8]) -> Result<T, CatalogError> {
    serde_json::from_slice(body).map_err(|_| failed("The music catalog sent something unreadable."))
}

/// Deezer's error objects come with status 200 and must not be kept.
fn keepable(body: &[u8]) -> bool {
    serde_json::from_slice::<Value>(body).is_ok_and(|v| v.get("error").is_none())
}

impl WebCatalog {
    /// A cached answer younger than `fresh_for` skips the network; an older one serves when
    /// the network fails.
    fn get<T: serde::de::DeserializeOwned>(
        &self,
        base: &str,
        params: &[(&str, &str)],
        fresh_for: Duration,
    ) -> Result<T, CatalogError> {
        let url = url::Url::parse_with_params(base, params.iter().copied())
            .map_err(|_| failed("bad catalog address"))?;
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
        match self.runtime.block_on(self.fetch(url.clone())) {
            Ok(body) => {
                let value = parse(&body)?;
                if let Some(cache) = &self.cache
                    && keepable(&body)
                {
                    cache.put(url.as_str(), &body, SystemTime::now());
                }
                Ok(value)
            }
            Err(e) => cached.and_then(|entry| parse(&entry.body).ok()).ok_or(e),
        }
    }

    async fn fetch(&self, url: url::Url) -> Result<Vec<u8>, CatalogError> {
        let mut last = self.last.lock().await;
        if let Some(at) = *last {
            tokio::time::sleep(self.source.spacing().saturating_sub(at.elapsed())).await;
        }
        *last = Some(Instant::now());
        let response = self
            .client
            .get(url)
            .send()
            .await
            .map_err(|_| failed("The music catalog didn't answer. Check the connection."))?;
        match response.status().as_u16() {
            200 => read_body(response).await,
            403 | 429 | 503 => Err(failed("The music catalog is busy. Try again in a moment.")),
            _ => Err(failed("The music catalog refused the request.")),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ids_must_be_numbers() {
        assert!(check_id("4938").is_ok());
        assert!(check_id("49a").is_err());
        assert!(check_id("../1").is_err());
        assert!(check_id("").is_err());
    }

    #[test]
    fn deezer_albums_rank_studio_first_and_drop_repeated_editions() {
        let list: DzList<DzAlbum> = serde_json::from_str(
            r#"{"data":[
                {"id":1,"title":"Hits","release_date":"2020-01-01","record_type":"compile"},
                {"id":2,"title":"Old","release_date":"1990-01-01","record_type":"album"},
                {"id":3,"title":"New","release_date":"2010-05-01","record_type":"album","cover_medium":"c"},
                {"id":4,"title":"new","release_date":"2010-05-01","record_type":"album"},
                {"id":5,"title":"Song","release_date":"2015-01-01","record_type":"single"}
            ]}"#,
        )
        .unwrap();
        let albums = dz_albums(list);
        let ids: Vec<&str> = albums.iter().map(|a| a.id.as_str()).collect();
        assert_eq!(ids, ["3", "2", "5", "1"]);
        assert_eq!(albums[0].cover_url, "c");
        assert_eq!(albums[3].kind, "Compilation");
    }

    #[test]
    fn deezer_album_numbers_tracks_and_converts_seconds() {
        let album: DzAlbumDetail = serde_json::from_str(
            r#"{"id":9,"title":"Discovery","release_date":"2001-03-07","artist":{"id":27,"name":"Daft Punk"}}"#,
        )
        .unwrap();
        let tracks: DzList<DzTrack> = serde_json::from_str(
            r#"{"data":[{"id":11,"title":"One More Time","duration":320,"track_position":1,"disk_number":1}]}"#,
        )
        .unwrap();
        let d = dz_detail(album, tracks).unwrap();
        assert_eq!(d.artist_id.as_deref(), Some("27"));
        assert_eq!(d.year, Some(2001));
        assert_eq!(d.tracks[0].duration_ms, Some(320_000));
        assert_eq!(d.tracks[0].artist, "Daft Punk");
    }

    #[test]
    fn deezer_error_objects_fail() {
        let list: DzList<DzArtist> =
            serde_json::from_str(r#"{"error":{"type":"DataException","code":800}}"#).unwrap();
        assert!(dz_ok(list.error.as_ref()).is_err());
    }

    #[test]
    fn itunes_marks_singles_by_title_and_sorts_tracks() {
        let albums = it_albums(
            serde_json::from_str(
                r#"{"results":[
                    {"wrapperType":"artist","artistId":1,"artistName":"A"},
                    {"wrapperType":"collection","collectionId":2,"collectionName":"Tema - Single","releaseDate":"2020-01-01T08:00:00Z","artworkUrl100":"https://x/100x100bb.jpg"},
                    {"wrapperType":"collection","collectionId":3,"collectionName":"Disco","releaseDate":"2009-03-05T08:00:00Z"}
                ]}"#,
            )
            .unwrap(),
        );
        assert_eq!(albums[0].title, "Disco");
        assert_eq!(albums[1].title, "Tema");
        assert_eq!(albums[1].kind, "Single");
        assert_eq!(albums[1].cover_url, "https://x/250x250bb.jpg");

        let detail = it_detail(
            serde_json::from_str(
                r#"{"results":[
                    {"wrapperType":"collection","collectionId":3,"collectionName":"Disco","artistId":1,"artistName":"A"},
                    {"wrapperType":"track","kind":"song","trackId":21,"trackName":"Two","trackNumber":2,"discNumber":1},
                    {"wrapperType":"track","kind":"song","trackId":20,"trackName":"One","trackNumber":1,"discNumber":1},
                    {"wrapperType":"track","kind":"music-video","trackId":22,"trackName":"Clip","trackNumber":3}
                ]}"#,
            )
            .unwrap(),
        )
        .unwrap();
        let titles: Vec<&str> = detail.tracks.iter().map(|t| t.title.as_str()).collect();
        assert_eq!(titles, ["One", "Two"]);
        assert_eq!(detail.artist_id.as_deref(), Some("1"));
    }

    #[test]
    fn deezer_photos_skip_the_blank_placeholder() {
        let photo = |json: &str| dz_photo(serde_json::from_str(json).unwrap());
        assert_eq!(
            photo(r#"{"picture_medium":"https://cdn/images/artist/ab12/250x250.jpg"}"#).as_deref(),
            Some("https://cdn/images/artist/ab12/250x250.jpg")
        );
        assert_eq!(
            photo(r#"{"picture_medium":"https://cdn/images/artist//250x250.jpg"}"#),
            None
        );
        assert_eq!(
            photo(r#"{"picture_medium":"http://cdn/images/artist/ab12/250x250.jpg"}"#),
            None
        );
        assert_eq!(photo("{}"), None);
    }

    #[test]
    fn theaudiodb_photos_take_the_small_thumb() {
        let photo = |json: &str| adb_photo(serde_json::from_str(json).unwrap());
        assert_eq!(
            photo(r#"{"artists":[{"strArtistThumb":"https://r2.theaudiodb.com/a/thumb/x.jpg"}]}"#)
                .as_deref(),
            Some("https://r2.theaudiodb.com/a/thumb/x.jpg/small")
        );
        assert_eq!(photo(r#"{"artists":[{"strArtistThumb":null}]}"#), None);
        assert_eq!(photo(r#"{"artists":null}"#), None);
    }

    #[test]
    fn theaudiodb_takes_musicbrainz_ids_only() {
        let catalog = WebCatalog::new(WebSource::TheAudioDb, None).unwrap();
        assert!(catalog.artist_photo("../x".to_owned()).is_err());
        assert!(catalog.search_artists("Queen".to_owned()).is_err());
    }

    #[test]
    fn deezer_errors_are_not_kept() {
        assert!(!keepable(br#"{"error":{"type":"Exception","code":4}}"#));
        assert!(keepable(br#"{"data":[]}"#));
        assert!(!keepable(b"not json"));
    }

    #[test]
    fn release_notes_leave_track_titles() {
        assert_eq!(clean_title("In The Mood (1989 Remastered)"), "In The Mood");
        assert_eq!(clean_title("Help! - Remastered 2009"), "Help!");
        assert_eq!(clean_title("Song [Mono Version]"), "Song");
        assert_eq!(clean_title("Song (Club Remix)"), "Song (Club Remix)");
        assert_eq!(clean_title("Pennsylvania 6-5000"), "Pennsylvania 6-5000");
        assert_eq!(
            clean_title("Él - versión acústica (Remasterizado)"),
            "Él - versión acústica"
        );
    }
}
