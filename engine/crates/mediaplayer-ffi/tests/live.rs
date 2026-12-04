//! Calls the real catalog, search services and swarm. Run with `cargo test -- --ignored`.

use mediaplayer_catalog::{Catalog, TmdbCatalog, VideoKind, WebCatalog, WebSource};
use mediaplayer_ffi::{AudioOutput, NetworkSetup, SearchMode, Streamer};

#[test]
#[ignore = "needs the network"]
fn catalog_finds_an_artist_and_its_albums() {
    let catalog = Catalog::new(None).unwrap();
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
    let streamer = Streamer::new(
        dir.path().to_string_lossy().into_owned(),
        NetworkSetup::Direct,
    )
    .unwrap();
    let hits = streamer
        .search("Glenn Miller Moonlight Serenade".into(), SearchMode::Music)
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
    let streamer = Streamer::new(
        dir.path().to_string_lossy().into_owned(),
        NetworkSetup::Direct,
    )
    .unwrap();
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

#[test]
#[ignore = "needs the network and an audio device"]
fn a_stream_plays_on_the_desktop_within_seconds() {
    let Ok(output) = AudioOutput::new() else {
        println!("no audio device");
        return;
    };
    output.set_volume(0.0);
    let dir = tempfile::tempdir().unwrap();
    let streamer = Streamer::new(
        dir.path().to_string_lossy().into_owned(),
        NetworkSetup::Direct,
    )
    .unwrap();
    let summary = streamer
        .open(
            "https://archive.org/download/glenn-miller-orchestra-moonlight-serenade/glenn-miller-orchestra-moonlight-serenade_archive.torrent".into(),
            90,
        )
        .unwrap();
    let file = summary
        .files
        .iter()
        .filter(|f| f.audio)
        .max_by_key(|f| f.size_bytes)
        .unwrap();
    streamer
        .play(summary.info_hash.clone(), file.index)
        .unwrap();
    let started = std::time::Instant::now();
    output
        .load_stream(streamer.clone(), summary.info_hash.clone(), file.index, 0)
        .unwrap();
    output.play();
    let mut first_sound = None;
    while started.elapsed() < std::time::Duration::from_secs(60) {
        let status = output.status();
        assert_eq!(status.error, None);
        if status.position_ms >= 2_000 {
            first_sound = Some(started.elapsed());
            break;
        }
        std::thread::sleep(std::time::Duration::from_millis(100));
    }
    let first_sound = first_sound.expect("2 s played within a minute");
    println!(
        "{} ({} bytes): 2 s played after {first_sound:?}",
        file.path, file.size_bytes
    );
    // A seek far ahead plays from there while the rest downloads.
    output.seek(60_000).unwrap();
    std::thread::sleep(std::time::Duration::from_secs(5));
    let status = output.status();
    println!("after seeking to 60 s: {status:?}");
    assert!(status.position_ms >= 60_000);
    assert!(
        first_sound < std::time::Duration::from_secs(15),
        "{first_sound:?}"
    );
}

#[test]
#[ignore = "needs the network"]
fn web_catalogs_find_an_artist_and_an_album() {
    for source in [WebSource::Deezer, WebSource::Itunes] {
        let catalog = WebCatalog::new(source, None).unwrap();
        let artists = catalog.search_artists("Ricardo Arjona".into()).unwrap();
        let artist = artists.iter().find(|a| a.name == "Ricardo Arjona").unwrap();
        let albums = catalog.artist_albums(artist.id.clone()).unwrap();
        assert!(albums.len() >= 10, "{source:?}: {} albums", albums.len());
        let detail = catalog.album(albums[0].id.clone()).unwrap();
        assert!(!detail.tracks.is_empty());
        println!(
            "{source:?}: {} albums; {} has {} tracks",
            albums.len(),
            detail.title,
            detail.tracks.len()
        );
    }
}

#[test]
#[ignore = "needs the network and TMDB_API_KEY"]
fn tmdb_finds_a_movie_and_a_show() {
    let key = std::env::var("TMDB_API_KEY").unwrap();
    let catalog = TmdbCatalog::new(key, None).unwrap();
    let movie = catalog
        .lookup_movies("The Matrix".into(), Some(1999))
        .unwrap();
    let detail = catalog.movie(movie[0].id).unwrap();
    assert_eq!(detail.imdb_id.as_deref(), Some("tt0133093"));
    let show = catalog
        .lookup_shows("Doctor Who".into(), Some(2005))
        .unwrap();
    let season = catalog.season(show[0].id, 1).unwrap();
    assert!(!season.episodes.is_empty());
    assert!(!catalog.trending(VideoKind::Movie).unwrap().is_empty());
    let found = catalog.search_videos("Breaking Bad".into()).unwrap();
    let bb = found
        .iter()
        .find(|h| h.kind == VideoKind::Show && h.title == "Breaking Bad")
        .unwrap();
    let seasons = catalog.show(bb.id).unwrap().seasons;
    assert_eq!(seasons.iter().filter(|s| s.number > 0).count(), 5);
    assert!(
        !catalog.season(bb.id, 5).unwrap().episodes[0]
            .title
            .is_empty()
    );
}

#[test]
#[ignore = "needs the network"]
fn a_video_search_answers_within_seconds() {
    let dir = tempfile::tempdir().unwrap();
    let streamer = Streamer::new(
        dir.path().to_string_lossy().into_owned(),
        NetworkSetup::Direct,
    )
    .unwrap();
    for query in [
        "Night of the Living Dead 1968",
        "The Lighthouse Keeper 1911",
    ] {
        let started = std::time::Instant::now();
        let hits = streamer.search(query.into(), SearchMode::Video).unwrap();
        let took = started.elapsed();
        println!("{query}: {} hits in {} ms", hits.len(), took.as_millis());
        assert!(took.as_secs() < 11, "{query} took {took:?}");
    }
}
