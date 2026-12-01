#!/usr/bin/env bash
# Builds Media3's FFmpeg decoder extension for Android: its Java sources and libffmpegJNI.so per ABI.
# FFmpeg is the unmodified release tarball, LGPL only, with just the Dolby and DTS audio decoders.
set -euo pipefail

if [[ $# -lt 4 ]]; then
    echo "Usage: $0 OUT_DIR NDK MIN_SDK MEDIA3_VERSION [ABI...]" >&2
    echo "NDK is an NDK directory, or a version such as 27.1.12297006 to download the Linux NDK." >&2
    exit 2
fi
out=$1 ndk=$2 min_sdk=$3 media3=$4
shift 4
abis=("$@")

ffmpeg_version=6.0.1
ffmpeg_sha256=9b16b8731d78e596b4be0d720428ca42df642bb2d78342881ff7f5bc29fc9623
media3_version=1.11.1
media3_commit=8c6678b657ede1e7883fc164ef73ed483c7796c3
decoders=(ac3 eac3 dca truehd mlp)

if [[ $media3 != "$media3_version" ]]; then
    echo "Media3 is $media3 but this script pins $media3_version; update media3_version and media3_commit" >&2
    exit 1
fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
jobs=$(nproc 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo 4)

fetch_ndk() {
    local version=$1 cache=${NDK_CACHE:-$HOME/.cache/android-ndk}
    if [[ ! -d $cache/$version ]]; then
        local zip
        zip=$(curl -sfL https://dl.google.com/android/repository/repository2-3.xml | tr -d '\n' |
            grep -o "path=\"ndk;$version\".*" | grep -o '<url>android-ndk-[^<]*-linux\.zip</url>' |
            head -1 | sed 's/<[^>]*>//g')
        [[ -n $zip ]] || { echo "No Linux NDK $version in Google's repository" >&2; exit 1; }
        echo "Downloading $zip" >&2
        curl -sfL -o "$work/ndk.zip" "https://dl.google.com/android/repository/$zip"
        unzip -q "$work/ndk.zip" -d "$work/ndk"
        mkdir -p "$cache"
        mv "$work/ndk"/android-ndk-* "$cache/$version"
        rm "$work/ndk.zip"
    fi
    echo "$cache/$version"
}

[[ -d $ndk ]] || ndk=$(fetch_ndk "$ndk")
case "$(uname -s)" in
    Linux) host=linux-x86_64 ;;
    Darwin) host=darwin-x86_64 ;;
    *) echo "Build on Linux or macOS, or through Docker on Windows" >&2; exit 1 ;;
esac
bin=$ndk/toolchains/llvm/prebuilt/$host/bin

git -c advice.detachedHead=false clone -q --depth 1 --branch "$media3" --filter=blob:none --sparse \
    https://github.com/androidx/media.git "$work/media"
git -C "$work/media" sparse-checkout set libraries/decoder_ffmpeg/src/main
[[ $(git -C "$work/media" rev-parse HEAD) == "$media3_commit" ]] ||
    { echo "Media3 tag $media3 isn't commit $media3_commit" >&2; exit 1; }
ext=$work/media/libraries/decoder_ffmpeg/src/main

# Results go to a temporary name in $out and are renamed into place, so an interrupted
# build never leaves a partial file that Gradle would take as cached.
mkdir -p "$out"
rm -rf "$out/.java.tmp"
cp -r "$ext/java" "$out/.java.tmp"
rm -rf "$out/java"
mv "$out/.java.tmp" "$out/java"

