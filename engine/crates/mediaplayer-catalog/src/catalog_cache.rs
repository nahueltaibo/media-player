//! Catalog answers kept on the device, one file per request, so pages already opened load at
//! once and still load while `MusicBrainz` is down.

use std::fs;
use std::io::{self, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

/// Entries not refreshed for this long are deleted when the catalog starts.
const KEEP: Duration = Duration::from_secs(180 * 24 * 60 * 60);

static WRITES: AtomicU64 = AtomicU64::new(0);

/// A cached answer and how long ago it was fetched.
pub(crate) struct Entry {
    pub(crate) body: Vec<u8>,
    pub(crate) age: Duration,
}

/// A directory of answers keyed by request address. Failures only cost a cache miss.
pub(crate) struct DiskCache {
    dir: PathBuf,
}

/// FNV-1a: stable across Rust releases, unlike `DefaultHasher`.
fn fnv(key: &str) -> u64 {
    key.bytes().fold(0xcbf2_9ce4_8422_2325, |h, b| {
        (h ^ u64::from(b)).wrapping_mul(0x0100_0000_01b3)
    })
}

fn secs(at: SystemTime) -> u64 {
    at.duration_since(UNIX_EPOCH).map_or(0, |d| d.as_secs())
}

impl DiskCache {
    pub(crate) fn new(dir: PathBuf) -> Self {
        Self { dir }
    }

    fn path(&self, key: &str) -> PathBuf {
        self.dir.join(format!("{:016x}.json", fnv(key)))
    }

    /// The answer stored for `key`, if any.
    pub(crate) fn get(&self, key: &str, now: SystemTime) -> Option<Entry> {
        let raw = fs::read(self.path(key)).ok()?;
        let end = raw.iter().position(|b| *b == b'\n')?;
        let (at, stored) = std::str::from_utf8(&raw[..end]).ok()?.split_once(' ')?;
        // Two keys can share a hash; the header says whose answer this is.
        if stored != key {
            return None;
        }
        let at = UNIX_EPOCH + Duration::from_secs(at.parse().ok()?);
        Some(Entry {
            body: raw[end + 1..].to_vec(),
            age: now.duration_since(at).unwrap_or_default(),
        })
    }

    /// Stores `body` for `key`, fetched at `at`. `key` must not contain a newline.
    pub(crate) fn put(&self, key: &str, body: &[u8], at: SystemTime) {
        if let Err(e) = self.write(key, body, at) {
            tracing::debug!("catalog cache write failed: {e}");
        }
    }

    fn write(&self, key: &str, body: &[u8], at: SystemTime) -> io::Result<()> {
        fs::create_dir_all(&self.dir)?;
        let path = self.path(key);
        // Written aside, then renamed, so a reader never sees half an answer.
        let n = WRITES.fetch_add(1, Ordering::Relaxed);
        let tmp = path.with_extension(format!("{}-{n}.tmp", std::process::id()));
        let mut file = fs::File::create(&tmp)?;
        writeln!(file, "{} {key}", secs(at))?;
        file.write_all(body)?;
        drop(file);
        fs::rename(&tmp, &path).inspect_err(|_| {
            let _ = fs::remove_file(&tmp);
        })
    }

    /// Deletes entries and leftovers older than [`KEEP`].
    pub(crate) fn prune(dir: &Path, now: SystemTime) {
        let Ok(entries) = fs::read_dir(dir) else {
            return;
        };
        for entry in entries.flatten() {
            let old = entry
                .metadata()
                .and_then(|m| m.modified())
                .is_ok_and(|at| now.duration_since(at).unwrap_or_default() > KEEP);
            if old {
                let _ = fs::remove_file(entry.path());
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const DAY: Duration = Duration::from_secs(24 * 60 * 60);

    #[test]
    fn an_answer_comes_back_with_its_age() {
        let dir = tempfile::tempdir().unwrap();
        let cache = DiskCache::new(dir.path().join("catalog"));
        let now = SystemTime::now();
        assert!(cache.get("https://mb/artist?query=a", now).is_none());
        cache.put(
            "https://mb/artist?query=a",
            b"{\"artists\":[]}",
            now - 2 * DAY,
        );
        let entry = cache.get("https://mb/artist?query=a", now).unwrap();
        assert_eq!(entry.body, b"{\"artists\":[]}");
        assert_eq!(entry.age.as_secs() / DAY.as_secs(), 2);
        cache.put("https://mb/artist?query=a", b"{}", now);
        assert_eq!(
            cache.get("https://mb/artist?query=a", now).unwrap().body,
            b"{}"
        );
    }

    #[test]
    fn another_key_in_the_same_file_is_a_miss() {
        let dir = tempfile::tempdir().unwrap();
        let cache = DiskCache::new(dir.path().to_owned());
        cache.put("a", b"{}", SystemTime::now());
        fs::rename(cache.path("a"), cache.path("b")).unwrap();
        assert!(cache.get("b", SystemTime::now()).is_none());
    }

    #[test]
    fn pruning_keeps_recent_entries() {
        let dir = tempfile::tempdir().unwrap();
        let cache = DiskCache::new(dir.path().to_owned());
        cache.put("old", b"{}", SystemTime::now());
        cache.put("new", b"{}", SystemTime::now());
        let file = fs::File::options()
            .write(true)
            .open(cache.path("old"))
            .unwrap();
        file.set_modified(SystemTime::now() - KEEP - DAY).unwrap();
        drop(file);
        DiskCache::prune(dir.path(), SystemTime::now());
        assert!(cache.get("old", SystemTime::now()).is_none());
        assert!(cache.get("new", SystemTime::now()).is_some());
    }
}
