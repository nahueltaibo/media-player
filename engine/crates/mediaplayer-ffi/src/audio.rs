//! Audio output for the desktop app: one file or torrent stream at a time, decoded with symphonia
//! through rodio.
//!
//! The audio device isn't `Send` on every platform, so a dedicated thread owns it and the
//! [`AudioOutput`] handle talks to that thread over a channel. Android plays through Media3, so
//! there the same API exists (`UniFFI` checks every export when the library loads) but
//! [`AudioOutput::new`] fails.

use std::sync::{Arc, Mutex, mpsc};

use crate::stream::Streamer;

/// Why the audio output refused a request.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error, uniffi::Error)]
pub enum AudioError {
    /// No device, or an unreadable file.
    #[error("{reason}")]
    Failed {
        /// A sentence the app can show.
        reason: String,
    },
    /// The file is in a format the desktop decoders don't read, such as Opus.
    #[error("{reason}")]
    UnsupportedFormat {
        /// What the decoder said.
        reason: String,
    },
}

/// Opens `path` for decoding, telling a format the decoders don't read from other failures.
#[cfg(not(target_os = "android"))]
pub(crate) fn decode_file(
    path: &str,
) -> Result<rodio::Decoder<std::io::BufReader<std::fs::File>>, AudioError> {
    use rodio::decoder::DecoderError;
    let file = std::fs::File::open(path).map_err(failed)?;
    rodio::Decoder::try_from(file).map_err(|e| match e {
        DecoderError::UnrecognizedFormat => AudioError::UnsupportedFormat {
            reason: e.to_string(),
        },
        DecoderError::DecodeError(reason) if reason.contains("unsupported") => {
            AudioError::UnsupportedFormat {
                reason: reason.to_owned(),
            }
        }
        other => failed(other),
    })
}

// Takes the error by value so it fits `map_err(failed)`.
#[allow(clippy::needless_pass_by_value)]
fn failed(reason: impl ToString) -> AudioError {
    AudioError::Failed {
        reason: reason.to_string(),
    }
}

/// Where playback is, polled by the app a few times a second.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct AudioStatus {
    /// Sound is coming out.
    pub playing: bool,
    /// Position in the loaded file.
    pub position_ms: u64,
    /// The file's length, when its container says.
    pub duration_ms: Option<u64>,
    /// The loaded file played to its end.
    pub finished: bool,
    /// A stream is waiting for data while it should play.
    pub buffering: bool,
    /// Why a stream stopped, such as an unsupported format.
    pub error: Option<String>,
}

impl AudioStatus {
    fn idle() -> Self {
        Self {
            playing: false,
            position_ms: 0,
            duration_ms: None,
            finished: false,
            buffering: false,
            error: None,
        }
    }
}

#[cfg_attr(target_os = "android", allow(dead_code))]
enum Command {
    Load {
        path: String,
        start_ms: u64,
        reply: mpsc::Sender<Result<(), AudioError>>,
    },
    LoadStream {
        streamer: Arc<Streamer>,
        info_hash: String,
        file: u32,
        start_ms: u64,
        reply: mpsc::Sender<Result<(), AudioError>>,
    },
    Play,
    Pause,
    Seek {
        position_ms: u64,
        reply: mpsc::Sender<Result<(), AudioError>>,
    },
    SetVolume(f32),
    SetSpeed(f32),
    Status(mpsc::Sender<AudioStatus>),
}

/// The desktop's audio device, playing one loaded file or stream.
#[derive(uniffi::Object)]
pub struct AudioOutput {
    commands: Mutex<mpsc::Sender<Command>>,
}

impl std::fmt::Debug for AudioOutput {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("AudioOutput")
    }
}

#[uniffi::export]
impl AudioOutput {
    /// Opens the default output device.
    ///
    /// # Errors
    ///
    /// Fails when there's no audio device, and always on Android.
    #[uniffi::constructor]
    pub fn new() -> Result<Arc<Self>, AudioError> {
        let commands = Self::start()?;
        Ok(Arc::new(Self {
            commands: Mutex::new(commands),
        }))
    }

    /// Replaces what's loaded with the file at `path`, paused at `start_ms`.
    ///
    /// # Errors
    ///
    /// Fails when the file can't be opened or decoded.
    pub fn load(&self, path: String, start_ms: u64) -> Result<(), AudioError> {
        let (reply, answer) = mpsc::channel();
        self.send(Command::Load {
            path,
            start_ms,
            reply,
        })?;
        answer.recv().map_err(failed)?
    }

