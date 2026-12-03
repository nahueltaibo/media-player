//! Downloads one file over HTTP, such as a podcast episode, resuming where an earlier try
//! stopped.
//!
//! The bytes go to `<dest>.part` and the file is renamed to `dest` once complete, so a partial
//! file never passes for a whole one. Each download runs on its own runtime, apart from the
//! catalogs', and the app polls [`Download::progress`] while [`Download::run`] blocks.

// UniFFI hands exported functions owned strings.
#![allow(clippy::needless_pass_by_value)]

use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;

use tokio::io::AsyncWriteExt;
use tokio_util::sync::CancellationToken;

const USER_AGENT: &str = concat!("MediaPlayer/", env!("CARGO_PKG_VERSION"));
const CONNECT_TIMEOUT: Duration = Duration::from_secs(15);
const READ_TIMEOUT: Duration = Duration::from_secs(60);
/// `total` while the size isn't known.
const UNKNOWN: u64 = u64::MAX;

/// Why a download stopped.
#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error, uniffi::Error)]
pub enum DownloadError {
    /// The host didn't answer, refused, or the file couldn't be written.
    #[error("{reason}")]
    Failed {
        /// A sentence the app can show.
        reason: String,
        /// The HTTP status, when the host answered with an error.
        status: Option<u16>,
        /// The connection itself failed: the host refused it or its TLS handshake failed. Not
        /// set when the name didn't resolve (offline), on a timeout, an HTTP error or a disk error.
        connection: bool,
    },
    /// [`Download::cancel`] stopped it; what came so far stays for the next try.
    #[error("The download was cancelled.")]
    Cancelled,
}

fn failed(reason: impl Into<String>) -> DownloadError {
    DownloadError::Failed {
        reason: reason.into(),
        status: None,
        connection: false,
    }
}

/// Whether `error` is the host refusing the connection or a failed TLS handshake, as opposed to
/// a name that didn't resolve or a network that can't be reached, which is what offline looks like.
fn refused_or_tls(error: &reqwest::Error) -> bool {
    error.is_connect()
        && !error.is_timeout()
        && refused_or_tls_cause(std::error::Error::source(error))
}

fn refused_or_tls_cause(mut source: Option<&(dyn std::error::Error + 'static)>) -> bool {
    while let Some(cause) = source {
        let text = cause.to_string().to_ascii_lowercase();
        if ["dns", "lookup", "resolve", "unreachable", "no route"]
            .iter()
            .any(|w| text.contains(w))
        {
            return false;
        }
        if let Some(io) = cause.downcast_ref::<std::io::Error>() {
            match io.kind() {
                std::io::ErrorKind::ConnectionRefused => return true,
                std::io::ErrorKind::NetworkUnreachable
                | std::io::ErrorKind::HostUnreachable
                | std::io::ErrorKind::NetworkDown
                | std::io::ErrorKind::TimedOut => return false,
                _ => {}
            }
        }
        source = cause.source();
    }
    // A connect error that isn't name resolution or reachability: the TLS handshake.
    true
}

/// How far a download is.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Record)]
pub struct DownloadProgress {
    /// Bytes on disk so far, counting an earlier try's.
    pub bytes: u64,
    /// The file's size, once the host says.
    pub total: Option<u64>,
}

/// One file to fetch from `url` into `dest_path`.
#[derive(uniffi::Object)]
pub struct Download {
    url: String,
    dest: PathBuf,
    bytes: AtomicU64,
    total: AtomicU64,
    cancel: CancellationToken,
}

impl std::fmt::Debug for Download {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Download")
            .field("dest", &self.dest)
            .finish_non_exhaustive()
    }
}

#[uniffi::export]
impl Download {
    /// A download of `url` to `dest_path`; nothing happens until [`Download::run`].
    #[uniffi::constructor]
    #[must_use]
    pub fn new(url: String, dest_path: String) -> Arc<Self> {
        Arc::new(Self {
            url,
            dest: PathBuf::from(dest_path),
            bytes: AtomicU64::new(0),
            total: AtomicU64::new(UNKNOWN),
            cancel: CancellationToken::new(),
        })
    }

