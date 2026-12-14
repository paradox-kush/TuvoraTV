#!/bin/bash
# Same regression test on an arm64 Android device/emulator, against a nuvio-libass
# prebuilt package (build/libass-dist zip, extracted): asserts are ON in those builds,
# exactly as shipped. Usage: run-android.sh <extracted libass-android-* dir> [adb serial]
set -euo pipefail
PKG=$(cd "$1" && pwd); SERIAL=${2:-}; HERE=$(cd "$(dirname "$0")" && pwd)
NDK=${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/29.0.14206865}/toolchains/llvm/prebuilt/darwin-x86_64/bin
OUT=$(mktemp -d)/worker_msg_test
"$NDK/aarch64-linux-android29-clang" -O1 -I"$PKG/include" "$HERE/worker_msg_test.c" "$PKG/lib/arm64-v8a/libass.a" -lm -o "$OUT"
ADB="adb ${SERIAL:+-s $SERIAL}"
$ADB push "$OUT" /data/local/tmp/worker_msg_test >/dev/null
for i in 1 2 3; do
  $ADB shell 'cd /data/local/tmp && chmod 755 worker_msg_test && ASS_DEFAULT_FONT=/system/fonts/Roboto-Regular.ttf ./worker_msg_test >/dev/null 2>&1; echo $?' | grep -qx 0 \
    || { echo "FAIL: run $i aborted (ass_msg_buffer_begin)"; exit 1; }
done
echo "PASS: 3 runs on device, no abort"
