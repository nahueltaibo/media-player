# Writing a plugin

A plugin is a `manifest.json` and one JavaScript file next to it. People install it by typing the manifest's URL. The app shows what the plugin may do and installs it only if they accept.

The plugins in [`plugins/`](../plugins) are complete examples: `internet-archive` is a source, `torrent` is a transport and `cover-art` provides artwork.

## The manifest

```json
{
  "id": "my-source",
  "name": "My Source",
  "version": "1.0.0",
  "apiVersion": 1,
  "description": "One line people see before installing.",
  "provides": ["catalog", "stream"],
  "hosts": ["api.example.com"],
  "entry": "plugin.js",
  "settings": [
    { "key": "token", "label": "API token", "type": "secret", "required": true }
  ]
}
```

- **`id`**: lowercase letters, digits, dots and dashes. It must stay the same across versions.
- **`apiVersion`**: `1`. The app refuses any other value.
- **`provides`**: one or more of `catalog`, `stream`, `metadata`, `transport`, `artwork`. Builds from before `artwork` existed refuse manifests that list it; the API version stays 1 because nothing else changed.
- **`hosts`**: the only hosts `host.fetch` may call. Subdomains are included.
- **`permissions`**: `sockets` (raw TCP/UDP, and HTTP to any host) and `downloads` (files in the plugin's own folder). Only ask for what you use. Users see each one.
- **`transports`**: for transport plugins, the source kinds you open, such as `torrent`.
- **`settings`**: fields the app draws as a form. Types are `text`, `secret`, `number`, `toggle` and `choice` (with `options`). Secrets never sync to other devices.

An update that adds hosts, permissions, kinds or transports waits for the user's approval. Bump `version` with every change.

## The script

The entry file is an ES module whose default export holds the functions for the kinds you provide.

```javascript
export default {
  async search(query) {},        // catalog
  async artist(id) {},           // catalog
  async album(id) {},            // catalog
  async streams(song) {},        // stream
  async enrich(song) {},         // metadata
  async artwork(request) {},     // artwork
  async open(source) {},         // transport
  async available(session, offset) {},
  async status(session) {},      // transport, optional
  async close(session) {},
};
```

| Function | Gets | Returns |
| --- | --- | --- |
| `search` | `{ text, field }`, where `field` is `any`, `artist`, `title` or `genre` | `{ songs, artists, albums }` |
| `artist` | an artist id you returned | `{ artist, topSongs, albums }` |
| `album` | an album id you returned | `{ album, songs }` |
| `streams` | a song, possibly from another plugin | a list of `{ source, quality?, sizeBytes? }` |
| `enrich` | a song | the same song with fields filled in |
| `artwork` | `{ type, artist?, album?, title?, mbid? }`, where `type` is `album`, `artist` or `song` | `{ url }` of an image, or `null` |
| `open` | a source of a kind you declared | `{ session, file, size }` |
| `available` | a session and a byte offset | how many contiguous bytes are ready there |
| `status` | a session | `{ peers?, downloaded?, readPos?, ready?, sharing? }`, shown on the Now playing screen |
| `close` | a session | nothing |

A song is `{ id, title, artist?, artistId?, album?, albumId?, genre?, durationMs?, artworkUrl?, mbid?, isrc? }`. Your `id` only has to be unique within your plugin. Fill in `mbid` (MusicBrainz) or `isrc` when you know them: the app uses them to merge the same song across plugins, and falls back to artist, title and duration.

A source is one of:

- `{ kind: "url", url, headers? }`, played directly.
- `{ kind: "file", uri }`, for local files.
- Any other kind, such as `{ kind: "torrent", infoHash | magnet | torrentUrl, fileIndex?, fileName? }`. A transport plugin that declares that kind opens it.

`streams` gets songs from every catalog, not just yours. Return an empty list for songs you can't find.

## Artwork

The app downloads the `url` you return, so it must be on one of your `hosts`. It caches images on disk, up to 64 MB, and remembers a `null` for a week before asking again. A few rules keep that cache honest:

- Return `null` only when there's really no picture. Throw on rate limits and outages: the app retries after ten minutes instead of caching a miss.
- Calls run one at a time, at least a second apart, which matches what MusicBrainz allows.
- A picture in a local file's tags wins, then the `artworkUrl` its catalog gave. Artwork plugins only fill the gaps.
- `mbid` is the MusicBrainz id of whatever `type` names, when the app knows it. For songs that's the recording id.

## The host object

Plugins see only `host`. Don't call it at the module's top level, because it's set up after your module loads.

| Call | What it does |
| --- | --- |
| `await host.fetch(url, { method, headers, body })` | Text HTTP. Returns `{ status, ok, headers, body }`. |
| `await host.fetchBytes(url, options)` | Same, with `bytes` (a `Uint8Array`) instead of `body`. |
| `host.settings` | The user's values from your settings form. |
| `host.storage.get(key)` / `set(key, value)` | Small private key-value storage. |
| `host.log(...parts)` | A line in your plugin's log, shown on its page in Sources. |
| `host.connection()` | `"wifi"`, `"mobile"` or `"none"`. |
| `host.crypto.sha1(bytes)` | Native SHA-1, as a `Uint8Array`. |
| `await host.net.tcp(address, port)` | A socket with `write(bytes)`, `read(max)` and `close()`. Needs `sockets`. |
| `await host.net.udp()` | A socket with `send(address, port, bytes)`, `receive()` and `close()`. Needs `sockets`. |
| `host.files.write(name, offset, bytes)` | Writes into your download folder. Also `read`, `size`, `remove` and `list`. Needs `downloads`. |

The app refuses sockets on mobile data unless the user allows it, so a plugin can't break that rule.

## Limits

- Each call has 20 seconds, and `open` has 90. A call that runs over restarts your plugin.
- Your plugin keeps one sandbox between calls, so caching a token in a variable works. A restart clears it; use `host.storage` for anything that must survive.
- Calls run concurrently, so don't assume one finishes before the next starts.
- There are no timers, no `fetch` and no file system beyond `host`.

## Testing a plugin

Put it in a folder under `plugins/`. `TorrentPluginTest.everyPluginInTheRepoLoads` checks that every plugin there parses in the real sandbox. Rebuilding the app bundles it, so it shows under Sources as available to install.
