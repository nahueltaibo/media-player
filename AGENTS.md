# Agent notes

## CI runs on homelab-p1

GitHub-hosted minutes on private repos cost money, so CI runs on our own runner on homelab-p1.

- The repo opts in with the Actions variable `CI_RUNNER=homelab-ci`, which is already set.
- Every job uses `runs-on: ${{ vars.CI_RUNNER || 'ubuntu-latest' }}`. Keep it that way in any new workflow or job.
- The runner image has git, curl, jq, python3, unzip and Docker, but no `gh`. Install tools with setup actions, as [ci.yml](.github/workflows/ci.yml) does.
- Once the homelab image with JDK 17, the Android SDK and NDK, Rust and cargo-ndk is deployed ([homelab#56](https://github.com/nahueltaibo/homelab/pull/56)), set `gh variable set CI_IMAGE_TOOLS --body true`. CI then skips those setup actions, uses the runner's cache volume, and compiles Rust through sccache. Keep the setup actions for the GitHub-hosted fallback.
- If homelab-p1 is down and jobs queue, delete the variable to fall back to GitHub-hosted runners: `gh variable delete CI_RUNNER`.
- Remove the variable before making the repo public.

Runner setup and risks: [homelab bootstrap §13](https://github.com/nahueltaibo/homelab/blob/main/docs/bootstrap.md#13-ci-runners-for-private-repos).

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
- Service keys (`TMDB_API_KEY`, `OPENSUBTITLES_API_KEY`) come from repo secrets in CI. Pipeline sessions get them from `~/.config/issue-dispatcher/keys/media-player.env` on homelab-p1 ([homelab bootstrap §11d](https://github.com/nahueltaibo/homelab/blob/main/docs/bootstrap.md#11d-issue-dispatcher)). A missing key turns its feature off, so QA can't check it.

## Demo video in every PR

Every PR links a short narrated video of the features it changes. QA makes it while testing:

1. Record the screen on the device while you test (ffmpeg `gdigrab` on Windows, `x11grab` under Xvfb, `adb shell screenrecord` on Android). Computer-use screenshots never reach disk, so record on the device itself.
2. Cut the moments that show the change and write a `storyboard.json` with one spoken line each.
3. Build it with [tools/demo-video](tools/demo-video/README.md): Kokoro narration, captions and a player page.
4. Publish it as a Claude artifact (or, without artifact tools, as an asset on the `qa-demos` prerelease) and put `**Demo:** [PR <n> demo video](<link>)` near the top of the PR body. Videos never go in the git tree.
