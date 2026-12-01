# Third-party notices

The Android app bundles the native code below. Gradle libraries keep the licences in their own artifacts, and the engine's notices are in [`engine/THIRD_PARTY_NOTICES.md`](engine/THIRD_PARTY_NOTICES.md).

## FFmpeg

**FFmpeg** 6.0.1 (LGPL-2.1-or-later), <https://ffmpeg.org>, decodes AC-3, E-AC-3, DTS and TrueHD audio in videos.

- It's the unmodified release tarball, [`ffmpeg-6.0.1.tar.xz`](https://ffmpeg.org/releases/ffmpeg-6.0.1.tar.xz), configured without `--enable-gpl` or `--enable-nonfree`. The build fails if FFmpeg reports any licence other than LGPL.
- Only the `ac3`, `eac3`, `dca`, `truehd` and `mlp` decoders, plus libswresample, are compiled in.
- It's linked statically into `libffmpegJNI.so`, a separate shared library in the APK. You can rebuild it from source with [`player/ffmpeg/build-ffmpeg.sh`](player/ffmpeg/build-ffmpeg.sh) and swap it in.
- The licence text is <https://www.gnu.org/licenses/old-licenses/lgpl-2.1.html>.

## Media3 FFmpeg extension

The Java classes and JNI wrapper (`ffmpeg_jni.cc`) come from Media3's [`decoder_ffmpeg`](https://github.com/androidx/media/tree/release/libraries/decoder_ffmpeg) module at the tag matching the app's Media3 version, under the Apache License 2.0.
