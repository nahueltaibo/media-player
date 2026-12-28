//! Torrent streaming for the app: adds torrents, serves their files over the loopback server,
//! steers downloads to the playhead, and searches for torrents.
//!
//! Every method blocks the calling thread on the engine's own runtime, so Kotlin calls them
//! from a background dispatcher.

// UniFFI hands exported functions owned strings.
#![allow(clippy::needless_pass_by_value)]

use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

use crate::network::{NetworkHealth, NetworkSetup};
use crate::torrent_subtitles::{
    MAX_SUBTITLE_BYTES, SUBTITLE_DOWNLOADS, SubtitleRequests, SubtitleStream, SubtitleText,
    TorrentSubtitle, is_subtitle_path, player_text, video_subtitles,
};

use torrentplayer_search::{
    CombinedProvider, EmberglowProvider, InternetArchiveProvider, Query, SearchProvider,
    SearchResponse,
};
use torrentplayer_stream::{ServerConfig, StreamId, StreamServer};
use torrentplayer_torrent::{
    BackendKind, EngineError, FileKind, Playback, StreamEngine, StreamEngineConfig, TorrentId,
    TorrentInfo, TorrentSource, TorrentState,
};

/// How many buckets [`StreamStats::pieces`] has, whatever the torrent's piece count.
const PIECE_BUCKETS: usize = 64;

/// Why a streaming call failed. Every message is safe to show.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error, uniffi::Error)]
pub enum StreamError {
    /// The link or query was refused before anything was fetched.
    #[error("{reason}")]
    Refused {
        /// A sentence the app can show.
        reason: String,
    },
    /// The torrent isn't added, or has no such file.
    #[error("{reason}")]
    NotFound {
        /// A sentence the app can show.
        reason: String,
    },
    /// Nothing answered in time: no peers for a magnet link, or a slow search.
    #[error("{reason}")]
    TimedOut {
        /// A sentence the app can show.
        reason: String,
    },
    /// The engine, the server or a search service failed.
    #[error("{reason}")]
    Failed {
        /// A sentence the app can show.
        reason: String,
    },
}

impl From<EngineError> for StreamError {
    fn from(error: EngineError) -> Self {
        match error {
            EngineError::MetadataTimeout => Self::TimedOut {
                reason: error.to_string(),
            },
            EngineError::UnknownTorrent | EngineError::UnknownFile => Self::NotFound {
                reason: error.to_string(),
            },
            EngineError::Source(_)
            | EngineError::UnsafePath(_)
            | EngineError::TooManyFiles
            | EngineError::InvalidTorrent(_) => Self::Refused {
                reason: error.to_string(),
            },
            EngineError::Unsupported(reason) => Self::Failed {
                reason: reason.to_owned(),
            },
            // librqbit's messages may hold local paths.
            EngineError::Engine(detail) => {
                tracing::warn!(%detail, "engine error");
                Self::Failed {
                    reason: "The torrent engine failed.".to_owned(),
                }
            }
        }
    }
}

/// One file of a torrent.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TorrentFile {
    /// The engine's index for the file.
    pub index: u32,
    /// Path inside the torrent, `/`-separated.
    pub path: String,
    /// Length in bytes.
    pub size_bytes: u64,
    /// Whether the extension is one the players can try as audio.
    pub audio: bool,
    /// Whether the extension is one the players can try as video.
    pub video: bool,
}

/// An added torrent.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TorrentSummary {
    /// Lowercase hex info hash.
    pub info_hash: String,
    /// Display name.
    pub name: String,
    /// Files, padding excluded.
    pub files: Vec<TorrentFile>,
}

/// What a torrent is doing, for the diagnostics screen and the cache.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct StreamStats {
    /// `starting`, `live`, `paused` or `error`.
    pub state: String,
    /// Bytes per second.
    pub download_bps: u64,
    /// Bytes per second.
    pub upload_bps: u64,
    /// Peers connected now.
    pub peers_live: u32,
    /// Peers learned about.
    pub peers_seen: u32,
    /// Verified bytes per file, indexed like [`TorrentFile::index`].
    pub file_bytes: Vec<u64>,
    /// Share of pieces present, 0 to 100, in 64 equal runs of the torrent.
    pub pieces: Vec<u8>,
    /// The engine's message when the torrent stopped with an error.
    pub error: Option<String>,
}

/// A torrent search result.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TorrentHit {
    /// The result's title, cleaned of control characters.
    pub title: String,
    /// A magnet or `.torrent` link [`Streamer::open`] accepts.
    pub link: String,
    /// Lowercase hex info hash, when the result gives one.
    pub info_hash: Option<String>,
    /// Total size in bytes, when known.
    pub size_bytes: Option<u64>,
    /// Seeders, when known.
    pub seeders: Option<u32>,
    /// Served by a web seed too (Internet Archive items), so it plays without peers.
    pub web_seed: bool,
    /// The search crate's rank score; higher is better.
    pub score: i32,
}

/// A file that matches a track title, best first.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TrackFileMatch {
    /// The file's index in the torrent.
    pub index: u32,
    /// Higher is better.
    pub score: u32,
}

/// What a torrent search looks for, which decides its categories and ranking.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum SearchMode {
    /// Movies and episodes, among everything; answers once the results settle.
    Video,
    /// Albums: audio categories, lossless first.
    Music,
    /// Audiobooks: audio categories, M4B and unabridged first.
    Books,
}

