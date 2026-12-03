//! Podcasts: search through iTunes, trending shows from Podcast Index, and RSS feeds.
//!
//! Feeds are untrusted and often break the spec, so the parser is lenient: an item it can't use
//! is skipped, and only a document that isn't a feed at all fails. Ids are computed here, so the
//! Android and desktop apps agree on them.

// UniFFI hands exported functions owned strings.
#![allow(clippy::needless_pass_by_value)]

use std::borrow::Cow;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use quick_xml::XmlVersion;
use quick_xml::events::{BytesStart, Event};
use serde::Deserialize;
use sha1::{Digest, Sha1};

use crate::catalog_cache::DiskCache;

const ITUNES: &str = "https://itunes.apple.com";
const PODCAST_INDEX: &str = "https://api.podcastindex.org/api/1.0";
const USER_AGENT: &str = concat!("MediaPlayer/", env!("CARGO_PKG_VERSION"));
const MAX_JSON_BYTES: usize = 4 * 1024 * 1024;
// Feeds with years of episodes and long notes run to tens of megabytes.
const MAX_FEED_BYTES: usize = 48 * 1024 * 1024;
const TIMEOUT: Duration = Duration::from_secs(30);
const SEARCH_FRESH: Duration = Duration::from_secs(24 * 60 * 60);
const TRENDING_FRESH: Duration = Duration::from_secs(6 * 60 * 60);
const FEED_FRESH: Duration = Duration::from_secs(60 * 60);
const MAX_TEXT_CHARS: usize = 4_000;

/// Why a podcast request got no answer.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error, uniffi::Error)]
pub enum PodcastError {
    /// The query or address isn't one to ask for.
    #[error("{reason}")]
    Refused {
        /// A sentence the app can show.
        reason: String,
    },
    /// The service or the feed's host didn't answer.
    #[error("{reason}")]
    Failed {
        /// A sentence the app can show.
        reason: String,
    },
    /// The address answered with something that isn't a podcast feed.
    #[error("{reason}")]
    Unreadable {
        /// A sentence the app can show.
        reason: String,
    },
    /// A newer search replaced this one before it was answered; nothing to show.
    #[error("A newer search replaced this one.")]
    Superseded,
}

fn failed(reason: &str) -> PodcastError {
    PodcastError::Failed {
        reason: reason.to_owned(),
    }
}

fn unreadable() -> PodcastError {
    PodcastError::Unreadable {
        reason: "This feed can't be read".to_owned(),
    }
}

/// A podcast as search and trending lists give it.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PodcastHit {
    /// The app's id for the podcast, from its feed address.
    pub id: String,
    /// The show's name.
    pub title: String,
    /// Who makes it.
    pub author: Option<String>,
    /// Square artwork.
    pub artwork_url: Option<String>,
    /// The RSS feed.
    pub feed_url: String,
}

/// One episode of a feed.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FeedEpisode {
    /// The app's id for the episode, from the feed address and its guid.
    pub id: String,
    /// The feed's guid, or the enclosure address when there is none.
    pub guid: String,
    /// The episode's title.
    pub title: String,
    /// When it was published, in milliseconds since 1970.
    pub published_at_ms: Option<i64>,
    /// The audio file.
    pub enclosure_url: String,
    /// The audio's MIME type, as the feed says.
    pub enclosure_type: Option<String>,
    /// The audio's size in bytes, as the feed says.
    pub enclosure_length: Option<u64>,
    /// The running time.
    pub duration_ms: Option<u64>,
    /// The episode's own artwork, else the show's.
    pub artwork_url: Option<String>,
    /// The notes, as plain text.
    pub description: Option<String>,
}

/// A podcast's feed: the show and its episodes, in feed order.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PodcastFeed {
    /// The app's id for the podcast.
    pub id: String,
    /// The address it was read from.
    pub feed_url: String,
    /// The show's name.
    pub title: String,
    /// Who makes it.
    pub author: Option<String>,
    /// Square artwork.
    pub artwork_url: Option<String>,
    /// The show's description, as plain text.
    pub description: Option<String>,
    /// The episodes it could use.
    pub episodes: Vec<FeedEpisode>,
}

fn hex(bytes: &[u8]) -> String {
    use std::fmt::Write;
    bytes
        .iter()
        .fold(String::with_capacity(bytes.len() * 2), |mut out, b| {
            let _ = write!(out, "{b:02x}");
            out
        })
}

fn sha1_hex(text: &str) -> String {
    hex(&Sha1::digest(text.as_bytes()))
}

/// The app's id for the podcast whose feed is at `feed_url`: `pod:<sha1 of the address>`.
#[uniffi::export]
#[must_use]
pub fn podcast_id(feed_url: String) -> String {
    format!("pod:{}", sha1_hex(feed_url.trim()))
}

/// The app's id for an episode: `pod:ep:<sha1 of the feed address, a newline and the guid>`.
#[uniffi::export]
#[must_use]
pub fn podcast_episode_id(feed_url: String, guid: String) -> String {
    format!(
        "pod:ep:{}",
        sha1_hex(&format!("{}\n{guid}", feed_url.trim()))
    )
}