    /// Replaces what's loaded with one file of an added torrent, paused at `start_ms`. It plays
    /// as it downloads: [`AudioStatus::buffering`] says when it waits for data, and a format
    /// it can't decode shows in [`AudioStatus::error`].
    ///
    /// # Errors
    ///
    /// Fails when the torrent isn't added or has no such file.
    pub fn load_stream(
        &self,
        streamer: Arc<Streamer>,
        info_hash: String,
        file: u32,
        start_ms: u64,
    ) -> Result<(), AudioError> {
        let (reply, answer) = mpsc::channel();
        self.send(Command::LoadStream {
            streamer,
            info_hash,
            file,
            start_ms,
            reply,
        })?;
        answer.recv().map_err(failed)?
    }

    /// Starts or resumes playback.
    pub fn play(&self) {
        let _ = self.send(Command::Play);
    }

    /// Pauses playback.
    pub fn pause(&self) {
        let _ = self.send(Command::Pause);
    }

    /// Moves to `position_ms` in what's loaded.
    ///
    /// # Errors
    ///
    /// Fails when the format can't seek or nothing is loaded.
    pub fn seek(&self, position_ms: u64) -> Result<(), AudioError> {
        let (reply, answer) = mpsc::channel();
        self.send(Command::Seek { position_ms, reply })?;
        answer.recv().map_err(failed)?
    }

    /// Sets the volume, from 0 (silent) to 1 (as recorded).
    pub fn set_volume(&self, volume: f32) {
        let _ = self.send(Command::SetVolume(volume.clamp(0.0, 1.0)));
    }

    /// Sets the playback speed, from 0.5 to 3; voices keep their pitch. It applies to what's
    /// loaded now and to everything loaded after.
    pub fn set_speed(&self, speed: f32) {
        let _ = self.send(Command::SetSpeed(speed));
    }

    /// Where playback is now.
    #[must_use]
    pub fn status(&self) -> AudioStatus {
        let (reply, answer) = mpsc::channel();
        if self.send(Command::Status(reply)).is_err() {
            return AudioStatus::idle();
        }
        answer.recv().unwrap_or_else(|_| AudioStatus::idle())
    }
}

impl AudioOutput {
    #[cfg(not(target_os = "android"))]
    fn start() -> Result<mpsc::Sender<Command>, AudioError> {
        let (commands, receiver) = mpsc::channel();
        let (ready, opened) = mpsc::channel();
        std::thread::Builder::new()
            .name("audio-output".into())
            .spawn(move || device::run(&receiver, &ready))
            .map_err(failed)?;
        opened.recv().map_err(failed)??;
        Ok(commands)
    }

    #[cfg(target_os = "android")]
    fn start() -> Result<mpsc::Sender<Command>, AudioError> {
        Err(failed("Android plays through Media3"))
    }

    fn send(&self, command: Command) -> Result<(), AudioError> {
        let sender = self.commands.lock().map_err(failed)?;
        sender
            .send(command)
            .map_err(|_| failed("the audio thread stopped"))
    }
}

#[cfg(not(target_os = "android"))]
mod device {
    use super::{AudioError, AudioStatus, Command, failed};
    use crate::audio_stream::{self, AHEAD_CHUNKS, Format, Media, Shared, StreamSource};
    use crate::tempo::{Position, Speed, Tempo};
    use rodio::{DeviceSinkBuilder, Player, Source};
    use std::sync::{Arc, mpsc};
    use std::time::Duration;

    /// How often the output thread looks for decoder threads that finished reading a header.
    const EVENT_POLL: Duration = Duration::from_millis(50);

    fn millis(duration: Duration) -> u64 {
        u64::try_from(duration.as_millis()).unwrap_or(u64::MAX)
    }

    /// A decoder thread read its stream's header: stream `id` can join the output.
    struct Ready {
        id: u64,
        format: Result<Format, String>,
    }

    struct Stream {
        id: u64,
        shared: Arc<Shared>,
        /// Handed to the source once the format is known.
        chunks: Option<mpsc::Receiver<Chunks>>,
        player: Option<Player>,
        duration: Option<Duration>,
        /// What the user asked for, kept while the header is still loading.
        playing: bool,
        error: Option<String>,
        media: (Arc<crate::stream::Streamer>, String, u32),
    }

    type Chunks = audio_stream::Chunk;

