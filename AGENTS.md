# Agent notes

## CI runners

CI runs on the owner's self-hosted Linux runner when the Actions variable `CI_RUNNER` names its label, and on GitHub-hosted runners otherwise. The Windows MSI job works the same way with `CI_WINDOWS_RUNNER`.

- Every job uses `runs-on: ${{ github.event.pull_request.head.repo.fork && 'ubuntu-latest' || vars.CI_RUNNER || 'ubuntu-latest' }}` (or `windows-latest` and `CI_WINDOWS_RUNNER`). Keep it that way in any new workflow or job: a pull request from a fork must never run on a self-hosted runner.
- Jobs that run on `push` only, such as `release`, can use `vars.CI_RUNNER || 'ubuntu-latest'` directly.
- The workflow token is read-only by default. A job that needs to write asks for it in its own `permissions` block, as `release` does.
- The self-hosted image has git, curl, jq, python3, unzip and Docker, but no `gh`. Install tools with setup actions, as [ci.yml](.github/workflows/ci.yml) does. With `CI_IMAGE_TOOLS=true` the image also carries the JDK, Android SDK and NDK, Rust and cargo-ndk, and CI skips those setup actions. Keep the setup actions for GitHub-hosted runs.
- If the self-hosted runner is down and jobs queue, delete the variable to fall back to GitHub-hosted runners: `gh variable delete CI_RUNNER`.

## Testing on a device

Test on a real phone when one is available over adb; the project's notes say which devices to use and how to reach them. Drive only a device you've been told you may drive, and ask the user to test on any other. Otherwise use an emulator (`Medium_Phone` AVD).

Don't skip screenshots on the emulator. The UI still needs checking.

Debug builds sign with [`androidApp/debug.keystore`](androidApp/debug.keystore), checked in so every machine and run shares one key. Any job can install its debug build over another's to test an update.

If `adb install -r` still fails with `INSTALL_FAILED_UPDATE_INCOMPATIBLE` or `INSTALL_FAILED_VERSION_DOWNGRADE`, the phone holds a debug build from another key or a newer run. Uninstall `ca.taibo.mediaplayer.debug` and install yours. Never touch the release app, `ca.taibo.mediaplayer`.

The app's `minSdk` is 26: devices on SDK 25 or older can't run it.

## Demo video in every PR

Every PR links a short narrated video of the features it changes. QA makes it while testing:

1. Record the screen on the device while you test (ffmpeg `gdigrab` on Windows, `x11grab` under Xvfb, `adb shell screenrecord` on Android). Computer-use screenshots never reach disk, so record on the device itself.
2. Cut the moments that show the change and write a `storyboard.json` with one spoken line each.
3. Build it with the `pr-demo-video` skill from [nahueltaibo/ai](https://github.com/nahueltaibo/ai/tree/main/skills/pr-demo-video) (Kokoro narration, captions and a player page). Install it with `/plugin marketplace add nahueltaibo/ai` + `/plugin install nahuel-ai@nahuel-ai` (Claude Code), the same with `copilot plugin` (Copilot CLI), or `gh skill install nahueltaibo/ai pr-demo-video --scope user`. Without the plugin, follow its SKILL.md, which clones the script.
4. Publish it as a Claude artifact (or, without artifact tools, as an asset on the `qa-demos` prerelease) and put `**Demo:** [PR <n> demo video](<link>)` near the top of the PR body. Videos never go in the git tree.