/// When the app serves torrent pieces to other peers.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, uniffi::Enum)]
pub enum UploadPolicy {
    /// Never.
    Off,
    /// Only the torrent being played, while it plays.
    WhilePlaying,
    /// Every added torrent.
    #[default]
    Always,
}

/// How the engine may use the network. Applies to every torrent, added now or later.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, uniffi::Record)]
pub struct NetworkRules {
    /// Downloads nothing, playback included, as on mobile data with Wi-Fi only on.
    pub downloads_paused: bool,
    /// Who gets uploads.
    pub upload: UploadPolicy,
    /// Bytes per second for everything together; `None` is unlimited.
    pub download_limit_bps: Option<u32>,
    /// Bytes per second for everything together; `None` is unlimited.
    pub upload_limit_bps: Option<u32>,
}

/// The file being played and its prioritization.
struct Current {
    info_hash: String,
    file: usize,
    playback: Playback,
}

/// The streaming engine, its loopback server and torrent search.
#[derive(uniffi::Object)]
pub struct Streamer {
    runtime: tokio::runtime::Runtime,
    engine: StreamEngine,
    server: StreamServer,
    search: CombinedProvider,
    swarm_dir: PathBuf,
    published: Mutex<HashMap<(String, usize), String>>,
    subtitles: Mutex<HashMap<(String, usize), (StreamId, SubtitleStream)>>,
    subtitle_requests: Mutex<SubtitleRequests>,
    subtitle_slots: tokio::sync::Semaphore,
    current: Mutex<Option<Current>>,
    rules: Mutex<NetworkRules>,
    network: torrentplayer_net::Network,
}

impl std::fmt::Debug for Streamer {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Streamer").finish_non_exhaustive()
    }
}

fn failed(reason: &str) -> StreamError {
    StreamError::Failed {
        reason: reason.to_owned(),
    }
}

fn file_of(info: &TorrentInfo, index: u32) -> Result<usize, StreamError> {
    let index = usize::try_from(index).map_err(|_| failed("bad file index"))?;
    if info.files.iter().any(|f| f.index == index) {
        Ok(index)
    } else {
        Err(StreamError::NotFound {
            reason: "The torrent has no such file.".to_owned(),
        })
    }
}

fn summary(info: &TorrentInfo) -> TorrentSummary {
    TorrentSummary {
        info_hash: info.info_hash.to_ascii_lowercase(),
        name: info.name.clone(),
        files: info
            .files
            .iter()
            .map(|f| TorrentFile {
                index: u32::try_from(f.index).unwrap_or(u32::MAX),
                path: f.path.clone(),
                size_bytes: f.len,
                audio: f.kind == FileKind::Audio,
                video: f.kind == FileKind::Video,
            })
            .collect(),
    }
}

/// Folds a piece bitfield into [`PIECE_BUCKETS`] percentages.
fn buckets(have: &[bool]) -> Vec<u8> {
    if have.is_empty() {
        return vec![0; PIECE_BUCKETS];
    }
    (0..PIECE_BUCKETS)
        .map(|b| {
            let start = b * have.len() / PIECE_BUCKETS;
            let end = ((b + 1) * have.len() / PIECE_BUCKETS)
                .max(start + 1)
                .min(have.len());
            let present = have[start..end].iter().filter(|p| **p).count();
            u8::try_from(present * 100 / (end - start)).unwrap_or(100)
        })
        .collect()
}

#[uniffi::export]
impl Streamer {
    /// Starts the engine with its files under `data_dir`, its traffic going through `network`,
    /// and the loopback server.
    ///
    /// # Errors
    ///
    /// Returns [`StreamError::Failed`] if the folder, the engine or the server can't start.
    #[uniffi::constructor]
    pub fn new(data_dir: String, network: NetworkSetup) -> Result<Arc<Self>, StreamError> {
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(4)
            .thread_name("engine")
            .enable_all()
            .build()
            .map_err(|_| failed("The engine's threads didn't start."))?;
        let root = PathBuf::from(data_dir);
        let mut config = StreamEngineConfig::new(root.clone());
        config.dht_state_dir = Some(root.clone());
        let (network, engine, server) = runtime.block_on(async {
            let network = torrentplayer_net::Network::start(
                crate::network::config(&network),
                torrentplayer_net::NetworkOptions::default(),
            )
            .await
            .map_err(|_| EngineError::Unsupported("The network manager didn't start."))?;
            let engine = StreamEngine::start_with_network(config, Some(network.clone())).await?;
            let server = StreamServer::start(ServerConfig::default())
                .await
                .map_err(|_| EngineError::Unsupported("The stream server didn't start."))?;
            Ok::<_, EngineError>((network, engine, server))
        })?;
        // Some providers' clients need the runtime while they are built.
        let guard = runtime.enter();
        // Searches go through the privacy mode too: they say what the user looks for.
        let client = |builder: reqwest::ClientBuilder| {
            network
                .configure_http(builder)
                .ok()
                .and_then(|b| b.build().ok())
                .ok_or_else(|| failed("The search client didn't start."))
        };
        let address = |url: &str| url::Url::parse(url).map_err(|_| failed("bad search address"));
        let search = CombinedProvider::new(vec![
            Box::new(InternetArchiveProvider::with_client(
                address(torrentplayer_search::ARCHIVE_BASE_URL)?,
                client(InternetArchiveProvider::client_builder())?,
            )),
            Box::new(EmberglowProvider::with_client(
                address(torrentplayer_search::DEFAULT_BASE_URL)?,
                client(EmberglowProvider::client_builder())?,
            )),
        ]);
        drop(guard);
        Ok(Arc::new(Self {
            runtime,
            engine,
            server,
            search,
            swarm_dir: root.join("torrentplayer-swarm"),
            published: Mutex::new(HashMap::new()),
            subtitles: Mutex::new(HashMap::new()),
            subtitle_requests: Mutex::new(SubtitleRequests::default()),
            subtitle_slots: tokio::sync::Semaphore::new(SUBTITLE_DOWNLOADS),
            current: Mutex::new(None),
            rules: Mutex::new(NetworkRules::default()),
            network,
        }))
    }

