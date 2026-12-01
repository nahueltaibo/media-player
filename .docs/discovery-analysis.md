# Discovery and Playability Analysis

The earlier sketch points the right way: discography gaps first, then similar artists, filtered by what `AlbumResolver` found. It needs four corrections before it works:

- **Fix the leaks first.** Several lists and the Android Auto tree still show things that won't play. Discovery on top of that inherits the dead taps.
- **Findings don't exist for cold albums.** `AlbumResolver` only runs when a user opens an album page or keeps it offline. A suggested album has no finding, so "filter through findings" filters out almost everything. A cheap "seeded" tier is needed.
- **A found torrent never expires.** `resolve()` only retries misses. A swarm that died last month still counts as playable until a 20-second stall at play time.
- **Most artist ids aren't MusicBrainz ids.** `CombinedCatalog` asks Deezer, then iTunes, and only falls back to MusicBrainz. Saved artists are mostly `dz:artist:…`, and local ones are `local:artist:<hash>` with no catalog id at all. ListenBrainz needs MBIDs, so Deezer's own related-artists endpoint is the cheaper first similar-artist source.

## Where Unplayable Music Shows Today

Commit `7cc251f` made `playableArtists`, `playableAlbums`, `playableTracks`, `recentlyPlayed` and `mostPlayed` require a row in `source`. Everything else still reads `item` directly.

| Where | What leaks | Why |
|---|---|---|
| Catalog search (`CatalogPages.kt`) | Artists with no playable album | No check at all |
| Catalog artist page | Every album, EP and single | No check; album opens to "Finding a source…" then maybe "Not found" |
| Catalog album page | Tracks the torrent lacks (greyed) | `needed()` accepts a torrent matching 60% of tracks |
| Library artist page | Albums opened but never found | `albumsByArtist`, `tracksByArtist` aren't filtered |
| Library album page | Its unmatched tracks | `children` isn't filtered |
| Liked, playlists, genres | Tracks with no source | `likedTracks`, `playlistTracks`, `tracksByGenre`, `genres` aren't filtered |
| Local search (`MediaLibrary.search`) | Any saved catalog item | FTS query has no source check |
| Android Auto (`LibraryTree.kt`) | All of the above, plus albums flagged playable | `artist|` uses `albumsBy`; `albumNode` sets `setIsPlayable(true)`; Liked, playlists and voice search are unfiltered |

A `source` row also doesn't mean the item plays **now**:

- **Dead swarm.** `kind = 'torrent'` means a torrent was chosen once. Peers leave. `StreamFollower.stalled()` only notices after 20 s of buffering, then `replace()` tries the next candidate.
- **Wrong tracks.** `match()` pairs files by title, then by track number when file counts are close. A wrong pair plays the wrong song with nothing to catch it.
- **Engine not loaded.** When `startStreaming` fails, `streaming` is null and `SourceResolver.playable()` returns null for torrent sources. The SQL lists still count them, so Recent and Albums show items that `QueueItems.items()` silently drops.
- **Wi-Fi only on mobile data.** `StreamRules` pauses downloads. Torrent items still list as normal; only cached ones play.
- **Privacy hold.** A `PrivacyMode.Hold` or a down kill switch blocks all traffic, same effect as a dead swarm.
- **Android Auto blocking.** `QueueItems.items()` resolves every track up front. For an uncached torrent, `ensureAdded()` can block up to 60 s (`ADD_TIMEOUT_SECS`) per torrent, long enough for the car UI to give up.

## Making "Playable" a Cheap Check

### A confidence ladder

Store one tier per album (and derive tracks from it) instead of a found/missing flag.

| Tier | Meaning | How it's earned | Stays valid |
|---|---|---|---|
| **Local** | User or cached file on disk | `SourceResolver` already checks the file | Until the file is gone |
| **Verified** | Torrent chosen and probed fast | Today's `AlbumResolver.save()` | 14 days, then **Stale** |
| **Stale** | Verified, but not re-checked | Time | Shown, ranked lower, re-checked on Wi-Fi |
| **Seeded** | Search found a live candidate, never opened | Title match or spanning discography with seeders or a web seed | 3 days |
| **Unknown** | Never looked | — | — |
| **Missing / Failed** | Searched, no fit / search failed | Existing `resolution` states | 24 h / 10 min (existing) |

