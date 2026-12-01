//! Similar artists from the `ListenBrainz` labs API, keyed by `MusicBrainz` artist id.
//!
//! It is a labs endpoint, so the algorithm is pinned and answers are cached for a week.
//! Responses are untrusted: sizes are capped and every field is optional.

// UniFFI hands exported functions owned strings.
#![allow(clippy::needless_pass_by_value)]

use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime};

use serde_json::Value;

use crate::catalog::{CatalogError, check_id};
use crate::catalog_cache::DiskCache;

const API: &str = "https://labs.api.listenbrainz.org/similar-artists/json";
const ALGORITHM: &str =
    "session_based_days_7500_session_300_contribution_5_threshold_10_limit_100_filter_True_skip_30";
const USER_AGENT: &str = concat!("MediaPlayer/", env!("CARGO_PKG_VERSION"));
const MAX_RESPONSE_BYTES: usize = 4 * 1024 * 1024;
const SPACING: Duration = Duration::from_secs(1);
const FRESH: Duration = Duration::from_secs(7 * 24 * 60 * 60);

/// An artist `ListenBrainz` listeners often play next to another.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct SimilarArtist {
    /// `MusicBrainz` artist id.
    pub mbid: String,
    /// Display name.
    pub name: String,
    /// How strongly they go together; only the order within one answer means anything.
    pub score: f64,
}

fn failed(reason: &str) -> CatalogError {
    CatalogError::Failed {
        reason: reason.to_owned(),
    }
}

/// The artists in an answer, best first, without `mbid` itself. Older answers wrapped the
/// list in `[{"data": [...]}]`, so both shapes are read.
fn similar(body: &[u8], mbid: &str) -> Result<Vec<SimilarArtist>, CatalogError> {
    let value: Value = serde_json::from_slice(body)
        .map_err(|_| failed("The similar-artists service sent something unreadable."))?;
    let rows: Vec<&Value> = match &value {
        Value::Array(items) => items
            .iter()
            .flat_map(|item| match item.get("data") {
                Some(Value::Array(data)) => data.iter().collect(),
                _ => vec![item],
            })
            .collect(),
        _ => {
            return Err(failed(
                "The similar-artists service sent something unreadable.",
            ));
        }
    };
    let mut artists: Vec<SimilarArtist> = rows
        .into_iter()
        .filter_map(|row| {
            let id = row.get("artist_mbid")?.as_str()?;
            check_id(id).ok()?;
            Some(SimilarArtist {
                mbid: id.to_owned(),
                name: row.get("name")?.as_str()?.to_owned(),
                score: row.get("score").and_then(Value::as_f64).unwrap_or(0.0),
            })
        })
        .filter(|a| a.mbid != mbid)
        .collect();
    artists.sort_by(|a, b| b.score.total_cmp(&a.score));
    Ok(artists)
}

/// A `ListenBrainz` client that asks at most once a second.
#[derive(uniffi::Object)]
pub struct ListenBrainz {
    runtime: tokio::runtime::Runtime,
    client: reqwest::Client,
    api: String,
    last: tokio::sync::Mutex<Option<Instant>>,
    cache: Option<DiskCache>,
}

impl std::fmt::Debug for ListenBrainz {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ListenBrainz").finish_non_exhaustive()
    }
}

#[uniffi::export]
impl ListenBrainz {
    /// A client with its own small runtime, keeping answers under `cache_dir` when given.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Failed`] if the HTTP client can't start.
    #[uniffi::constructor]
    pub fn new(cache_dir: Option<String>) -> Result<Arc<Self>, CatalogError> {
        Self::build(API.to_owned(), cache_dir.map(PathBuf::from))
    }

    /// Artists similar to the one with `MusicBrainz` id `mbid`, most similar first.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Refused`] for a malformed id, [`CatalogError::Failed`] when the service
    /// doesn't answer or sends something unreadable.
    pub fn similar_artists(&self, mbid: String) -> Result<Vec<SimilarArtist>, CatalogError> {
        let id = check_id(&mbid)?;
        let url = url::Url::parse_with_params(
            &self.api,
            [("artist_mbids", id), ("algorithm", ALGORITHM)],
        )
        .map_err(|_| failed("bad similar-artists address"))?;
        let cached = self
            .cache
            .as_ref()
            .and_then(|c| c.get(url.as_str(), SystemTime::now()));
        if let Some(entry) = &cached
            && entry.age < FRESH
            && let Ok(artists) = similar(&entry.body, id)
        {
            return Ok(artists);
        }
        match self.runtime.block_on(self.fetch(url.clone())) {
            Ok(body) => {
                let artists = similar(&body, id)?;
                if let Some(cache) = &self.cache {
                    cache.put(url.as_str(), &body, SystemTime::now());
                }
                Ok(artists)
            }
            Err(e) => cached
                .and_then(|entry| similar(&entry.body, id).ok())
                .ok_or(e),
        }
    }
}

