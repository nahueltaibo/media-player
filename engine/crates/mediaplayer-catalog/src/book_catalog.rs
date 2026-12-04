//! The book catalog: works from Open Library, with covers from its cover server.
//!
//! Open Library needs no key, but asks clients to name themselves and go easy on it, so
//! [`OpenLibrary`] sends its own user agent and spaces its requests. Answers are kept on disk
//! as the other catalogs keep theirs. Responses are untrusted: sizes are capped and every field
//! but the work key is optional.

// UniFFI hands exported functions owned strings.
#![allow(clippy::needless_pass_by_value)]

use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime};

use serde::Deserialize;

use crate::catalog::CatalogError;
use crate::catalog_cache::DiskCache;

const API: &str = "https://openlibrary.org";
const COVERS: &str = "https://covers.openlibrary.org/b/id";
const USER_AGENT: &str = concat!("MediaPlayer/", env!("CARGO_PKG_VERSION"), " (audiobooks)");
const MAX_RESPONSE_BYTES: usize = 4 * 1024 * 1024;
// Open Library has no published limit for named clients; a few requests a second is polite.
const SPACING: Duration = Duration::from_millis(350);
const TIMEOUT: Duration = Duration::from_secs(20);
const RETRIES: u32 = 3;
// How long a cached answer is used without asking again; an older one still serves when
// Open Library fails.
const SEARCH_FRESH: Duration = Duration::from_secs(7 * 24 * 60 * 60);
const WORK_FRESH: Duration = Duration::from_secs(30 * 24 * 60 * 60);
const SEARCH_FIELDS: &str = "key,title,author_name,first_publish_year,cover_i";
const SEARCH_LIMIT: &str = "20";
const MAX_DESCRIPTION_CHARS: usize = 4000;

/// A work as a search gives it.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct BookHit {
    /// Open Library work id, as `OL66554W`.
    pub work_id: String,
    /// Title of the work.
    pub title: String,
    /// The first author named.
    pub author: Option<String>,
    /// Year of first publication.
    pub year: Option<i32>,
    /// Cover, large.
    pub cover_url: Option<String>,
}

/// What a work's own record adds to a search hit.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct BookDetail {
    /// Open Library work id.
    pub work_id: String,
    /// Title of the work.
    pub title: String,
    /// A description, as plain text.
    pub description: Option<String>,
    /// Cover, large: the work's first.
    pub cover_url: Option<String>,
}

#[derive(Deserialize)]
struct SearchJson {
    #[serde(default)]
    docs: Vec<DocJson>,
}

#[derive(Deserialize)]
struct DocJson {
    key: String,
    title: Option<String>,
    #[serde(default)]
    author_name: Vec<String>,
    first_publish_year: Option<i32>,
    cover_i: Option<i64>,
}

/// A description is a plain string in older records and `{type, value}` in newer ones.
#[derive(Deserialize)]
#[serde(untagged)]
enum TextJson {
    Plain(String),
    Typed { value: String },
}