    impl Drop for Stream {
        fn drop(&mut self) {
            self.shared.stop();
            if let Some(player) = &self.player {
                player.stop();
            }
        }
    }

    enum Loaded {
        File {
            player: Player,
            duration: Option<Duration>,
            /// Where the file is: the player's own clock counts time played, not file time.
            position: Arc<Position>,
        },
        Stream(Stream),
    }

    struct Device {
        sink: rodio::MixerDeviceSink,
        loaded: Option<Loaded>,
        volume: f32,
        speed: Arc<Speed>,
        next_id: u64,
        events: mpsc::Sender<Ready>,
    }

    pub(super) fn run(
        commands: &mpsc::Receiver<Command>,
        ready: &mpsc::Sender<Result<(), AudioError>>,
    ) {
        let sink = match DeviceSinkBuilder::open_default_sink() {
            Ok(sink) => {
                let _ = ready.send(Ok(()));
                sink
            }
            Err(error) => {
                let _ = ready.send(Err(failed(error)));
                return;
            }
        };
        let (events, arrived) = mpsc::channel();
        let mut device = Device {
            sink,
            loaded: None,
            volume: 1.0,
            speed: Speed::new(),
            next_id: 1,
            events,
        };
        // Ends when the AudioOutput, and with it the sender, is dropped.
        loop {
            match commands.recv_timeout(EVENT_POLL) {
                Ok(command) => device.handle(command),
                Err(mpsc::RecvTimeoutError::Timeout) => {}
                Err(mpsc::RecvTimeoutError::Disconnected) => return,
            }
            while let Ok(event) = arrived.try_recv() {
                device.ready(event);
            }
        }
    }

    impl Device {
        fn handle(&mut self, command: Command) {
            match command {
                Command::Load {
                    path,
                    start_ms,
                    reply,
                } => {
                    self.unload();
                    let result = self.open(&path, start_ms).map(|l| self.loaded = Some(l));
                    let _ = reply.send(result);
                }
                Command::LoadStream {
                    streamer,
                    info_hash,
                    file,
                    start_ms,
                    reply,
                } => {
                    self.unload();
                    let result = self.stream(streamer, info_hash, file, start_ms, false);
                    let _ = reply.send(result);
                }
                Command::Play => self.set_playing(true),
                Command::Pause => self.set_playing(false),
                Command::Seek { position_ms, reply } => {
                    let _ = reply.send(self.seek(position_ms));
                }
                Command::SetVolume(volume) => {
                    self.volume = volume;
                    match &self.loaded {
                        Some(Loaded::File { player, .. }) => player.set_volume(volume),
                        Some(Loaded::Stream(s)) => {
                            if let Some(p) = &s.player {
                                p.set_volume(volume);
                            }
                        }
                        None => {}
                    }
                }
                Command::SetSpeed(speed) => self.speed.set(speed),
                Command::Status(reply) => {
                    let _ = reply.send(self.status());
                }
            }
        }

        fn unload(&mut self) {
            if let Some(Loaded::File { player, .. }) = self.loaded.take() {
                player.stop();
            }
        }

        fn open(&self, path: &str, start_ms: u64) -> Result<Loaded, AudioError> {
            let source = super::decode_file(path)?;
            let duration = source.total_duration();
            let position = Arc::new(Position::default());
            let source = Tempo::new(source, Arc::clone(&self.speed), Arc::clone(&position));
            let player = Player::connect_new(self.sink.mixer());
            player.set_volume(self.volume);
            player.pause();
            player.append(source);
            if start_ms > 0 {
                // A format that can't seek still plays, from the start.
                let _ = player.try_seek(Duration::from_millis(start_ms));
            }
            Ok(Loaded::File {
                player,
                duration,
                position,
            })
        }

        /// Starts a decoder thread; the stream joins the output when its header is read.
        fn stream(
            &mut self,
            streamer: Arc<crate::stream::Streamer>,
            info_hash: String,
            file: u32,
            start_ms: u64,
            playing: bool,
        ) -> Result<(), AudioError> {
            let (source, handle) = streamer.media(&info_hash, file).map_err(failed)?;
            let id = self.next_id;
            self.next_id += 1;
            let shared = Shared::starting_at(start_ms);
            let (tx, rx) = mpsc::sync_channel(AHEAD_CHUNKS);
            let events = self.events.clone();
            let media = Media {
                _streamer: Arc::clone(&streamer),
                source,
                handle,
            };
            audio_stream::spawn(
                media,
                Arc::clone(&shared),
                tx,
                Box::new(move |format| {
                    let _ = events.send(Ready { id, format });
                }),
            )
            .map_err(failed)?;
            self.loaded = Some(Loaded::Stream(Stream {
                id,
                shared,
                chunks: Some(rx),
                player: None,
                duration: None,
                playing,
                error: None,
                media: (streamer, info_hash, file),
            }));
            Ok(())
        }

