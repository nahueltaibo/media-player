# Discovery and Playability Analysis

Discovery uses two sources: **missing albums by artists the user already plays** (`artistAlbums`) and **ListenBrainz similar artists**. Neither gets to the screen on its own. Every candidate goes through torrent search and `AlbumResolver` first, and **only albums that play now are shown**. Search results only decide which albums are worth checking.

That rule shapes the design:

- **Fix the leaks first.** Several lists and the Android Auto tree still show things that won't play.
- **Pre-resolve in the background.** `AlbumResolver` only runs when someone opens an album or keeps it offline, so a new candidate has no `Finding`. A small, budgeted resolver has to run before the row has anything to show.
- **Keep suggestions out of the library.** `saveCatalogAlbum` plus a found torrent makes an album show under Albums today. Pre-resolving would fill the library with albums the user never picked.
- **Give findings an expiry.** `resolve()` only retries misses. A found torrent counts as playable forever, even after its swarm dies.
- **Map artists to MusicBrainz ids.** ListenBrainz is keyed by MBID. Most saved artists are `dz:artist:…` (Deezer answers first in `CombinedCatalog`), and local ones are `local:artist:<hash>` with no catalog id.

## Where Unplayable Music Shows Today

Commit `7cc251f` made `playableArtists`, `playableAlbums`, `playableTracks`, `recentlyPlayed` and `mostPlayed` require a row in `source`. Everything else still reads `item` directly.

| Where | What leaks | Why |
|---|---|---|
| Catalog search (`CatalogPages.kt`) | Artists with no playable album | No check at all |
| Catalog artist page | Every album, EP and single | No check. The album opens to "Finding a source…", then maybe "Not found" |
| Catalog album page | Tracks the torrent lacks (greyed) | `needed()` accepts a torrent matching 60% of tracks |
| Library artist page | Albums opened but never found | `albumsByArtist` and `tracksByArtist` aren't filtered |
| Library album page | Its unmatched tracks | `children` isn't filtered |
| Liked, playlists, genres | Tracks with no source | `likedTracks`, `playlistTracks`, `tracksByGenre` and `genres` aren't filtered |
| Local search (`MediaLibrary.search`) | Any saved catalog item | The FTS query has no source check |
| Android Auto (`LibraryTree.kt`) | All of the above, plus every album marked playable | `artist|` uses `albumsBy`, and `albumNode` sets `setIsPlayable(true)`. Liked, playlists and voice search aren't filtered |

A `source` row also doesn't mean the item plays **now**:

- **Dead swarm.** `kind = 'torrent'` means a torrent was chosen once. Peers leave. `StreamFollower.stalled()` only notices after 20 s of buffering. Then `replace()` tries the next candidate.
- **Wrong tracks.** `match()` pairs files by title, then by track number when the file counts are close. A wrong pair plays the wrong song, and nothing catches it.
- **Engine not loaded.** When `startStreaming` fails, `streaming` is null and `SourceResolver.playable()` returns null for torrent sources. The SQL lists still count them, so `QueueItems.items()` silently drops items the user can see.
- **Wi-Fi only on mobile data.** `StreamRules` pauses downloads. Torrent items still look normal. Only cached ones play.
- **Privacy hold.** `PrivacyMode.Hold` or a down kill switch blocks all traffic. The effect is the same as a dead swarm.
- **Android Auto blocking.** `QueueItems.items()` resolves every track up front. For an uncached torrent, `ensureAdded()` can block for up to 60 s (`ADD_TIMEOUT_SECS`), long enough for the car UI to give up.

## The Two Sources

### Missing albums by artists the user plays

- **Seeds:** the top 10 artists by affinity. Affinity is plays with a 30-day half-life, plus weight for likes, playlist entries and kept albums.
- **Candidates:** `artistAlbums(id)` minus albums already in the library. Releases come from MusicBrainz, Deezer or iTunes, depending on the id. `catalog.rs` caches the list for 7 days. Compare albums by normalized artist and title, not by id: a library album can be `dz:` while the same candidate is `mb:`.
- **Hit rate:** high. Each seed artist's torrent search often returns a discography. Once one discography fits (the `collection:<artist>` setting), the artist's other albums are matched against a file list the app already has.
- **Sent off the device:** artist ids to the catalog (browsing already does this) and artist and album names to Emberglow and the Internet Archive.
- **Catch:** local artists have no catalog id. Map each one once by name through `searchArtists`. Store the mapping only on an exact normalized-name match; skip ambiguous names.

### ListenBrainz similar artists

- **Seeds:** the top 5 artists by affinity that have an MBID.
- **Lookup:** the labs `similar-artists` endpoint, which takes artist MBIDs and an algorithm name. Pin one algorithm and check that it still answers before each release. It's a labs API, so expect changes. No account or key is needed.
- **Getting MBIDs:** `mb:` artists already have one. For `dz:`, `it:` and mapped local artists, search MusicBrainz by name (the slow half of `CombinedCatalog`, 1 request per second). Keep exact matches only and cache the result in the library.
- **Candidates:** take the top 10 similar artists per seed, dropping duplicates and artists the user already plays (about 30 artists). Their albums come from MusicBrainz `artistAlbums`. The results are `mb:` ids, so no mapping is needed.
- **Choosing albums:** a similar artist can have 100 release groups. Rank them by what search can provide. One artist-level torrent search shows which albums appear on their own or inside a discography. Check only those, plus "Album" over EP or single.
- **Sent off the device:** the seed artists' MBIDs and the device's IP go to ListenBrainz. In effect, that's the user's top artists.

