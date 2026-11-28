# Features

Scope for the media player app. Each feature is a user story. Add details, acceptance criteria, and open questions under each one as we refine them.

## How It Fits Together

```mermaid
graph TD
    UI[Player UI] --> Search[Search]
    UI --> Playback[Playback]
    Search --> Plugins[Media-source plugins]
    Playback --> Plugins
    Plugins --> Local[Local files plugin]
    Plugins --> Torrent[Torrent plugin]
    Plugins --> Remote[Plugins installed from a URL]
    Torrent --> Library[Local media folders]
    Local --> Library
```

## Player Layout

As a user, I want a music player layout similar to other music playing apps.

## Plugin Configuration

As a user, I want to configure source plugins.

## Local Files Plugin

As a user, I can choose a local files plugin that reads local media files for playing.

## Install Plugins From a URL

As a user, I can install other media-source plugins from a URL I type.

## Search

As a user, I want to search media by author, name, and genre across my configured media-source plugins.

## Torrent Plugin

As a user, I want a media-source plugin that streams music from torrents.

Music streamed from a torrent stays in my configured local media folders. I choose one of two retention modes:

- **Keep everything.** Downloaded tracks stay until I delete them.
- **Fit the allowed space.** Keep the latest tracks that fit in the allowed folder size, and remove the ones I listen to least.
