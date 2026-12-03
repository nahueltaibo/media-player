//! The streaming engine as the app sees it: a small API that `UniFFI` turns into Kotlin.
//!
//! The Kotlin side is generated at build time from this crate's compiled library, so every
//! exported item here is part of the app's contract with the engine.

// UniFFI's scaffolding is extern "C" code; nothing in this file writes `unsafe` itself.
#![allow(unsafe_code)]

use torrentplayer_torrent::{TorrentSource, magnet_info_hash};

mod audio;
#[cfg(not(target_os = "android"))]
mod audio_stream;
mod catalog;
mod catalog_cache;
mod download;
mod listenbrainz;
mod network;
mod podcast_catalog;
mod stream;
mod subtitles;
mod torrent_subtitles;
mod video_catalog;
mod web_catalog;
pub use audio::{AudioError, AudioOutput, AudioStatus};
pub use catalog::{
    Catalog, CatalogAlbum, CatalogAlbumDetail, CatalogArtist, CatalogError, CatalogTrack,
};
pub use download::{Download, DownloadError, DownloadProgress};
pub use listenbrainz::{ListenBrainz, SimilarArtist};
pub use network::{NetworkHealth, NetworkSetup, WireGuardCheck, check_wireguard};
pub use podcast_catalog::{
    FeedEpisode, PodcastCatalog, PodcastError, PodcastFeed, PodcastHit, podcast_episode_id,
    podcast_id,
};
pub use stream::{
    NetworkRules, StreamError, StreamStats, Streamer, TorrentFile, TorrentHit, TorrentSummary,
    TrackFileMatch, UploadPolicy, match_track_files,
};
pub use subtitles::{
    OpenSubtitles, SubtitleDownload, SubtitleError, SubtitleHit, SubtitleQuery, opensubtitles_hash,
};
pub use torrent_subtitles::{SubtitleStream, TorrentSubtitle};
pub use video_catalog::{
    CastMember, EpisodeDetail, ExternalIds, MovieDetail, SeasonDetail, SeasonSummary, ShowDetail,
    TmdbCatalog, VideoHit, VideoKind,
};
pub use web_catalog::{WebCatalog, WebSource};

uniffi::setup_scaffolding!();

/// The engine version this library was built from.
#[uniffi::export]
#[must_use]
pub fn engine_version() -> String {
    env!("CARGO_PKG_VERSION").to_owned()
}

/// What kind of torrent source a link points at.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum SourceKind {
    /// A `magnet:` link.
    Magnet,
    /// An `http(s)` link to a `.torrent` file.
    TorrentUrl,
}

/// A link the engine accepted.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct SourceInfo {
    /// The kind of source.
    pub kind: SourceKind,
    /// The lowercase hex info hash, when the link carries one.
    pub info_hash: Option<String>,
}

/// Why the engine refused a link.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error, uniffi::Error)]
pub enum LinkError {
    /// The link is malformed, too long, or uses another scheme.
    #[error("{reason}")]
    Refused {
        /// A sentence the app can show.
        reason: String,
    },
}

/// Checks a magnet or `.torrent` link with the same rules the engine applies when adding it.
///
/// # Errors
///
/// Returns [`LinkError::Refused`] for an empty, overlong, malformed, or non-torrent link.
#[uniffi::export]
pub fn parse_link(link: &str) -> Result<SourceInfo, LinkError> {
    match TorrentSource::parse_link(link) {
        Ok(TorrentSource::Magnet(magnet)) => Ok(SourceInfo {
            kind: SourceKind::Magnet,
            info_hash: magnet_info_hash(&magnet),
        }),
        Ok(TorrentSource::Url(_)) => Ok(SourceInfo {
            kind: SourceKind::TorrentUrl,
            info_hash: None,
        }),
        // parse_link never returns file contents; only from_file_bytes does.
        Ok(TorrentSource::File(_)) => Err(LinkError::Refused {
            reason: "not a link".to_owned(),
        }),
        Err(error) => Err(LinkError::Refused {
            reason: error.to_string(),
        }),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const HASH: &str = "08ada5a7a6183aae1e09d831df6748d566095a10";

    #[test]
    fn magnet_link_yields_its_info_hash() {
        let info = parse_link(&format!(
            "Magnet:?xt=urn:btih:{}&dn=Sintel",
            HASH.to_uppercase()
        ))
        .unwrap();
        assert_eq!(
            info,
            SourceInfo {
                kind: SourceKind::Magnet,
                info_hash: Some(HASH.to_owned())
            }
        );
    }

    #[test]
    fn torrent_url_is_accepted_without_a_hash() {
        let info = parse_link("https://example.com/sintel.torrent").unwrap();
        assert_eq!(info.kind, SourceKind::TorrentUrl);
        assert_eq!(info.info_hash, None);
    }

    #[test]
    fn other_schemes_are_refused() {
        assert!(matches!(
            parse_link("file:///etc/passwd"),
            Err(LinkError::Refused { .. })
        ));
        assert!(matches!(parse_link(""), Err(LinkError::Refused { .. })));
    }
}
