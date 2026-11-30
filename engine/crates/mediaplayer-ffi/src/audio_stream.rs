//! A torrent file played while it downloads. A decoder thread reads the engine's stream through
//! a blocking reader and hands decoded samples to the output callback over a bounded channel.
//! The callback never waits: when no samples are ready it plays silence and reports buffering.

use std::io::{self, Read, Seek, SeekFrom};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, PoisonError, mpsc};
use std::time::Duration;

use rodio::{ChannelCount, Decoder, Sample, SampleRate, Source};
use tokio::io::{AsyncReadExt, AsyncSeekExt};
use tokio::runtime::Handle;
use torrentplayer_stream::{MediaReader, MediaSource};

use crate::stream::Streamer;

/// Samples per chunk sent to the output: whole frames for up to 8 channels.
const CHUNK: usize = 4096;
/// Chunks decoded ahead of the output, about 2 s of CD audio.
pub(crate) const AHEAD_CHUNKS: usize = 48;
/// How often a blocked read or a full channel checks for a seek or a stop.
const POLL: Duration = Duration::from_millis(200);

/// The decoded format, known once the decoder has read the file's header.
#[derive(Debug, Clone, Copy)]
pub(crate) struct Format {
    pub(crate) channels: ChannelCount,
    pub(crate) rate: SampleRate,
    pub(crate) duration: Option<Duration>,
}

/// Decoded samples of one seek generation; empty marks the end of the file.
pub(crate) struct Chunk {
    generation: u64,
    samples: Vec<Sample>,
}

/// What the decoder thread, the output callback and status queries share.
#[derive(Default)]
pub(crate) struct Shared {
    /// Bumped by every seek: older chunks are dropped, and a read for an older one gives up.
    generation: AtomicU64,
    seek_ms: AtomicU64,
    /// Samples played since the last seek, silence excluded.
    played: AtomicU64,
    /// Samples per second across all channels; 0 until the format is known.
    samples_per_sec: AtomicU64,
    underrun: AtomicBool,
    stop: AtomicBool,
    error: Mutex<Option<String>>,
}

impl Shared {
    pub(crate) fn starting_at(position_ms: u64) -> Arc<Self> {
        let shared = Self::default();
        shared.seek_ms.store(position_ms, Ordering::Relaxed);
        Arc::new(shared)
    }

    pub(crate) fn position_ms(&self) -> u64 {
        let rate = self.samples_per_sec.load(Ordering::Relaxed);
        let played = self.played.load(Ordering::Relaxed);
        let base = self.seek_ms.load(Ordering::Relaxed);
        base + (played * 1000).checked_div(rate).unwrap_or(0)
    }

    pub(crate) fn seek(&self, position_ms: u64) {
        self.seek_ms.store(position_ms, Ordering::Relaxed);
        self.played.store(0, Ordering::Relaxed);
        self.generation.fetch_add(1, Ordering::Release);
    }

    pub(crate) fn underrun(&self) -> bool {
        self.underrun.load(Ordering::Relaxed)
    }

    pub(crate) fn stop(&self) {
        self.stop.store(true, Ordering::Relaxed);
    }

    pub(crate) fn error(&self) -> Option<String> {
        self.error
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }

    fn fail(&self, reason: String) {
        *self.error.lock().unwrap_or_else(PoisonError::into_inner) = Some(reason);
    }

    fn stopped(&self) -> bool {
        self.stop.load(Ordering::Relaxed)
    }

    fn current(&self) -> u64 {
        self.generation.load(Ordering::Acquire)
    }
}

/// The output's side: a rodio source that plays what the decoder thread sent.
pub(crate) struct StreamSource {
    shared: Arc<Shared>,
    chunks: mpsc::Receiver<Chunk>,
    buffer: Vec<Sample>,
    next: usize,
    generation: u64,
    format: Format,
    /// Position inside the current frame, so silence never splits one.
    phase: u16,
    ended: bool,
}

impl StreamSource {
    pub(crate) fn new(shared: Arc<Shared>, chunks: mpsc::Receiver<Chunk>, format: Format) -> Self {
        let generation = shared.current();
        Self {
            shared,
            chunks,
            buffer: Vec::new(),
            next: 0,
            generation,
            format,
            phase: 0,
            ended: false,
        }
    }

    fn refill(&mut self) {
        loop {
            match self.chunks.try_recv() {
                Ok(chunk) if chunk.generation != self.generation => {}
                Ok(chunk) if chunk.samples.is_empty() => {
                    self.ended = true;
                    return;
                }
                Ok(chunk) => {
                    self.buffer = chunk.samples;
                    self.next = 0;
                    return;
                }
                Err(mpsc::TryRecvError::Empty) => return,
                Err(mpsc::TryRecvError::Disconnected) => {
                    self.ended = true;
                    return;
                }
            }
        }
    }

    fn advance_phase(&mut self) {
        self.phase = (self.phase + 1) % self.format.channels.get();
    }
}