/// Podcast Index signs each request with the key, the time and a hash of both and the secret.
fn podcast_index_headers(key: &str, secret: &str, now_secs: u64) -> [(&'static str, String); 3] {
    let date = now_secs.to_string();
    [
        ("X-Auth-Key", key.to_owned()),
        ("X-Auth-Date", date.clone()),
        ("Authorization", sha1_hex(&format!("{key}{secret}{date}"))),
    ]
}

fn text(value: Option<String>) -> Option<String> {
    value.map(|v| v.trim().to_owned()).filter(|v| !v.is_empty())
}

fn web_url(value: Option<String>) -> Option<String> {
    text(value).filter(|u| {
        u.len() <= 2_048
            && (u.starts_with("https://") || u.starts_with("http://"))
            && !u.chars().any(char::is_whitespace)
    })
}

// iTunes

#[derive(Deserialize)]
struct ItunesPage {
    #[serde(default)]
    results: Vec<ItunesHit>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ItunesHit {
    collection_name: Option<String>,
    track_name: Option<String>,
    artist_name: Option<String>,
    artwork_url600: Option<String>,
    artwork_url100: Option<String>,
    feed_url: Option<String>,
}

/// Each podcast once, where it first appears: iTunes can list the same feed twice.
fn distinct(hits: impl Iterator<Item = PodcastHit>) -> Vec<PodcastHit> {
    let mut seen = std::collections::HashSet::new();
    hits.filter(|h| seen.insert(h.id.clone())).collect()
}

fn itunes_hits(page: ItunesPage) -> Vec<PodcastHit> {
    distinct(page.results.into_iter().filter_map(|h| {
        let feed_url = web_url(h.feed_url)?;
        Some(PodcastHit {
            id: podcast_id(feed_url.clone()),
            title: text(h.collection_name).or_else(|| text(h.track_name))?,
            author: text(h.artist_name),
            artwork_url: web_url(h.artwork_url600).or_else(|| web_url(h.artwork_url100)),
            feed_url,
        })
    }))
}

// Podcast Index

#[derive(Deserialize)]
struct TrendingPage {
    #[serde(default)]
    feeds: Vec<TrendingFeed>,
}

#[derive(Deserialize)]
struct TrendingFeed {
    url: Option<String>,
    title: Option<String>,
    author: Option<String>,
    artwork: Option<String>,
    image: Option<String>,
}

fn trending_hits(page: TrendingPage) -> Vec<PodcastHit> {
    distinct(page.feeds.into_iter().filter_map(|f| {
        let feed_url = web_url(f.url)?;
        Some(PodcastHit {
            id: podcast_id(feed_url.clone()),
            title: text(f.title)?,
            author: text(f.author),
            artwork_url: web_url(f.artwork).or_else(|| web_url(f.image)),
            feed_url,
        })
    }))
}

// RSS

/// `itunes:duration` as seconds, `mm:ss` or `h:mm:ss`, possibly with a fraction.
fn parse_duration(value: &str) -> Option<u64> {
    let value = value.trim();
    if value.is_empty() {
        return None;
    }
    let mut seconds = 0.0_f64;
    for part in value.split(':') {
        let n: f64 = part.trim().parse().ok()?;
        if !(n.is_finite() && n >= 0.0) {
            return None;
        }
        seconds = seconds * 60.0 + n;
    }
    // Capped well below u64's range, so the cast can't overflow.
    if seconds > 1.0e7 {
        return None;
    }
    #[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
    let ms = (seconds * 1000.0).round() as u64;
    (ms > 0).then_some(ms)
}

fn days_from_civil(year: i64, month: i64, day: i64) -> i64 {
    let y = if month <= 2 { year - 1 } else { year };
    let era = y.div_euclid(400);
    let yoe = y - era * 400;
    let mp = (month + 9) % 12;
    let doy = (153 * mp + 2) / 5 + day - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

fn month_number(name: &str) -> Option<i64> {
    const MONTHS: [&str; 12] = [
        "jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec",
    ];
    let name = name.get(..3)?.to_ascii_lowercase();
    MONTHS
        .iter()
        .position(|m| *m == name)
        .and_then(|i| i64::try_from(i + 1).ok())
}

fn zone_minutes(zone: &str) -> Option<i64> {
    let zone = zone.trim();
    if let Some(sign) = zone.chars().next().filter(|c| *c == '+' || *c == '-') {
        let digits: String = zone[1..].chars().filter(char::is_ascii_digit).collect();
        if digits.len() != 4 {
            return None;
        }
        let hours: i64 = digits[..2].parse().ok()?;
        let minutes: i64 = digits[2..].parse().ok()?;
        let total = hours * 60 + minutes;
        return Some(if sign == '-' { -total } else { total });
    }
    match zone.to_ascii_uppercase().as_str() {
        "" | "GMT" | "UT" | "UTC" | "Z" => Some(0),
        "EDT" => Some(-4 * 60),
        "EST" | "CDT" => Some(-5 * 60),
        "CST" | "MDT" => Some(-6 * 60),
        "MST" | "PDT" => Some(-7 * 60),
        "PST" => Some(-8 * 60),
        _ => None,
    }
}

/// An RFC 2822 date, as `pubDate` has it, in milliseconds since 1970. Weekday and seconds are
/// optional, and an unknown zone counts as UTC.
fn parse_pub_date(value: &str) -> Option<i64> {
    let value = value.trim();
    let value = value.split_once(',').map_or(value, |(_, rest)| rest);
    let mut parts = value.split_whitespace();
    let day: i64 = parts.next()?.parse().ok()?;
    let month = month_number(parts.next()?)?;
    let mut year: i64 = parts.next()?.parse().ok()?;
    if year < 100 {
        year += if year < 50 { 2000 } else { 1900 };
    }
    let mut time = parts.next().unwrap_or("00:00:00").split(':');
    let hour: i64 = time.next()?.parse().ok()?;
    let minute: i64 = time.next().unwrap_or("0").parse().ok()?;
    let second: i64 = time.next().unwrap_or("0").split('.').next()?.parse().ok()?;
    let offset = parts.next().and_then(zone_minutes).unwrap_or(0);
    let valid = (1..=31).contains(&day)
        && (1970..=2200).contains(&year)
        && (0..24).contains(&hour)
        && (0..60).contains(&minute)
        && (0..=60).contains(&second);
    if !valid {
        return None;
    }
    let secs = days_from_civil(year, month, day) * 86_400 + hour * 3_600 + minute * 60 + second
        - offset * 60;
    Some(secs * 1000)
}

/// HTML notes as plain text: tags dropped, paragraphs and breaks as line breaks, entities decoded.
fn strip_html(html: &str) -> Option<String> {
    let mut out = String::with_capacity(html.len().min(MAX_TEXT_CHARS * 2));
    let mut rest = html;
    while let Some(start) = rest.find('<') {
        out.push_str(&rest[..start]);
        let Some(end) = rest[start..].find('>') else {
            rest = "";
            break;
        };
        let tag = rest[start + 1..start + end]
            .trim_start_matches('/')
            .split(|c: char| c.is_whitespace() || c == '/')
            .next()
            .unwrap_or("")
            .to_ascii_lowercase();
        if matches!(tag.as_str(), "br" | "p" | "div" | "li" | "h1" | "h2" | "h3") {
            out.push('\n');
        }
        rest = &rest[start + end + 1..];
    }
    out.push_str(rest);
    let decoded = decode_entities(&out);
    let mut text = String::new();
    for line in decoded.lines() {
        let line = line.split_whitespace().collect::<Vec<_>>().join(" ");
        if line.is_empty() {
            if !text.is_empty() && !text.ends_with("\n\n") {
                text.push('\n');
            }
            continue;
        }
        if !text.is_empty() && !text.ends_with('\n') {
            text.push('\n');
        }
        text.push_str(&line);
    }
    let text = text.trim();
    if text.is_empty() {
        return None;
    }
    Some(match text.char_indices().nth(MAX_TEXT_CHARS) {
        Some((at, _)) => format!("{}…", &text[..at]),
        None => text.to_owned(),
    })
}

fn decode_entities(text: &str) -> Cow<'_, str> {
    if !text.contains('&') {
        return Cow::Borrowed(text);
    }
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(at) = rest.find('&') {
        out.push_str(&rest[..at]);
        rest = &rest[at..];
        let end = rest.find(';').filter(|e| *e <= 10);
        let decoded = end.and_then(|e| entity(&rest[1..e]));
        if let (Some(e), Some(c)) = (end, decoded) {
            out.push_str(&c);
            rest = &rest[e + 1..];
        } else {
            out.push('&');
            rest = &rest[1..];
        }
    }
    out.push_str(rest);
    Cow::Owned(out)
}

fn entity(name: &str) -> Option<String> {
    if let Some(number) = name.strip_prefix('#') {
        let code = match number.strip_prefix(['x', 'X']) {
            Some(hex) => u32::from_str_radix(hex, 16).ok()?,
            None => number.parse().ok()?,
        };
        return char::from_u32(code).map(String::from);
    }
    let c = match name {
        "amp" => "&",
        "lt" => "<",
        "gt" => ">",
        "quot" => "\"",
        "apos" => "'",
        "nbsp" => " ",
        "hellip" => "…",
        "mdash" => "—",
        "ndash" => "–",
        "rsquo" => "’",
        "lsquo" => "‘",
        "rdquo" => "”",
        "ldquo" => "“",
        _ => return None,
    };
    Some(c.to_owned())
}

/// A feed's bytes as text: UTF-8, else the encoding its XML declaration names.
fn feed_text(body: &[u8]) -> Cow<'_, str> {
    if let Ok(text) = std::str::from_utf8(body) {
        return Cow::Borrowed(text.trim_start_matches('\u{feff}'));
    }
    let head = String::from_utf8_lossy(&body[..body.len().min(200)]).to_ascii_lowercase();
    let label = head
        .split_once("encoding=")
        .and_then(|(_, rest)| rest.get(1..))
        .and_then(|rest| rest.split(['"', '\'']).next())
        .unwrap_or("windows-1252");
    let encoding =
        encoding_rs::Encoding::for_label(label.as_bytes()).unwrap_or(encoding_rs::WINDOWS_1252);
    let (text, _, _) = encoding.decode(body);
    text
}

#[derive(Default)]
struct ItemDraft {
    title: Option<String>,
    guid: Option<String>,
    pub_date: Option<String>,
    enclosure_url: Option<String>,
    enclosure_type: Option<String>,
    enclosure_length: Option<u64>,
    duration: Option<String>,
    image: Option<String>,
    description: Option<String>,
    summary: Option<String>,
    content: Option<String>,
}

#[derive(Default)]
struct ChannelDraft {
    title: Option<String>,
    author: Option<String>,
    itunes_image: Option<String>,
    image_url: Option<String>,
    description: Option<String>,
    summary: Option<String>,
}

fn attribute(element: &BytesStart<'_>, name: &[u8]) -> Option<String> {
    element
        .attributes()
        .flatten()
        .find(|a| a.key.as_ref() == name)
        .and_then(|a| {
            a.normalized_value(XmlVersion::Implicit1_0)
                .ok()
                .map(Cow::into_owned)
        })
}

/// Reads an RSS 2.0 feed. `Err` only when the document isn't a feed with a title.
fn parse_feed(feed_url: &str, body: &[u8]) -> Result<PodcastFeed, PodcastError> {
    let source = feed_text(body);
    let mut reader = quick_xml::Reader::from_str(&source);
    reader.config_mut().trim_text(false);
    reader.config_mut().check_end_names = false;
    let mut path: Vec<String> = Vec::new();
    let mut channel = ChannelDraft::default();
    let mut item: Option<ItemDraft> = None;
    let mut items: Vec<ItemDraft> = Vec::new();
    let mut buffer = String::new();
    let mut seen_rss = false;
    loop {
        let event = match reader.read_event() {
            Ok(event) => event,
            // A feed cut short still gives what came before; anything else isn't a feed.
            Err(_) if channel.title.is_some() => break,
            Err(_) => return Err(unreadable()),
        };
        match event {
            Event::Start(e) => {
                let name = String::from_utf8_lossy(e.name().as_ref()).into_owned();
                if name == "rss" || name == "rdf:RDF" {
                    seen_rss = true;
                }
                if name == "item" && path.last().is_some_and(|p| p == "channel") {
                    item = Some(ItemDraft::default());
                }
                start_element(&name, &e, item.as_mut());
                // Some feeds write <itunes:image href="…"></itunes:image> rather than an empty tag.
                channel_image(&mut channel, &path, &name, &e, item.is_some());
                path.push(name);
                buffer.clear();
            }
            Event::Empty(e) => {
                let name = String::from_utf8_lossy(e.name().as_ref()).into_owned();
                start_element(&name, &e, item.as_mut());
                channel_image(&mut channel, &path, &name, &e, item.is_some());
            }
            Event::Text(t) => {
                if let Ok(text) = t.xml10_content() {
                    buffer.push_str(&text);
                }
            }
            Event::CData(t) => buffer.push_str(&String::from_utf8_lossy(&t.into_inner())),
            Event::GeneralRef(r) => {
                let name = String::from_utf8_lossy(&r.into_inner()).into_owned();
                // Unknown entities stay as written.
                buffer.push_str(&entity(&name).unwrap_or_else(|| format!("&{name};")));
            }
            Event::End(_) => {
                let Some(name) = path.pop() else { continue };
                let value = std::mem::take(&mut buffer);
                let parent = path.last().map_or("", String::as_str);
                if name == "item" && parent == "channel" {
                    if let Some(done) = item.take() {
                        items.push(done);
                    }
                } else if let Some(open) = item.as_mut().filter(|_| parent == "item") {
                    end_item_element(open, &name, value);
                } else if parent == "channel" {
                    end_channel_element(&mut channel, &name, value);
                } else if parent == "image"
                    && name == "url"
                    && path.len() >= 2
                    && path[path.len() - 2] == "channel"
                {
                    channel.image_url = text(Some(value));
                }
            }
            Event::Eof => break,
            _ => {}
        }
    }
    let title = match text(channel.title) {
        Some(title) if seen_rss => title,
        _ => return Err(unreadable()),
    };
    let artwork = web_url(channel.itunes_image).or_else(|| web_url(channel.image_url));
    // A guid repeated in a feed is one episode: the first one listed.
    let mut seen = std::collections::HashSet::new();
    let episodes = items
        .into_iter()
        .filter_map(|i| episode(feed_url, i, artwork.as_ref()))
        .filter(|e| seen.insert(e.id.clone()))
        .collect();
    Ok(PodcastFeed {
        id: podcast_id(feed_url.to_owned()),
        feed_url: feed_url.to_owned(),
        title,
        author: text(channel.author),
        artwork_url: artwork,
        description: channel
            .description
            .or(channel.summary)
            .as_deref()
            .and_then(strip_html),
        episodes,
    })
}

/// The show's `itunes:image`, written as an empty tag or an open and close pair.
fn channel_image(
    channel: &mut ChannelDraft,
    path: &[String],
    name: &str,
    element: &BytesStart<'_>,
    in_item: bool,
) {
    if !in_item && name == "itunes:image" && path.last().is_some_and(|p| p == "channel") {
        channel.itunes_image = channel
            .itunes_image
            .take()
            .or_else(|| attribute(element, b"href"));
    }
}

fn start_element(name: &str, element: &BytesStart<'_>, item: Option<&mut ItemDraft>) {
    let Some(item) = item else { return };
    match name {
        "enclosure" if item.enclosure_url.is_none() => {
            item.enclosure_url = attribute(element, b"url");
            item.enclosure_type = text(attribute(element, b"type"));
            item.enclosure_length = attribute(element, b"length")
                .and_then(|l| l.trim().parse().ok())
                .filter(|l| *l > 0);
        }
        "itunes:image" => item.image = item.image.take().or_else(|| attribute(element, b"href")),
        _ => {}
    }
}

fn end_item_element(item: &mut ItemDraft, name: &str, value: String) {
    let slot = match name {
        "title" => &mut item.title,
        "guid" => &mut item.guid,
        "pubDate" => &mut item.pub_date,
        "itunes:duration" => &mut item.duration,
        "description" => &mut item.description,
        "itunes:summary" => &mut item.summary,
        "content:encoded" => &mut item.content,
        _ => return,
    };
    if slot.is_none() {
        *slot = Some(value);
    }
}

fn end_channel_element(channel: &mut ChannelDraft, name: &str, value: String) {
    let slot = match name {
        "title" => &mut channel.title,
        "itunes:author" => &mut channel.author,
        "description" => &mut channel.description,
        "itunes:summary" => &mut channel.summary,
        _ => return,
    };
    if slot.is_none() {
        *slot = Some(value);
    }
}

/// An item the app can play: it needs an enclosure; the guid falls back to its address.
fn episode(feed_url: &str, item: ItemDraft, artwork: Option<&String>) -> Option<FeedEpisode> {
    let enclosure_url = web_url(item.enclosure_url)?;
    let guid = text(item.guid).unwrap_or_else(|| enclosure_url.clone());
    let title = text(
        item.title
            .as_deref()
            .map(|t| decode_entities(t).into_owned()),
    )
    .unwrap_or_else(|| "Untitled episode".to_owned());
    Some(FeedEpisode {
        id: podcast_episode_id(feed_url.to_owned(), guid.clone()),
        guid,
        title,
        published_at_ms: item.pub_date.as_deref().and_then(parse_pub_date),
        enclosure_url,
        enclosure_type: item.enclosure_type,
        enclosure_length: item.enclosure_length,
        duration_ms: item.duration.as_deref().and_then(parse_duration),
        artwork_url: web_url(item.image).or_else(|| artwork.cloned()),
        description: item
            .description
            .or(item.summary)
            .or(item.content)
            .as_deref()
            .and_then(strip_html),
    })
}

fn check_query(query: &str) -> Result<String, PodcastError> {
    let query = query
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .to_lowercase();
    if query.is_empty() || query.chars().count() > 200 || query.chars().any(char::is_control) {
        Err(PodcastError::Refused {
            reason: "Type a podcast's name.".to_owned(),
        })
    } else {
        Ok(query)
    }
}

fn check_feed_url(url: &str) -> Result<url::Url, PodcastError> {
    let url = url.trim();
    let parsed = url::Url::parse(url).map_err(|_| unreadable())?;
    if !matches!(parsed.scheme(), "http" | "https")
        || parsed.host_str().is_none()
        || url.len() > 2_048
    {
        return Err(unreadable());
    }
    Ok(parsed)
}

/// Podcast search, trending shows and feeds, with answers kept on disk.
#[derive(uniffi::Object)]
pub struct PodcastCatalog {
    runtime: tokio::runtime::Runtime,
    client: reqwest::Client,
    itunes: String,
    podcast_index: String,
    /// Podcast Index's key and secret; without them trending is empty.
    keys: Option<(String, String)>,
    /// Bumped by every search: a search holding an older number gives up its place.
    searches: tokio::sync::watch::Sender<u64>,
    cache: Option<DiskCache>,
}

impl std::fmt::Debug for PodcastCatalog {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("PodcastCatalog").finish_non_exhaustive()
    }
}