    /// Adds a torrent from a magnet or `.torrent` link, waiting up to `timeout_secs` for its
    /// metadata. Adding one that is already added returns it at once.
    ///
    /// # Errors
    ///
    /// [`StreamError::Refused`] for a bad link or an unsafe torrent, [`StreamError::TimedOut`]
    /// when no peer sends the metadata in time.
    pub fn open(&self, link: String, timeout_secs: u32) -> Result<TorrentSummary, StreamError> {
        let source = TorrentSource::parse_link(&link).map_err(|e| StreamError::Refused {
            reason: e.to_string(),
        })?;
        let added = self.runtime.block_on(async {
            tokio::time::timeout(
                Duration::from_secs(timeout_secs.into()),
                self.engine.add(source),
            )
            .await
        });
        match added {
            Ok(info) => {
                let info = info?;
                self.apply_rules();
                Ok(summary(&info))
            }
            Err(_) => Err(StreamError::TimedOut {
                reason: "No peer sent the torrent's details in time.".to_owned(),
            }),
        }
    }

    /// The torrent with this info hash, if it is added.
    #[must_use]
    pub fn added(&self, info_hash: String) -> Option<TorrentSummary> {
        let id = self.engine.torrent_with_hash(&info_hash)?;
        self.engine.info(id).ok().map(|info| summary(&info))
    }

    /// A loopback URL that streams one file, downloading what the player reads. The URL holds
    /// a secret token: don't log it.
    ///
    /// # Errors
    ///
    /// [`StreamError::NotFound`] if the torrent isn't added or has no such file.
    pub fn stream_url(&self, info_hash: String, file: u32) -> Result<String, StreamError> {
        let (id, info) = self.lookup(&info_hash)?;
        let file = file_of(&info, file)?;
        let key = (info.info_hash.to_ascii_lowercase(), file);
        if let Some(url) = self.published().get(&key) {
            return Ok(url.clone());
        }
        let source = self.runtime.block_on(self.engine.media_source(id, file))?;
        let url = self.server.publish(source).url;
        self.published().insert(key, url.clone());
        Ok(url)
    }

    /// The subtitle files that belong to video `file`, with their language and flags.
    ///
    /// # Errors
    ///
    /// [`StreamError::NotFound`] if the torrent isn't added or has no such file.
    pub fn subtitles(
        &self,
        info_hash: String,
        file: u32,
    ) -> Result<Vec<TorrentSubtitle>, StreamError> {
        let (_, info) = self.lookup(&info_hash)?;
        file_of(&info, file)?;
        let files = summary(&info).files;
        let video = files
            .iter()
            .find(|f| f.index == file)
            .ok_or_else(|| failed("bad file index"))?;
        Ok(video_subtitles(video, &files))
    }

    /// A loopback URL serving subtitle `file` as SRT or VTT. Downloads the file first, behind
    /// the playhead and at most [`SUBTITLE_DOWNLOADS`] at a time, waiting up to
    /// `timeout_secs`. `request` groups calls that [`Streamer::cancel_subtitles`] stops
    /// together. The URL holds a secret token.
    ///
    /// # Errors
    ///
    /// [`StreamError::NotFound`] if the torrent isn't added or has no such file,
    /// [`StreamError::TimedOut`] if it didn't download in time, [`StreamError::Refused`] if it
    /// isn't a subtitle file, is too large or holds nothing to show, and
    /// [`StreamError::Failed`] once its request is cancelled.
    pub fn subtitle_url(
        &self,
        info_hash: String,
        file: u32,
        timeout_secs: u32,
        request: u64,
    ) -> Result<SubtitleStream, StreamError> {
        let (id, info) = self.lookup(&info_hash)?;
        let file = file_of(&info, file)?;
        let refused = |reason: &str| StreamError::Refused {
            reason: reason.to_owned(),
        };
        let path = info
            .files
            .iter()
            .find(|f| f.index == file)
            .map(|f| f.path.clone())
            .ok_or_else(|| failed("bad file index"))?;
        if !is_subtitle_path(&path) {
            return Err(refused("That file isn't a subtitle file."));
        }
        let key = (info.info_hash.to_ascii_lowercase(), file);
        if let Some((_, stream)) = self.served_subtitles().get(&key) {
            return Ok(stream.clone());
        }
        let cancelled = || failed("The subtitle download was cancelled.");
        let cancel = self
            .subtitle_requests()
            .start(request)
            .ok_or_else(cancelled)?;
        let read = self.runtime.block_on(async {
            let download = tokio::time::timeout(Duration::from_secs(timeout_secs.into()), async {
                let _slot = self.subtitle_slots.acquire().await;
                self.engine
                    .read_small_file(id, file, MAX_SUBTITLE_BYTES)
                    .await
            });
            tokio::select! {
                () = cancel.cancelled() => None,
                read = download => Some(read),
            }
        });
        self.subtitle_requests().finish(request);
        let bytes = read
            .ok_or_else(cancelled)?
            .map_err(|_| StreamError::TimedOut {
                reason: "The subtitle file didn't download in time.".to_owned(),
            })?
            .map_err(|e| match e {
                EngineError::Unsupported(_) => refused("The subtitle file is too large."),
                e => e.into(),
            })?;
        let (text, vtt) = player_text(&path, &bytes)
            .ok_or_else(|| refused("The subtitle file has no lines to show."))?;
        let published = self.server.publish(Arc::new(SubtitleText {
            bytes: Arc::new(text.into_bytes()),
            vtt,
        }));
        let stream = SubtitleStream {
            url: published.url,
            vtt,
        };
        let mut served = self.served_subtitles();
        // Another call may have served it meanwhile; one copy is enough.
        if let Some((_, first)) = served.get(&key) {
            self.server.unpublish(published.id);
            return Ok(first.clone());
        }
        served.insert(key, (published.id, stream.clone()));
        Ok(stream)
    }