impl Iterator for StreamSource {
    type Item = Sample;

    fn next(&mut self) -> Option<Sample> {
        let generation = self.shared.current();
        if generation != self.generation {
            self.generation = generation;
            self.buffer.clear();
            self.next = 0;
            self.ended = false;
        }
        if self.next >= self.buffer.len() && self.phase == 0 && !self.ended {
            self.refill();
        }
        if let Some(sample) = self.buffer.get(self.next).copied() {
            self.next += 1;
            self.advance_phase();
            self.shared.played.fetch_add(1, Ordering::Relaxed);
            self.shared.underrun.store(false, Ordering::Relaxed);
            return Some(sample);
        }
        if self.ended && self.phase == 0 {
            return None;
        }
        self.shared.underrun.store(true, Ordering::Relaxed);
        self.advance_phase();
        Some(0.0)
    }
}

impl Source for StreamSource {
    fn current_span_len(&self) -> Option<usize> {
        None
    }

    fn channels(&self) -> ChannelCount {
        self.format.channels
    }

    fn sample_rate(&self) -> SampleRate {
        self.format.rate
    }

    fn total_duration(&self) -> Option<Duration> {
        self.format.duration
    }
}

/// The engine's async reader made blocking for the decoder. Gives up once a seek or a stop
/// makes its read useless, so the decoder thread never hangs on a stalled torrent.
struct BlockingReader {
    reader: Mutex<Box<dyn MediaReader>>,
    handle: Handle,
    shared: Arc<Shared>,
    generation: u64,
}

impl BlockingReader {
    fn wait<T>(
        &self,
        mut op: impl FnMut(&mut Box<dyn MediaReader>) -> io::Result<Option<T>>,
    ) -> io::Result<T> {
        let mut reader = self.reader.lock().unwrap_or_else(PoisonError::into_inner);
        loop {
            if self.shared.stopped() || self.shared.current() != self.generation {
                // Not Interrupted: read_exact retries on that.
                return Err(io::Error::other("the read was cancelled"));
            }
            if let Some(value) = op(&mut reader)? {
                return Ok(value);
            }
        }
    }
}

impl Read for BlockingReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let handle = self.handle.clone();
        self.wait(
            |r| match handle.block_on(tokio::time::timeout(POLL, r.read(buf))) {
                Ok(result) => result.map(Some),
                Err(_) => Ok(None),
            },
        )
    }
}

impl Seek for BlockingReader {
    fn seek(&mut self, pos: SeekFrom) -> io::Result<u64> {
        let handle = self.handle.clone();
        self.wait(
            |r| match handle.block_on(tokio::time::timeout(POLL, r.seek(pos))) {
                Ok(result) => result.map(Some),
                Err(_) => Ok(None),
            },
        )
    }
}

/// Where the decoder thread gets its bytes.
pub(crate) struct Media {
    /// Held, not read: it keeps the runtime behind `handle` alive.
    pub(crate) _streamer: Arc<Streamer>,
    pub(crate) source: Arc<dyn MediaSource>,
    pub(crate) handle: Handle,
}

/// Decodes `media` from the shared seek position on its own thread. `ready` gets the format,
/// or why the file can't play, once; later failures go to [`Shared::error`].
pub(crate) fn spawn(
    media: Media,
    shared: Arc<Shared>,
    chunks: mpsc::SyncSender<Chunk>,
    ready: Box<dyn FnOnce(Result<Format, String>) + Send>,
) -> io::Result<()> {
    std::thread::Builder::new()
        .name("audio-decoder".into())
        .spawn(move || {
            // The reader's timeouts need the runtime's timer.
            let _runtime = media.handle.enter();
            let run = std::panic::AssertUnwindSafe(|| decode(&media, &shared, &chunks, ready));
            if std::panic::catch_unwind(run).is_err() {
                shared.fail("The audio decoder stopped.".to_owned());
            }
        })
        .map(|_| ())
}

fn open(
    media: &Media,
    shared: &Arc<Shared>,
    generation: u64,
) -> Result<(Decoder<BlockingReader>, Format), String> {
    let reader = loop {
        if shared.stopped() || shared.current() != generation {
            return Err("cancelled".to_owned());
        }
        if let Ok(reader) = media
            .handle
            .block_on(tokio::time::timeout(POLL, media.source.open()))
        {
            break reader.map_err(|_| "The torrent's file couldn't be opened.".to_owned())?;
        }
    };
    let reader = BlockingReader {
        reader: Mutex::new(reader),
        handle: media.handle.clone(),
        shared: Arc::clone(shared),
        generation,
    };
    let mut decoder = Decoder::builder()
        .with_data(reader)
        .with_byte_len(media.source.byte_len())
        .with_mime_type(media.source.content_type())
        .with_seekable(true)
        .build()
        .map_err(|e| e.to_string())?;
    let start = shared.seek_ms.load(Ordering::Relaxed);
    if start > 0 {
        // A format that can't seek plays from the start.
        let _ = decoder.try_seek(Duration::from_millis(start));
    }
    let format = Format {
        channels: decoder.channels(),
        rate: decoder.sample_rate(),
        duration: decoder.total_duration(),
    };
    Ok((decoder, format))
}