#[derive(Deserialize)]
struct WorkJson {
    key: String,
    title: Option<String>,
    description: Option<TextJson>,
    #[serde(default)]
    covers: Vec<i64>,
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

fn text(value: Option<String>) -> Option<String> {
    value.map(|v| v.trim().to_owned()).filter(|v| !v.is_empty())
}

/// A cover address for Open Library's cover id; ids of 0 or less mean none.
fn cover(id: Option<i64>) -> Option<String> {
    id.filter(|i| *i > 0).map(|i| format!("{COVERS}/{i}-L.jpg"))
}

fn year(value: Option<i32>) -> Option<i32> {
    value.filter(|y| (1..=2200).contains(y))
}

/// The work id in `OL66554W` or `/works/OL66554W`; anything else is `None`.
fn work_id(key: &str) -> Option<String> {
    let id = key.strip_prefix("/works/").unwrap_or(key);
    let digits = id.strip_prefix("OL")?.strip_suffix('W')?;
    (!digits.is_empty() && digits.len() <= 12 && digits.bytes().all(|b| b.is_ascii_digit()))
        .then(|| id.to_owned())
}

/// The description as shown: what comes before Open Library's `----------` line, which
/// starts its "Also contained in" links, trimmed and capped.
fn description(value: Option<TextJson>) -> Option<String> {
    let raw = match value? {
        TextJson::Plain(s) | TextJson::Typed { value: s } => s,
    };
    let normalized = raw.replace("\r\n", "\n");
    let body = normalized
        .split("\n----------")
        .next()
        .unwrap_or_default()
        .trim();
    let shown: String = body.chars().take(MAX_DESCRIPTION_CHARS).collect();
    text(Some(shown))
}

fn hits(page: SearchJson) -> Vec<BookHit> {
    page.docs
        .into_iter()
        .filter_map(|d| {
            Some(BookHit {
                work_id: work_id(&d.key)?,
                title: text(d.title)?,
                author: d.author_name.into_iter().find_map(|a| text(Some(a))),
                year: year(d.first_publish_year),
                cover_url: cover(d.cover_i),
            })
        })
        .collect()
}

fn detail(json: WorkJson) -> Option<BookDetail> {
    Some(BookDetail {
        work_id: work_id(&json.key)?,
        title: text(json.title)?,
        description: description(json.description),
        cover_url: cover(json.covers.into_iter().find(|c| *c > 0)),
    })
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
            Self::Final(failed("Open Library hung up. Try again in a moment."))
        }
    }

    fn into_error(self) -> CatalogError {
        match self {
            Self::Busy(_) => failed("Open Library is busy. Try again in a moment."),
            Self::Slow => failed("Open Library is too slow right now. Try again in a moment."),
            Self::Unreachable => failed("Open Library didn't answer. Check the connection."),
            Self::Final(e) => e,
        }
    }
}

async fn read_body(mut response: reqwest::Response) -> Result<Vec<u8>, Miss> {
    let mut body = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|e| Miss::of(&e))? {
        body.extend_from_slice(&chunk);
        if body.len() > MAX_RESPONSE_BYTES {
            return Err(Miss::Final(failed("Open Library sent too much.")));
        }
    }
    Ok(body)
}

fn parse<T: serde::de::DeserializeOwned>(body: &[u8]) -> Result<T, CatalogError> {
    serde_json::from_slice(body).map_err(|_| failed("Open Library sent something unreadable."))
}

/// An Open Library client that spaces its requests and caches answers on disk.
#[derive(uniffi::Object)]
pub struct OpenLibrary {
    runtime: tokio::runtime::Runtime,
    client: reqwest::Client,
    api: String,
    spacing: Duration,
    last: tokio::sync::Mutex<Option<Instant>>,
    /// Bumped by every search: a search holding an older number gives up its place.
    searches: tokio::sync::watch::Sender<u64>,
    cache: Option<DiskCache>,
}

impl std::fmt::Debug for OpenLibrary {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("OpenLibrary").finish_non_exhaustive()
    }
}

#[uniffi::export]
impl OpenLibrary {
    /// A client keeping answers under `cache_dir` when given. It may share the other
    /// catalogs' directory.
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

    /// Works matching `query`, a title, an author or both, best match first.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Refused`] for an empty query, [`CatalogError::Failed`] when Open
    /// Library doesn't answer, [`CatalogError::Superseded`] when a later search or
    /// [`OpenLibrary::cancel_search`] replaced this one first.
    pub fn search(&self, query: String) -> Result<Vec<BookHit>, CatalogError> {
        let mine = self.next_search();
        let query = check_query(&query)?;
        let page: SearchJson = self.get(
            "search.json",
            &[
                ("q", query.as_str()),
                ("fields", SEARCH_FIELDS),
                ("limit", SEARCH_LIMIT),
            ],
            Some(mine),
            SEARCH_FRESH,
        )?;
        Ok(hits(page))
    }

    /// Works titled `title`, by `author` when given, for lookups in the background: it
    /// neither replaces the user's search nor is replaced by one.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Refused`] for an empty title, [`CatalogError::Failed`] when Open
    /// Library doesn't answer.
    pub fn lookup(
        &self,
        title: String,
        author: Option<String>,
    ) -> Result<Vec<BookHit>, CatalogError> {
        let title = check_query(&title)?;
        let author = author.map(|a| check_query(&a)).transpose()?;
        let mut params = vec![
            ("title", title.as_str()),
            ("fields", SEARCH_FIELDS),
            ("limit", SEARCH_LIMIT),
        ];
        if let Some(a) = &author {
            params.push(("author", a.as_str()));
        }
        let page: SearchJson = self.get("search.json", &params, None, SEARCH_FRESH)?;
        Ok(hits(page))
    }