## From Candidate to Shown Album

```mermaid
flowchart TD
    A[Seeds<br/>top artists by affinity] --> B[Candidates<br/>gaps + similar artists' albums]
    B --> C[Search check<br/>one torrent search per artist]
    C -->|a live hit or<br/>a discography covers it| D[Pre-resolve queue<br/>best score first]
    C -->|no hit| X[Drop, look again in 7 days]
    D --> E[AlbumResolver.resolve]
    E -->|3+ live peers<br/>and a fast probe| F[Verified: shown]
    E -->|missing or failed| X
    F -->|10 days pass, or a stall| G[Re-check]
    G -->|3+ live peers| F
    G -->|fewer than 3| H[Stale: hidden,<br/>try other torrents]
```

### Confidence needed to show an album

| State | Shown? | How it's earned | How long it lasts |
|---|---|---|---|
| **Local** | Yes | User file or cached file on disk | Until the file is gone |
| **Verified** | Yes | `AlbumResolver` chose a torrent, at least 3 live peers answered, and the 8 s probe was fast | 14 days, re-checked after 10 |
| **Searched** | No, queued only | A live hit titled like the album, or a discography whose years span it | 3 days |
| **Stale** | No | A re-check or a stall found fewer than 3 live peers | Until a re-check finds 3 or more |
| **Missing / Failed** | No | The current `resolution` states | 24 h / 10 min, as today |

A "now" check sits on top, and it needs no network. If the engine isn't loaded, if the device is waiting for Wi-Fi, or if privacy is holding traffic, only Local albums show. Under Wi-Fi only on mobile data, the row quietly shrinks to cached albums instead of offering streams that would wait.

The bar is Verified, not Searched, because search seeder counts are often stale. `AlbumResolver` already distrusts them for the same reason, so only peers that answer when the app opens the torrent count. An album also needs at least 80% of its tracks matched to be suggested, higher than `needed()`'s 60%. A suggestion with greyed-out tracks feels broken.

### How many to pre-resolve

- **Row target:** 10 albums, at most 2 per artist, with gaps and similar artists mixed by score.
- **Candidate pool:** rebuilt once a day. About 10 gap seeds and 30 similar artists give a few hundred albums. That's cheap: catalog lists are cached, and MusicBrainz at 1 request per second takes under a minute for 40 artists.
- **Search checks:** one torrent search per artist, at most 40 a day. One more album-title search runs only for top candidates the artist search didn't cover.
- **Full resolves:** keep a pool of about 10 Searched candidates. Resolve at most 5 per run and 10 a day. `AlbumResolver` holds one lock, so they run one at a time, and a slow one can take ~2 minutes (up to 9 opens at 30 s, three at a time, plus probes).
- **Refill trigger:** when fewer than 10 Verified suggestions remain, or when a re-check or a stall removes one.
- **Fill time:** the row fills over a day or two.
- **Later:** a heavier budget, once suggestions prove useful (Phase 4).

### When and on which network

- **Only while the app process is alive.** No background jobs.
- **Unmetered only.** Use the same `unmetered` flow that `StreamRules` reads, whatever the Wi-Fi-only setting says. On desktop (`detectsMobileData = false`), treat the connection as unmetered, as `StreamRules` does.
- **Not while streaming.** A probe pulls at least 1 MB (128 KB/s for 8 s) and competes with playback. Wait until `StreamFollower` has nothing playing.
- **Not under `PrivacyMode.Hold`.** Respect the kill switch, and say in Settings that background checks join swarms and send album names to search services. Make them a toggle.
- **Cost:** about 10 full resolves a day comes to 10–30 MB on Wi-Fi, plus search JSON and metadata.
- **Clean up after probing.** `save()` keeps the chosen torrent in the engine, and `torrentsInUse` keeps it from eviction, so 10 suggestions would mean 10 torrents seeding and holding data. After a background resolve, call `streaming.remove()` (which deletes the probed data) and keep the `source` row and the stored link. `ensureAdded()` adds the torrent back when the user plays it.

### When a shown album stops being available

- **Before the user taps it:** re-check Verified suggestions after 10 days, so they rarely reach 14. A re-check opens metadata and counts live peers, with no data probe: tens of KB. With fewer than 3 live peers, the album turns Stale, leaves the row at the next refresh (never while the user is looking at it), and the resolver tries its other torrents.
- **When the user plays it and it stalls:** today's flow applies. After 20 s, `replace()` moves to the next candidate that fits. The stall also triggers a re-check, and fewer than 3 live peers makes the album Stale.
- **Coming back:** a Stale album returns only when a later re-check finds at least 3 live peers.
- **When nothing else fits:** the album page shows "Not found" with Retry, as today. The album leaves the suggestions and returns as a candidate only after the normal 24 h retry and a fresh search check.
- **When the device can't stream right now:** the "now" check hides streaming suggestions, so the row never offers something that would only wait.

