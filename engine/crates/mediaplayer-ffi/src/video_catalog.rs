//! The video catalog: movies and TV shows from TMDB, with posters from its image server.
//!
//! TMDB takes a v3 API key as a query parameter or a v4 read token as a bearer header.
//! [`TmdbCatalog`] tells them apart by shape and keeps either out of its disk cache, which is
//! keyed by the address without the key. Responses are untrusted: sizes are capped and every
//! field but the id is optional.

// UniFFI hands exported functions owned strings.
#![allow(clippy::needless_pass_by_value)]

use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime};

use serde::Deserialize;

use crate::catalog::CatalogError;
use crate::catalog_cache::DiskCache;

const API: &str = "https://api.themoviedb.org/3";
const IMAGES: &str = "https://image.tmdb.org/t/p";
const USER_AGENT: &str = concat!("MediaPlayer/", env!("CARGO_PKG_VERSION"));
const MAX_RESPONSE_BYTES: usize = 4 * 1024 * 1024;
// TMDB allows about 50 requests a second; a big first scan stays well under it.
const SPACING: Duration = Duration::from_millis(60);
const TIMEOUT: Duration = Duration::from_secs(15);
const RETRIES: u32 = 3;
// How long a cached answer is used without asking again; an older one still serves when
// TMDB fails.
const SEARCH_FRESH: Duration = Duration::from_secs(7 * 24 * 60 * 60);
const DETAIL_FRESH: Duration = Duration::from_secs(14 * 24 * 60 * 60);
const TRENDING_FRESH: Duration = Duration::from_secs(6 * 60 * 60);
const MAX_CAST: usize = 12;

/// A movie or a TV show.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum VideoKind {
    /// A film.
    Movie,
    /// A TV series.
    Show,
}

/// A movie or a show as searches and trending lists give it.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct VideoHit {
    /// TMDB id, unique within [`VideoHit::kind`].
    pub id: u64,
    /// Movie or show.
    pub kind: VideoKind,
    /// Title in English, else as released.
    pub title: String,
    /// Title as released.
    pub original_title: Option<String>,
    /// Year of release or first broadcast.
    pub year: Option<i32>,
    /// Plot summary.
    pub overview: Option<String>,
    /// Portrait poster, 342 px wide.
    pub poster_url: Option<String>,
    /// Landscape still, 780 px wide.
    pub backdrop_url: Option<String>,
}

/// An actor and their part.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct CastMember {
    /// The actor's name.
    pub name: String,
    /// The part they play.
    pub character: Option<String>,
    /// Portrait, 185 px wide.
    pub photo_url: Option<String>,
}

/// A movie's page.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct MovieDetail {
    /// TMDB movie id.
    pub id: u64,
    /// Title.
    pub title: String,
    /// Title as released.
    pub original_title: Option<String>,
    /// Year of release.
    pub year: Option<i32>,
    /// Plot summary.
    pub overview: Option<String>,
    /// Portrait poster.
    pub poster_url: Option<String>,
    /// Landscape still.
    pub backdrop_url: Option<String>,
    /// Running time in minutes.
    pub runtime_min: Option<u32>,
    /// Genre names.
    pub genres: Vec<String>,
    /// Billed cast, leads first.
    pub cast: Vec<CastMember>,
    /// The `IMDb` id, as `tt0133093`.
    pub imdb_id: Option<String>,
}

/// One season as a show's page lists it.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SeasonSummary {
    /// Season number; 0 holds specials.
    pub number: u32,
    /// Name, such as "Season 1" or "Specials".
    pub title: String,
    /// Episodes in the season.
    pub episode_count: u32,
    /// Year of first broadcast.
    pub year: Option<i32>,
    /// Plot summary.
    pub overview: Option<String>,
    /// Portrait poster.
    pub poster_url: Option<String>,
}

/// A show's page.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ShowDetail {
    /// TMDB show id.
    pub id: u64,
    /// Title.
    pub title: String,
    /// Title as broadcast.
    pub original_title: Option<String>,
    /// Year of first broadcast.
    pub year: Option<i32>,
    /// Plot summary.
    pub overview: Option<String>,
    /// Portrait poster.
    pub poster_url: Option<String>,
    /// Landscape still.
    pub backdrop_url: Option<String>,
    /// Genre names.
    pub genres: Vec<String>,
    /// Regular cast, leads first.
    pub cast: Vec<CastMember>,
    /// The `IMDb` id.
    pub imdb_id: Option<String>,
    /// Seasons in number order.
    pub seasons: Vec<SeasonSummary>,
}

/// An episode of a season.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct EpisodeDetail {
    /// TMDB episode id.
    pub id: u64,
    /// Season number.
    pub season: u32,
    /// Episode number within the season.
    pub number: u32,
    /// Title.
    pub title: String,
    /// Plot summary.
    pub overview: Option<String>,
    /// Landscape still, 300 px wide.
    pub still_url: Option<String>,
    /// Broadcast date, as `2005-03-26`.
    pub air_date: Option<String>,
    /// Running time in minutes.
    pub runtime_min: Option<u32>,
    /// Actors appearing in this episode only.
    pub guest_stars: Vec<CastMember>,
}