        fn ready(&mut self, event: Ready) {
            let Some(Loaded::Stream(s)) = &mut self.loaded else {
                return;
            };
            if s.id != event.id {
                return;
            }
            match (event.format, s.chunks.take()) {
                (Ok(format), Some(chunks)) => {
                    let player = Player::connect_new(self.sink.mixer());
                    player.set_volume(self.volume);
                    player.pause();
                    // The stream counts its own position as the tempo reads it, so this one's
                    // is unused.
                    player.append(Tempo::new(
                        StreamSource::new(Arc::clone(&s.shared), chunks, format),
                        Arc::clone(&self.speed),
                        Arc::new(Position::default()),
                    ));
                    if s.playing {
                        player.play();
                    }
                    s.duration = format.duration;
                    s.player = Some(player);
                }
                (Err(reason), _) => s.error = Some(reason),
                (Ok(_), None) => {}
            }
        }

        fn set_playing(&mut self, playing: bool) {
            match &mut self.loaded {
                Some(Loaded::File { player, .. }) => {
                    if playing {
                        player.play();
                    } else {
                        player.pause();
                    }
                }
                Some(Loaded::Stream(s)) => {
                    s.playing = playing;
                    if let Some(p) = &s.player {
                        if playing {
                            p.play();
                        } else {
                            p.pause();
                        }
                    }
                }
                None => {}
            }
        }

        fn seek(&mut self, position_ms: u64) -> Result<(), AudioError> {
            match &self.loaded {
                Some(Loaded::File { player, .. }) => player
                    .try_seek(Duration::from_millis(position_ms))
                    .map_err(failed),
                Some(Loaded::Stream(s)) => {
                    // A stream that played to its end has no decoder left: start one there.
                    if s.player.as_ref().is_some_and(Player::empty) {
                        let (streamer, hash, file) = s.media.clone();
                        let playing = s.playing;
                        self.loaded = None;
                        return self.stream(streamer, hash, file, position_ms, playing);
                    }
                    s.shared.seek(position_ms);
                    Ok(())
                }
                None => Err(failed("nothing is loaded")),
            }
        }

        fn status(&self) -> AudioStatus {
            match &self.loaded {
                Some(Loaded::File {
                    player,
                    duration,
                    position,
                }) => AudioStatus {
                    playing: !player.is_paused() && !player.empty(),
                    position_ms: position.ms(),
                    duration_ms: duration.map(millis),
                    finished: player.empty(),
                    buffering: false,
                    error: None,
                },
                Some(Loaded::Stream(s)) => {
                    let finished = s.player.as_ref().is_some_and(Player::empty);
                    let error = s.error.clone().or_else(|| s.shared.error());
                    let waiting = s.player.is_none() || s.shared.underrun();
                    AudioStatus {
                        playing: s.playing && !finished && !waiting,
                        position_ms: s.shared.position_ms(),
                        duration_ms: s.duration.map(millis),
                        finished,
                        buffering: s.playing && !finished && waiting && error.is_none(),
                        error,
                    }
                }
                None => AudioStatus::idle(),
            }
        }
    }
}

#[cfg(all(test, not(target_os = "android")))]
mod format_tests {
    use super::*;
    use rodio::Source;

    fn fixture(name: &str) -> String {
        format!("{}/testdata/audio/{name}", env!("CARGO_MANIFEST_DIR"))
    }

    #[test]
    fn an_m4a_episode_decodes() {
        let mut source = decode_file(&fixture("tone.m4a")).unwrap();
        assert_eq!(source.channels().get(), 1);
        assert_eq!(source.sample_rate().get(), 22_050);
        let samples = source.by_ref().take(22_050 / 2).count();
        assert_eq!(samples, 22_050 / 2);
    }

    #[test]
    fn an_opus_episode_is_an_unsupported_format() {
        assert!(matches!(
            decode_file(&fixture("tone.opus")),
            Err(AudioError::UnsupportedFormat { .. })
        ));
        assert!(matches!(
            decode_file(&fixture("missing.mp3")),
            Err(AudioError::Failed { .. })
        ));
    }
}