#[uniffi::export]
impl PodcastCatalog {
    /// A catalog keeping answers under `cache_dir` when given. Trending needs Podcast Index's
    /// `api_key` and `api_secret`; without them it is empty.
    ///
    /// # Errors
    ///
    /// [`PodcastError::Failed`] if the HTTP client can't start.
    #[uniffi::constructor]
    pub fn new(
        cache_dir: Option<String>,
        api_key: Option<String>,
        api_secret: Option<String>,
    ) -> Result<Arc<Self>, PodcastError> {
        Self::build(
            ITUNES.to_owned(),
            PODCAST_INDEX.to_owned(),
            api_key.zip(api_secret),
            TIMEOUT,
            cache_dir.map(PathBuf::from),
        )
    }

    /// Drops any search still waiting for an answer.
    pub fn cancel_search(&self) {
        self.searches.send_modify(|g| *g += 1);
    }

    /// Podcasts matching `query` on iTunes, best match first.
    ///
    /// # Errors
    ///
    /// [`PodcastError::Refused`] for an empty query, [`PodcastError::Failed`] when iTunes
    /// doesn't answer, [`PodcastError::Superseded`] when a later search replaced this one.
    pub fn search(&self, query: String) -> Result<Vec<PodcastHit>, PodcastError> {
        let mine = self.next_search();
        let query = check_query(&query)?;
        let url = url::Url::parse_with_params(
            &format!("{}/search", self.itunes),
            [
                ("media", "podcast"),
                ("entity", "podcast"),
                ("limit", "30"),
                ("term", query.as_str()),
            ],
        )
        .map_err(|_| failed("bad search address"))?;
        let body = self.get(&url, &[], SEARCH_FRESH, false, MAX_JSON_BYTES, Some(mine))?;
        let page: ItunesPage = serde_json::from_slice(&body)
            .map_err(|_| failed("The podcast search sent something unreadable."))?;
        Ok(itunes_hits(page))
    }