On top of the tier, a **now** check that costs nothing: engine loaded, privacy mode not holding, and not waiting for Wi-Fi. If any fails, only Local counts. That fixes the engine-missing and Wi-Fi leaks with no network at all.

Demotions: a stall reported by `StreamFollower` marks the album Stale and the candidate `Stalled` (it already does the latter). A play that succeeds refreshes `checked_at`, so heavy rotation never needs a background re-check.

### What each step costs

- **Seeded check.** One torrent search per artist, not per album: the bare artist query returns discographies that cover many albums, and Emberglow caches it for 10 minutes. Then one album-title query only for albums the artist query didn't cover. A few KB of JSON each.
- **Remembered discography.** When a discography already fit one album (`collection:<artist>` setting), its file list is known once the torrent is added. Matching other albums against it is CPU only. This is the cheapest path to Verified-ish for whole discographies.
- **Full resolve.** Up to 2 searches, up to 9 metadata opens (3 at a time, 30 s timeout each, so up to ~90 s), then an 8 s probe per fitting candidate. A fast probe pulls at least 1 MB (128 KB/s × 8 s). It also joins swarms, which exposes the device's IP to peers unless a privacy mode is on.
- **Re-check of a Stale album.** Open metadata and count live peers, no data probe. Tens of KB and a few peer connections.

### Background budget

- Run pre-resolution only on unmetered networks. On Android, also only while charging; the app has no WorkManager today, so this needs the `work-runtime` dependency or a check in the existing app scope.
- Cap it: about 10 full resolves and 30 seeded checks a day, top-ranked suggestions first.
- Never run it while `PrivacyMode.Hold` is active, and never on mobile data, whatever the Wi-Fi-only setting says.
- Searching for albums the user never opened sends their names to Emberglow and the Internet Archive. Say so in Settings and make background checks a toggle, on by default only for discography gaps.

## Where Taste-Based Discovery Can Come From

Taste signals already on the device: `play` rows (counted past half a track or 4 minutes), `liked`, playlist membership, `kept` collections, and genre tags on local files. Skips aren't recorded anywhere.

Ranked by value for effort:

1. **Discography gaps.** For the artists the user plays most, `artistAlbums()` minus albums already in the library. Highest hit rate, and the remembered-discography trick makes many of them nearly free to verify. Sends the artist id to Deezer, iTunes or MusicBrainz (already happens when browsing) plus torrent search queries. Catch: local artists have no catalog id. Map them once by name through `searchArtists`, which sends the name.
2. **Skip tracking.** On-device only, nothing leaves. `PlayHistory` already sees every entry change; a change before ~30 s that wasn't a seek is a skip. Use it to demote artists and albums, and to hide suggestions the user keeps skipping. Small change, high value as a filter.
3. **Deezer related artists.** `api.deezer.com/artist/{id}/related`, keyed by the `dz:` ids most artists already have. No key, same client as `web_catalog.rs`. Sends Deezer artist ids. Check Deezer's API terms before shipping.
4. **ListenBrainz similar artists.** The labs `similar-artists` endpoint, keyed by MBID. Works directly for `mb:` artists; `dz:` and `it:` ones need an MBID lookup first (MusicBrainz URL relationship, 1 request per second). No account. Sends MBIDs. The endpoint lives under "labs", so expect it to change.
5. **MusicBrainz tags.** `inc=tags+genres` on the artist, then artist search by tag. Noisy and slow at 1 request per second. Better as a tie-breaker than a source. Local genre tags (`genres()`) do the same job for local music with nothing sent.
6. **ListenBrainz personal recommendations.** Needs an account and submitting listens, which sends the full play history off the device. Opt-in only, and last.

## Ranking

Rank first, then filter to playable, then show. Nothing reaches the screen in Unknown.

```mermaid
flowchart TD
    A[Seed artists<br/>plays, likes, playlists, kept, minus skips] --> B[Candidates<br/>discography gaps, related artists' albums]
    B --> C[Score<br/>affinity × similarity × release type × novelty]
    C --> D{Tier now?}
    D -->|Local / Verified| E[Show, badge Ready]
    D -->|Seeded / Stale| F[Show below Ready]
    D -->|Unknown| G[Queue for background check]
    D -->|Missing / Failed| H[Drop]
    G --> D
```