[[ ${#abis[@]} -gt 0 ]] || exit 0

curl -sfL -o "$work/ffmpeg.tar.xz" "https://ffmpeg.org/releases/ffmpeg-$ffmpeg_version.tar.xz"
echo "$ffmpeg_sha256  $work/ffmpeg.tar.xz" | { sha256sum -c --quiet 2>/dev/null || shasum -a 256 -c --quiet; }
tar -xJf "$work/ffmpeg.tar.xz" -C "$work"
src=$work/ffmpeg-$ffmpeg_version

# Options from Media3's build_ffmpeg.sh, with everything but the needed decoders left out.
# Gradle checks that the notices quote every flag here, from the flags/<abi>.txt files below.
options=(
    --target-os=android --enable-static --disable-shared --disable-doc --disable-programs
    --disable-everything --disable-avdevice --disable-avformat --disable-swscale --disable-postproc
    --disable-avfilter --disable-symver --enable-swresample --disable-v4l2-m2m --disable-vulkan
)
for d in "${decoders[@]}"; do options+=(--enable-decoder="$d"); done
tools=(--nm="$bin/llvm-nm" --ar="$bin/llvm-ar" --ranlib="$bin/llvm-ranlib" --strip="$bin/llvm-strip")
cflags=(-std=c++11 -O2 -fPIC -shared -fvisibility=hidden -fvisibility-inlines-hidden
    -ffunction-sections -fdata-sections -fstack-protector-strong -D_FORTIFY_SOURCE=2)
libs=(-lswresample -lavcodec -lavutil -landroid -llog -lm -static-libstdc++)
ldflags=(-Wl,--gc-sections -Wl,--no-undefined -Wl,-z,relro -Wl,-z,now -Wl,--build-id=sha1 -Wl,-z,max-page-size=16384)

for abi in "${abis[@]}"; do
    case $abi in
        arm64-v8a) triple=aarch64-linux-android; arch=(--arch=aarch64 --cpu=armv8-a) ;;
        armeabi-v7a) triple=armv7a-linux-androideabi
            arch=(--arch=arm --cpu=armv7-a --extra-cflags="-march=armv7-a -mfloat-abi=softfp" --extra-ldflags=-Wl,--fix-cortex-a8) ;;
        x86_64) triple=x86_64-linux-android; arch=(--arch=x86_64 --cpu=x86-64 --disable-asm) ;;
        x86) triple=i686-linux-android; arch=(--arch=x86 --cpu=i686 --disable-asm) ;;
        *) echo "Unknown ABI $abi" >&2; exit 1 ;;
    esac
    abi_ldflags=()
    [[ $abi == arm64-v8a ]] && abi_ldflags+=(-Wl,-Bsymbolic)
    prefix=$work/install/$abi
    mkdir -p "$work/build/$abi"
    (
        cd "$work/build/$abi"
        "$src/configure" --prefix="$prefix" --cross-prefix="$bin/$triple$min_sdk-" "${arch[@]}" "${options[@]}" "${tools[@]}" >/dev/null
        grep -q '#define FFMPEG_LICENSE "LGPL' config.h || { echo "FFmpeg isn't configured LGPL-only" >&2; exit 1; }
        make -j"$jobs" >/dev/null
        make install-libs install-headers >/dev/null
    )

    lib=$work/install/$abi/libffmpegJNI.so
    "$bin/$triple$min_sdk-clang++" "${cflags[@]}" -I"$prefix/include" "$ext/jni/ffmpeg_jni.cc" -o "$lib" \
        -L"$prefix/lib" "${libs[@]}" "${ldflags[@]}" ${abi_ldflags[@]+"${abi_ldflags[@]}"}
    "$bin/llvm-strip" --strip-unneeded "$lib"
    mkdir -p "$out/jniLibs/$abi" "$out/flags"
    printf '%s\n' "${options[@]}" "${arch[@]}" "${cflags[@]}" "${libs[@]}" "${ldflags[@]}" \
        ${abi_ldflags[@]+"${abi_ldflags[@]}"} > "$out/flags/.$abi.txt.tmp"
    cp "$lib" "$out/jniLibs/$abi/.libffmpegJNI.so.tmp"
    mv "$out/flags/.$abi.txt.tmp" "$out/flags/$abi.txt"
    mv "$out/jniLibs/$abi/.libffmpegJNI.so.tmp" "$out/jniLibs/$abi/libffmpegJNI.so"
    echo "Built $abi"
done
