//! The online catalogs and subtitle search the app browses, exported to Kotlin through `UniFFI`.
//!
//! `mediaplayer-ffi` links this crate into its library; nothing here touches torrents.

// UniFFI's scaffolding is extern "C" code; nothing in this crate writes `unsafe` itself.
#![allow(unsafe_code)]

mod book_catalog;
mod catalog;
mod catalog_cache;
mod listenbrainz;
mod subtitles;
mod video_catalog;
mod web_catalog;
pub use book_catalog::{BookDetail, BookHit, OpenLibrary};
pub use catalog::{
    Catalog, CatalogAlbum, CatalogAlbumDetail, CatalogArtist, CatalogError, CatalogTrack,
};
pub use listenbrainz::{ListenBrainz, SimilarArtist};
pub use subtitles::{
    OpenSubtitles, SubtitleDownload, SubtitleError, SubtitleHit, SubtitleQuery, opensubtitles_hash,
};
pub use video_catalog::{
    CastMember, EpisodeDetail, ExternalIds, MovieDetail, SeasonDetail, SeasonSummary, ShowDetail,
    TmdbCatalog, VideoHit, VideoKind,
};
pub use web_catalog::{WebCatalog, WebSource};

uniffi::setup_scaffolding!();