    /// Stops the subtitle downloads of `request`; its later calls fail at once.
    pub fn cancel_subtitles(&self, request: u64) {
        self.subtitle_requests().cancel(request);
    }

    /// Makes `file` the one being played: its pieces at the playhead come first. Replaces the
    /// file played before.
    ///
    /// # Errors
    ///
    /// [`StreamError::NotFound`] if the torrent isn't added or has no such file.
    pub fn play(&self, info_hash: String, file: u32) -> Result<(), StreamError> {
        let (id, info) = self.lookup(&info_hash)?;
        let file = file_of(&info, file)?;
        let hash = info.info_hash.to_ascii_lowercase();
        if self
            .current()
            .as_ref()
            .is_some_and(|c| c.info_hash == hash && c.file == file)
        {
            return Ok(());
        }
        // The previous playback stops prioritizing when dropped.
        *self.current() = None;
        let playback = self.runtime.block_on(self.engine.start_playback(
            id,
            file,
            torrentplayer_prioritize::Config::default(),
        ))?;
        *self.current() = Some(Current {
            info_hash: hash,
            file,
            playback,
        });
        self.apply_rules();
        Ok(())
    }

    /// Reports the player's position in the file being played. Seeks take effect at once.
    pub fn report_position(&self, position_ms: u64, duration_ms: Option<u64>) {
        #[allow(clippy::cast_precision_loss)]
        let seconds = |ms: u64| ms as f64 / 1000.0;
        if let Some(current) = self.current().as_ref() {
            let _guard = self.runtime.enter();
            current
                .playback
                .update(seconds(position_ms), duration_ms.map(seconds));
        }
    }

    /// Stops prioritizing the file being played. Its download carries on in the background.
    pub fn stop_playback(&self) {
        *self.current() = None;
        self.apply_rules();
    }

    /// Replaces the network rules; they take effect at once.
    pub fn set_rules(&self, rules: NetworkRules) {
        let limit = |bps: Option<u32>| bps.and_then(std::num::NonZeroU32::new);
        *self.rules.lock().unwrap_or_else(PoisonError::into_inner) = rules;
        self.runtime.block_on(self.engine.set_rate_limits(
            limit(rules.download_limit_bps),
            limit(rules.upload_limit_bps),
        ));
        self.apply_rules();
    }

    /// Switches the privacy mode. Outside direct mode nothing connects until the new mode is
    /// verified, and torrents keep their progress.
    ///
    /// # Errors
    ///
    /// [`StreamError::Failed`] if the network manager has stopped.
    pub fn set_network(&self, network: NetworkSetup) -> Result<NetworkHealth, StreamError> {
        let status = self
            .runtime
            .block_on(self.engine.apply_network(crate::network::config(&network)))
            .map_err(|e| failed(&e.to_string()))?;
        Ok(crate::network::health(&status))
    }

    /// Where the privacy mode stands now.
    #[must_use]
    pub fn network_health(&self) -> NetworkHealth {
        crate::network::health(&self.network.status())
    }

