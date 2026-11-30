//! The music catalog: artists, albums and tracks from `MusicBrainz`, covers from the Cover Art
//! Archive.
//!
//! `MusicBrainz` asks clients for at most one request a second and a descriptive user agent;
//! [`Catalog`] keeps to both. Responses are untrusted: sizes are capped and every field is
//! optional.

// UniFFI hands exported functions owned strings.
#![allow(clippy::needless_pass_by_value)]

use std::sync::Arc;
use std::time::{Duration, Instant};

use serde::Deserialize;

const API: &str = "https://musicbrainz.org/ws/2";
const COVERS: &str = "https://coverartarchive.org/release-group";
const USER_AGENT: &str = concat!("MediaPlayer/", env!("CARGO_PKG_VERSION"));
const MAX_RESPONSE_BYTES: usize = 4 * 1024 * 1024;
const SPACING: Duration = Duration::from_millis(1100);
const RETRIES: u32 = 3;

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
fn check_id(id: &str) -> Result<&str, CatalogError> {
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
    last: tokio::sync::Mutex<Option<Instant>>,
}

impl std::fmt::Debug for Catalog {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Catalog").finish_non_exhaustive()
    }
}

#[uniffi::export]
impl Catalog {
    /// A client with its own small runtime.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Failed`] if the HTTP client can't start.
    #[uniffi::constructor]
    pub fn new() -> Result<Arc<Self>, CatalogError> {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|_| failed("The catalog client didn't start."))?;
        let client = reqwest::Client::builder()
            .user_agent(USER_AGENT)
            .connect_timeout(Duration::from_secs(10))
            .timeout(Duration::from_secs(20))
            .build()
            .map_err(|_| failed("The catalog client didn't start."))?;
        Ok(Arc::new(Self {
            runtime,
            client,
            last: tokio::sync::Mutex::new(None),
        }))
    }

    /// Artists whose name matches `query`, best match first.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Refused`] for an empty query, [`CatalogError::Failed`] when the catalog
    /// doesn't answer.
    pub fn search_artists(&self, query: String) -> Result<Vec<CatalogArtist>, CatalogError> {
        let query = query.trim();
        if query.is_empty() || query.chars().count() > 200 || query.chars().any(char::is_control) {
            return Err(CatalogError::Refused {
                reason: "Type an artist's name.".to_owned(),
            });
        }
        let list: ArtistList = self.get("artist", &[("query", query), ("limit", "25")])?;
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
        )?;
        album_detail(id, list).ok_or_else(|| failed("The catalog lists no tracks for this album."))
    }
}

async fn read_json<T: serde::de::DeserializeOwned>(
    mut response: reqwest::Response,
) -> Result<T, CatalogError> {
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
    serde_json::from_slice(&body)
        .map_err(|_| failed("The music catalog sent something unreadable."))
}

impl Catalog {
    fn get<T: serde::de::DeserializeOwned>(
        &self,
        path: &str,
        params: &[(&str, &str)],
    ) -> Result<T, CatalogError> {
        self.runtime.block_on(async {
            let mut last = self.last.lock().await;
            let url = url::Url::parse_with_params(
                &format!("{API}/{path}"),
                params.iter().copied().chain([("fmt", "json")]),
            )
            .map_err(|_| failed("bad catalog address"))?;
            // A busy answer (503) means slow down: wait longer each time, then give up.
            let mut wait = SPACING;
            for attempt in 0..=RETRIES {
                if let Some(at) = *last {
                    tokio::time::sleep(wait.saturating_sub(at.elapsed())).await;
                }
                *last = Some(Instant::now());
                let response = self.client.get(url.clone()).send().await.map_err(|_| {
                    failed("The music catalog didn't answer. Check the connection.")
                })?;
                match response.status().as_u16() {
                    200 => return read_json(response).await,
                    503 if attempt < RETRIES => wait *= 2,
                    503 => return Err(failed("The music catalog is busy. Try again in a moment.")),
                    _ => return Err(failed("The music catalog refused the request.")),
                }
            }
            Err(failed("The music catalog is busy. Try again in a moment."))
        })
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
}