/// A season with its episodes.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SeasonDetail {
    /// TMDB season id.
    pub id: u64,
    /// Season number.
    pub number: u32,
    /// Name.
    pub title: String,
    /// Plot summary.
    pub overview: Option<String>,
    /// Portrait poster.
    pub poster_url: Option<String>,
    /// Episodes in number order.
    pub episodes: Vec<EpisodeDetail>,
}

/// Other catalogs' ids for the same movie or show, which subtitle services take.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ExternalIds {
    /// The `IMDb` id.
    pub imdb_id: Option<String>,
    /// `TheTVDB` id, for shows.
    pub tvdb_id: Option<u64>,
}

#[derive(Deserialize)]
struct Page<T> {
    #[serde(default = "Vec::new")]
    results: Vec<T>,
}

#[derive(Deserialize)]
struct HitJson {
    id: u64,
    title: Option<String>,
    name: Option<String>,
    original_title: Option<String>,
    original_name: Option<String>,
    release_date: Option<String>,
    first_air_date: Option<String>,
    overview: Option<String>,
    poster_path: Option<String>,
    backdrop_path: Option<String>,
}

#[derive(Deserialize)]
struct MultiJson {
    media_type: Option<String>,
    #[serde(flatten)]
    hit: HitJson,
}

#[derive(Deserialize)]
struct NamedJson {
    name: Option<String>,
}

#[derive(Deserialize)]
struct CastJson {
    name: Option<String>,
    character: Option<String>,
    profile_path: Option<String>,
}

#[derive(Deserialize)]
struct CreditsJson {
    #[serde(default)]
    cast: Vec<CastJson>,
}

#[derive(Deserialize)]
struct ExternalJson {
    imdb_id: Option<String>,
    tvdb_id: Option<u64>,
}

#[derive(Deserialize)]
struct MovieJson {
    #[serde(flatten)]
    hit: HitJson,
    runtime: Option<u32>,
    #[serde(default)]
    genres: Vec<NamedJson>,
    credits: Option<CreditsJson>,
    external_ids: Option<ExternalJson>,
}

#[derive(Deserialize)]
struct SeasonSummaryJson {
    season_number: Option<u32>,
    name: Option<String>,
    episode_count: Option<u32>,
    air_date: Option<String>,
    overview: Option<String>,
    poster_path: Option<String>,
}

#[derive(Deserialize)]
struct ShowJson {
    #[serde(flatten)]
    hit: HitJson,
    #[serde(default)]
    genres: Vec<NamedJson>,
    credits: Option<CreditsJson>,
    external_ids: Option<ExternalJson>,
    #[serde(default)]
    seasons: Vec<SeasonSummaryJson>,
}

#[derive(Deserialize)]
struct EpisodeJson {
    id: u64,
    season_number: Option<u32>,
    episode_number: Option<u32>,
    name: Option<String>,
    overview: Option<String>,
    still_path: Option<String>,
    air_date: Option<String>,
    runtime: Option<u32>,
    #[serde(default)]
    guest_stars: Vec<CastJson>,
}

