#!/bin/bash
# run-android.sh <mpv-android-lib .aar> <FFmpeg source at the AAR's commit> [adb serial]
# Builds hevc_no_extradata for arm64 against the AAR's own libavcodec/libavutil and runs it on an
# arm64 device or emulator. Exit 0 = no abort. Stock 0.2.2 aborts (exit 134); the patched AAR passes.
set -euo pipefail
AAR=$1; SRC=$2; SERIAL=${3:-${ANDROID_SERIAL:-}}
HERE=$(cd "$(dirname "$0")" && pwd)
NDK=${ANDROID_NDK_HOME:-${ANDROID_HOME:?set ANDROID_HOME}/ndk/29.0.14206865}
TC=$(echo "$NDK"/toolchains/llvm/prebuilt/*/bin)
ADB="$ANDROID_HOME/platform-tools/adb${SERIAL:+ -s $SERIAL}"
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
(cd "$T" && unzip -q "$AAR" 'jni/arm64-v8a/*')
LIBS="$T/jni/arm64-v8a"
# Headers: the AAR's commit. config-independent public headers, plus the generated version headers.
mkdir -p "$T/inc/libavutil"
cp -R "$SRC/libavcodec" "$SRC/libavutil" "$T/inc/" 2>/dev/null
printf '#define AV_HAVE_BIGENDIAN 0\n#define AV_HAVE_FAST_UNALIGNED 1\n' > "$T/inc/libavutil/avconfig.h"
printf '#define FFMPEG_VERSION "test"\n' > "$T/inc/libavutil/ffversion.h"
"$TC/aarch64-linux-android24-clang" -I"$T/inc" "$HERE/hevc_no_extradata.c" -o "$T/hevc_no_extradata" \
    -L"$LIBS" -lavcodec -lavutil
$ADB shell rm -rf /data/local/tmp/hevc-test
$ADB shell mkdir -p /data/local/tmp/hevc-test
$ADB push "$T/hevc_no_extradata" "$LIBS"/libavcodec.so "$LIBS"/libavutil.so "$LIBS"/libswresample.so \
    /data/local/tmp/hevc-test/ >/dev/null
set +e
$ADB shell "cd /data/local/tmp/hevc-test && chmod 755 hevc_no_extradata && LD_LIBRARY_PATH=. ./hevc_no_extradata; echo exit=\$?" | tee "$T/out"
$ADB shell rm -rf /data/local/tmp/hevc-test
grep -q '^exit=0' "$T/out"
