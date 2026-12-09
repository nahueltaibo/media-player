# Media Player

One app for music, video and audiobooks, shared with family as a sideloaded APK. It plays from your folders or streams from torrents, and torrents stay out of sight: you browse artists, shows and books, and the second play comes from the local cache.

This is a rebuild. The previous plugin-based app lives on the [`legacy`](https://github.com/nahueltaibo/media-player/tree/legacy) branch, and the plan is in the [rebuild proposal](https://claude.ai/artifact/WxLfevwxzExbsq1P16hdRK). M1 is in: pick music folders and the app reads them into artists, albums, genres and playlists, then plays them in the background with lock-screen controls. Streaming is in too: search an artist in the MusicBrainz catalog, open an album, and press Play to stream it from a torrent. Finished songs stay in the cache, so the next play works offline, and Keep offline downloads a whole album or playlist. Watch plays local video: add a folder with movies or shows, and their names, seasons and episodes come from the file names. Videos play full screen with resume, audio and subtitle tracks, and speeds. Listen has your audiobooks: add an audiobook folder, and each book plays by chapter, at its own speed, with 15 s and 30 s skips and a sleep timer, and resumes where you stopped. Search Listen for any book and Open Library's results come up too: press Play and the book streams from a torrent.

## Build and run

You need JDK 17, the Android SDK (platform 37) with NDK 27.1.12297006, Rust (`rust-toolchain.toml` pins the version) and cargo-ndk. The FFmpeg audio decoder also needs `bash`, `make`, `curl`, `git` and `xz` on Linux or macOS, or Docker on Windows.

```powershell
rustup target add aarch64-linux-android x86_64-linux-android
```

```powershell
cargo install cargo-ndk --locked
```

```powershell
.\gradlew.bat :androidApp:assembleDebug
```

```powershell
adb install -r androidApp\build\outputs\apk\debug\androidApp-debug.apk
```

Gradle builds the Rust engine itself. The first build takes a few minutes per ABI; set `rustAbis=arm64-v8a` in `~/.gradle/gradle.properties` to build only the one your phone needs.

Gradle also builds FFmpeg with Media3's FFmpeg extension (`player/ffmpeg/build-ffmpeg.sh`), so videos with AC-3, E-AC-3, DTS and TrueHD audio play with sound. On Windows it runs the script in an `ubuntu:24.04` container, since FFmpeg's configure needs a POSIX shell and make; Docker Desktop must be running, and the Linux NDK is kept in the `media-player-ndk` Docker volume (about 2 GB; `docker volume rm media-player-ndk` frees it). Builds land in `.cache/ffmpeg`, so the next one only copies them, and CI caches that folder.

Run the tests:

```powershell
.\gradlew.bat :core:model:desktopTest :core:db:desktopTest :core:engine:desktopTest :core:library:desktopTest :core:playback:desktopTest :core:cast:desktopTest :core:streaming:desktopTest :core:music:desktopTest :core:video:desktopTest :core:app:desktopTest :ui:app:desktopTest :desktopApp:test
```

```powershell
cargo test --workspace --manifest-path engine\Cargo.toml
```

The desktop app (`.\gradlew.bat :desktopApp:run`) has the same music features; it plays through the engine's own audio output and streams songs as they download. It plays video through libmpv: the Windows build downloads a pinned `libmpv-2.dll` and the installer carries it, while Linux and macOS use the system's libmpv (`apt install libmpv2`). Video plays in the window: the full screen button, a double-click, F or F11 toggle full screen, Esc leaves it, Space plays and pauses, and the arrows skip. `:desktopApp:test` plays a clip through libmpv when libmpv and FFmpeg are installed, and skips it otherwise.

## How it fits together

```mermaid
graph TD
    Apps[androidApp / desktopApp] --> UI[ui:app: tabs, music pages, Now Playing]
    UI --> Design[ui:design: theme, cards, shelves, mini player]
    UI --> Library[core:library: folder scanner, tags, covers]
    UI --> Playback[core:playback: player API, play history]
    Apps --> App[core:app: builds the services both apps share]
    UI --> App
    App --> Music[core:music: album resolver, discovery, offline]
    App --> Video[core:video: video streams, TMDB browse, subtitles]
    Music --> Streaming[core:streaming: sources, cache, playhead follower, books]
    Video --> Streaming
    Streaming --> Engine
    Streaming --> Library
    Streaming --> Playback
    Apps --> Player[player:android: Media3 service]
    Player --> Playback
    Player --> Ffmpeg[player:ffmpeg: FFmpeg decoder for Dolby and DTS audio]
    Library --> DB[core:db: SQLDelight library and search]
    Playback --> DB
    DB --> Model[core:model: media kinds and playback profiles]
    Apps --> Engine[core:engine: Kotlin API over the engine]
    Engine -->|UniFFI + JNA| FFI[engine/crates/mediaplayer-ffi]
    FFI --> Crates[engine/crates: torrent streaming engine]
```

- **`engine/`** is the Rust streaming engine, moved here from torrentplayer with its history. Its docs are in [`engine/docs`](engine/docs).
- **`mediaplayer-ffi`** is the only crate the app links. Everything it exports becomes Kotlin through UniFFI, generated at build time from the compiled library.
- **`mediaplayer-catalog`** holds the MusicBrainz, TMDB, Open Library, ListenBrainz and OpenSubtitles clients. `mediaplayer-ffi` re-exports it, so its types land in their own Kotlin package.
- **`core:app`** wires the services once for both apps. Each app passes in a `Platform` with its own player, folders and secrets.
- **`buildSrc/RustTasks.kt`** holds the Gradle tasks that run Cargo, cargo-ndk and the binding generator.
- **Scanning** reads tags only from files that are new or changed since the last scan. Each folder is a music, a watch or an audiobook folder and gives only that kind's files; a folder can't be, hold or sit inside another one. Only audiobook folders read `.m4b` files. Videos get a still and their quality from the file, and sidecar subtitles beside them become choices in the player. Android reads folders through the system picker, so the app needs no storage permission.
- **Streaming** finds an album's torrent by searching the Internet Archive and public indexes, then matches each track to a file by title or track number. It measures a few seconds of download before choosing, and moves to the next torrent if a stream stalls; Choose another version on the album page lets you pick one. Songs stream through a loopback HTTP server, and the next two in the queue download ahead.
- **The cache** holds finished songs up to the limit in Settings (5 GB by default) and evicts the least recently played first. Kept albums and playlists are never evicted.
- **Network** settings cover Wi-Fi only (Android), uploads and speed limits. Privacy modes send torrent traffic through a SOCKS5 proxy or a WireGuard tunnel with a kill switch; their secrets are encrypted with the Android Keystore or Windows DPAPI.
- **Diagnostics** is hidden: long-press the engine version in Settings to paste a magnet or `.torrent` link and watch peers, speed and pieces.
- **Playback profiles** in `core:model` decide how the player behaves for each kind of media: resume, skip lengths, speeds, what plays next.

## Releases

CI checks and tests the engine and the app on every pull request, and builds the APK. Each push to `main` also publishes a release, `v0.2.<run number>`, with the APK attached.

Releases are signed with the key in the `SIGNING_KEYSTORE_BASE64` and `SIGNING_PASSWORD` secrets (alias `release`). Without them, each release gets a different throwaway key, so it won't install over the previous one.

## Licenses

The app is licensed under the GNU General Public License v3.0; see [`LICENSE`](LICENSE). It bundles FFmpeg (LGPL-2.1-or-later) for video audio, and the Windows installer bundles libmpv, which is under the GPL; see [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md). The engine crates under `engine/` keep their MIT OR Apache-2.0 licence (`engine/LICENSE-*`), and their third-party notices are in `engine/THIRD_PARTY_NOTICES.md`.

## Tabs

The app has three tabs in its bottom bar, on Android and desktop:

- **Music** holds your folders and streamed albums: artists, albums, genres and playlists.
- **Watch** holds your local movies and shows, plus what's trending this week.
- **Listen** holds your audiobooks: a search over your books and Open Library, Continue listening and the Books grid.

## Audiobook folders

Add one in Settings with **Add audiobook folder**. The scanner groups its files into books:

```mermaid
graph TD
    F[Audiobook folder] --> A["Dune.m4b<br/>one book"]
    F --> B["Emma/01.mp3, 02.mp3 … 10.mp3<br/>one book, in number order"]
    F --> C["Herbert/Messiah/CD 1, CD 2<br/>one book by Herbert, CD 1 then CD 2"]
```

- Files in one folder are one book, ordered `1, 2, 10`. Pick a single book's folder and you get that book.
- A folder holding only part folders (`CD 1`, `Disc 2`, `Part 3`) is one book, its own files first.
- Loose files beside book folders are one book each, such as a lone `.m4b`.
- The title is the album tag most parts share, else the folder or file name without tags like `[MP3 64kbps]`. The author is the album artist or artist tag, else the folder above, for `Author/Title/` layouts.
- The cover is the first file's embedded picture, else `cover`, `folder`, `front` or any image in the book's folder, or the folder above a part folder.
- Chapters come from M4B `chpl` and MP3 `CHAP` tags (Android reads both; desktop reads MP3 chapters and plays an M4B as one). A file without them is one chapter.
- A book's id comes from its folder, so renaming or moving the folder makes a new book and loses its progress.
- Several books' files mixed in one folder become one book; give each book its own folder.
- A book without a cover or description gets Open Library's, matched by title and author. Its own cover and description stay. This sends the titles and authors of those books to openlibrary.org.

## Audiobooks from torrents

Search Listen and open a result under **From Open Library**. Its page shows the cover, author, year and description, and the book isn't added to your library until you play or keep it.

```mermaid
flowchart LR
  S[Listen search] --> P[Open Library book page]
  P -- Play or Keep offline --> R[Find a torrent:<br/>author and title, then title + audiobook]
  R --> W[Its files become the book's parts,<br/>one chapter each]
  W --> B[Plays as a book,<br/>joins the Books grid]
```

- Play says **Finding a copy…** while it searches. Without one it says **Not found**, with **Try again**; later automatic tries wait a while.
- The best results are tried a few at a time, and the first whose details arrive with audio in it is used. In a pack of several books, only the folder named after the book is.
- Each file is a part and a chapter, in `1, 2, 10` order. A single M4B gets its own chapters once it's cached, on Android only.
- Lengths are estimated from file sizes until each part plays once, so the time left and chapter marks can shift slightly the first time through.
- A streamed book counts as finished only at the end of its last part.
- **Keep offline** downloads every part, so the book plays without a connection.
- If a book's torrent stalls, it doesn't move to another one yet: play it again later.
- Test with public-domain books only, such as LibriVox recordings.