    /// Up to `max` podcasts trending on Podcast Index; empty without a key.
    ///
    /// # Errors
    ///
    /// [`PodcastError::Failed`] when Podcast Index doesn't answer or refuses the key.
    pub fn trending(&self, max: u32) -> Result<Vec<PodcastHit>, PodcastError> {
        let Some((key, secret)) = &self.keys else {
            return Ok(Vec::new());
        };
        let max = max.clamp(1, 100).to_string();
        let url = url::Url::parse_with_params(
            &format!("{}/podcasts/trending", self.podcast_index),
            [("max", max.as_str()), ("lang", "en")],
        )
        .map_err(|_| failed("bad trending address"))?;
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_or(0, |d| d.as_secs());
        let headers = podcast_index_headers(key, secret, now);
        let body = self.get(&url, &headers, TRENDING_FRESH, false, MAX_JSON_BYTES, None)?;
        let page: TrendingPage = serde_json::from_slice(&body)
            .map_err(|_| failed("Podcast Index sent something unreadable."))?;
        Ok(trending_hits(page))
    }

    /// The feed at `url`, from the cache when read in the last hour unless `force`.
    ///
    /// # Errors
    ///
    /// [`PodcastError::Unreadable`] when the address isn't a feed, [`PodcastError::Failed`]
    /// when its host doesn't answer.
    pub fn feed(&self, url: String, force: bool) -> Result<PodcastFeed, PodcastError> {
        let address = check_feed_url(&url)?;
        let body = self.get(&address, &[], FEED_FRESH, force, MAX_FEED_BYTES, None)?;
        parse_feed(url.trim(), &body)
    }
}