    /// The rules in force.
    #[must_use]
    pub fn rules(&self) -> NetworkRules {
        *self.rules.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// The torrent's live statistics. Also schedules complete audio and video files to be
    /// saved as normal files (see [`Streamer::saved_file`]).
    ///
    /// # Errors
    ///
    /// [`StreamError::NotFound`] if the torrent isn't added.
    pub fn stats(&self, info_hash: String) -> Result<StreamStats, StreamError> {
        let (id, _) = self.lookup(&info_hash)?;
        let (stats, have) = self.runtime.block_on(self.engine.stats_and_have(id))?;
        // Saving runs as a task on the engine's runtime.
        let guard = self.runtime.enter();
        self.engine.save_completed_files(id, &have)?;
        drop(guard);
        Ok(StreamStats {
            state: match stats.state {
                TorrentState::Initializing => "starting",
                TorrentState::Live => "live",
                TorrentState::Paused => "paused",
                TorrentState::Error => "error",
            }
            .to_owned(),
            download_bps: stats.download_bps,
            upload_bps: stats.upload_bps,
            peers_live: stats.peers_live,
            peers_seen: stats.peers_seen,
            file_bytes: stats.file_progress,
            pieces: buckets(&have),
            // The engine's message may hold local paths.
            error: stats
                .error
                .map(|_| "The torrent stopped with an error.".to_owned()),
        })
    }

    /// Where the complete file was saved as a normal file, once it has been. The app may move
    /// it: the engine plays from its own piece store, not from this copy.
    ///
    /// # Errors
    ///
    /// [`StreamError::NotFound`] if the torrent isn't added or has no such file.
    pub fn saved_file(&self, info_hash: String, file: u32) -> Result<Option<String>, StreamError> {
        let (id, info) = self.lookup(&info_hash)?;
        let file = file_of(&info, file)?;
        let status = self
            .runtime
            .block_on(self.engine.file_save_status(id, file))?;
        Ok(status.path.map(|p| p.to_string_lossy().into_owned()))
    }

    /// Why a complete file has no saved copy yet: `saving` while its pieces are copied out, the
    /// last error, or `waiting` until it is complete or queued. `None` once it is saved.
    ///
    /// # Errors
    ///
    /// [`StreamError::NotFound`] if the torrent isn't added or has no such file.
    pub fn save_state(&self, info_hash: String, file: u32) -> Result<Option<String>, StreamError> {
        let (id, info) = self.lookup(&info_hash)?;
        let file = file_of(&info, file)?;
        let status = self
            .runtime
            .block_on(self.engine.file_save_status(id, file))?;
        Ok(match status {
            s if s.path.is_some() => None,
            s if s.error.is_some() => s.error,
            s if s.saving => Some("saving".to_owned()),
            _ => Some("waiting".to_owned()),
        })
    }

    /// Downloads a whole file in the background, after whatever is being played.
    ///
    /// # Errors
    ///
    /// [`StreamError::NotFound`] if the torrent isn't added or has no such file.
    pub fn download(&self, info_hash: String, file: u32) -> Result<(), StreamError> {
        let (id, info) = self.lookup(&info_hash)?;
        let file = file_of(&info, file)?;
        Ok(self.runtime.block_on(self.engine.download_file(id, file))?)
    }

    /// Downloads the start and end of a file behind the playing file's pieces, so it starts at
    /// once when it plays next. Only torrentplayer-swarm torrents can fetch part of a file; on
    /// librqbit this does nothing, as selecting the whole file would compete with playback.
    ///
    /// # Errors
    ///
    /// [`StreamError::NotFound`] if the torrent isn't added or has no such file.
    pub fn prefetch(&self, info_hash: String, file: u32) -> Result<(), StreamError> {
        let (id, info) = self.lookup(&info_hash)?;
        let file = file_of(&info, file)?;
        if self.engine.backend(id)? != BackendKind::Swarm {
            tracing::debug!(torrent = id, file, "librqbit can't prefetch part of a file");
            return Ok(());
        }
        self.runtime
            .block_on(self.engine.prefetch_file(id, Some(file)))?;
        Ok(())
    }

    /// Stops what [`Streamer::prefetch`] asked for. Downloaded pieces stay, and playing the
    /// file still downloads what it needs.
    ///
    /// # Errors
    ///
    /// [`StreamError::NotFound`] if the torrent isn't added or has no such file.
    pub fn stop_prefetch(&self, info_hash: String, file: u32) -> Result<(), StreamError> {
        let (id, info) = self.lookup(&info_hash)?;
        let file = file_of(&info, file)?;
        if self.engine.backend(id)? != BackendKind::Swarm {
            return Ok(());
        }
        self.runtime
            .block_on(self.engine.stop_downloading_file(id, file))?;
        Ok(())
    }

    /// Removes a torrent and deletes its downloaded pieces. Saved files the app moved away
    /// are kept.
    ///
    /// # Errors
    ///
    /// [`StreamError::Failed`] if the engine fails to stop it.
    pub fn remove(&self, info_hash: String) -> Result<(), StreamError> {
        let hash = info_hash.to_ascii_lowercase();
        if self.current().as_ref().is_some_and(|c| c.info_hash == hash) {
            *self.current() = None;
        }
        self.published().retain(|(h, _), _| *h != hash);
        self.served_subtitles().retain(|(h, _), (id, _)| {
            if *h == hash {
                self.server.unpublish(*id);
            }
            *h != hash
        });
        if let Some(id) = self.engine.torrent_with_hash(&hash) {
            self.runtime.block_on(self.engine.remove(id))?;
        }
        // Only a 40-hex name can name a folder inside the store.
        if hash.len() == 40 && hash.bytes().all(|b| b.is_ascii_hexdigit()) {
            let dir = self.swarm_dir.join(&hash);
            if dir.exists() {
                std::fs::remove_dir_all(&dir)
                    .map_err(|_| failed("The torrent's files couldn't be deleted."))?;
            }
        }
        Ok(())
    }

    /// Info hashes of the added torrents.
    #[must_use]
    pub fn torrents(&self) -> Vec<String> {
        self.engine
            .torrent_ids()
            .into_iter()
            .filter_map(|id| self.engine.info(id).ok())
            .map(|info| info.info_hash.to_ascii_lowercase())
            .collect()
    }

    /// Bytes the engine's piece store takes on disk, saved files included.
    #[must_use]
    pub fn store_bytes(&self) -> u64 {
        fn size(path: &std::path::Path) -> u64 {
            let Ok(entries) = std::fs::read_dir(path) else {
                return 0;
            };
            entries
                .filter_map(Result::ok)
                .map(|e| match e.file_type() {
                    Ok(t) if t.is_dir() => size(&e.path()),
                    Ok(t) if t.is_file() => e.metadata().map_or(0, |m| m.len()),
                    _ => 0,
                })
                .sum()
        }
        size(&self.swarm_dir)
    }

    /// Searches public torrent indexes and the Internet Archive, best result first. `mode`
    /// [`SearchMode::Music`] and [`SearchMode::Books`] limit the search to audio categories and
    /// rank for albums or audiobooks; a video search answers once [`video_settled`].
    ///
    /// # Errors
    ///
    /// [`StreamError::Refused`] for a bad query, [`StreamError::Failed`] when every service
    /// fails.
    pub fn search(&self, query: String, mode: SearchMode) -> Result<Vec<TorrentHit>, StreamError> {
        let refused = |e: torrentplayer_search::SearchError| StreamError::Refused {
            reason: e.to_string(),
        };
        let mut query = Query::parse(&query).map_err(refused)?;
        match mode {
            SearchMode::Video => {}
            SearchMode::Music => query = query.with_categories(&[3000]).map_err(refused)?,
            SearchMode::Books => query = query.with_books(),
        }
        let latest: Mutex<Option<SearchResponse>> = Mutex::new(None);
        let response = self
            .runtime
            .block_on(async {
                let mut report = |p: torrentplayer_search::SearchProgress| {
                    *latest.lock().unwrap_or_else(PoisonError::into_inner) = Some(p.response);
                };
                let mut search = self.search.search_progressive(&query, &mut report);
                let started = tokio::time::Instant::now();
                loop {
                    let waited = started.elapsed();
                    if waited >= SEARCH_TIMEOUT {
                        return Err(());
                    }
                    let tick = SEARCH_TICK.min(SEARCH_TIMEOUT.saturating_sub(waited));
                    match tokio::time::timeout(tick, &mut search).await {
                        Ok(done) => return Ok(done),
                        Err(_) if mode == SearchMode::Video => {
                            let found = latest
                                .lock()
                                .unwrap_or_else(PoisonError::into_inner)
                                .clone();
                            let count = found.as_ref().map_or(0, |r| r.results.len());
                            if video_settled(started.elapsed(), count) {
                                return Ok(Ok(found.unwrap_or_default()));
                            }
                        }
                        Err(_) => {}
                    }
                }
            })
            .map_err(|()| StreamError::TimedOut {
                reason: "The search took too long.".to_owned(),
            })?
            .map_err(|e| failed(&e.to_string()))?;
        Ok(response
            .results
            .into_iter()
            .filter(|r| !r.suspicious)
            .map(|r| TorrentHit {
                link: r.magnet.clone().unwrap_or_else(|| r.link.clone()),
                title: r.title,
                info_hash: r.info_hash.map(|h| h.to_ascii_lowercase()),
                size_bytes: r.size_bytes,
                seeders: r.seeders,
                web_seed: r.web_seed,
                score: r.watch_score,
            })
            .collect())
    }
}

const SEARCH_TIMEOUT: Duration = Duration::from_secs(30);
const SEARCH_TICK: Duration = Duration::from_millis(250);

/// Whether a video search has enough to answer before its slowest indexers. The fast ones
/// hold the well-seeded releases; waiting for the last one cost 10–25 s on a phone.
fn video_settled(waited: Duration, results: usize) -> bool {
    (waited >= Duration::from_secs(3) && results >= 20)
        || (waited >= Duration::from_secs(5) && results > 0)
        || waited >= Duration::from_secs(10)
}

impl Streamer {
    /// Pauses or resumes every torrent and sets who uploads, from the rules and what plays.
    /// librqbit can't stop uploading one torrent, so there only pausing applies.
    fn apply_rules(&self) {
        let rules = self.rules();
        let playing = self.current().as_ref().map(|c| c.info_hash.clone());
        for id in self.engine.torrent_ids() {
            let Ok(info) = self.engine.info(id) else {
                continue;
            };
            let upload = match rules.upload {
                UploadPolicy::Off => false,
                UploadPolicy::Always => true,
                UploadPolicy::WhilePlaying => {
                    playing.as_deref() == Some(info.info_hash.to_ascii_lowercase().as_str())
                }
            };
            let _ = self.engine.set_upload_enabled(id, upload);
            if let Err(error) = self
                .runtime
                .block_on(self.engine.set_paused(id, rules.downloads_paused))
            {
                tracing::warn!(%error, "couldn't pause or resume a torrent");
            }
        }
    }

