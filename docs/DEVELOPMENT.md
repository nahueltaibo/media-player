# Development

How to build, test and release the app, and how its parts fit together. The app is a rebuild; the earlier plugin-based app lives on the [`legacy`](https://github.com/nahueltaibo/media-player/tree/legacy) branch.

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
.\gradlew.bat :core:model:desktopTest :core:db:desktopTest :core:engine:desktopTest :core:library:desktopTest :core:playback:desktopTest :core:cast:desktopTest :core:jellyfin:desktopTest :core:streaming:desktopTest :core:music:desktopTest :core:video:desktopTest :core:app:desktopTest :ui:app:desktopTest :desktopApp:test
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
    App --> Jellyfin[core:jellyfin: the user's Jellyfin server]
    Jellyfin --> Streaming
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

- **`engine/`** is the Rust streaming engine, moved here from torrentplayer with its history. Its docs are in [`engine/docs`](../engine/docs).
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