## Keeping Suggestions Out of the Library

`AlbumResolver` needs the album and its tracks saved as items, because sources point at track ids. Once a torrent is found, `playableAlbums` lists the album under Albums and Music home as if the user had added it.

Add a `suggestion` table (album id, origin, score, state, shown_at). Browse queries leave out albums that appear in it until the user engages: a play, a like, adding to a playlist, or keeping it offline. Engaging deletes the row, so the album joins the library on its own.

## Phased Plan

### Phase 0: stop the leaks

- Filter `albumsByArtist`, `tracksByArtist`, `likedTracks`, `playlistTracks`, `tracksByGenre`, `genres` and `search` the way `playableAlbums` does. In the app, grey unplayable liked and playlist tracks instead of hiding them, so likes don't seem to vanish. In the car, hide them.
- Add the "now" check to the playable flows: when the engine is missing, downloads are paused for Wi-Fi, or privacy is holding, count only user and cached sources.
- In `LibraryTree`, set `setIsPlayable` only for albums with a playable track, and resolve queue items lazily so one cold torrent doesn't block the car.
- Files: `Media.sq`, `Collection.sq`, `MediaLibrary.kt`, `MusicPages.kt`, `LibraryTree.kt`, `QueueItems.kt`.
- Risk: the "now" check needs state from `StreamRules` and privacy. Pass it in as flags so `core/db` doesn't depend on `core/streaming`.

### Phase 1: missing albums, Verified only

- Add the `suggestion` table and the browse-query exclusion.
- Add `Discovery.kt`: seeds, the `artistAlbums` gaps, one search check per artist, and the remembered-discography match.
- Add a pre-resolver: unmetered, not streaming, not on hold, while the app runs. It allows 5 resolves per run and 10 a day, requires 3 live peers, removes each torrent after its probe, and runs the 10-day and post-stall re-checks.
- Add a Music home row with Verified and Local suggestions only.
- Files: new `core/streaming/.../Discovery.kt` and `PreResolver.kt`; `AlbumResolver.kt` (split the search-and-rank step out of `search()` so the search check reuses `candidates()`; add a mode that drops the torrent after saving); `StreamFollower.kt` (report stalls); `Stream.sq` and `4.sqm` (`probed_at`, the `suggestion` table); `Media.sq`; `MusicHome.kt`; `MediaPlayerApp.kt`; desktop `Main.kt`; a toggle in `NetworkSettings.kt`.
- Risks:
  - The row takes a day or two to fill. Show nothing rather than a placeholder.
  - Emberglow's rate limit.
  - Swarm joins expose the IP outside a privacy mode.
  - Local artists get no gaps until Phase 2 maps them.

### Phase 2: ListenBrainz similar artists

- Map seed artists to MBIDs: `mb:` as is, others by an exact-name MusicBrainz search, cached. Local artists get a catalog id the same way, which also gives them gaps.
- Add `similarArtists(mbid)`, a small ListenBrainz client next to `catalog.rs`, with the same response-size limits and cache as the MusicBrainz client.
- Merge the new candidates into the Phase 1 pool with a similarity weight, choosing albums by what the artist-level search can provide.
- Files: `catalog.rs` or a new `listenbrainz.rs`, `lib.rs` and the UniFFI bindings, `Streaming.kt` (`MusicCatalog.similarArtists`), `CombinedCatalog.kt`, `NativeStreaming.kt`, `Media.sq` and `5.sqm` (the stored MBID), `Discovery.kt`.
- Risks:
  - The labs endpoint may change or vanish.
  - Name matching can pick the wrong artist, so keep exact matches only.
  - Similar-artist lists skew toward popular artists, so cap two albums per artist.
  - ListenBrainz learns the user's top artists.

### Phase 3: tuning

- Show discovery counts in Diagnostics: candidates, searched, verified, stale, missing, and today's searches and resolves.
- Log how many Searched candidates become Verified, and how many Verified suggestions turn Stale within 14 days. Use that to tune the pool size, the daily cap and the 80% track bar.
- Files: `PreResolver.kt`, `DiagnosticsPage.kt`.

### Phase 4: heavier budget, once suggestions prove useful

- Raise the budget to 20 resolves a day with a pool of 20.
- Add WorkManager on Android (unmetered and charging), so the pool refills while the app is closed.
- Files: `androidApp` build and `MediaPlayerApp.kt`, `PreResolver.kt`.
- Risk: 20–60 MB a day and more battery use, so ship it only if the Phase 3 numbers show people use the row.

## Later

- **Skip tracking.** Record early entry changes in `PlayHistory` as an on-device negative signal for affinity and suggestions.
- **MusicBrainz tags.** A tie-breaker for ranking. Too noisy and slow as a source.
- **ListenBrainz personal recommendations.** Needs an account and submitting listens, which sends the full play history off the device. Opt-in only.
- **Deezer related artists.** A fallback for seeds with no MBID, keyed by the `dz:` ids most artists already have.