    /// One file's media source and the runtime that drives it, for the desktop's audio output.
    pub(crate) fn media(
        &self,
        info_hash: &str,
        file: u32,
    ) -> Result<
        (
            Arc<dyn torrentplayer_stream::MediaSource>,
            tokio::runtime::Handle,
        ),
        StreamError,
    > {
        let (id, info) = self.lookup(info_hash)?;
        let file = file_of(&info, file)?;
        let source = self.runtime.block_on(self.engine.media_source(id, file))?;
        Ok((source, self.runtime.handle().clone()))
    }

    fn lookup(&self, info_hash: &str) -> Result<(TorrentId, TorrentInfo), StreamError> {
        let id = self
            .engine
            .torrent_with_hash(info_hash)
            .ok_or_else(|| StreamError::NotFound {
                reason: "The torrent isn't added.".to_owned(),
            })?;
        Ok((id, self.engine.info(id)?))
    }

    fn published(&self) -> std::sync::MutexGuard<'_, HashMap<(String, usize), String>> {
        self.published
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
    }

    fn served_subtitles(
        &self,
    ) -> std::sync::MutexGuard<'_, HashMap<(String, usize), (StreamId, SubtitleStream)>> {
        self.subtitles
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
    }

    fn subtitle_requests(&self) -> std::sync::MutexGuard<'_, SubtitleRequests> {
        self.subtitle_requests
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
    }

    fn current(&self) -> std::sync::MutexGuard<'_, Option<Current>> {
        self.current.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