#[derive(Deserialize)]
struct SeasonJson {
    id: u64,
    season_number: Option<u32>,
    name: Option<String>,
    overview: Option<String>,
    poster_path: Option<String>,
    #[serde(default)]
    episodes: Vec<EpisodeJson>,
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

fn bad_key(reason: &str) -> CatalogError {
    CatalogError::KeyRefused {
        reason: reason.to_owned(),
    }
}

fn year(date: Option<&str>) -> Option<i32> {
    date.and_then(|d| d.get(..4)).and_then(|y| y.parse().ok())
}

fn text(value: Option<String>) -> Option<String> {
    value.map(|v| v.trim().to_owned()).filter(|v| !v.is_empty())
}

/// An image address on TMDB's server. Paths come from responses, so only plain file names
/// such as `/abc123.jpg` pass.
fn image(size: &str, path: Option<&str>) -> Option<String> {
    let name = path?.strip_prefix('/')?;
    let plain = !name.is_empty()
        && name.len() <= 100
        && !name.starts_with('.')
        && name
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'));
    plain.then(|| format!("{IMAGES}/{size}/{name}"))
}

fn hit(json: HitJson, kind: VideoKind) -> Option<VideoHit> {
    let (title, original, date) = match kind {
        VideoKind::Movie => (json.title, json.original_title, json.release_date),
        VideoKind::Show => (json.name, json.original_name, json.first_air_date),
    };
    Some(VideoHit {
        id: json.id,
        kind,
        title: text(title)?,
        original_title: text(original),
        year: year(date.as_deref()),
        overview: text(json.overview),
        poster_url: image("w342", json.poster_path.as_deref()),
        backdrop_url: image("w780", json.backdrop_path.as_deref()),
    })
}

fn hits(page: Page<HitJson>, kind: VideoKind) -> Vec<VideoHit> {
    page.results
        .into_iter()
        .filter_map(|h| hit(h, kind))
        .collect()
}

/// Movies and shows from a mixed search, in TMDB's order; people and anything else are dropped.
fn multi_hits(page: Page<MultiJson>) -> Vec<VideoHit> {
    page.results
        .into_iter()
        .filter_map(|m| match m.media_type.as_deref() {
            Some("movie") => hit(m.hit, VideoKind::Movie),
            Some("tv") => hit(m.hit, VideoKind::Show),
            _ => None,
        })
        .collect()
}

fn cast(people: Vec<CastJson>) -> Vec<CastMember> {
    people
        .into_iter()
        .filter_map(|p| {
            Some(CastMember {
                name: text(p.name)?,
                character: text(p.character),
                photo_url: image("w185", p.profile_path.as_deref()),
            })
        })
        .take(MAX_CAST)
        .collect()
}

fn genres(list: Vec<NamedJson>) -> Vec<String> {
    list.into_iter().filter_map(|g| text(g.name)).collect()
}

/// `IMDb` ids are `tt` and digits; anything else is dropped.
fn imdb(id: Option<String>) -> Option<String> {
    id.filter(|i| {
        i.len() <= 16
            && i.starts_with("tt")
            && i.len() > 2
            && i[2..].bytes().all(|b| b.is_ascii_digit())
    })
}

fn movie_detail(json: MovieJson) -> Option<MovieDetail> {
    let found = hit(json.hit, VideoKind::Movie)?;
    Some(MovieDetail {
        id: found.id,
        title: found.title,
        original_title: found.original_title,
        year: found.year,
        overview: found.overview,
        poster_url: found.poster_url,
        backdrop_url: found.backdrop_url,
        runtime_min: json.runtime.filter(|m| *m > 0),
        genres: genres(json.genres),
        cast: cast(json.credits.map(|c| c.cast).unwrap_or_default()),
        imdb_id: imdb(json.external_ids.and_then(|e| e.imdb_id)),
    })
}

fn show_detail(json: ShowJson) -> Option<ShowDetail> {
    let found = hit(json.hit, VideoKind::Show)?;
    let mut seasons: Vec<SeasonSummary> = json
        .seasons
        .into_iter()
        .filter_map(|s| {
            let number = s.season_number?;
            Some(SeasonSummary {
                number,
                title: text(s.name).unwrap_or_else(|| format!("Season {number}")),
                episode_count: s.episode_count.unwrap_or(0),
                year: year(s.air_date.as_deref()),
                overview: text(s.overview),
                poster_url: image("w342", s.poster_path.as_deref()),
            })
        })
        .collect();
    seasons.sort_by_key(|s| s.number);
    Some(ShowDetail {
        id: found.id,
        title: found.title,
        original_title: found.original_title,
        year: found.year,
        overview: found.overview,
        poster_url: found.poster_url,
        backdrop_url: found.backdrop_url,
        genres: genres(json.genres),
        cast: cast(json.credits.map(|c| c.cast).unwrap_or_default()),
        imdb_id: imdb(json.external_ids.and_then(|e| e.imdb_id)),
        seasons,
    })
}

fn season_detail(json: SeasonJson, number: u32) -> SeasonDetail {
    let number = json.season_number.unwrap_or(number);
    let mut episodes: Vec<EpisodeDetail> = json
        .episodes
        .into_iter()
        .filter_map(|e| {
            let n = e.episode_number?;
            Some(EpisodeDetail {
                id: e.id,
                season: e.season_number.unwrap_or(number),
                number: n,
                title: text(e.name).unwrap_or_else(|| format!("Episode {n}")),
                overview: text(e.overview),
                still_url: image("w300", e.still_path.as_deref()),
                air_date: text(e.air_date),
                runtime_min: e.runtime.filter(|m| *m > 0),
                guest_stars: cast(e.guest_stars),
            })
        })
        .collect();
    episodes.sort_by_key(|e| e.number);
    SeasonDetail {
        id: json.id,
        number,
        title: text(json.name).unwrap_or_else(|| format!("Season {number}")),
        overview: text(json.overview),
        poster_url: image("w342", json.poster_path.as_deref()),
        episodes,
    }
}

fn check_id(id: u64) -> Result<String, CatalogError> {
    if id == 0 {
        Err(refused("That isn't a catalog id."))
    } else {
        Ok(id.to_string())
    }
}

/// Searches ignore case and spacing, so one cache entry serves every spelling.
fn check_query(query: &str) -> Result<String, CatalogError> {
    let query = query
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_lowercase();
    if query.is_empty() || query.chars().count() > 200 || query.chars().any(char::is_control) {
        Err(refused("Type a title."))
    } else {
        Ok(query)
    }
}

fn check_year(year: Option<i32>) -> Result<Option<String>, CatalogError> {
    match year {
        None => Ok(None),
        Some(y) if (1870..=2200).contains(&y) => Ok(Some(y.to_string())),
        Some(_) => Err(refused("That isn't a year.")),
    }
}

/// How requests prove who is asking.
enum Auth {
    /// A v3 API key, sent as the `api_key` parameter.
    Key(String),
    /// A v4 read access token, a JWT, sent as a bearer header.
    Bearer(String),
}

impl Auth {
    fn of(key: &str) -> Result<Self, CatalogError> {
        let key = key.trim();
        if key.is_empty() {
            return Err(bad_key("There's no TMDB key. Add one in Settings."));
        }
        if key.len() > 1024 || !key.bytes().all(|b| b.is_ascii_graphic()) {
            return Err(bad_key("That isn't a TMDB key."));
        }
        // A JWT is three base64url parts joined by dots; a v3 key is 32 hex digits.
        if key.split('.').count() == 3 {
            Ok(Self::Bearer(key.to_owned()))
        } else {
            Ok(Self::Key(key.to_owned()))
        }
    }
}

/// Why one request got no answer.
enum Miss {
    Busy(Option<Duration>),
    Slow,
    Unreachable,
    Final(CatalogError),
}

impl Miss {
    fn of(e: &reqwest::Error) -> Self {
        if e.is_connect() {
            Self::Unreachable
        } else if e.is_timeout() {
            Self::Slow
        } else {
            Self::Final(failed("The video catalog hung up. Try again in a moment."))
        }
    }

