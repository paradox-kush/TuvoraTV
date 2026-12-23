# FFmpeg Decoder Downmix

This repo supports two build modes for the patched FFmpeg decoder:

## Default mode

The app uses the patched prebuilt AAR in `app/libs/lib-decoder-ffmpeg-release.aar`.

This is the default. No local FFmpeg source tree is required.

## Local development mode

Use the source module `:ffmpeg-decoder-downmix` only when you need to rebuild or modify the patched decoder.

Enable it with one of:

- Gradle property: `-PuseLocalFfmpegDecoder=true`
- Environment variable: `USE_LOCAL_FFMPEG_DECODER=true`
- `local.properties`: `USE_LOCAL_FFMPEG_DECODER=true`

When local development mode is enabled, you must also provide:

- `FFMPEG_SOURCE_DIR`
- `FFMPEG_BUILD_DIR`

These can be set in `local.properties` or environment variables. See `local.example.properties`.

## Typical workflow

1. Build and test normally with the prebuilt AAR.
2. Switch on `USE_LOCAL_FFMPEG_DECODER` only when working on native decoder changes.
3. Rebuild the patched AAR after validating local decoder changes with `:ffmpeg-decoder-downmix:assembleRelease`.
4. Replace `app/libs/lib-decoder-ffmpeg-release.aar` with `ffmpeg-decoder-downmix/build/outputs/aar/ffmpeg-decoder-downmix-release.aar`.

## The 32-bit library

`jni/armeabi-v7a/libffmpegJNI.so` in the shipped AAR comes from `rebuild-armeabi-v7a.sh`, which builds FFmpeg
n7.0.2 with `--disable-armv5te` and leaves every other file in the AAR alone. FFmpeg's ARMv5TE TrueHD filter
runs off its buffers when a damaged block leaves the block size at 0 (Sentry TUVORA-ANDROID-TV-24); the C
filter it falls back to checks first. `FfmpegDecoderLibraryTest` (TV and NuvioMobile) fails if it comes back.

`test/truehd_damaged.c` decodes a TrueHD file with seeded bit damage. Linked statically (NDK, armv7,
`-Wl,-z,muldefs`) and run under `qemu-arm-static`, 2026-12-23: with the ARMv5TE code it died with SIGSEGV on
the first seed; without it 40 of 40 seeds finished, and the undamaged file decoded to the same bytes in both.

When rebuilding the whole AAR, `src/main/jni/build_ffmpeg.sh` already passes the flag.