/// Sends `chunk`, waiting while the output is full. False when the output is gone or stopped.
fn send(chunks: &mpsc::SyncSender<Chunk>, shared: &Shared, mut chunk: Chunk) -> bool {
    loop {
        if shared.stopped() || shared.current() != chunk.generation {
            return !shared.stopped();
        }
        match chunks.try_send(chunk) {
            Ok(()) => return true,
            Err(mpsc::TrySendError::Full(back)) => {
                chunk = back;
                std::thread::sleep(POLL / 10);
            }
            Err(mpsc::TrySendError::Disconnected(_)) => return false,
        }
    }
}

fn wait_for_seek(shared: &Shared, generation: u64) {
    while !shared.stopped() && shared.current() == generation {
        std::thread::sleep(POLL);
    }
}

fn decode(
    media: &Media,
    shared: &Arc<Shared>,
    chunks: &mpsc::SyncSender<Chunk>,
    ready: Box<dyn FnOnce(Result<Format, String>) + Send>,
) {
    let mut ready = Some(ready);
    while !shared.stopped() {
        let generation = shared.current();
        // A seek reopens the file: its pending read may wait on pieces the seek made unwanted.
        let (mut decoder, format) = match open(media, shared, generation) {
            Ok(opened) => opened,
            Err(_) if shared.stopped() || shared.current() != generation => continue,
            Err(reason) => {
                match ready.take() {
                    Some(ready) => ready(Err(reason)),
                    None => shared.fail(reason),
                }
                wait_for_seek(shared, generation);
                continue;
            }
        };
        let rate = u64::from(format.rate.get()) * u64::from(format.channels.get());
        shared.samples_per_sec.store(rate, Ordering::Relaxed);
        if let Some(ready) = ready.take() {
            ready(Ok(format));
        }
        let frame = usize::from(format.channels.get());
        let size = CHUNK - CHUNK % frame;
        let mut samples = Vec::with_capacity(size);
        loop {
            if shared.stopped() || shared.current() != generation {
                break;
            }
            if let Some(sample) = decoder.next() {
                samples.push(sample);
                if samples.len() < size {
                    continue;
                }
            }
            let end = samples.len() < size;
            let full = std::mem::replace(&mut samples, Vec::with_capacity(size));
            if !full.is_empty()
                && !send(
                    chunks,
                    shared,
                    Chunk {
                        generation,
                        samples: full,
                    },
                )
            {
                return;
            }
            if end {
                if shared.current() == generation
                    && !send(
                        chunks,
                        shared,
                        Chunk {
                            generation,
                            samples: Vec::new(),
                        },
                    )
                {
                    return;
                }
                wait_for_seek(shared, generation);
                break;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn format() -> Format {
        Format {
            channels: ChannelCount::new(2).unwrap(),
            rate: SampleRate::new(10).unwrap(),
            duration: None,
        }
    }

    #[test]
    fn plays_silence_without_data_and_counts_only_real_samples() {
        let shared = Shared::starting_at(1_000);
        let (tx, rx) = mpsc::sync_channel(4);
        let mut source = StreamSource::new(Arc::clone(&shared), rx, format());

        assert_eq!(source.next(), Some(0.0));
        assert_eq!(source.next(), Some(0.0));
        assert!(shared.underrun());
        tx.send(Chunk {
            generation: 0,
            samples: vec![0.5; 4],
        })
        .unwrap();
        let played: Vec<_> = (0..4).map(|_| source.next()).collect();
        assert_eq!(played, vec![Some(0.5); 4]);
        assert!(!shared.underrun());
        shared.samples_per_sec.store(20, Ordering::Relaxed);
        // 4 samples at 20 a second after the 1 s start.
        assert_eq!(shared.position_ms(), 1_200);
        tx.send(Chunk {
            generation: 0,
            samples: Vec::new(),
        })
        .unwrap();
        assert_eq!(source.next(), None);
    }

    #[test]
    fn a_seek_drops_samples_decoded_before_it() {
        let shared = Shared::starting_at(0);
        let (tx, rx) = mpsc::sync_channel(4);
        let mut source = StreamSource::new(Arc::clone(&shared), rx, format());
        tx.send(Chunk {
            generation: 0,
            samples: vec![0.1; 2],
        })
        .unwrap();
        assert_eq!(source.next(), Some(0.1));
        assert_eq!(source.next(), Some(0.1));

        tx.send(Chunk {
            generation: 0,
            samples: vec![0.1; 2],
        })
        .unwrap();
        shared.seek(5_000);
        tx.send(Chunk {
            generation: 1,
            samples: vec![0.9; 2],
        })
        .unwrap();

        assert_eq!(source.next(), Some(0.9));
        assert_eq!(shared.position_ms(), 5_000);
    }
}
