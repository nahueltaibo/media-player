# Media Player

**One app for your music, movies, shows and audiobooks, on Android, Android TV and Windows.**

Media Player plays what's in your folders and streams what isn't from torrents, without ever showing you a torrent. You browse artists, albums, movies, shows and books the way you would in a streaming app, press Play, and it finds a copy, streams it while it downloads, and keeps it for next time. It's free, open source, has no account, no ads and no tracking.

[![Media Player on Windows](docs/screenshots/windows-watch.jpg)](https://claude.ai/artifact/ExmXRgztUDapMhuJagMuQW)

▶ **[Watch the 4-minute showcase](https://claude.ai/artifact/ExmXRgztUDapMhuJagMuQW)** on Windows, an ultrawide monitor, an Android phone, a tablet and Android TV.

## Screenshots

| Phone | | |
| --- | --- | --- |
| <img src="docs/screenshots/phone-watch.jpg" width="260" alt="Watch on a phone"> | <img src="docs/screenshots/phone-music.jpg" width="260" alt="Now Playing on a phone"> | <img src="docs/screenshots/phone-listen.jpg" width="260" alt="An audiobook playing on a phone"> |

| Tablet | |
| --- | --- |
| <img src="docs/screenshots/tablet-watch.jpg" alt="Watch on a tablet"> | <img src="docs/screenshots/tablet-listen.jpg" alt="An audiobook on a tablet"> |

| Windows | |
| --- | --- |
| <img src="docs/screenshots/windows-music.jpg" alt="An album on Windows"> | <img src="docs/screenshots/windows-listen.jpg" alt="An audiobook on Windows"> |
| <img src="docs/screenshots/windows-player.jpg" alt="A film full screen with subtitles"> | <img src="docs/screenshots/tv-movie.jpg" alt="A movie page on Android TV"> |

On an ultrawide monitor, Fill crops the black bars so the film reaches both edges:

![A film filling a 3440x1440 ultrawide screen](docs/screenshots/ultrawide-player.jpg)

Everything shown is Creative Commons or public domain: [Blender open movies](https://studio.blender.org/films/), Nine Inch Nails' *Ghosts I–IV* (CC BY-NC-SA) and a [LibriVox](https://librivox.org) recording of *Alice's Adventures in Wonderland*.

## Why use it

- **Everything in one place.** Music, video and audiobooks each get a home built for them, instead of three apps that each half-handle the other two.
- **It looks like a streaming service, but it's yours.** Covers, posters, plots, seasons and chapters, on top of the files you already have.
- **Streaming without the hassle.** Search an album, a movie or a book and press Play. The app picks a source, starts playing within seconds, and moves on if one stalls. You never handle magnet links or pick files out of a torrent.
- **Works offline.** What you've played stays in a cache, and Keep offline downloads a whole album, playlist, season or book before a trip.
- **Fits every screen.** Phone tabs, a tablet navigation rail, a desktop sidebar that fills an ultrawide monitor, and a remote-friendly layout for the TV.
- **Private by default.** No sign-up, no analytics. Torrent traffic can go through a SOCKS5 proxy or a WireGuard tunnel with a kill switch.

## Features

### Music
- Reads your music folders into artists, albums, genres and playlists, with covers.
- Background playback with lock-screen and notification controls, and Android Auto.
- Search any artist in the MusicBrainz catalog, open an album and stream it.
- Played songs stay in the cache (5 GB by default, you choose), and Keep offline keeps whole albums and playlists.

### Watch
- Turns a folder of movies and shows into a library with posters, plots, seasons and episodes from TMDB.
- Search for a movie or show and stream it, or download a whole season or the episodes you pick.
- Continue watching, resume where you stopped, audio and subtitle tracks, playback speed.
- Subtitles from your files or downloaded from OpenSubtitles, with automatic timing correction and a manual earlier/later control.
- Fit or Fill on wide screens, with black bars baked into the video cropped away.
- Cast to Chromecast and DLNA TVs.

### Listen
- Audiobook folders become books with chapters, covers and descriptions, whatever their layout (one M4B, a folder of MP3s, CD 1 / CD 2 folders). See [Audiobooks](docs/AUDIOBOOKS.md).
- Each book keeps its own speed and place. 15 s and 30 s skips and a sleep timer.
- Search Open Library and stream public-domain audiobooks, such as LibriVox recordings.

### Everywhere
- Android phones and tablets (Android 8.0 and later), Android TV, and Windows 10 and 11.
- Updates itself from GitHub releases.
- Multi-select to queue or delete, and a Storage page that shows what's taking up space.
- Wi-Fi-only streaming, upload and speed limits.

## Install

Download the latest build from [**Releases**](https://github.com/nahueltaibo/media-player/releases/latest):

| Device | File |
| --- | --- |
| Android phone, tablet or TV (64-bit, most devices from the last few years) | `media-player-v<version>.apk` |
| Older or 32-bit Android devices, such as Amazon Fire tablets | `media-player-v<version>-32bit.apk` |
| Windows 10 or 11 | `media-player-v<version>.msi` |

**Android:** open the APK on the device and allow your browser or file manager to install apps when asked. On a TV, install it with a file manager app or `adb install`. The app checks GitHub for new releases and offers to update itself.

**Windows:** run the MSI. A newer MSI upgrades the installed app in place.

Then open Settings and add your folders: a music folder, a watch folder and an audiobook folder. You can also start with nothing and stream.

## Using it legally

Media Player is a player. It doesn't host, index or provide any content. Streaming searches public sources such as the Internet Archive, and what you download is your responsibility: only stream and keep what you have the right to, under the laws where you live. There's plenty to start with that's free to use, such as the [Blender open movies](https://studio.blender.org/films/), public-domain films on the [Internet Archive](https://archive.org/details/feature_films) and [LibriVox](https://librivox.org) audiobooks.

Torrents share what you download with other people while you play it. Settings lets you limit upload speed and send torrent traffic through a proxy or VPN.

## Contributing

Bug reports and pull requests are welcome. [Development](docs/DEVELOPMENT.md) explains how to build the app, run the tests and how its parts fit together.

## License

Media Player is licensed under the GNU General Public License v3.0; see [`LICENSE`](LICENSE). It bundles FFmpeg (LGPL-2.1-or-later), and the Windows installer bundles libmpv (GPL); see [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md). The torrent engine under `engine/` keeps its MIT OR Apache-2.0 licence (`engine/LICENSE-*`).

Movie and show data comes from [TMDB](https://www.themoviedb.org), music data from [MusicBrainz](https://musicbrainz.org), book data from [Open Library](https://openlibrary.org) and subtitles from [OpenSubtitles](https://www.opensubtitles.com). This product uses the TMDB API but is not endorsed or certified by TMDB.