- **Affinity** per artist: plays with a 30-day half-life, plus weight for likes, playlist entries and kept albums, minus skips.
- **Similarity:** 1 for the same artist, the related-artist score otherwise.
- **Release type:** album above EP above single, using `CatalogAlbum.kind`.
- **Novelty:** drop albums already in the library or skipped twice; cap two suggestions per artist so one discography doesn't fill the row.
- Background checks take candidates in score order, so the budget goes where it'll be shown.

## Phased Plan

### Phase 0: stop the leaks

- Filter `albumsByArtist`, `tracksByArtist`, `likedTracks`, `playlistTracks`, `tracksByGenre`, `genres` and `search` the way `playableAlbums` does. In the app, grey unplayable liked and playlist tracks rather than hide them, so likes don't seem to vanish. In the car, hide them.
- Add the **now** check to `MediaLibrary`'s playable flows: count only local and cached sources when the engine is missing, downloads are paused for Wi-Fi, or privacy is holding.
- `LibraryTree`: set `setIsPlayable` only for albums with a playable track; resolve queue items lazily so one cold torrent doesn't block the car.
- Files: `Media.sq`, `Collection.sq`, `MediaLibrary.kt`, `MusicPages.kt`, `LibraryTree.kt`, `QueueItems.kt`.
- Risk: the now check needs `StreamRules` and privacy state inside DB queries; pass them as flags rather than coupling `core/db` to `core/streaming`.

### Phase 1: "More from artists you play" (smallest discovery slice)

- Top 10 artists by affinity that have a catalog id. `artistAlbums()` each (cached 7 days), minus owned albums.
- Tier each candidate with what's free: an existing finding, a remembered discography's file list, and one artist-level torrent search for Seeded.
- Show only Local, Verified and Seeded on a new Music home row. Opening an album runs today's `resolve()`.
- Files: new `core/streaming/.../Discovery.kt`, `MusicHome.kt`, `Stream.sq` plus `4.sqm` (tier and `probed_at` on `resolution`), `AlbumResolver.kt` (split the search and ranking step out of `search()` so Seeded can reuse `candidates()`).
- Risk: Seeded is a guess; some will open to "Not found". Measure how often before widening it. Local-only artists get nothing until Phase 2 maps them.

### Phase 2: background checks and freshness

- A budgeted worker that promotes top Seeded and Unknown candidates to Verified, and re-checks Stale ones.
- Give Verified a 14-day life; feed stalls and successful plays back into `checked_at`.
- Map local artists to catalog ids by name, stored in a new column or setting.
- Files: `AlbumResolver.kt`, `StreamFollower.kt`, `Stream.sq` and a migration, `MediaPlayerApp.kt`, desktop `Main.kt`, `PrivacySection.kt` or `NetworkSettings.kt` for the toggle.
- Risks: battery and data on Android, Emberglow's rate limit, swarm joins exposing the IP, and name mapping picking the wrong artist.

### Phase 3: related artists and skips

- Record skips in a new `skip` table from `PlayHistory`.
- Add `relatedArtists(id)` to `MusicCatalog`: Deezer for `dz:` ids, ListenBrainz for `mb:` ids. Their albums join the Phase 1 candidates with a similarity weight.
- Files: `PlayHistory.kt`, `Playback.sq` plus migration, `web_catalog.rs`, `catalog.rs` (or a new ListenBrainz client) and the UniFFI bindings, `Streaming.kt`, `CombinedCatalog.kt`, `NativeStreaming.kt`, `Discovery.kt`.
- Risks: third-party API terms and stability; related-artist lists skew popular, so cap per-artist and favour artists with Verified albums.

### Phase 4: tags and opt-in ListenBrainz

- MusicBrainz tags as a tie-breaker, and personal recommendations behind an explicit opt-in that explains listens leave the device.
- Files: `catalog.rs`, a ListenBrainz client with token storage in `SecretStore`, Settings UI.
- Risks: privacy, and very little gain until the user has a ListenBrainz history.
