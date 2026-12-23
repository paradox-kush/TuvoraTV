#!/bin/bash
# Rebuilds only jni/armeabi-v7a/libffmpegJNI.so of lib-decoder-ffmpeg-release.aar and repacks the AAR.
#
#   rebuild-armeabi-v7a.sh <work dir> <shipped .aar> <out .aar>
#
# Why: FFmpeg's ARMv5TE TrueHD/MLP filter (ff_mlp_filter_channel_arm) runs past its buffers when a damaged
# block leaves blocksize 0 (its loop counts down before testing) - Sentry TUVORA-ANDROID-TV-24, SIGSEGV on
# 32-bit boxes. --disable-armv5te selects the C filter; NEON, VFP and ARMv6 code stays.
#
# Every other file in the AAR keeps its bytes, so our AC-3 changes and the other ABIs cannot drift.
# CONTROL=1 builds with the ARMv5TE code (to compare the recipe with the library it replaces).
set -euo pipefail

FFMPEG_COMMIT=e3a61e91030696348b56361bdf80ea358aef4a19   # n7.0.2
DECODERS="vorbis opus flac alac pcm_mulaw pcm_alaw mp3 amrnb amrwb aac aac_latm ac3 eac3 dca mlp truehd"

WORK=$(mkdir -p "$1" && cd "$1" && pwd)
IN_AAR=$(cd "$(dirname "$2")" && pwd)/$(basename "$2")
OUT_AAR=$(cd "$(dirname "$3")" && pwd)/$(basename "$3")
HERE=$(cd "$(dirname "$0")" && pwd)
SDK=${ANDROID_HOME:?set ANDROID_HOME}
NDK=$SDK/ndk/29.0.14206865
TC=$(echo "$NDK"/toolchains/llvm/prebuilt/*/bin)
CMAKE=$SDK/cmake/3.22.1/bin
API=24
JOBS=${JOBS:-4}
ASM_FLAG=--disable-armv5te
[ -z "${CONTROL:-}" ] || ASM_FLAG=

SRC=$WORK/ffmpeg
if [ ! -d "$SRC" ]; then
  git init -q "$SRC"
  git -C "$SRC" fetch -q --depth 1 https://github.com/FFmpeg/FFmpeg.git "$FFMPEG_COMMIT"
  git -C "$SRC" checkout -q FETCH_HEAD
fi
[ "$(git -C "$SRC" rev-parse HEAD)" = "$FFMPEG_COMMIT" ] || { echo "wrong FFmpeg commit" >&2; exit 1; }

enable=""
for d in $DECODERS; do enable="$enable --enable-decoder=$d"; done
cd "$SRC"
make distclean >/dev/null 2>&1 || true
# Same options as src/main/jni/build_ffmpeg.sh.
# shellcheck disable=SC2086
./configure --libdir=android-libs/armeabi-v7a --arch=arm --cpu=armv7-a \
  --cross-prefix="$TC/armv7a-linux-androideabi$API-" \
  --cc="$TC/armv7a-linux-androideabi$API-clang" --cxx="$TC/armv7a-linux-androideabi$API-clang++" \
  --nm="$TC/llvm-nm" --ar="$TC/llvm-ar" --ranlib="$TC/llvm-ranlib" --strip="$TC/llvm-strip" \
  --extra-cflags="-march=armv7-a -mfloat-abi=softfp" --extra-ldflags="-Wl,--fix-cortex-a8" $ASM_FLAG \
  --target-os=android --enable-static --disable-shared --disable-doc --disable-programs --disable-everything \
  --disable-avdevice --disable-avformat --disable-swscale --disable-avfilter --disable-symver \
  --enable-swresample --enable-encoder=ac3 --extra-ldexeflags=-pie --disable-v4l2-m2m --disable-vulkan \
  $enable >/dev/null
make -j"$JOBS" >/dev/null 2>&1
make install-libs >/dev/null

rm -rf "$WORK/jni"
"$CMAKE/cmake" -G Ninja -DCMAKE_MAKE_PROGRAM="$CMAKE/ninja" -S "$HERE/src/main/jni" -B "$WORK/jni" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI=armeabi-v7a \
  -DANDROID_PLATFORM=android-$API -DCMAKE_BUILD_TYPE=RelWithDebInfo \
  -DFFMPEG_SOURCE_DIR="$SRC" -DFFMPEG_BUILD_DIR="$SRC/android-libs" >/dev/null
"$CMAKE/ninja" -C "$WORK/jni" >/dev/null
"$TC/llvm-strip" --strip-unneeded -o "$WORK/libffmpegJNI.so" "$WORK/jni/libffmpegJNI.so"

python3 -I - "$IN_AAR" "$OUT_AAR" "$WORK/libffmpegJNI.so" <<'PY'
import sys, zipfile
src, out, so = sys.argv[1:4]
name = "jni/armeabi-v7a/libffmpegJNI.so"
with zipfile.ZipFile(src) as zin, zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as zout:
    assert name in zin.namelist()
    for info in zin.infolist():
        body = open(so, "rb").read() if info.filename == name else zin.read(info.filename)
        zi = zipfile.ZipInfo(info.filename, date_time=info.date_time)
        zi.compress_type, zi.external_attr = info.compress_type, info.external_attr
        zout.writestr(zi, body)
PY
shasum -a 256 "$OUT_AAR"
