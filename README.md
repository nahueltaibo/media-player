# Media Player

One app for music, video, podcasts and audiobooks, shared with family as a sideloaded APK. It plays from your folders or streams from torrents, and torrents stay out of sight: you browse artists, shows and books, and the second play comes from the local cache.

This is a rebuild. The previous plugin-based app lives on the [`legacy`](https://github.com/nahueltaibo/media-player/tree/legacy) branch, and the plan is in the [rebuild proposal](https://claude.ai/artifact/WxLfevwxzExbsq1P16hdRK). M0 (the foundation) is done: the app opens to its three tabs, but doesn't play anything yet.

## Build and run

You need JDK 17, the Android SDK (platform 37) with NDK 27.1.12297006, Rust (`rust-toolchain.toml` pins the version) and cargo-ndk.

```powershell
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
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

Run the tests:

```powershell
.\gradlew.bat :core:model:desktopTest :core:db:desktopTest :core:engine:desktopTest
```

```powershell
cargo test --workspace --manifest-path engine\Cargo.toml
```

The desktop app (`.\gradlew.bat :desktopApp:run`) shows the same screens.

## How it fits together

```mermaid
graph TD
    Apps[androidApp / desktopApp] --> UI[ui:app: tabs and settings]
    UI --> Design[ui:design: theme, cards, shelves, mini player]
    Apps --> DB[core:db: SQLDelight library and search]
    Apps --> Engine[core:engine: Kotlin API over the engine]
    DB --> Model[core:model: media kinds and playback profiles]
    Engine -->|UniFFI + JNA| FFI[engine/crates/mediaplayer-ffi]
    FFI --> Crates[engine/crates: torrent streaming engine]
```

- **`engine/`** is the Rust streaming engine, moved here from torrentplayer with its history. Its docs are in [`engine/docs`](engine/docs).
- **`mediaplayer-ffi`** is the only crate the app links. Everything it exports becomes Kotlin through UniFFI, generated at build time from the compiled library.
- **`buildSrc/RustTasks.kt`** holds the Gradle tasks that run Cargo, cargo-ndk and the binding generator.
- **Playback profiles** in `core:model` decide how the player behaves for each kind of media: resume, skip lengths, speeds, what plays next.

## Releases

CI checks and tests the engine and the app on every pull request, and builds the APK. Each push to `main` also publishes a release, `v0.2.<run number>`, with the APK attached.

Releases are signed with the key in the `SIGNING_KEYSTORE_BASE64` and `SIGNING_PASSWORD` secrets (alias `release`). Without them, each release gets a different throwaway key, so it won't install over the previous one.

## Licenses

The app is private. The engine crates under `engine/` keep their MIT OR Apache-2.0 licence (`engine/LICENSE-*`), and their third-party notices are in `engine/THIRD_PARTY_NOTICES.md`.
