# Jellyfin connect and play: implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Sign in to a Jellyfin server and play its movies and episodes, with torrents as the fallback.

**Architecture:** `core:streaming` gets a small `ServerSource` interface, which `SourceResolver` asks between files and torrents. The new `core:jellyfin` module implements it: `MediaServer` (common code) holds the rules over a narrow `ServerApi`, and `JellyfinApi` (JVM code for both targets) implements that with the Jellyfin SDK. The index of what the server holds is a table in the app's database.

**Tech stack:** Kotlin Multiplatform, Jellyfin Kotlin SDK 1.9.2, SQLDelight, Media3 HLS, libmpv.

**Spec:** [2026-12-27-jellyfin-connect-and-play-design.md](../specs/2026-12-27-jellyfin-connect-and-play-design.md)

## Global constraints

- Jellyfin 12.0 or later. The token goes in the authorization header, or in the `ApiKey` query parameter for URLs a player opens.
- Never log a URL of the server's: it holds the token.
- Never call an endpoint that deletes media or changes watched state. End conversions with `DELETE /Videos/ActiveEncodings`, not `/Sessions/Playing/Stopped`, which marks items watched.
- Wait at most 3 seconds for a server that doesn't answer.
- Without a server the app behaves as before.
- Text fields carry `Modifier.textEntry()`; images go through `imageModel`.

## Review focus

- The server goes down mid-movie on desktop: mpv reports the end of the file, not an error. Expected: the message and Retry, and the next episode doesn't start.
- The token is revoked: expected, videos play from torrents and Settings asks to sign in again.
- A download asked for while the server holds the video: expected, it still downloads from a torrent.
- An address typed with no scheme or port, such as `homelab`: expected, it finds the server on port 8096.
- A public host over plain HTTP: expected, refused before the password is sent.

## Tasks

### Task 1: The index table

**Files:** `core/db`: `Server.sq`, `10.sqm`, `databases/10.db`, `ServerStore.kt`, `MediaLibrary.kt`; test `ServerStoreTest.kt`.

**Produces:** `ServerItem(id: MediaId, itemId: String, title: String, year: Int?, posterUrl: String?, addedAtMs: Long)`; `ServerStore.serverItems(): List<ServerItem>`, `saveServerItems(List<ServerItem>)`, which replaces all.

- [ ] Test: saving a second list replaces the first; an empty one clears it.
- [ ] Add the table, migration and store. Run `:core:db:desktopTest :core:db:verifySqlDelightMigration`.

### Task 2: The server in the source order

**Files:** `core/streaming`: `ServerSource.kt`, `Sources.kt`, `StreamFollower.kt`; `core/video`: `VideoAvailability.kt`, `VideoStreams.kt`, `NextEpisodes.kt`, `TorrentSubtitles.kt`, `ServerVideos.kt`; `core/music`: `AlbumResolver.kt`, `OfflineKeeper.kt`; `core/cast`: `TrackPublisher.kt`.

**Produces:** `ServerSource { holds(id), answers(id), open(id), original(id) }`; `ServerFile(url, name, size)`; `PlaySource.Server`; `VideoAvailability.OnServer` and `VideoAvailability.plays`; `SourceResolver.playable(id, server = true)`, `file(id)`; `StreamingVideoResolver.findTorrent(target)`; `ServerVideoResolver`.

- [ ] Tests: a file wins over the server, and the server over a torrent; `uri` falls back to the torrent when `open` gives null; `resolve` searches no torrent when the server answers, and searches when it doesn't; `fetch` downloads the torrent of a video the server holds.
- [ ] Implement, then run the module tests.

### Task 3: `MediaServer` and its rules

**Files:** `core/jellyfin/src/commonMain`: `ServerAddress.kt`, `ServerApi.kt`, `ServerQuality.kt`, `MediaServer.kt`; tests with a fake `ServerApi`.

**Produces:** `ServerAddress.candidates(typed): List<String>`; `MediaServer : ServerSource` with `state`, `recent`, `signIn`, `quickConnect`, `signOut`, `test`, `refresh`, `quality`, `setQuality`, `subtitles(id)`, `follow(scope)`, `playing(id)`.

- [ ] Tests: addresses and the HTTP rule; sign-in saves the token in the secret store and never the password; a 401 asks to sign in again; matching by TMDB id; an unreachable server gives up at 3 s; quality by network; a conversion ends when its video closes; an open video stays the server's when it stops answering.
- [ ] Implement.

### Task 4: `JellyfinApi`

**Files:** `core/jellyfin/src/jvmShared`: `JellyfinApi.kt`, `Profiles.kt`; tests against a local HTTP server with canned answers.

- [ ] Tests: the original's URL when direct play is supported; the conversion's URL when not; text subtitles delivered as files; the profile's width and bitrate for each quality.
- [ ] Implement.

### Task 5: Wiring and players

**Files:** `AppCore.kt`, `MediaPlayerApp.kt`, `Main.kt`, `VideoSession.kt`, `MpvVideoSession.kt`, `VideoPlayback.kt`, `FileSamples.kt`, `network_security_config.xml`, `player/android/build.gradle.kts`.

- [ ] Test: an early end of a server's video counts as a failure, a real end doesn't.
- [ ] Implement: `VideoState.canRetry`, the message, HLS on Android, device formats from `MediaCodecList`.

### Task 6: Screens

**Files:** `ui/app`: `ServerSection.kt`, `SettingsSheet.kt`, `WatchHome.kt`, `WatchPages.kt`, `StreamPlay.kt`, `VideoScreen.kt`; docs, CI test list, notices.

- [ ] Test: `StreamPlay` opens a video that is on the server and offers no versions for it.
- [ ] Implement.

### Task 7: Check it for real

- [ ] Original, forced conversion, subtitles, the server going offline, on the Windows VM and an Android device, with a demo video in the pull request.