impl Drop for Streamer {
    fn drop(&mut self) {
        *self.current() = None;
        self.runtime.block_on(self.engine.shutdown());
        self.network.shutdown();
    }
}

/// The files among `files` whose names match `title` (a track title, perhaps with its artist),
/// best first. `torrent_title` counts as part of every path. Pass audio files only.
#[uniffi::export]
#[must_use]
pub fn match_track_files(
    title: String,
    torrent_title: String,
    files: Vec<TorrentFile>,
) -> Vec<TrackFileMatch> {
    torrentplayer_search::tracks::match_tracks(
        &title,
        &torrent_title,
        files.iter().map(|f| (f.index as usize, f.path.as_str())),
    )
    .into_iter()
    .map(|m| TrackFileMatch {
        index: u32::try_from(m.index).unwrap_or(u32::MAX),
        score: m.score,
    })
    .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    const SRT: &[u8] = b"1\n00:00:01,000 --> 00:00:02,000\nHello\n";

    /// A librqbit seeder on loopback with a video, its subtitles and a subtitle too large to
    /// read; returns the seeder (keep it alive), its folder, its address and the torrent.
    fn seed(
        runtime: &tokio::runtime::Runtime,
    ) -> (
        Arc<librqbit::Session>,
        tempfile::TempDir,
        std::net::SocketAddr,
        TorrentSource,
    ) {
        use librqbit::{
            AddTorrent, AddTorrentOptions, CreateTorrentOptions, ListenerOptions, Session,
            SessionOptions, create_torrent, spawn_utils::BlockingSpawner,
        };
        let dir = tempfile::tempdir().unwrap();
        let folder = dir.path().join("Show.S01E02");
        std::fs::create_dir_all(folder.join("Subs")).unwrap();
        std::fs::write(folder.join("Show.S01E02.mkv"), vec![7u8; 1024 * 1024]).unwrap();
        std::fs::write(folder.join("Subs").join("2_English.srt"), SRT).unwrap();
        let big = usize::try_from(MAX_SUBTITLE_BYTES).unwrap() + 1;
        std::fs::write(folder.join("Subs").join("9_Huge.srt"), vec![b'a'; big]).unwrap();
        runtime.block_on(async {
            let created = create_torrent(
                &folder,
                CreateTorrentOptions {
                    name: None,
                    trackers: Vec::new(),
                    piece_length: Some(256 * 1024),
                },
                &BlockingSpawner::new(4),
            )
            .await
            .unwrap();
            let torrent = created.as_bytes().unwrap();
            let seeder = Session::new_with_opts(
                dir.path().to_path_buf(),
                SessionOptions {
                    dht: None,
                    disable_trackers: true,
                    disable_local_service_discovery: true,
                    listen: Some(ListenerOptions {
                        listen_addr: (std::net::Ipv4Addr::LOCALHOST, 0).into(),
                        enable_upnp_port_forwarding: false,
                        ..ListenerOptions::default()
                    }),
                    ..SessionOptions::default()
                },
            )
            .await
            .unwrap();
            seeder
                .add_torrent(
                    AddTorrent::from_bytes(torrent.clone()),
                    Some(AddTorrentOptions {
                        overwrite: true,
                        output_folder: Some(folder.to_string_lossy().into_owned()),
                        ..AddTorrentOptions::default()
                    }),
                )
                .await
                .unwrap()
                .into_handle()
                .unwrap()
                .wait_until_initialized()
                .await
                .unwrap();
            let addr = seeder.listen_addr().unwrap();
            let source = TorrentSource::from_file_bytes(torrent).unwrap();
            (seeder, dir, addr, source)
        })
    }

    #[test]
    fn subtitles_are_listed_served_once_and_unpublished_with_their_torrent() {
        let seeder_runtime = tokio::runtime::Runtime::new().unwrap();
        let (_seeder, _seed_dir, addr, source) = seed(&seeder_runtime);
        let dir = tempfile::tempdir().unwrap();
        let streamer = Streamer::new(
            dir.path().to_string_lossy().into_owned(),
            NetworkSetup::Direct,
        )
        .unwrap();
        let info = streamer
            .runtime
            .block_on(streamer.engine.add_with_peers(source, vec![addr]))
            .unwrap();
        let hash = info.info_hash.to_ascii_lowercase();
        let index = |name: &str| {
            let found = info.files.iter().find(|f| f.path.ends_with(name)).unwrap();
            u32::try_from(found.index).unwrap()
        };
        let (video, english, huge) = (
            index("Show.S01E02.mkv"),
            index("2_English.srt"),
            index("9_Huge.srt"),
        );

        // The torrent's file order follows the directory listing, which differs between machines.
        let mut listed = streamer.subtitles(hash.clone(), video).unwrap();
        listed.sort_by_key(|s| s.index);
        let mut expected = [(english, Some("en")), (huge, None)];
        expected.sort_by_key(|(index, _)| *index);
        assert_eq!(
            listed
                .iter()
                .map(|s| (s.index, s.language.as_deref()))
                .collect::<Vec<_>>(),
            expected
        );

        let served = streamer.subtitle_url(hash.clone(), english, 60, 1).unwrap();
        assert!(!served.vtt);
        let get = |url: &str| {
            let url = url.to_owned();
            std::thread::spawn(move || reqwest::blocking::get(url).unwrap())
                .join()
                .unwrap()
        };
        assert_eq!(get(&served.url).bytes().unwrap().as_ref(), SRT);
        // Served once: a second call answers from the cache, even for a cancelled request.
        streamer.cancel_subtitles(2);
        assert_eq!(
            streamer.subtitle_url(hash.clone(), english, 0, 2),
            Ok(served.clone())
        );

        assert!(matches!(
            streamer.subtitle_url(hash.clone(), huge, 60, 1),
            Err(StreamError::Refused { .. })
        ));
        assert!(matches!(
            streamer.subtitle_url(hash.clone(), video, 60, 1),
            Err(StreamError::Refused { .. })
        ));
        assert!(matches!(
            streamer.subtitle_url(hash.clone(), 99, 60, 1),
            Err(StreamError::NotFound { .. })
        ));
        assert!(
            streamer.subtitle_requests().is_idle(),
            "finished calls leave nothing"
        );
        streamer.cancel_subtitles(1);
        assert!(matches!(
            streamer.subtitle_url(hash.clone(), huge, 60, 1),
            Err(StreamError::Failed { .. })
        ));

        streamer.remove(hash.clone()).unwrap();
        assert!(streamer.served_subtitles().is_empty());
        assert_eq!(get(&served.url).status(), reqwest::StatusCode::NOT_FOUND);
        assert!(matches!(
            streamer.subtitles(hash, video),
            Err(StreamError::NotFound { .. })
        ));
    }

    #[test]
    fn a_cancelled_request_stops_waiting_for_its_download() {
        let dir = tempfile::tempdir().unwrap();
        let streamer = Streamer::new(
            dir.path().to_string_lossy().into_owned(),
            NetworkSetup::Direct,
        )
        .unwrap();
        // No peer has it, so the download waits until cancelled.
        let seeder_runtime = tokio::runtime::Runtime::new().unwrap();
        let (seeder, _seed_dir, _addr, source) = seed(&seeder_runtime);
        drop(seeder);
        let info = streamer
            .runtime
            .block_on(streamer.engine.add_with_peers(source, Vec::new()))
            .unwrap();
        let english = info
            .files
            .iter()
            .find(|f| f.path.ends_with("2_English.srt"))
            .map(|f| u32::try_from(f.index).unwrap())
            .unwrap();
        let hash = info.info_hash.to_ascii_lowercase();
        let waiting = {
            let streamer = Arc::clone(&streamer);
            std::thread::spawn(move || streamer.subtitle_url(hash, english, 600, 7))
        };
        while streamer.subtitle_requests().is_idle() {
            std::thread::sleep(Duration::from_millis(10));
        }
        streamer.cancel_subtitles(7);
        assert!(matches!(
            waiting.join().unwrap(),
            Err(StreamError::Failed { .. })
        ));
    }

    #[test]
    fn a_video_search_answers_before_its_slowest_indexers() {
        let s = Duration::from_secs;
        assert!(!video_settled(s(1), 200));
        assert!(video_settled(s(3), 20));
        assert!(!video_settled(s(4), 5));
        assert!(video_settled(s(5), 5));
        assert!(!video_settled(s(9), 0));
        assert!(video_settled(s(10), 0));
    }

    #[test]
    fn buckets_fold_pieces_into_percentages() {
        let mut have = vec![false; 128];
        have[..64].fill(true);
        let b = buckets(&have);
        assert_eq!(b.len(), PIECE_BUCKETS);
        assert!(b[..32].iter().all(|p| *p == 100));
        assert!(b[32..].iter().all(|p| *p == 0));
        assert_eq!(buckets(&[true; 3]).len(), PIECE_BUCKETS);
        assert_eq!(buckets(&[]), vec![0; PIECE_BUCKETS]);
    }

    #[test]
    fn rules_apply_to_the_engine_and_default_to_uploading() {
        let dir = tempfile::tempdir().unwrap();
        let streamer = Streamer::new(
            dir.path().to_string_lossy().into_owned(),
            NetworkSetup::Direct,
        )
        .unwrap();
        assert_eq!(streamer.rules().upload, UploadPolicy::Always);
        let rules = NetworkRules {
            downloads_paused: true,
            upload: UploadPolicy::WhilePlaying,
            download_limit_bps: Some(500_000),
            upload_limit_bps: Some(0),
        };
        streamer.set_rules(rules);
        assert_eq!(streamer.rules(), rules);
    }

    #[test]
    fn nothing_connects_while_the_proxy_is_down() {
        let dir = tempfile::tempdir().unwrap();
        let proxy = NetworkSetup::Socks5 {
            host: "127.0.0.1".into(),
            port: 9,
            username: None,
            password: None,
        };
        let streamer = Streamer::new(dir.path().to_string_lossy().into_owned(), proxy).unwrap();
        let health = streamer.network_health();
        assert_eq!(health.mode, "socks5");
        assert!(!health.traffic_allowed);
        assert!(
            streamer
                .search("Glenn Miller".into(), SearchMode::Music)
                .is_err()
        );

        let direct = streamer.set_network(NetworkSetup::Direct).unwrap();
        assert_eq!(direct.state, "direct");
        assert!(direct.traffic_allowed);
    }

    #[test]
    fn track_files_match_by_title() {
        let file = |index, path: &str| TorrentFile {
            index,
            path: path.to_owned(),
            size_bytes: 1,
            audio: true,
            video: false,
        };
        let matches = match_track_files(
            "Time".to_owned(),
            "Pink Floyd - The Dark Side of the Moon".to_owned(),
            vec![file(0, "01 - Speak to Me.flac"), file(3, "04 - Time.flac")],
        );
        assert_eq!(matches.first().map(|m| m.index), Some(3));
    }
}