    /// The work's description and cover.
    ///
    /// # Errors
    ///
    /// [`CatalogError::Refused`] for an id that isn't a work id, [`CatalogError::NotFound`]
    /// when Open Library doesn't know it, [`CatalogError::Failed`] when it doesn't answer.
    pub fn work(&self, work_id: String) -> Result<BookDetail, CatalogError> {
        let id = self::work_id(&work_id).ok_or_else(|| refused("That isn't a book id."))?;
        let json: WorkJson = self.get(&format!("works/{id}.json"), &[], None, WORK_FRESH)?;
        detail(json).ok_or_else(|| failed("Open Library has no title for this book."))
    }
}

impl OpenLibrary {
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

    fn next_search(&self) -> u64 {
        let mut mine = 0;
        self.searches.send_modify(|g| {
            *g += 1;
            mine = *g;
        });
        mine
    }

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
        // A 429 or 503 means slow down: wait as asked, or longer each time, then give up.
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
        let response = self
            .client
            .get(url.clone())
            .header("Accept", "application/json")
            .send()
            .await
            .map_err(|e| Miss::of(&e))?;
        match response.status().as_u16() {
            200 => read_body(response).await,
            404 => Err(Miss::Final(CatalogError::NotFound {
                reason: "Open Library doesn't know that book.".to_owned(),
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
            _ => Err(Miss::Final(failed("Open Library refused the request."))),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture(name: &str) -> &'static str {
        match name {
            "search" => include_str!("../testdata/openlibrary/search.json"),
            "work_text" => include_str!("../testdata/openlibrary/work_text.json"),
            "work_value" => include_str!("../testdata/openlibrary/work_value.json"),
            _ => include_str!("../testdata/openlibrary/not_found.json"),
        }
    }

    /// The recorded answer for a request line, with its status.
    fn answer(line: &str) -> (u16, &'static str) {
        let path = line.split_whitespace().nth(1).unwrap_or("");
        let path = path.split_once('?').map_or(path, |(p, _)| p);
        let name = match path {
            "/search.json" => "search",
            "/works/OL66554W.json" => "work_text",
            "/works/OL66562W.json" => "work_value",
            _ => return (404, fixture("not_found")),
        };
        (200, fixture(name))
    }

    /// A local stand-in for Open Library answering with recorded responses. It logs each
    /// request's head and answers after `delay(line)`.
    fn stub(
        delay: impl Fn(&str) -> Duration + Send + Sync + 'static,
    ) -> (String, Arc<std::sync::Mutex<Vec<String>>>) {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let api = format!("http://{}", listener.local_addr().unwrap());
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

    fn quick(api: String, dir: Option<PathBuf>) -> Arc<OpenLibrary> {
        OpenLibrary::build(api, Duration::from_millis(5), Duration::from_secs(5), dir).unwrap()
    }

    fn dead() -> String {
        let port = std::net::TcpListener::bind("127.0.0.1:0")
            .unwrap()
            .local_addr()
            .unwrap()
            .port();
        format!("http://127.0.0.1:{port}")
    }

    #[test]
    fn a_search_gives_works_with_authors_years_and_covers() {
        let (api, seen) = stub(|_| Duration::ZERO);
        let hits = quick(api, None)
            .search("Pride  and Prejudice".to_owned())
            .unwrap();
        assert_eq!(
            hits.len(),
            2,
            "an author record and a blank title are dropped"
        );
        let pride = &hits[0];
        assert_eq!(pride.work_id, "OL66554W");
        assert_eq!(pride.title, "Pride and Prejudice");
        assert_eq!(pride.author.as_deref(), Some("Jane Austen"));
        assert_eq!(pride.year, Some(1813));
        assert_eq!(
            pride.cover_url.as_deref(),
            Some("https://covers.openlibrary.org/b/id/14348537-L.jpg")
        );
        assert_eq!(hits[1].author.as_deref(), Some("Seth Grahame-Smith"));
        assert_eq!(hits[1].cover_url, None);
        let head = &seen.lock().unwrap()[0];
        assert!(head.contains("q=pride+and+prejudice"), "{head}");
        assert!(head.contains("fields=key%2Ctitle%2Cauthor_name"), "{head}");
        assert!(head.contains("MediaPlayer/"), "{head}");
    }

    #[test]
    fn a_lookup_asks_by_title_and_author() {
        let (api, seen) = stub(|_| Duration::ZERO);
        quick(api, None)
            .lookup(
                "Pride and Prejudice".to_owned(),
                Some("Jane Austen".to_owned()),
            )
            .unwrap();
        let head = &seen.lock().unwrap()[0];
        assert!(head.contains("title=pride+and+prejudice"), "{head}");
        assert!(head.contains("author=jane+austen"), "{head}");
        assert!(!head.contains("q="), "{head}");
    }

    #[test]
    fn a_plain_description_loses_its_also_contained_in_links() {
        let (api, _) = stub(|_| Duration::ZERO);
        let work = quick(api, None).work("OL66554W".to_owned()).unwrap();
        assert_eq!(work.title, "Pride and Prejudice");
        assert_eq!(
            work.description.as_deref(),
            Some("Elizabeth Bennet meets the proud Mr. Darcy.")
        );
        assert_eq!(
            work.cover_url.as_deref(),
            Some("https://covers.openlibrary.org/b/id/14348537-L.jpg")
        );
    }

    #[test]
    fn a_typed_description_gives_its_value() {
        let (api, _) = stub(|_| Duration::ZERO);
        let work = quick(api, None).work("/works/OL66562W".to_owned()).unwrap();
        assert_eq!(
            work.description.as_deref(),
            Some("Two sisters, one sensible and one romantic.")
        );
        assert_eq!(
            work.cover_url.as_deref(),
            Some("https://covers.openlibrary.org/b/id/9278312-L.jpg"),
            "a cover id of -1 means none"
        );
    }

    #[test]
    fn an_unknown_work_fails_and_a_bad_id_is_refused() {
        let (api, _) = stub(|_| Duration::ZERO);
        let catalog = quick(api, None);
        assert!(matches!(
            catalog.work("OL404W".to_owned()),
            Err(CatalogError::NotFound { .. })
        ));
        for bad in ["", "OL1A", "OLW", "../OL1W", "OL1W/x"] {
            assert!(
                matches!(
                    catalog.work(bad.to_owned()),
                    Err(CatalogError::Refused { .. })
                ),
                "{bad}"
            );
        }
        assert!(matches!(
            catalog.search("  ".to_owned()),
            Err(CatalogError::Refused { .. })
        ));
    }

    #[test]
    fn answers_are_cached_and_serve_while_open_library_is_unreachable() {
        let dir = tempfile::tempdir().unwrap();
        let (api, seen) = stub(|_| Duration::ZERO);
        let catalog = quick(api, Some(dir.path().to_owned()));
        catalog.work("OL66554W".to_owned()).unwrap();
        catalog.work("OL66554W".to_owned()).unwrap();
        assert_eq!(seen.lock().unwrap().len(), 1);

        let offline = quick(dead(), Some(dir.path().to_owned()));
        let url = offline.address("works/OL66562W.json", &[]).unwrap();
        DiskCache::new(dir.path().to_owned()).put(
            url.as_str(),
            fixture("work_value").as_bytes(),
            SystemTime::now() - 2 * WORK_FRESH,
        );
        assert_eq!(
            offline.work("OL66562W".to_owned()).unwrap().title,
            "Sense and Sensibility"
        );
        let why = offline.work("OL1W".to_owned()).unwrap_err();
        assert!(why.to_string().contains("Check the connection"), "{why}");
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
        let catalog = quick(api, None);
        let stale = {
            let c = Arc::clone(&catalog);
            std::thread::spawn(move || c.search("slow".to_owned()))
        };
        std::thread::sleep(Duration::from_millis(150));
        let lookup = {
            let c = Arc::clone(&catalog);
            std::thread::spawn(move || c.lookup("emma".to_owned(), None))
        };
        std::thread::sleep(Duration::from_millis(50));
        let latest = catalog.search("pride and prejudice".to_owned());
        assert_eq!(stale.join().unwrap(), Err(CatalogError::Superseded));
        assert!(latest.is_ok());
        assert!(lookup.join().unwrap().is_ok());
    }

    #[test]
    fn work_ids_must_look_like_work_ids() {
        assert_eq!(work_id("/works/OL66554W").as_deref(), Some("OL66554W"));
        assert_eq!(work_id("OL1W").as_deref(), Some("OL1W"));
        assert_eq!(work_id("/authors/OL21594A"), None);
        assert_eq!(work_id("/books/OL1M"), None);
        assert_eq!(work_id("OL12x4W"), None);
    }
}
