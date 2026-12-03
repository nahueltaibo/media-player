#!/usr/bin/env bash
# Installs this repo's build toolchain under $HOME for AI sessions on a long-lived host, such as the homelab dispatcher.
# Same versions as .github/actions/ai-setup. The host installs system packages itself, since this runs without sudo.
# Idempotent. Prints the session's environment as KEY=value lines; PATH_PREPEND goes in front of PATH.
set -euo pipefail

ROOT="${AI_TOOLCHAINS:-$HOME/.local/share/ai-toolchains}"
JDK_VERSION=17.0.21.1_2
JDK_URL="https://github.com/adoptium/temurin17-binaries/releases/download/jdk-17.0.21.1%2B2/OpenJDK17U-jdk_x64_linux_hotspot_$JDK_VERSION.tar.gz"
JDK_SHA256=0b0ac5eab6db6abaec68c9913bcddb31321e5da411c45073d520d9c125e6f7b4
CMDLINE_TOOLS_URL=https://dl.google.com/android/repository/commandlinetools-linux-17093898_latest.zip
CMDLINE_TOOLS_SHA1=004febf4fc1c08a429c3a8bb9811ce5b48c69652
NDK=27.1.12297006 # Must match libs.versions.toml.

JAVA_HOME="$ROOT/jdk-$JDK_VERSION"
ANDROID_HOME="$ROOT/android-sdk"
export JAVA_HOME ANDROID_HOME CARGO_HOME="${CARGO_HOME:-$HOME/.cargo}" RUSTUP_HOME="${RUSTUP_HOME:-$HOME/.rustup}"
export PATH="$JAVA_HOME/bin:$CARGO_HOME/bin:$PATH"
mkdir -p "$ROOT"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

if [ ! -x "$JAVA_HOME/bin/java" ]; then
    curl -fsSL "$JDK_URL" -o "$tmp/jdk.tar.gz"
    echo "$JDK_SHA256  $tmp/jdk.tar.gz" | sha256sum -c - >&2
    mkdir -p "$JAVA_HOME"
    tar -xzf "$tmp/jdk.tar.gz" -C "$JAVA_HOME" --strip-components=1
fi

SDKMANAGER="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
if [ ! -x "$SDKMANAGER" ]; then
    curl -fsSL "$CMDLINE_TOOLS_URL" -o "$tmp/tools.zip"
    echo "$CMDLINE_TOOLS_SHA1  $tmp/tools.zip" | sha1sum -c - >&2
    mkdir -p "$ANDROID_HOME/cmdline-tools"
    python3 -m zipfile -e "$tmp/tools.zip" "$tmp/tools"
    mv "$tmp/tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
    chmod +x "$ANDROID_HOME/cmdline-tools/latest/bin/"*
fi
# No platform-tools: its adb would fight the host's shared adb server. Gradle fetches platforms itself once licenses are in.
if [ ! -d "$ANDROID_HOME/ndk/$NDK" ]; then
    # yes dies of SIGPIPE when sdkmanager stops reading, which pipefail would treat as a failure.
    { yes || true; } | "$SDKMANAGER" --licenses >/dev/null
    "$SDKMANAGER" "ndk;$NDK" >&2
fi

if ! command -v rustup >/dev/null; then
    curl -fsSL https://sh.rustup.rs | sh -s -- -y --no-modify-path --default-toolchain none >&2
fi
# rust-toolchain.toml picks the channel. The Android targets aren't in it, so add them to that channel.
channel="$(sed -n 's/^channel *= *"\(.*\)"/\1/p' "$(dirname "$0")/../../engine/rust-toolchain.toml")"
rustup toolchain install "$channel" --profile minimal -c rustfmt -c clippy \
    -t aarch64-linux-android -t armv7-linux-androideabi -t x86_64-linux-android >&2
command -v cargo-ndk >/dev/null || cargo +"$channel" install cargo-ndk --locked >&2

cat <<EOF
JAVA_HOME=$JAVA_HOME
ANDROID_HOME=$ANDROID_HOME
ANDROID_SDK_ROOT=$ANDROID_HOME
ANDROID_NDK_HOME=$ANDROID_HOME/ndk/$NDK
CARGO_HOME=$CARGO_HOME
RUSTUP_HOME=$RUSTUP_HOME
PATH_PREPEND=$JAVA_HOME/bin:$CARGO_HOME/bin
EOF