    /// Fetches the file, blocking until it is complete at `dest_path`. A `.part` file left by an
    /// earlier try is resumed with a range request when the host allows it.
    ///
    /// # Errors
    ///
    /// [`DownloadError::Failed`] when the host refuses or stops answering or the file can't be
    /// written, [`DownloadError::Cancelled`] after [`Download::cancel`].
    pub fn run(&self) -> Result<(), DownloadError> {
        if self.cancel.is_cancelled() {
            return Err(DownloadError::Cancelled);
        }
        let runtime = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|_| failed("The download didn't start."))?;
        runtime.block_on(async {
            tokio::select! {
                biased;
                () = self.cancel.cancelled() => Err(DownloadError::Cancelled),
                done = self.fetch() => done,
            }
        })
    }

    /// Bytes so far and the size, for a progress bar.
    pub fn progress(&self) -> DownloadProgress {
        let total = self.total.load(Ordering::Relaxed);
        DownloadProgress {
            bytes: self.bytes.load(Ordering::Relaxed),
            total: (total != UNKNOWN).then_some(total),
        }
    }

    /// Stops the download; [`Download::run`] returns [`DownloadError::Cancelled`].
    pub fn cancel(&self) {
        self.cancel.cancel();
    }
}

fn part_path(dest: &Path) -> PathBuf {
    let mut name = dest.as_os_str().to_owned();
    name.push(".part");
    PathBuf::from(name)
}

/// Where a `Content-Range: bytes a-b/size` header starts.
fn range_start(value: &str) -> Option<u64> {
    value
        .trim()
        .strip_prefix("bytes")?
        .trim()
        .split('-')
        .next()?
        .trim()
        .parse()
        .ok()
}

/// The full size from a `Content-Range: bytes a-b/size` header.
fn range_total(value: &str) -> Option<u64> {
    value.rsplit_once('/')?.1.trim().parse().ok()
}

impl Download {
    async fn fetch(&self) -> Result<(), DownloadError> {
        let part = part_path(&self.dest);
        if let Some(dir) = self.dest.parent() {
            tokio::fs::create_dir_all(dir)
                .await
                .map_err(|_| failed("The download folder can't be written."))?;
        }
        let mut have = tokio::fs::metadata(&part).await.map_or(0, |m| m.len());
        let client = reqwest::Client::builder()
            .user_agent(USER_AGENT)
            .connect_timeout(CONNECT_TIMEOUT)
            .read_timeout(READ_TIMEOUT)
            .build()
            .map_err(|_| failed("The download didn't start."))?;
        let (mut response, resuming) = loop {
            let mut request = client.get(&self.url);
            if have > 0 {
                request = request.header("Range", format!("bytes={have}-"));
            }
            let response = request.send().await.map_err(|e| DownloadError::Failed {
                reason: if e.is_timeout() {
                    "The host is too slow right now."
                } else {
                    "The host didn't answer. Check the connection."
                }
                .to_owned(),
                status: None,
                connection: refused_or_tls(&e),
            })?;
            let status = response.status().as_u16();
            let start = response
                .headers()
                .get("content-range")
                .and_then(|v| v.to_str().ok())
                .and_then(range_start);
            match status {
                // The host must resume where the part file ends, or the file would be garbled.
                206 if have > 0 && start == Some(have) => break (response, true),
                200 => break (response, false),
                // A range past the end, or one starting elsewhere: the part file can't be
                // trusted, so the download starts over.
                206 | 416 if have > 0 => {
                    let _ = tokio::fs::remove_file(&part).await;
                    have = 0;
                }
                _ => {
                    return Err(DownloadError::Failed {
                        reason: format!("The host refused the download ({status})."),
                        status: Some(status),
                        connection: false,
                    });
                }
            }
        };
        let total = if resuming {
            response
                .headers()
                .get("content-range")
                .and_then(|v| v.to_str().ok())
                .and_then(range_total)
        } else {
            response.content_length()
        };
        if let Some(total) = total {
            self.total.store(total, Ordering::Relaxed);
        }
        let mut file = tokio::fs::OpenOptions::new()
            .create(true)
            .write(true)
            .append(resuming)
            .truncate(!resuming)
            .open(&part)
            .await
            .map_err(|_| failed("The download can't be saved."))?;
        let mut written = if resuming { have } else { 0 };
        self.bytes.store(written, Ordering::Relaxed);
        while let Some(chunk) = response
            .chunk()
            .await
            .map_err(|_| failed("The host stopped sending. The download resumes next time."))?
        {
            file.write_all(&chunk)
                .await
                .map_err(|_| failed("The download can't be saved. Is the disk full?"))?;
            written += chunk.len() as u64;
            self.bytes.store(written, Ordering::Relaxed);
        }
        file.flush()
            .await
            .map_err(|_| failed("The download can't be saved."))?;
        drop(file);
        if total.is_some_and(|t| written < t) {
            return Err(failed(
                "The host stopped sending. The download resumes next time.",
            ));
        }
        self.finish(&part, written).await
    }

