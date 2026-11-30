//! Calls the real catalog, search services and swarm. Run with `cargo test -- --ignored`.

use mediaplayer_ffi::{Catalog, Streamer};

#[test]
#[ignore = "needs the network"]
fn catalog_finds_an_artist_and_its_albums() {
    let catalog = Catalog::new().unwrap();
    let artists = catalog.search_artists("Pink Floyd".into()).unwrap();
    let artist = artists.iter().find(|a| a.name == "Pink Floyd").unwrap();
    let albums = catalog.artist_albums(artist.id.clone()).unwrap();
    let dark = albums
        .iter()
        .find(|a| a.title == "The Dark Side of the Moon")
        .unwrap();
    let detail = catalog.album(dark.id.clone()).unwrap();
    assert!(detail.tracks.len() >= 9, "{} tracks", detail.tracks.len());
    println!(
        "{} by {}: {} tracks",
        detail.title,
        detail.artist_name,
        detail.tracks.len()
    );
}

#[test]
#[ignore = "needs the network"]
fn streams_a_public_domain_album() {
    let dir = tempfile::tempdir().unwrap();
    let streamer = Streamer::new(dir.path().to_string_lossy().into_owned()).unwrap();
    let hits = streamer
        .search("Glenn Miller Moonlight Serenade".into(), true)
        .unwrap();
    println!("{} hits", hits.len());
    for h in hits.iter().take(5) {
        println!(
            "  {} seeders={:?} web_seed={} score={}",
            h.title, h.seeders, h.web_seed, h.score
        );
    }
    let hit = hits
        .iter()
        .find(|h| h.web_seed)
        .expect("an archive.org result");
    let summary = streamer.open(hit.link.clone(), 90).unwrap();
    let audio = summary
        .files
        .iter()
        .find(|f| f.audio)
        .expect("an audio file");
    let url = streamer
        .stream_url(summary.info_hash.clone(), audio.index)
        .unwrap();
    streamer
        .play(summary.info_hash.clone(), audio.index)
        .unwrap();
    let body = reqwest::blocking::Client::new()
        .get(&url)
        .header("Range", "bytes=0-65535")
        .send()
        .unwrap();
    assert_eq!(body.status().as_u16(), 206);
    assert_eq!(body.bytes().unwrap().len(), 65536);
    let stats = streamer.stats(summary.info_hash.clone()).unwrap();
    println!(
        "{} {}: {} B/s, {} peers",
        summary.name, audio.path, stats.download_bps, stats.peers_live
    );
    streamer.remove(summary.info_hash).unwrap();
}

#[test]
#[ignore = "needs the network"]
fn a_complete_file_is_saved() {
    let dir = tempfile::tempdir().unwrap();
    let streamer = Streamer::new(dir.path().to_string_lossy().into_owned()).unwrap();
    let summary = streamer
        .open(
            "https://archive.org/download/glenn-miller-orchestra-moonlight-serenade/glenn-miller-orchestra-moonlight-serenade_archive.torrent".into(),
            90,
        )
        .unwrap();
    let file = summary
        .files
        .iter()
        .find(|f| {
            std::path::Path::new(&f.path)
                .extension()
                .is_some_and(|e| e.eq_ignore_ascii_case("mp3"))
        })
        .unwrap();
    streamer
        .play(summary.info_hash.clone(), file.index)
        .unwrap();
    streamer
        .download(summary.info_hash.clone(), file.index)
        .unwrap();
    let mut saved = None;
    for _ in 0..120 {
        match streamer.stats(summary.info_hash.clone()) {
            Ok(stats) => {
                let have = stats.file_bytes[file.index as usize];
                println!("{have} of {}", file.size_bytes);
                if have == file.size_bytes {
                    saved = streamer
                        .saved_file(summary.info_hash.clone(), file.index)
                        .unwrap();
                    if saved.is_some() {
                        break;
                    }
                }
            }
            Err(e) => println!("stats failed: {e}"),
        }
        std::thread::sleep(std::time::Duration::from_secs(1));
    }
    let saved = saved.expect("saved");
    assert_eq!(std::fs::metadata(&saved).unwrap().len(), file.size_bytes);
}