    fn into_error(self) -> CatalogError {
        match self {
            Self::Busy(_) => failed("The video catalog is busy. Try again in a moment."),
            Self::Slow => failed("The video catalog is too slow right now. Try again in a moment."),
            Self::Unreachable => failed("The video catalog didn't answer. Check the connection."),
            Self::Final(e) => e,
        }
    }
}

async fn read_body(mut response: reqwest::Response) -> Result<Vec<u8>, Miss> {
    let mut body = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|e| Miss::of(&e))? {
        body.extend_from_slice(&chunk);
        if body.len() > MAX_RESPONSE_BYTES {
            return Err(Miss::Final(failed("The video catalog sent too much.")));
        }
    }
    Ok(body)
}

fn parse<T: serde::de::DeserializeOwned>(body: &[u8]) -> Result<T, CatalogError> {
    serde_json::from_slice(body).map_err(|_| failed("The video catalog sent something unreadable."))
}

/// A TMDB client that keeps to its rate limit and caches answers on disk.
#[derive(uniffi::Object)]
pub struct TmdbCatalog {
    runtime: tokio::runtime::Runtime,
    client: reqwest::Client,
    api: String,
    auth: Auth,
    spacing: Duration,
    last: tokio::sync::Mutex<Option<Instant>>,
    /// Bumped by every search: a search holding an older number gives up its place.
    searches: tokio::sync::watch::Sender<u64>,
    cache: Option<DiskCache>,
}

impl std::fmt::Debug for TmdbCatalog {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("TmdbCatalog").finish_non_exhaustive()
    }
}

#[uniffi::export]
impl TmdbCatalog {
    /// A client asking with `api_key`, a v3 key or a v4 read token, keeping answers under
    /// `cache_dir` when given. It may share the music catalog's directory.
    ///
    /// # Errors
    ///
    /// [`CatalogError::KeyRefused`] for an empty or malformed key, [`CatalogError::Failed`] if
    /// the HTTP client can't start.
    #[uniffi::constructor]
    pub fn new(api_key: String, cache_dir: Option<String>) -> Result<Arc<Self>, CatalogError> {
        Self::build(
            API.to_owned(),
            &api_key,
            SPACING,
            TIMEOUT,
            cache_dir.map(PathBuf::from),
        )
    }

    /// Asks TMDB, skipping the cache, whether it takes the key.
    ///
    /// # Errors
    ///
    /// [`CatalogError::KeyRefused`] when it doesn't, [`CatalogError::Failed`] when TMDB
    /// doesn't answer.
    pub fn check_key(&self) -> Result<(), CatalogError> {
        let url = self.address("authentication", &[])?;
        self.runtime.block_on(self.fetch(&url)).map(|_| ())
    }

    /// Drops any search still queued or waiting for an answer.
    pub fn cancel_search(&self) {
        self.searches.send_modify(|g| *g += 1);
    }

    /// Movies matching `query`, released in `year` when given, best match first.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Refused`] for an empty query, [`CatalogError::Failed`] when TMDB
    /// doesn't answer, [`CatalogError::Superseded`] when a later search or
    /// [`TmdbCatalog::cancel_search`] replaced this one first.
    pub fn search_movies(
        &self,
        query: String,
        year: Option<i32>,
    ) -> Result<Vec<VideoHit>, CatalogError> {
        let mine = self.next_search();
        self.search(VideoKind::Movie, &query, year, Some(mine))
    }

    /// Shows matching `query`, first broadcast in `year` when given, best match first.
    ///
    /// # Errors
    ///
    /// As [`TmdbCatalog::search_movies`].
    pub fn search_shows(
        &self,
        query: String,
        year: Option<i32>,
    ) -> Result<Vec<VideoHit>, CatalogError> {
        let mine = self.next_search();
        self.search(VideoKind::Show, &query, year, Some(mine))
    }

    /// Movies and shows matching `query` in one request, best match first.
    ///
    /// # Errors
    ///
    /// As [`TmdbCatalog::search_movies`].
    pub fn search_videos(&self, query: String) -> Result<Vec<VideoHit>, CatalogError> {
        let mine = self.next_search();
        let query = check_query(&query)?;
        let params = [("query", query.as_str()), ("include_adult", "false")];
        let page: Page<MultiJson> = self.get("search/multi", &params, Some(mine), SEARCH_FRESH)?;
        Ok(multi_hits(page))
    }

    /// Like [`TmdbCatalog::search_movies`], for lookups in the background: it neither
    /// replaces the user's search nor is replaced by one.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Refused`] for an empty query, [`CatalogError::Failed`] when TMDB
    /// doesn't answer.
    pub fn lookup_movies(
        &self,
        query: String,
        year: Option<i32>,
    ) -> Result<Vec<VideoHit>, CatalogError> {
        self.search(VideoKind::Movie, &query, year, None)
    }