    async fn finish(&self, part: &Path, bytes: u64) -> Result<(), DownloadError> {
        tokio::fs::rename(part, &self.dest)
            .await
            .map_err(|_| failed("The download can't be saved."))?;
        self.bytes.store(bytes, Ordering::Relaxed);
        self.total.store(bytes, Ordering::Relaxed);
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fmt::Write as _;
    use std::io::{Read, Write};
    use std::sync::Mutex;

    fn body() -> Vec<u8> {
        (0..200_000u32).map(|i| (i % 251) as u8).collect()
    }

    /// A host serving [`body`] with range support, logging each request's Range header. The
    /// first answer stops after `cut` bytes when given; `slow` sends in small pieces.
    fn host(
        status: Option<u16>,
        cut: Option<usize>,
        slow: bool,
    ) -> (String, Arc<Mutex<Vec<String>>>) {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/episode.mp3", listener.local_addr().unwrap());
        let ranges = Arc::new(Mutex::new(Vec::new()));
        let log = Arc::clone(&ranges);
        std::thread::spawn(move || {
            let data = body();
            let mut first = true;
            for stream in listener.incoming() {
                let mut stream = stream.unwrap();
                let mut head = Vec::new();
                let mut byte = [0];
                while !head.ends_with(b"\r\n\r\n") && stream.read(&mut byte).unwrap_or(0) == 1 {
                    head.push(byte[0]);
                }
                let head = String::from_utf8_lossy(&head).to_lowercase();
                let range = head
                    .lines()
                    .find_map(|l| l.strip_prefix("range: bytes="))
                    .map(|r| r.trim_end_matches('-').parse::<usize>().unwrap());
                log.lock()
                    .unwrap()
                    .push(range.map_or("none".to_owned(), |r| r.to_string()));
                if let Some(status) = status {
                    let _ = write!(
                        stream,
                        "HTTP/1.1 {status} X\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    );
                    continue;
                }
                let (code, from) = match range {
                    Some(r) if r >= data.len() => {
                        let _ = write!(
                            stream,
                            "HTTP/1.1 416 X\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        );
                        continue;
                    }
                    Some(r) => (206, r),
                    None => (200, 0),
                };
                let rest = &data[from..];
                let mut header = format!(
                    "HTTP/1.1 {code} X\r\nContent-Length: {}\r\nConnection: close\r\n",
                    rest.len()
                );
                if code == 206 {
                    let _ = write!(
                        header,
                        "Content-Range: bytes {from}-{}/{}\r\n",
                        data.len() - 1,
                        data.len()
                    );
                }
                header += "\r\n";
                let _ = stream.write_all(header.as_bytes());
                let send = if first {
                    cut.unwrap_or(rest.len())
                } else {
                    rest.len()
                };
                first = false;
                for piece in rest[..send].chunks(if slow { 1_000 } else { 64 * 1024 }) {
                    if stream.write_all(piece).is_err() {
                        break;
                    }
                    if slow {
                        std::thread::sleep(Duration::from_millis(20));
                    }
                }
            }
        });
        (url, ranges)
    }

    #[test]
    fn a_file_downloads_whole() {
        let dir = tempfile::tempdir().unwrap();
        let dest = dir.path().join("ep").join("one.mp3");
        let (url, ranges) = host(None, None, false);
        let download = Download::new(url, dest.to_string_lossy().into_owned());
        download.run().unwrap();
        assert_eq!(std::fs::read(&dest).unwrap(), body());
        assert!(!part_path(&dest).exists());
        assert_eq!(
            download.progress(),
            DownloadProgress {
                bytes: 200_000,
                total: Some(200_000)
            }
        );
        assert_eq!(*ranges.lock().unwrap(), vec!["none"]);
    }

    #[test]
    fn a_cut_download_resumes_where_it_stopped() {
        let dir = tempfile::tempdir().unwrap();
        let dest = dir.path().join("two.mp3");
        let (url, ranges) = host(None, Some(70_000), false);
        let first = Download::new(url.clone(), dest.to_string_lossy().into_owned());
        assert!(matches!(first.run(), Err(DownloadError::Failed { .. })));
        assert_eq!(std::fs::metadata(part_path(&dest)).unwrap().len(), 70_000);
        let second = Download::new(url, dest.to_string_lossy().into_owned());
        second.run().unwrap();
        assert_eq!(std::fs::read(&dest).unwrap(), body());
        assert_eq!(*ranges.lock().unwrap(), vec!["none", "70000"]);
        assert_eq!(second.progress().total, Some(200_000));
    }

    #[test]
    fn a_whole_part_file_is_checked_by_downloading_again() {
        let dir = tempfile::tempdir().unwrap();
        let dest = dir.path().join("three.mp3");
        std::fs::write(part_path(&dest), body()).unwrap();
        let (url, _) = host(None, None, false);
        Download::new(url, dest.to_string_lossy().into_owned())
            .run()
            .unwrap();
        assert_eq!(std::fs::read(&dest).unwrap(), body());
    }

    #[test]
    fn a_part_file_longer_than_the_file_starts_over() {
        let dir = tempfile::tempdir().unwrap();
        let dest = dir.path().join("five.mp3");
        let mut longer = body();
        longer.extend_from_slice(b"garbage");
        std::fs::write(part_path(&dest), longer).unwrap();
        let (url, ranges) = host(None, None, false);
        Download::new(url, dest.to_string_lossy().into_owned())
            .run()
            .unwrap();
        assert_eq!(std::fs::read(&dest).unwrap(), body());
        assert_eq!(*ranges.lock().unwrap(), vec!["200007", "none"]);
    }

    #[test]
    fn a_range_from_elsewhere_starts_over() {
        assert_eq!(range_start("bytes 70000-199999/200000"), Some(70_000));
        assert_eq!(range_start("bytes */200000"), None);
        let dir = tempfile::tempdir().unwrap();
        let dest = dir.path().join("six.mp3");
        std::fs::write(part_path(&dest), vec![9u8; 1_000]).unwrap();
        let (url, ranges) = host_with_offset(500);
        Download::new(url, dest.to_string_lossy().into_owned())
            .run()
            .unwrap();
        assert_eq!(std::fs::read(&dest).unwrap(), body());
        assert_eq!(*ranges.lock().unwrap(), vec!["1000", "none"]);
    }

    /// A host that answers any range from `offset` instead of where it was asked.
    fn host_with_offset(offset: usize) -> (String, Arc<Mutex<Vec<String>>>) {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let url = format!("http://{}/episode.mp3", listener.local_addr().unwrap());
        let ranges = Arc::new(Mutex::new(Vec::new()));
        let log = Arc::clone(&ranges);
        std::thread::spawn(move || {
            let data = body();
            for stream in listener.incoming() {
                let mut stream = stream.unwrap();
                let mut head = Vec::new();
                let mut byte = [0];
                while !head.ends_with(b"\r\n\r\n") && stream.read(&mut byte).unwrap_or(0) == 1 {
                    head.push(byte[0]);
                }
                let head = String::from_utf8_lossy(&head).to_lowercase();
                let range = head
                    .lines()
                    .find_map(|l| l.strip_prefix("range: bytes="))
                    .map(|r| r.trim_end_matches('-').to_owned());
                log.lock()
                    .unwrap()
                    .push(range.clone().unwrap_or_else(|| "none".to_owned()));
                let (code, from) = if range.is_some() {
                    (206, offset)
                } else {
                    (200, 0)
                };
                let rest = &data[from..];
                let mut header = format!(
                    "HTTP/1.1 {code} X\r\nContent-Length: {}\r\nConnection: close\r\n",
                    rest.len()
                );
                if code == 206 {
                    let _ = write!(
                        header,
                        "Content-Range: bytes {from}-{}/{}\r\n",
                        data.len() - 1,
                        data.len()
                    );
                }
                header += "\r\n";
                let _ = stream.write_all(header.as_bytes());
                let _ = stream.write_all(rest);
            }
        });
        (url, ranges)
    }

    #[test]
    fn cancelling_stops_and_keeps_what_came() {
        let dir = tempfile::tempdir().unwrap();
        let dest = dir.path().join("four.mp3");
        let (url, _) = host(None, None, true);
        let download = Download::new(url, dest.to_string_lossy().into_owned());
        let running = Arc::clone(&download);
        let worker = std::thread::spawn(move || running.run());
        while download.progress().bytes < 5_000 {
            std::thread::sleep(Duration::from_millis(10));
        }
        download.cancel();
        assert_eq!(worker.join().unwrap(), Err(DownloadError::Cancelled));
        assert!(!dest.exists());
        assert!(std::fs::metadata(part_path(&dest)).unwrap().len() >= 5_000);
    }

    #[test]
    fn a_refusal_says_its_status() {
        let dir = tempfile::tempdir().unwrap();
        let (url, _) = host(Some(404), None, false);
        let result =
            Download::new(url, dir.path().join("x.mp3").to_string_lossy().into_owned()).run();
        assert!(matches!(
            result,
            Err(DownloadError::Failed {
                status: Some(404),
                connection: false,
                ..
            })
        ));
    }

    #[test]
    fn an_unreachable_network_isnt_a_refusal() {
        #[derive(Debug)]
        struct Wrapped(std::io::Error);
        impl std::fmt::Display for Wrapped {
            fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
                f.write_str("client error (Connect)")
            }
        }
        impl std::error::Error for Wrapped {
            fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
                Some(&self.0)
            }
        }
        let unreachable = Wrapped(std::io::Error::from(std::io::ErrorKind::NetworkUnreachable));
        assert!(!refused_or_tls_cause(Some(&unreachable)));
        let errno = Wrapped(std::io::Error::other(
            "Network is unreachable (os error 101)",
        ));
        assert!(!refused_or_tls_cause(Some(&errno)));
        let refused = Wrapped(std::io::Error::from(std::io::ErrorKind::ConnectionRefused));
        assert!(refused_or_tls_cause(Some(&refused)));
        let tls = Wrapped(std::io::Error::other(
            "invalid peer certificate: UnknownIssuer",
        ));
        assert!(refused_or_tls_cause(Some(&tls)));
    }

    #[test]
    fn a_refused_connection_says_so_and_an_unknown_name_doesnt() {
        let dir = tempfile::tempdir().unwrap();
        let port = std::net::TcpListener::bind("127.0.0.1:0")
            .unwrap()
            .local_addr()
            .unwrap()
            .port();
        let dest = dir.path().join("y.mp3").to_string_lossy().into_owned();
        let refused = Download::new(format!("http://127.0.0.1:{port}/a.mp3"), dest.clone()).run();
        assert!(matches!(
            refused,
            Err(DownloadError::Failed {
                status: None,
                connection: true,
                ..
            })
        ));
        let offline = Download::new("http://no-such-host.invalid/a.mp3".to_owned(), dest).run();
        assert!(matches!(
            offline,
            Err(DownloadError::Failed {
                connection: false,
                ..
            })
        ));
    }
}
