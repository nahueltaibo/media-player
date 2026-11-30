//! Audio output for the desktop app: one file at a time, decoded with symphonia through rodio.
//!
//! The audio device isn't `Send` on every platform, so a dedicated thread owns it and the
//! [`AudioOutput`] handle talks to that thread over a channel. Android plays through Media3, so
//! there the same API exists (`UniFFI` checks every export when the library loads) but
//! [`AudioOutput::new`] fails.

use std::sync::{Arc, Mutex, mpsc};

/// Why the audio output refused a request.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error, uniffi::Error)]
pub enum AudioError {
    /// No device, an unreadable file, or an unsupported format.
    #[error("{reason}")]
    Failed {
        /// A sentence the app can show.
        reason: String,
    },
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
}

#[cfg_attr(target_os = "android", allow(dead_code))]
enum Command {
    Load {
        path: String,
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
    Status(mpsc::Sender<AudioStatus>),
}

/// The desktop's audio device, playing one loaded file.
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

    /// Starts or resumes playback.
    pub fn play(&self) {
        let _ = self.send(Command::Play);
    }

    /// Pauses playback.
    pub fn pause(&self) {
        let _ = self.send(Command::Pause);
    }

    /// Moves to `position_ms` in the loaded file.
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

    /// Where playback is now.
    #[must_use]
    pub fn status(&self) -> AudioStatus {
        let (reply, answer) = mpsc::channel();
        let idle = AudioStatus {
            playing: false,
            position_ms: 0,
            duration_ms: None,
            finished: false,
        };
        if self.send(Command::Status(reply)).is_err() {
            return idle;
        }
        answer.recv().unwrap_or(idle)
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
    use rodio::{Decoder, DeviceSinkBuilder, Player, Source};
    use std::sync::mpsc;
    use std::time::Duration;

    fn millis(duration: Duration) -> u64 {
        u64::try_from(duration.as_millis()).unwrap_or(u64::MAX)
    }

    struct Loaded {
        player: Player,
        duration: Option<Duration>,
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
        let mut loaded: Option<Loaded> = None;
        // Ends when the AudioOutput, and with it the sender, is dropped.
        while let Ok(command) = commands.recv() {
            match command {
                Command::Load {
                    path,
                    start_ms,
                    reply,
                } => {
                    if let Some(old) = loaded.take() {
                        old.player.stop();
                    }
                    let result = open(&sink, &path, start_ms).map(|l| loaded = Some(l));
                    let _ = reply.send(result);
                }
                Command::Play => {
                    if let Some(l) = &loaded {
                        l.player.play();
                    }
                }
                Command::Pause => {
                    if let Some(l) = &loaded {
                        l.player.pause();
                    }
                }
                Command::Seek { position_ms, reply } => {
                    let result = match &loaded {
                        Some(l) => l
                            .player
                            .try_seek(Duration::from_millis(position_ms))
                            .map_err(failed),
                        None => Err(failed("nothing is loaded")),
                    };
                    let _ = reply.send(result);
                }
                Command::SetVolume(volume) => {
                    if let Some(l) = &loaded {
                        l.player.set_volume(volume);
                    }
                }
                Command::Status(reply) => {
                    let status = match &loaded {
                        Some(l) => AudioStatus {
                            playing: !l.player.is_paused() && !l.player.empty(),
                            position_ms: millis(l.player.get_pos()),
                            duration_ms: l.duration.map(millis),
                            finished: l.player.empty(),
                        },
                        None => AudioStatus {
                            playing: false,
                            position_ms: 0,
                            duration_ms: None,
                            finished: false,
                        },
                    };
                    let _ = reply.send(status);
                }
            }
        }
    }

    fn open(
        sink: &rodio::MixerDeviceSink,
        path: &str,
        start_ms: u64,
    ) -> Result<Loaded, AudioError> {
        let file = std::fs::File::open(path).map_err(failed)?;
        let source = Decoder::try_from(file).map_err(failed)?;
        let duration = source.total_duration();
        let player = Player::connect_new(sink.mixer());
        player.pause();
        player.append(source);
        if start_ms > 0 {
            // A format that can't seek still plays, from the start.
            let _ = player.try_seek(Duration::from_millis(start_ms));
        }
        Ok(Loaded { player, duration })
    }
}