impl PodcastCatalog {
    fn build(
        itunes: String,
        podcast_index: String,
        keys: Option<(String, String)>,
        timeout: Duration,
        cache_dir: Option<PathBuf>,
    ) -> Result<Arc<Self>, PodcastError> {
        if let Some(dir) = cache_dir.clone() {
            std::thread::spawn(move || DiskCache::prune(&dir, SystemTime::now()));
        }
        let keys = keys
            .map(|(k, s)| (k.trim().to_owned(), s.trim().to_owned()))
            .filter(|(k, s)| !k.is_empty() && !s.is_empty());
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|_| failed("The podcast catalog didn't start."))?;
        let client = reqwest::Client::builder()
            .user_agent(USER_AGENT)
            .connect_timeout((timeout / 2).min(Duration::from_secs(10)))
            .timeout(timeout)
            .build()
            .map_err(|_| failed("The podcast catalog didn't start."))?;
        Ok(Arc::new(Self {
            runtime,
            client,
            itunes,
            podcast_index,
            keys,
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

    /// A cached answer younger than `fresh_for` skips the network unless `force`; an older one
    /// serves when the network fails.
    fn get(
        &self,
        url: &url::Url,
        headers: &[(&'static str, String)],
        fresh_for: Duration,
        force: bool,
        max_bytes: usize,
        search: Option<u64>,
    ) -> Result<Vec<u8>, PodcastError> {
        let cached = self
            .cache
            .as_ref()
            .and_then(|c| c.get(url.as_str(), SystemTime::now()));
        if !force
            && let Some(entry) = &cached
            && entry.age < fresh_for
        {
            return Ok(entry.body.clone());
        }
        let answer = self.runtime.block_on(async {
            let fetch = self.fetch(url, headers, max_bytes);
            let Some(mine) = search else {
                return fetch.await;
            };
            let mut newer = self.searches.subscribe();
            tokio::select! {
                biased;
                _ = newer.wait_for(|g| *g != mine) => Err(PodcastError::Superseded),
                answer = fetch => answer,
            }
        });
        match answer {
            Ok(body) => {
                if let Some(cache) = &self.cache {
                    cache.put(url.as_str(), &body, SystemTime::now());
                }
                Ok(body)
            }
            Err(e @ PodcastError::Failed { .. }) => cached.map(|entry| entry.body).ok_or(e),
            Err(e) => Err(e),
        }
    }

    async fn fetch(
        &self,
        url: &url::Url,
        headers: &[(&'static str, String)],
        max_bytes: usize,
    ) -> Result<Vec<u8>, PodcastError> {
        let mut request = self.client.get(url.clone());
        for (name, value) in headers {
            request = request.header(*name, value);
        }
        let mut response = request.send().await.map_err(|e| {
            if e.is_timeout() {
                failed("The podcast service is too slow right now. Try again in a moment.")
            } else {
                failed("The podcast service didn't answer. Check the connection.")
            }
        })?;
        match response.status().as_u16() {
            200 => {}
            401 | 403 if !headers.is_empty() => {
                return Err(failed(
                    "Podcast Index refused the key. Check it in Settings.",
                ));
            }
            429 | 500..=599 => {
                return Err(failed(
                    "The podcast service is busy. Try again in a moment.",
                ));
            }
            _ => return Err(unreadable()),
        }
        let mut body = Vec::new();
        while let Some(chunk) = response
            .chunk()
            .await
            .map_err(|_| failed("The podcast service hung up. Try again in a moment."))?
        {
            body.extend_from_slice(&chunk);
            if body.len() > max_bytes {
                return Err(unreadable());
            }
        }
        Ok(body)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const NORMAL: &str = include_str!("../testdata/podcasts/normal.xml");
    const NO_GUIDS: &str = include_str!("../testdata/podcasts/no_guids.xml");
    const DURATIONS: &str = include_str!("../testdata/podcasts/durations.xml");
    const IMAGE_TAGS: &str = include_str!("../testdata/podcasts/image_tags.xml");
    const BROKEN: &str = include_str!("../testdata/podcasts/broken.xml");
    const ITUNES_SEARCH: &str = include_str!("../testdata/podcasts/itunes_search.json");
    const TRENDING: &str = include_str!("../testdata/podcasts/trending.json");
    const FEED: &str = "https://feeds.example.com/radiolab.xml";

    #[test]
    fn ids_are_pinned() {
        assert_eq!(
            podcast_id(FEED.to_owned()),
            "pod:6b9d62f02da0a1bc79d55fd61dd216eeb43ae071"
        );
        assert_eq!(
            podcast_episode_id(FEED.to_owned(), "ep-1".to_owned()),
            "pod:ep:b5c99c4cf8cb12af758ce17129ac5c89bf8677e8"
        );
        // Surrounding spaces don't make another podcast.
        assert_eq!(podcast_id(format!(" {FEED} ")), podcast_id(FEED.to_owned()));
    }

    #[test]
    fn podcast_index_requests_are_signed() {
        let headers = podcast_index_headers("KEY", "SECRET", 1_700_000_000);
        assert_eq!(headers[0], ("X-Auth-Key", "KEY".to_owned()));
        assert_eq!(headers[1], ("X-Auth-Date", "1700000000".to_owned()));
        assert_eq!(
            headers[2],
            (
                "Authorization",
                "5f8983664e541a83aaae7f3a47f1957fbca48aec".to_owned()
            )
        );
    }

    #[test]
    fn a_feed_gives_the_show_and_its_episodes() {
        let feed = parse_feed(FEED, NORMAL.as_bytes()).unwrap();
        assert_eq!(feed.id, podcast_id(FEED.to_owned()));
        assert_eq!(feed.title, "Radiolab");
        assert_eq!(feed.author.as_deref(), Some("WNYC Studios"));
        assert_eq!(
            feed.artwork_url.as_deref(),
            Some("https://media.example.com/radiolab.jpg")
        );
        assert_eq!(
            feed.description.as_deref(),
            Some("Investigating a strange world.\nCurious? Listen & learn.")
        );
        assert_eq!(
            feed.episodes.len(),
            2,
            "the item without an enclosure is skipped"
        );
        let first = &feed.episodes[0];
        assert_eq!(first.guid, "ep-2");
        assert_eq!(
            first.id,
            podcast_episode_id(FEED.to_owned(), "ep-2".to_owned())
        );
        assert_eq!(first.title, "The Cataclysm Sentence & More");
        assert_eq!(first.published_at_ms, Some(1_748_944_800_000));
        assert_eq!(first.enclosure_url, "https://media.example.com/ep2.mp3");
        assert_eq!(first.enclosure_type.as_deref(), Some("audio/mpeg"));
        assert_eq!(first.enclosure_length, Some(34_567_890));
        assert_eq!(first.duration_ms, Some(3_725_000));
        assert_eq!(
            first.artwork_url.as_deref(),
            Some("https://media.example.com/ep2.jpg")
        );
        assert_eq!(
            first.description.as_deref(),
            Some("What would you tell the future?\nA story in two parts.")
        );
        let second = &feed.episodes[1];
        assert_eq!(
            second.artwork_url.as_deref(),
            Some("https://media.example.com/radiolab.jpg")
        );
        assert_eq!(second.published_at_ms, Some(1_748_340_000_000));
        assert_eq!(second.enclosure_url, "http://media.example.com/ep1.m4a");
    }

    #[test]
    fn an_item_without_a_guid_goes_by_its_enclosure() {
        let feed = parse_feed(FEED, NO_GUIDS.as_bytes()).unwrap();
        assert_eq!(feed.episodes.len(), 2);
        assert_eq!(feed.episodes[0].guid, "https://media.example.com/a.mp3");
        assert_eq!(
            feed.episodes[0].id,
            podcast_episode_id(
                FEED.to_owned(),
                "https://media.example.com/a.mp3".to_owned()
            )
        );
        assert_ne!(feed.episodes[0].id, feed.episodes[1].id);
        // The channel's image/url stands in for itunes:image.
        assert_eq!(
            feed.artwork_url.as_deref(),
            Some("https://media.example.com/rss-image.png")
        );
    }

    #[test]
    fn images_written_as_open_and_close_tags_count() {
        let feed = parse_feed(FEED, IMAGE_TAGS.as_bytes()).unwrap();
        assert_eq!(
            feed.artwork_url.as_deref(),
            Some("https://media.example.com/show.jpg")
        );
        assert_eq!(
            feed.episodes[0].artwork_url.as_deref(),
            Some("https://media.example.com/episode.jpg")
        );
        assert_eq!(feed.episodes[0].title, "With art");
    }

    #[test]
    fn durations_come_in_seconds_minutes_or_hours() {
        let feed = parse_feed(FEED, DURATIONS.as_bytes()).unwrap();
        let durations: Vec<_> = feed.episodes.iter().map(|e| e.duration_ms).collect();
        assert_eq!(
            durations,
            vec![
                Some(1_800_000),
                Some(3_723_000),
                Some(754_000),
                Some(90_500),
                None,
                None
            ]
        );
        assert_eq!(parse_duration("01:02:03"), Some(3_723_000));
        assert_eq!(parse_duration("-5"), None);
    }

    #[test]
    fn dates_follow_rfc_2822_leniently() {
        assert_eq!(
            parse_pub_date("Tue, 03 Jun 2025 10:00:00 +0000"),
            Some(1_748_944_800_000)
        );
        assert_eq!(
            parse_pub_date("3 Jun 2025 06:00:00 -0400"),
            Some(1_748_944_800_000)
        );
        assert_eq!(
            parse_pub_date("Tue, 03 Jun 2025 03:00 PDT"),
            Some(1_748_944_800_000)
        );
        assert_eq!(
            parse_pub_date("Tue, 03 June 2025 10:00:00 GMT"),
            Some(1_748_944_800_000)
        );
        assert_eq!(parse_pub_date("yesterday"), None);
        assert_eq!(parse_pub_date("2025-06-03T10:00:00Z"), None);
    }

    #[test]
    fn something_that_isnt_a_feed_cant_be_read() {
        assert_eq!(
            parse_feed(FEED, BROKEN.as_bytes()),
            Err(PodcastError::Unreadable {
                reason: "This feed can't be read".to_owned()
            })
        );
        let html = "<!DOCTYPE html><html><head><title>Example</title></head><body>Hi</body></html>";
        assert!(matches!(
            parse_feed(FEED, html.as_bytes()),
            Err(PodcastError::Unreadable { .. })
        ));
        assert!(matches!(
            parse_feed(FEED, b"{\"json\": true}"),
            Err(PodcastError::Unreadable { .. })
        ));
    }

    #[test]
    fn html_notes_become_plain_text() {
        assert_eq!(
            strip_html("<p>One &amp; two</p><p>Three<br/>four &#8212; <a href=\"x\">five</a></p>")
                .as_deref(),
            Some("One & two\nThree\nfour — five")
        );
        assert_eq!(strip_html("<p> </p>"), None);
    }

    #[test]
    fn search_and_trending_answers_are_read() {
        let hits = itunes_hits(serde_json::from_str(ITUNES_SEARCH).unwrap());
        assert_eq!(
            hits.len(),
            2,
            "a result without a feed and a repeated feed are dropped"
        );
        assert_eq!(hits[0].title, "Radiolab");
        assert_eq!(hits[0].author.as_deref(), Some("WNYC Studios"));
        assert_eq!(
            hits[0].artwork_url.as_deref(),
            Some("https://is1-ssl.mzstatic.com/radiolab/600x600bb.jpg")
        );
        assert_eq!(hits[0].id, podcast_id(hits[0].feed_url.clone()));
        let trending = trending_hits(serde_json::from_str(TRENDING).unwrap());
        assert_eq!(trending.len(), 1);
        assert_eq!(trending[0].title, "The Daily");
        assert_eq!(
            trending[0].artwork_url.as_deref(),
            Some("https://image.example.com/daily.jpg")
        );
    }

    #[test]
    fn trending_without_a_key_is_empty_and_asks_nobody() {
        let catalog = PodcastCatalog::build(
            "http://127.0.0.1:9".to_owned(),
            "http://127.0.0.1:9".to_owned(),
            Some((" ".to_owned(), "secret".to_owned())),
            Duration::from_secs(1),
            None,
        )
        .unwrap();
        assert_eq!(catalog.trending(10), Ok(Vec::new()));
    }

    /// Serves `body` with `status` to every request, and counts them.
    fn serve(status: u16, body: &'static str) -> (String, Arc<std::sync::atomic::AtomicUsize>) {
        use std::io::{Read, Write};
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let count = Arc::new(std::sync::atomic::AtomicUsize::new(0));
        let seen = Arc::clone(&count);
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let mut stream = stream.unwrap();
                let mut head = Vec::new();
                let mut byte = [0];
                while !head.ends_with(b"\r\n\r\n") && stream.read(&mut byte).unwrap_or(0) == 1 {
                    head.push(byte[0]);
                }
                seen.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                let _ = write!(
                    stream,
                    "HTTP/1.1 {status} X\r\nContent-Type: text/xml\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
            }
        });
        (base, count)
    }

    fn catalog(dir: Option<PathBuf>) -> Arc<PodcastCatalog> {
        PodcastCatalog::build(
            "http://127.0.0.1:9".to_owned(),
            "http://127.0.0.1:9".to_owned(),
            None,
            Duration::from_secs(5),
            dir,
        )
        .unwrap()
    }

    #[test]
    fn a_feed_is_read_once_an_hour_unless_forced() {
        let dir = tempfile::tempdir().unwrap();
        let (base, count) = serve(200, NORMAL);
        let catalog = catalog(Some(dir.path().to_owned()));
        let url = format!("{base}/feed.xml");
        assert_eq!(catalog.feed(url.clone(), false).unwrap().title, "Radiolab");
        catalog.feed(url.clone(), false).unwrap();
        assert_eq!(count.load(std::sync::atomic::Ordering::SeqCst), 1);
        catalog.feed(url, true).unwrap();
        assert_eq!(count.load(std::sync::atomic::Ordering::SeqCst), 2);
    }

    #[test]
    fn a_page_or_a_missing_address_isnt_a_feed() {
        let (page, _) = serve(200, "<html><body>Welcome</body></html>");
        assert!(matches!(
            catalog(None).feed(format!("{page}/"), false),
            Err(PodcastError::Unreadable { .. })
        ));
        let (missing, _) = serve(404, "not found");
        assert!(matches!(
            catalog(None).feed(format!("{missing}/feed"), false),
            Err(PodcastError::Unreadable { .. })
        ));
        assert!(matches!(
            catalog(None).feed("ftp://example.com/feed".to_owned(), false),
            Err(PodcastError::Unreadable { .. })
        ));
        assert!(matches!(
            catalog(None).feed("not a url".to_owned(), false),
            Err(PodcastError::Unreadable { .. })
        ));
    }
}