    /// Like [`TmdbCatalog::search_shows`], for lookups in the background.
    ///
    /// # Errors
    ///
    /// As [`TmdbCatalog::lookup_movies`].
    pub fn lookup_shows(
        &self,
        query: String,
        year: Option<i32>,
    ) -> Result<Vec<VideoHit>, CatalogError> {
        self.search(VideoKind::Show, &query, year, None)
    }

    /// A movie with its cast and `IMDb` id.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Refused`] for id 0, [`CatalogError::NotFound`] when TMDB doesn't know
    /// the movie, [`CatalogError::KeyRefused`] when it refuses the key, [`CatalogError::Failed`]
    /// when it doesn't answer.
    pub fn movie(&self, id: u64) -> Result<MovieDetail, CatalogError> {
        let id = check_id(id)?;
        let json: MovieJson = self.get(
            &format!("movie/{id}"),
            &[("append_to_response", "credits,external_ids")],
            None,
            DETAIL_FRESH,
        )?;
        movie_detail(json).ok_or_else(|| failed("The catalog has no title for this movie."))
    }

    /// A show with its seasons, cast and `IMDb` id.
    ///
    /// # Errors
    ///
    /// As [`TmdbCatalog::movie`].
    pub fn show(&self, id: u64) -> Result<ShowDetail, CatalogError> {
        let id = check_id(id)?;
        let json: ShowJson = self.get(
            &format!("tv/{id}"),
            &[("append_to_response", "credits,external_ids")],
            None,
            DETAIL_FRESH,
        )?;
        show_detail(json).ok_or_else(|| failed("The catalog has no title for this show."))
    }

    /// Season `number` of show `show_id`, with its episodes.
    ///
    /// # Errors
    ///
    /// As [`TmdbCatalog::movie`].
    pub fn season(&self, show_id: u64, number: u32) -> Result<SeasonDetail, CatalogError> {
        let id = check_id(show_id)?;
        let json: SeasonJson =
            self.get(&format!("tv/{id}/season/{number}"), &[], None, DETAIL_FRESH)?;
        Ok(season_detail(json, number))
    }

    /// This week's most watched movies or shows.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Failed`] when TMDB doesn't answer.
    pub fn trending(&self, kind: VideoKind) -> Result<Vec<VideoHit>, CatalogError> {
        let path = match kind {
            VideoKind::Movie => "trending/movie/week",
            VideoKind::Show => "trending/tv/week",
        };
        let page: Page<HitJson> = self.get(path, &[], None, TRENDING_FRESH)?;
        Ok(hits(page, kind))
    }

    /// The `IMDb` id, and `TheTVDB` id for a show.
    ///
    /// # Errors
    ///
    /// As [`TmdbCatalog::movie`].
    pub fn external_ids(&self, kind: VideoKind, id: u64) -> Result<ExternalIds, CatalogError> {
        let id = check_id(id)?;
        let path = match kind {
            VideoKind::Movie => format!("movie/{id}/external_ids"),
            VideoKind::Show => format!("tv/{id}/external_ids"),
        };
        let json: ExternalJson = self.get(&path, &[], None, DETAIL_FRESH)?;
        Ok(ExternalIds {
            imdb_id: imdb(json.imdb_id),
            tvdb_id: json.tvdb_id.filter(|i| *i > 0),
        })
    }
}