impl ListenBrainz {
    fn build(api: String, cache_dir: Option<PathBuf>) -> Result<Arc<Self>, CatalogError> {
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|_| failed("The similar-artists client didn't start."))?;
        let client = reqwest::Client::builder()
            .user_agent(USER_AGENT)
            .connect_timeout(Duration::from_secs(5))
            .timeout(Duration::from_secs(20))
            .build()
            .map_err(|_| failed("The similar-artists client didn't start."))?;
        Ok(Arc::new(Self {
            runtime,
            client,
            api,
            last: tokio::sync::Mutex::new(None),
            cache: cache_dir.map(DiskCache::new),
        }))
    }

    async fn fetch(&self, url: url::Url) -> Result<Vec<u8>, CatalogError> {
        let mut last = self.last.lock().await;
        if let Some(at) = *last {
            tokio::time::sleep(SPACING.saturating_sub(at.elapsed())).await;
        }
        *last = Some(Instant::now());
        let mut response = self
            .client
            .get(url)
            .send()
            .await
            .map_err(|_| failed("The similar-artists service didn't answer."))?;
        match response.status().as_u16() {
            200 => {}
            429 | 503 => return Err(failed("The similar-artists service is busy.")),
            _ => return Err(failed("The similar-artists service refused the request.")),
        }
        let mut body = Vec::new();
        while let Some(chunk) = response
            .chunk()
            .await
            .map_err(|_| failed("The similar-artists answer was cut off."))?
        {
            body.extend_from_slice(&chunk);
            if body.len() > MAX_RESPONSE_BYTES {
                return Err(failed("The similar-artists service sent too much."));
            }
        }
        Ok(body)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SEED: &str = "83d91898-7763-47d7-b03b-b92132375c47";
    const A: &str = "a74b1b7f-71a5-4011-9441-d0b5e4122711";
    const B: &str = "5b11f4ce-a62d-471e-81fc-a69a8278c7da";

    #[test]
    fn answers_list_artists_best_first() {
        let body = format!(
            r#"[
                {{"artist_mbid":"{B}","name":"Nirvana","comment":"","type":"Group","gender":null,"score":120,"reference_mbid":"{SEED}"}},
                {{"artist_mbid":"{A}","name":"Radiohead","comment":"UK band","type":"Group","gender":null,"score":890,"reference_mbid":"{SEED}"}}
            ]"#
        );
        let artists = similar(body.as_bytes(), SEED).unwrap();
        assert_eq!(artists.len(), 2);
        assert_eq!(artists[0].mbid, A);
        assert_eq!(artists[0].name, "Radiohead");
        assert!((artists[0].score - 890.0).abs() < f64::EPSILON);
        assert_eq!(artists[1].name, "Nirvana");
    }

    #[test]
    fn bad_rows_and_the_seed_are_left_out() {
        let body = format!(
            r#"[
                {{"artist_mbid":"../x","name":"Bad","score":5}},
                {{"artist_mbid":"{A}","score":5}},
                {{"artist_mbid":"{SEED}","name":"Seed","score":9}},
                {{"artist_mbid":"{B}","name":"No score"}}
            ]"#
        );
        let artists = similar(body.as_bytes(), SEED).unwrap();
        let names: Vec<&str> = artists.iter().map(|a| a.name.as_str()).collect();
        assert_eq!(names, ["No score"]);
    }

    #[test]
    fn the_older_wrapped_shape_is_read_too() {
        let body = format!(
            r#"[{{"type":"dataset","data":[{{"artist_mbid":"{A}","name":"Radiohead","score":3}}]}}]"#
        );
        assert_eq!(similar(body.as_bytes(), SEED).unwrap()[0].name, "Radiohead");
    }

    #[test]
    fn unreadable_answers_fail() {
        assert!(similar(b"{\"error\":\"x\"}", SEED).is_err());
        assert!(similar(b"not json", SEED).is_err());
        assert!(similar(b"[]", SEED).unwrap().is_empty());
    }

    #[test]
    fn ids_must_be_uuids() {
        let client = ListenBrainz::new(None).unwrap();
        assert!(client.similar_artists("../artist".to_owned()).is_err());
    }
}
