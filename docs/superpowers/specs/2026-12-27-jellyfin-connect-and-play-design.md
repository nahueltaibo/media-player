# Play from your Jellyfin server

Approved on 2026-12-27. First of several steps; see "Not in this step".

## Why

Someone using the app should put in one address, see everything their server already has, and play it. Jellyfin and the arr apps already run on the owner's server and do this work well, so the app connects to Jellyfin instead of growing a server of its own. The app's torrents stay: they play what the server doesn't have.

## Approaches considered

- **Jellyfin and the arr apps, plus the app's torrents (chosen).** Reuses a server that already converts video and manages files.
- **A server of our own.** Full control, but it rebuilds library scanning, conversion and accounts.
- **Jellyfin only.** Simpler, but it drops instant play of what the server doesn't have.

## What people see

- **Settings > Server.** The server's address, then a sign-in with a name and password, or with Quick Connect, which shows a code to approve in Jellyfin. Once connected: the server's name, the user, Test connection and Sign out.
- **A badge**, "On your server", on movie and episode pages, beside "Downloaded" and "Ready to stream". Play works as before.
- **A Watch row**, "On your server", with the movies and shows added last. Hidden without a server.
- **Quality**, one setting for Wi-Fi and one for mobile data: Original, 1080p, 720p or 480p. It starts at Original on Wi-Fi and 720p on mobile data.

## Rules

1. A video plays from a file on the device, else the server, else a torrent.
2. When the server can't be reached, wait up to 3 seconds, then use a torrent.
3. When the server fails during a movie, stop with a message and Retry. Never move to a torrent alone.
4. Tell Jellyfin what the device plays. It sends the original when it can, and converts only when it must or a lower quality is chosen.
5. Match by TMDB id. Items without one don't appear.
6. Text subtitles can be picked. Picture subtitles show only when the original plays: burned into a converted video, they could not be turned off (changed on 2026-12-28, after testing).
7. Casting sends the original file through the phone or PC, as today.
8. The sign-in token goes in the protected storage that holds the TMDB key. The password is never saved. Server traffic doesn't use the torrent proxy or VPN.
9. Nothing on the server is ever deleted.
10. Without a server, nothing changes.
11. Plain HTTP is accepted only for home-network and Tailscale addresses. Others need HTTPS.

## Not in this step

Watched progress on the server, downloads from the server, requests for new titles, making room by removing old ones, music, audiobooks, and changing quality in the player.