impl TmdbCatalog {
    fn build(
        api: String,
        api_key: &str,
        spacing: Duration,
        timeout: Duration,
        cache_dir: Option<PathBuf>,
    ) -> Result<Arc<Self>, CatalogError> {
        let auth = Auth::of(api_key)?;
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
            auth,
            spacing,
            last: tokio::sync::Mutex::new(None),
            searches: tokio::sync::watch::Sender::new(0),
            cache: cache_dir.map(DiskCache::new),
        }))
    }

    fn next_search(&self) -> u64 {
        let mut mine = 0;
        self.searches.send_modify(|g| {
            *g += 1;
            mine = *g;
        });
        mine
    }

    fn search(
        &self,
        kind: VideoKind,
        query: &str,
        year: Option<i32>,
        search: Option<u64>,
    ) -> Result<Vec<VideoHit>, CatalogError> {
        let query = check_query(query)?;
        let year = check_year(year)?;
        let (path, year_param) = match kind {
            VideoKind::Movie => ("search/movie", "year"),
            VideoKind::Show => ("search/tv", "first_air_date_year"),
        };
        let mut params = vec![("query", query.as_str()), ("include_adult", "false")];
        if let Some(y) = &year {
            params.push((year_param, y.as_str()));
        }
        let page: Page<HitJson> = self.get(path, &params, search, SEARCH_FRESH)?;
        Ok(hits(page, kind))
    }

    /// The request address without the key, which is also its cache key.
    fn address(&self, path: &str, params: &[(&str, &str)]) -> Result<url::Url, CatalogError> {
        url::Url::parse_with_params(&format!("{}/{path}", self.api), params.iter().copied())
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
        // A 429 means slow down: wait as TMDB asks, or longer each time, then give up.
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
                Err(Miss::Busy(after)) if busy < RETRIES => {
                    busy += 1;
                    wait = after.unwrap_or(wait * 4).min(Duration::from_secs(10));
                }
                Err(Miss::Slow | Miss::Unreachable) if !retried => retried = true,
                Err(miss) => return Err(miss.into_error()),
            }
        }
    }

    async fn attempt(&self, url: &url::Url) -> Result<Vec<u8>, Miss> {
        let request = match &self.auth {
            Auth::Key(key) => {
                let mut keyed = url.clone();
                keyed.query_pairs_mut().append_pair("api_key", key);
                self.client.get(keyed)
            }
            Auth::Bearer(token) => self.client.get(url.clone()).bearer_auth(token),
        };
        let response = request
            .header("Accept", "application/json")
            .send()
            .await
            .map_err(|e| Miss::of(&e))?;
        match response.status().as_u16() {
            200 => read_body(response).await,
            401 => Err(Miss::Final(bad_key(
                "TMDB refused the key. Check it in Settings.",
            ))),
            404 => Err(Miss::Final(CatalogError::NotFound {
                reason: "The catalog doesn't know that item.".to_owned(),
            })),
            429 => {
                let after = response
                    .headers()
                    .get("retry-after")
                    .and_then(|v| v.to_str().ok())
                    .and_then(|v| v.trim().parse::<u64>().ok())
                    .map(Duration::from_secs);
                Err(Miss::Busy(after))
            }
            502..=504 => Err(Miss::Busy(None)),
            _ => Err(Miss::Final(failed(
                "The video catalog refused the request.",
            ))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const V3: &str = "0123456789abcdef0123456789abcdef";
    const V4: &str = "eyJhbGciOiJIUzI1NiJ9.eyJhdWQiOiJ0ZXN0In0.c2lnbmF0dXJl";

    fn fixture(name: &str) -> &'static str {
        match name {
            "search_movie" => include_str!("../testdata/tmdb/search_movie.json"),
            "search_tv" => include_str!("../testdata/tmdb/search_tv.json"),
            "search_tv_year" => include_str!("../testdata/tmdb/search_tv_year.json"),
            "search_multi" => include_str!("../testdata/tmdb/search_multi.json"),
            "movie" => include_str!("../testdata/tmdb/movie.json"),
            "tv" => include_str!("../testdata/tmdb/tv.json"),
            "season" => include_str!("../testdata/tmdb/season.json"),
            "trending_movie" => include_str!("../testdata/tmdb/trending_movie.json"),
            "trending_tv" => include_str!("../testdata/tmdb/trending_tv.json"),
            "external_ids" => include_str!("../testdata/tmdb/external_ids.json"),
            "authentication" => include_str!("../testdata/tmdb/authentication.json"),
            _ => include_str!("../testdata/tmdb/not_found.json"),
        }
    }

    /// The recorded answer for a request line, with its status.
    fn answer(line: &str) -> (u16, &'static str) {
        let path = line.split_whitespace().nth(1).unwrap_or("");
        let (path, query) = path.split_once('?').unwrap_or((path, ""));
        let name = match path {
            "/3/search/movie" => "search_movie",
            "/3/search/tv" if query.contains("first_air_date_year") => "search_tv_year",
            "/3/search/tv" => "search_tv",
            "/3/search/multi" => "search_multi",
            "/3/movie/603" => "movie",
            "/3/movie/603/external_ids" => "external_ids",
            "/3/tv/57243" => "tv",
            "/3/tv/57243/season/1" => "season",
            "/3/trending/movie/week" => "trending_movie",
            "/3/trending/tv/week" => "trending_tv",
            "/3/authentication" => "authentication",
            _ => return (404, fixture("not_found")),
        };
        (200, fixture(name))
    }

    /// A local stand-in for TMDB answering with recorded responses. It logs each request's
    /// head and answers after `delay(line)`.
    fn stub(
        delay: impl Fn(&str) -> Duration + Send + Sync + 'static,
    ) -> (String, Arc<std::sync::Mutex<Vec<String>>>) {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let api = format!("http://{}/3", listener.local_addr().unwrap());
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
                    let head = String::from_utf8_lossy(&head).into_owned();
                    let line = head.lines().next().unwrap_or("").to_owned();
                    log.lock().unwrap().push(head);
                    std::thread::sleep(delay(&line));
                    let (status, body) = answer(&line);
                    let _ = write!(
                        stream,
                        "HTTP/1.1 {status} X\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                        body.len()
                    );
                });
            }
        });
        (api, seen)
    }

    fn quick(api: String, key: &str, dir: Option<PathBuf>) -> Arc<TmdbCatalog> {
        TmdbCatalog::build(
            api,
            key,
            Duration::from_millis(5),
            Duration::from_secs(5),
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
        format!("http://127.0.0.1:{port}/3")
    }

    #[test]
    fn a_movie_search_gives_titles_years_and_posters() {
        let (api, _) = stub(|_| Duration::ZERO);
        let hits = quick(api, V3, None)
            .lookup_movies("The  Matrix".to_owned(), Some(1999))
            .unwrap();
        let matrix = &hits[0];
        assert_eq!(matrix.id, 603);
        assert_eq!(matrix.kind, VideoKind::Movie);
        assert_eq!(matrix.title, "The Matrix");
        assert_eq!(matrix.year, Some(1999));
        assert!(
            matrix
                .poster_url
                .as_deref()
                .unwrap()
                .starts_with("https://image.tmdb.org/t/p/w342/")
        );
        assert!(matrix.overview.is_some());
    }

    #[test]
    fn a_show_search_tells_same_named_shows_apart_by_year() {
        let (api, _) = stub(|_| Duration::ZERO);
        let catalog = quick(api, V3, None);
        let all = catalog.lookup_shows("Doctor Who".to_owned(), None).unwrap();
        let years: Vec<(u64, Option<i32>)> = all.iter().map(|h| (h.id, h.year)).collect();
        assert!(years.contains(&(57243, Some(2005))));
        assert!(years.contains(&(121, Some(1963))));
        let dated = catalog
            .lookup_shows("Doctor Who".to_owned(), Some(2005))
            .unwrap();
        assert_eq!(dated[0].id, 57243);
    }

    #[test]
    fn a_mixed_search_keeps_movies_and_shows_in_order() {
        let (api, seen) = stub(|_| Duration::ZERO);
        let hits = quick(api, V3, None)
            .search_videos("breaking bad".to_owned())
            .unwrap();
        let found: Vec<(u64, VideoKind)> = hits.iter().map(|h| (h.id, h.kind)).collect();
        assert_eq!(
            found,
            [(1396, VideoKind::Show), (559_969, VideoKind::Movie)]
        );
        assert_eq!(hits[0].title, "Breaking Bad");
        assert_eq!(hits[0].year, Some(2008));
        assert_eq!(hits[1].year, Some(2019));
        assert!(seen.lock().unwrap()[0].contains("include_adult=false"));
    }

    #[test]
    fn a_movie_comes_with_cast_genres_and_its_imdb_id() {
        let (api, _) = stub(|_| Duration::ZERO);
        let movie = quick(api, V3, None).movie(603).unwrap();
        assert_eq!(movie.title, "The Matrix");
        assert_eq!(movie.runtime_min, Some(136));
        assert_eq!(movie.imdb_id.as_deref(), Some("tt0133093"));
        assert_eq!(movie.cast[0].name, "Keanu Reeves");
        assert_eq!(movie.cast[0].character.as_deref(), Some("Neo"));
        assert_eq!(movie.genres, ["Action", "Science Fiction"]);
        assert!(movie.backdrop_url.unwrap().contains("/w780/"));
    }

    #[test]
    fn a_show_lists_its_seasons_and_a_season_its_episodes() {
        let (api, _) = stub(|_| Duration::ZERO);
        let catalog = quick(api, V3, None);
        let show = catalog.show(57243).unwrap();
        assert_eq!(show.year, Some(2005));
        assert_eq!(show.seasons[0].number, 0);
        assert_eq!(show.seasons[1].number, 1);
        assert_eq!(show.seasons[1].episode_count, 13);
        assert!(show.imdb_id.is_some());
        let season = catalog.season(57243, 1).unwrap();
        assert_eq!(season.number, 1);
        assert_eq!(season.episodes[0].number, 1);
        assert_eq!(season.episodes[0].title, "Rose");
        assert!(
            season.episodes[0]
                .still_url
                .as_deref()
                .unwrap()
                .contains("/w300/")
        );
        assert_eq!(season.episodes[0].guest_stars.len(), 2);
    }

    #[test]
    fn trending_and_external_ids_answer() {
        let (api, _) = stub(|_| Duration::ZERO);
        let catalog = quick(api, V3, None);
        assert_eq!(catalog.trending(VideoKind::Movie).unwrap().len(), 2);
        let shows = catalog.trending(VideoKind::Show).unwrap();
        assert!(shows.iter().all(|h| h.kind == VideoKind::Show));
        let ids = catalog.external_ids(VideoKind::Movie, 603).unwrap();
        assert_eq!(ids.imdb_id.as_deref(), Some("tt0133093"));
    }

    #[test]
    fn an_unknown_item_fails() {
        let (api, _) = stub(|_| Duration::ZERO);
        assert!(matches!(
            quick(api, V3, None).movie(1),
            Err(CatalogError::NotFound { .. })
        ));
    }

    #[test]
    fn a_v3_key_goes_in_the_address_and_a_v4_token_in_a_header() {
        let (api, seen) = stub(|_| Duration::ZERO);
        quick(api.clone(), V3, None).movie(603).unwrap();
        quick(api, V4, None).show(57243).unwrap();
        let seen = seen.lock().unwrap();
        assert!(seen[0].contains(&format!("api_key={V3}")));
        assert!(!seen[0].to_lowercase().contains("authorization"));
        assert!(!seen[1].contains("api_key"));
        assert!(seen[1].contains(&format!("authorization: Bearer {V4}")));
    }

    #[test]
    fn the_key_stays_out_of_the_cache() {
        let dir = tempfile::tempdir().unwrap();
        let (api, seen) = stub(|_| Duration::ZERO);
        let catalog = quick(api, V3, Some(dir.path().to_owned()));
        catalog.movie(603).unwrap();
        catalog
            .lookup_movies("the matrix".to_owned(), Some(1999))
            .unwrap();
        catalog.movie(603).unwrap();
        assert_eq!(seen.lock().unwrap().len(), 2);
        for entry in std::fs::read_dir(dir.path()).unwrap() {
            let body = std::fs::read_to_string(entry.unwrap().path()).unwrap();
            assert!(!body.contains(V3));
            assert!(!body.contains("api_key"));
        }
    }

    #[test]
    fn an_expired_answer_serves_while_tmdb_is_unreachable() {
        let dir = tempfile::tempdir().unwrap();
        let catalog = quick(dead(), V3, Some(dir.path().to_owned()));
        let url = catalog
            .address(
                "movie/603",
                &[("append_to_response", "credits,external_ids")],
            )
            .unwrap();
        DiskCache::new(dir.path().to_owned()).put(
            url.as_str(),
            fixture("movie").as_bytes(),
            SystemTime::now() - 2 * DETAIL_FRESH,
        );
        assert_eq!(catalog.movie(603).unwrap().title, "The Matrix");
        let why = catalog.movie(604).unwrap_err();
        assert!(why.to_string().contains("Check the connection"), "{why}");
    }

    #[test]
    fn a_good_key_checks_out_past_the_cache() {
        let dir = tempfile::tempdir().unwrap();
        let (api, seen) = stub(|_| Duration::ZERO);
        let catalog = quick(api, V3, Some(dir.path().to_owned()));
        catalog.check_key().unwrap();
        catalog.check_key().unwrap();
        assert_eq!(seen.lock().unwrap().len(), 2);
    }

    #[test]
    fn keys_are_told_apart_by_shape() {
        assert!(matches!(Auth::of(V3), Ok(Auth::Key(_))));
        assert!(matches!(Auth::of(&format!(" {V4}\n")), Ok(Auth::Bearer(_))));
        assert!(matches!(
            Auth::of("  "),
            Err(CatalogError::KeyRefused { .. })
        ));
        assert!(matches!(
            Auth::of("a key"),
            Err(CatalogError::KeyRefused { .. })
        ));
        assert!(TmdbCatalog::new(String::new(), None).is_err());
    }

    #[test]
    fn queries_years_and_ids_are_checked() {
        let catalog = quick(dead(), V3, None);
        assert!(matches!(
            catalog.lookup_movies("  ".to_owned(), None),
            Err(CatalogError::Refused { .. })
        ));
        assert!(matches!(
            catalog.lookup_movies("x".to_owned(), Some(99)),
            Err(CatalogError::Refused { .. })
        ));
        assert!(matches!(
            catalog.movie(0),
            Err(CatalogError::Refused { .. })
        ));
    }

    #[test]
    fn image_paths_must_be_plain_file_names() {
        assert_eq!(
            image("w342", Some("/abc_1-2.jpg")).as_deref(),
            Some("https://image.tmdb.org/t/p/w342/abc_1-2.jpg")
        );
        assert_eq!(image("w342", Some("/../x.jpg")), None);
        assert_eq!(image("w342", Some("/a/b.jpg")), None);
        assert_eq!(image("w342", Some("abc.jpg")), None);
        assert_eq!(image("w342", Some("/")), None);
        assert_eq!(image("w342", None), None);
    }

    #[test]
    fn imdb_ids_must_look_like_imdb_ids() {
        assert_eq!(
            imdb(Some("tt0133093".to_owned())).as_deref(),
            Some("tt0133093")
        );
        assert_eq!(imdb(Some("tt".to_owned())), None);
        assert_eq!(imdb(Some("nm123".to_owned())), None);
        assert_eq!(imdb(Some("tt12/3".to_owned())), None);
    }

    #[test]
    fn a_newer_search_drops_one_in_flight_but_not_a_lookup() {
        let (api, _) = stub(|line| {
            if line.contains("slow") {
                Duration::from_millis(800)
            } else {
                Duration::ZERO
            }
        });
        let catalog = quick(api, V3, None);
        let stale = {
            let c = Arc::clone(&catalog);
            std::thread::spawn(move || c.search_movies("slow".to_owned(), None))
        };
        std::thread::sleep(Duration::from_millis(150));
        let lookup = {
            let c = Arc::clone(&catalog);
            std::thread::spawn(move || c.lookup_shows("doctor who".to_owned(), None))
        };
        std::thread::sleep(Duration::from_millis(50));
        let latest = catalog.search_movies("the matrix".to_owned(), None);
        assert_eq!(stale.join().unwrap(), Err(CatalogError::Superseded));
        assert!(latest.is_ok());
        assert!(lookup.join().unwrap().is_ok());
    }

    #[test]
    fn busy_answers_are_tried_again() {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let api = format!("http://{}/3", listener.local_addr().unwrap());
        std::thread::spawn(move || {
            for (i, stream) in listener.incoming().enumerate() {
                let mut stream = stream.unwrap();
                let mut head = [0; 2048];
                let _ = stream.read(&mut head);
                let (status, body) = if i == 0 {
                    (429, "{}")
                } else {
                    (200, fixture("movie"))
                };
                let _ = write!(
                    stream,
                    "HTTP/1.1 {status} X\r\nRetry-After: 0\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
            }
        });
        assert_eq!(
            quick(api, V3, None).movie(603).unwrap().imdb_id.as_deref(),
            Some("tt0133093")
        );
    }

    #[test]
    fn a_refused_key_says_so() {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let api = format!("http://{}/3", listener.local_addr().unwrap());
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let mut stream = stream.unwrap();
                let mut head = [0; 2048];
                let _ = stream.read(&mut head);
                let body = r#"{"success":false,"status_code":7}"#;
                let _ = write!(
                    stream,
                    "HTTP/1.1 401 X\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
            }
        });
        let catalog = quick(api, V3, None);
        let why = catalog.movie(603).unwrap_err();
        assert!(matches!(why, CatalogError::KeyRefused { .. }), "{why}");
        assert!(matches!(
            catalog.check_key(),
            Err(CatalogError::KeyRefused { .. })
        ));
    }
}
