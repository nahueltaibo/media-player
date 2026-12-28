# Third-party notices

The Android app bundles the native code below. Gradle libraries keep the licences in their own artifacts, and the engine's notices are in [`engine/THIRD_PARTY_NOTICES.md`](engine/THIRD_PARTY_NOTICES.md).

The APK carries these notices and the full licence texts in `assets/licenses` ([`player/ffmpeg/src/main/assets/licenses`](player/ffmpeg/src/main/assets/licenses)). The app shows them under Settings → About → Open-source licences.

## FFmpeg

**FFmpeg** 6.0.1 (LGPL-2.1-or-later), copyright the FFmpeg developers, decodes AC-3, E-AC-3, DTS and TrueHD audio in videos.

- Source: the unmodified release tarball [`ffmpeg-6.0.1.tar.xz`](https://ffmpeg.org/releases/ffmpeg-6.0.1.tar.xz), SHA-256 `9b16b8731d78e596b4be0d720428ca42df642bb2d78342881ff7f5bc29fc9623`.
- It's configured without `--enable-gpl`, `--enable-version3` or `--enable-nonfree`. The build fails if FFmpeg reports any licence other than LGPL.
- It's linked statically into `libffmpegJNI.so`, a separate shared library in the APK.

The configure flags, with Android NDK 27.1.12297006 and minSdk 26:

```sh
--target-os=android --enable-static --disable-shared --disable-doc --disable-programs
--disable-everything --disable-avdevice --disable-avformat --disable-swscale --disable-postproc
--disable-avfilter --disable-symver --enable-swresample --disable-v4l2-m2m --disable-vulkan
--enable-decoder=ac3 --enable-decoder=eac3 --enable-decoder=dca --enable-decoder=truehd --enable-decoder=mlp
--cross-prefix=<NDK bin>/<target>26- --nm=<NDK bin>/llvm-nm --ar=<NDK bin>/llvm-ar
--ranlib=<NDK bin>/llvm-ranlib --strip=<NDK bin>/llvm-strip
```

Plus, per ABI:

- **arm64-v8a** (`aarch64-linux-android`): `--arch=aarch64 --cpu=armv8-a`
- **armeabi-v7a** (`armv7a-linux-androideabi`): `--arch=arm --cpu=armv7-a --extra-cflags="-march=armv7-a -mfloat-abi=softfp" --extra-ldflags=-Wl,--fix-cortex-a8`
- **x86_64** (`x86_64-linux-android`): `--arch=x86_64 --cpu=x86-64 --disable-asm`

## Media3 FFmpeg extension

The Java classes in `androidx.media3.decoder.ffmpeg` and the JNI wrapper `ffmpeg_jni.cc` are copyright The Android Open Source Project, under the Apache License 2.0. Source: [`decoder_ffmpeg` at commit `8c6678b`](https://github.com/androidx/media/tree/8c6678b657ede1e7883fc164ef73ed483c7796c3/libraries/decoder_ffmpeg) (Media3 1.11.1).

## Jellyfin Kotlin SDK

The Android and Windows apps talk to the user's Jellyfin server through the unmodified [Jellyfin Kotlin SDK](https://github.com/jellyfin/jellyfin-sdk-kotlin/tree/v1.9.2) 1.9.2 (LGPL-3.0), copyright the Jellyfin contributors, and [OkHttp](https://github.com/square/okhttp) (Apache-2.0). To use another version of the SDK, change `jellyfin` in [`gradle/libs.versions.toml`](gradle/libs.versions.toml) and build the app again.

## Replacing or relinking FFmpeg

`libffmpegJNI.so` sits at `lib/<abi>/libffmpegJNI.so` in the APK, so you can swap in your own FFmpeg build, align the APK with `zipalign -P 16 -f 4 in.apk out.apk` and sign it again with `apksigner`. [`player/ffmpeg/build-ffmpeg.sh`](player/ffmpeg/build-ffmpeg.sh) builds it with this link command (arm64-v8a adds `-Wl,-Bsymbolic`):

```sh
<NDK bin>/<target>26-clang++ -std=c++11 -O2 -fPIC -shared -fvisibility=hidden -fvisibility-inlines-hidden \
  -ffunction-sections -fdata-sections -fstack-protector-strong -D_FORTIFY_SOURCE=2 \
  -I<FFmpeg include> ffmpeg_jni.cc -o libffmpegJNI.so \
  -L<FFmpeg lib> -lswresample -lavcodec -lavutil -landroid -llog -lm -static-libstdc++ \
  -Wl,--gc-sections -Wl,--no-undefined -Wl,-z,relro -Wl,-z,now -Wl,--build-id=sha1 -Wl,-z,max-page-size=16384
```

## Written offer for source

For at least three years after you received the app, Nahuel Taibo ([github.com/nahueltaibo](https://github.com/nahueltaibo)), who distributes it, will give you on request the complete corresponding source of FFmpeg 6.0.1 and of `libffmpegJNI.so` as built for the app, with the scripts that build them, for no more than the cost of copying.

## Patents

The LGPL grants no patent rights. AC-3, E-AC-3, DTS and TrueHD may be covered by patents in some countries, and these notices grant no licence to them.

## libmpv (Windows installer)

The Windows installer carries `libmpv-2.dll`, which plays video in the desktop app. It's the unmodified `mpv-dev-x86_64-20261108-git-55d3feb45c` build by [shinchiro/mpv-winbuild-cmake](https://github.com/shinchiro/mpv-winbuild-cmake), downloaded from [SourceForge](https://sourceforge.net/projects/mpv-player-windows/files/libmpv/), SHA-256 `7c147cb7ceaba717414e782ef4398de728f679db6e86daaa8aeb175670cb7994`.

- That build links FFmpeg with GPL parts such as x264, so the DLL is under the GPL (version 3 or later), not the LGPL. Anyone given the installer can ask for the matching source of mpv and the libraries in it: [mpv](https://github.com/mpv-player/mpv) at commit `55d3feb45c`, and the build scripts above, which pin each library's version.
- The app loads it at run time through JNA, so you can replace the DLL in the install folder with another libmpv build.
- On Linux and macOS the app uses the system's libmpv and ships none.
