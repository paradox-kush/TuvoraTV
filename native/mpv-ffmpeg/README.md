# mpv-android-lib 0.2.2, patched libavcodec

`app/libs/mpv-android-lib-0.2.2-tuvora1.aar` (TV) and `composeApp/libs/` (NuvioMobile) are the stock
`io.github.abdallahmehiz:mpv-android-lib-android:0.2.2` AAR (sha256 in `stock-aar.sha256`) with one file
changed per ABI: `jni/<abi>/libavcodec.so`, rebuilt from the same FFmpeg commit plus
`patches/0001-mediacodecdec-dont-parse-empty-hevc-extradata.patch`. Every other file is byte-identical.
ARM only (`armeabi-v7a`, `arm64-v8a`): both apps ship only those.

## Why

Sentry `TUVORA-ANDROID-TV-R`: SIGABRT on live TV with the mpv engine, `hwdec=mediacodec`:

    ffmpeg:fatal  Assertion buf && buf_size >= 0 failed at libavcodec/bytestream.h:141

An HEVC MPEG-TS stream may carry its VPS/SPS/PPS only in-band, so the decoder opens with no extradata.
`hevc_set_extradata()` (libavcodec/mediacodecdec.c) passes NULL/0 to `ff_hevc_decode_extradata()` →
`bytestream2_init()`, which asserts on a NULL buffer since FFmpeg 6ba0b59d8b (2026-03-13). The stock AAR's
FFmpeg (`git-2026-11-22-359c825`) has that commit. The patch skips the parsing when there is no extradata,
as the function already does when it finds no parameter sets, and MediaCodec reads them in-band (or, on a
decoder that refuses a 0x0 format, open fails normally and mpv falls back to software decoding).

Not reported upstream yet; the patch and report are in `research/ffmpeg-hevc-extradata/`.

## Build

    ANDROID_HOME=… ./build.sh <work dir> <stock lib.aar> <out .aar> [<unstripped .so dir>]

Pins: FFmpeg `359c825152…` (the stock AAR's), dav1d `2a0775ca5e…` (1.5.5-5; mpv-android clones dav1d
master, this is master on 2026-11-22). Configure arguments are mpv-android v0.2.2
`buildscripts/scripts/ffmpeg.sh`'s (the stock library prints them), minus mbedtls and libxml2, which only
feed libavformat. NDK r29 (stock used r30); `-Wl,--build-id=sha1` added so crash symbols match.
Checked against stock: the same 200 exported functions, same NEEDED/SONAME, size within 0.15%.
Output is reproducible (fixed zip timestamps); sha256 is pinned in TV `forkedMpvHashes`.

Unstripped libraries (for Sentry native symbols, by build ID):
`research/mappings/mpv-android-lib-0.2.2-tuvora1/`.

## Test

`test/run-android.sh <aar> <FFmpeg source at 359c825> [adb serial]` builds `test/hevc_no_extradata.c` for
arm64 against the AAR's own libavcodec and runs it on a device: it opens `hevc_mediacodec` with no
extradata. Arm64 TV emulator, 2026-12-18: stock 0.2.2 aborted with the bytestream.h:141 assertion
(exit 134); the patched AAR returned from `avcodec_open2` (exit 0).
`MpvLibraryPatchTest` (TV unit test, NuvioMobile host test) fails if the app's AAR lacks the patched
libavcodec in either ABI.

## When bumping mpv-android-lib

Do not switch back to the Maven artifact unless its FFmpeg has the fix. Otherwise re-run `build.sh` with the
new stock AAR, its FFmpeg commit (`strings libavutil.so | grep git-`) and configure line, then the test.
