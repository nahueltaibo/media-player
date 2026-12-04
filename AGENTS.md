# Agent notes

## CI runs on homelab-p1

GitHub-hosted minutes on private repos cost money, so CI runs on our own runner on homelab-p1.

- The repo opts in with the Actions variable `CI_RUNNER=homelab-ci`, which is already set.
- Every job uses `runs-on: ${{ vars.CI_RUNNER || 'ubuntu-latest' }}`. Keep it that way in any new workflow or job.
- The runner image has git, curl, jq, python3, unzip and Docker, but no Java, Android SDK or `gh`. Install tools with setup actions, as [ci.yml](.github/workflows/ci.yml) does.
- If homelab-p1 is down and jobs queue, delete the variable to fall back to GitHub-hosted runners: `gh variable delete CI_RUNNER`.
- Remove the variable before making the repo public.

Runner setup and risks: [homelab bootstrap §13](https://github.com/nahueltaibo/homelab/blob/main/docs/bootstrap.md#13-ci-runners-for-private-repos).

## Podcast Index keys

The Listen tab's Trending row needs a Podcast Index key and secret. Builds read `PODCASTINDEX_API_KEY` and `PODCASTINDEX_API_SECRET` from the environment or `local.properties`, like `TMDB_API_KEY`. CI passes the repo secrets of the same names to the APK step only.

- Never commit them. `local.properties` is gitignored.
- The secret may hold any printable character, so `buildSrc/ApiKeys.kt` reads it verbatim (a `\` in `local.properties` stays a `\`, unlike Java properties files) and escapes it for `BuildConfig`.
- Without them Trending is hidden and nothing else changes. AI pipeline builds have them only once they're in the dispatcher's keys file (see below).

## Testing on a device

Pick the first device that works, in this order:

1. **Poco F1** (USB serial `d4c19ad5`, Wi-Fi adb `192.168.86.55:5555`). It's the preferred device, and you can drive it fully over adb.
2. **Galaxy S20 FE** (`SM_G781W`, Wi-Fi adb `192.168.86.42:5555`). If it's reachable, ask the user to test there. Don't drive it yourself.
3. **Emulator** (`Medium_Phone` AVD). Use it if the user can't test on the S20 FE at the time.

Don't skip screenshots on the emulator. The UI still needs checking.

Debug builds sign with [`androidApp/debug.keystore`](androidApp/debug.keystore), checked in so every machine and run shares one key. Any job can install its debug build over another's to test an update.

If `adb install -r` still fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE` or `INSTALL_FAILED_VERSION_DOWNGRADE`, the phone holds a debug build from another key or a newer run. Uninstall `ca.taibo.mediaplayer.debug` and install yours. Never touch the release app, `ca.taibo.mediaplayer`.

The Galaxy S5 runs SDK 23, below the app's `minSdk` 26, so it can't run the app.

## AI issue pipeline

Issues labeled `ai` go to Claude through [ai-issue.yml](.github/workflows/ai-issue.yml). How it routes: [ai-tools setup](https://github.com/nahueltaibo/ai-tools/blob/main/docs/setup.md).

- [ai-setup](.github/actions/ai-setup/action.yml) installs the toolchain for its build and fix jobs. When CI's toolchain changes (Java, NDK, Rust, FFmpeg cache), change it there too.
- QA drives the Poco F1 on homelab-p1 through the `ADB_SERVER_SOCKET` and `ANDROID_SERIAL` repo variables, and screenshots the desktop app under Xvfb.
- Service keys (`TMDB_API_KEY`, `OPENSUBTITLES_API_KEY`, `PODCASTINDEX_API_KEY`, `PODCASTINDEX_API_SECRET`) come from repo secrets in CI. Pipeline sessions get them from `~/.config/issue-dispatcher/keys/media-player.env` on homelab-p1 ([homelab bootstrap §11d](https://github.com/nahueltaibo/homelab/blob/main/docs/bootstrap.md#11d-issue-dispatcher)). A missing key turns its feature off, so QA can't check it.
