# Media Player

A Spotify-style music player for Android, shared with family and friends as a sideloaded APK. Music comes from local folders and from JavaScript plugins you install from a URL, including a torrent plugin that streams while it downloads.

Built with Kotlin Multiplatform and Compose Multiplatform. Windows and iPhone come later. The shared code is already split so they only need their own player and file access.

## Build and run

You need JDK 17 and the Android SDK (platform 37).

```powershell
.\gradlew.bat :androidApp:assembleDebug
```

```powershell
adb install -r androidApp\build\outputs\apk\debug\androidApp-debug.apk
```

Run the tests:

```powershell
.\gradlew.bat :core:model:desktopTest :runtime:js:desktopTest :search:desktopTest :storage:desktopTest :library:desktopTest :shared:desktopTest
```

The desktop app (`.\gradlew.bat :desktopApp:run`) browses, searches and manages plugins, but can't play yet.

## Releases

CI runs the tests and builds the APK on every pull request. Each push to `main` also publishes a GitHub release, `v0.1.<run number>`, with the APK attached.

Releases are signed with the key in the `SIGNING_KEYSTORE_BASE64` and `SIGNING_PASSWORD` secrets (alias `release`). Without them, each release gets a different throwaway key, so it won't install over the previous one.

## How it fits together

```mermaid
graph TD
    UI[ui: Compose screens] --> Shared[shared: controller, sync, playback contract]
    Shared --> Search[search: merge and rank]
    Shared --> Library[library: SQLDelight]
    Shared --> Storage[storage: downloads, size cap]
    Shared --> Runtime[runtime:js: QuickJS sandbox]
    Runtime --> API[core:plugin-api]
    Search --> API
    API --> Model[core:model]
    Player[player:android: Media3 service] --> Shared
    App[androidApp / desktopApp] --> UI
    App --> Player
    App --> Host[host:jvm: sockets, files, HTTP]
```

- Plugins only see what [`HostBindings`](runtime/js/src/commonMain/kotlin/ca/taibo/mediaplayer/runtime/HostBindings.kt) hands them, and every permission check happens there, in Kotlin.
- Plugins in [`plugins/`](plugins) ship inside the app as optional installs, and appear under Sources.
- Writing a plugin: [.docs/plugin-api.md](.docs/plugin-api.md).

## Google Drive sync

Sync needs an Android OAuth client before it works:

1. In Google Cloud, create a project and enable the Google Drive API.
2. Add an OAuth client of type Android, with package `ca.taibo.mediaplayer` and the SHA-1 of the key that signs your APK (`keytool -list -v -keystore <keystore>`; debug builds use `~/.android/debug.keystore`).
3. Add your family's Google accounts as test users on the consent screen.

The app stores one file in Drive's app data folder. It holds installed plugins, their settings without secrets, and app settings.

## What's not done yet

- Playback on Windows and the iPhone app.
- Artwork isn't loaded yet; songs show a placeholder.
- Folder scanning reads every file's tags on each rescan, so very large libraries scan slowly.
- Downloads go to the app's own music folder, not into a picked folder.
