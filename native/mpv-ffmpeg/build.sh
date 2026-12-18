#!/bin/bash
# Rebuilds libavcodec.so for mpv-android-lib 0.2.2 with patches/*.patch and repacks the AAR.
#
#   build.sh <work dir> <stock lib.aar> <out .aar> [<unstripped .so dir>]
#
# The stock AAR is io.github.abdallahmehiz:mpv-android-lib-android:0.2.2 (lib.aar from the Gradle
# cache). Only libavcodec.so changes; every other library in the AAR is kept byte-for-byte, so the
# rebuild must use the exact FFmpeg commit the stock libavutil/libavformat were built from.
# The output keeps the ARM ABIs only (both apps ship armeabi-v7a + arm64-v8a).
set -euo pipefail

FFMPEG_COMMIT=359c82515228774eb683dffce9d623b6b4a2fa53   # "FFmpeg version git-2026-11-22-359c825" in the stock AAR
DAV1D_COMMIT=2a0775ca5ea055450bdfbfe81758a3c9e001f58a    # 1.5.5-5, dav1d master on 2026-11-22 (mpv-android clones master)

WORK=$(mkdir -p "$1" && cd "$1" && pwd)
STOCK_AAR=$2
OUT_AAR=$(cd "$(dirname "$3")" && pwd)/$(basename "$3")
SYMBOLS=${4:-}
HERE=$(cd "$(dirname "$0")" && pwd)
NDK=${ANDROID_NDK_HOME:-${ANDROID_HOME:?set ANDROID_HOME}/ndk/29.0.14206865}
TC=$(echo "$NDK"/toolchains/llvm/prebuilt/*/bin)
API=24
JOBS=${JOBS:-4}

actual=$(shasum -a 256 "$STOCK_AAR" | cut -d' ' -f1)
[ "$actual" = "$(cat "$HERE/stock-aar.sha256")" ] || { echo "stock AAR sha256 $actual does not match stock-aar.sha256" >&2; exit 1; }

cd "$WORK"
[ -d ffmpeg ] || git clone -q https://code.ffmpeg.org/FFmpeg/FFmpeg.git ffmpeg
[ -d dav1d ] || git clone -q https://code.videolan.org/videolan/dav1d.git dav1d
git -C ffmpeg checkout -q -f "$FFMPEG_COMMIT"
git -C ffmpeg clean -qfdx
for p in "$HERE"/patches/*.patch; do git -C ffmpeg apply "$p"; done
git -C dav1d checkout -q -f "$DAV1D_COMMIT"

build_abi() {
    local abi=$1 triple=$2 clang=$3 arch=$4 cpu=$5 family=$6 cpuflags=$7
    local prefix="$WORK/prefix-$abi"
    rm -rf "$prefix" "$WORK/dav1d-$abi" "$WORK/ffmpeg-$abi"
    mkdir -p "$prefix" "$WORK/ffmpeg-$abi"

    cat > "$WORK/cross-$abi.txt" <<EOF
[built-in options]
buildtype = 'release'
default_library = 'static'
prefix = '/usr/local'
[binaries]
c = '$TC/$clang'
cpp = '$TC/$clang++'
ar = '$TC/llvm-ar'
nm = '$TC/llvm-nm'
strip = '$TC/llvm-strip'
pkgconfig = 'pkg-config'
[host_machine]
system = 'android'
cpu_family = '$family'
cpu = '${triple%%-*}'
endian = 'little'
EOF
    (cd "$WORK/dav1d" && meson setup "$WORK/dav1d-$abi" --cross-file "$WORK/cross-$abi.txt" \
        -Denable_tests=false -Denable_tools=false -Db_lto=true -Dstack_alignment=16 >/dev/null \
        && ninja -C "$WORK/dav1d-$abi" -j"$JOBS" >/dev/null \
        && DESTDIR="$prefix" ninja -C "$WORK/dav1d-$abi" install >/dev/null)

    # Same arguments as mpv-android v0.2.2 buildscripts/scripts/ffmpeg.sh (they are printed by
    # avcodec_configuration() in the stock library), minus mbedtls and libxml2: those only feed
    # libavformat, which is not rebuilt.
    (cd "$WORK/ffmpeg-$abi" && PKG_CONFIG_SYSROOT_DIR="$prefix" PKG_CONFIG_LIBDIR="$prefix/usr/local/lib/pkgconfig" \
        "$WORK/ffmpeg/configure" \
        --target-os=android --enable-cross-compile --cross-prefix="$triple-" --cc="$TC/$clang" \
        --pkg-config=pkg-config --nm="$TC/llvm-nm" --ar="$TC/llvm-ar" --ranlib="$TC/llvm-ranlib" --strip="$TC/llvm-strip" \
        --arch="$arch" --cpu=$cpu \
        --extra-cflags="-I$prefix/usr/local/include $cpuflags" --extra-ldflags="-L$prefix/usr/local/lib -Wl,--build-id=sha1" \
        --enable-jni --enable-mediacodec --disable-static --enable-shared \
        --enable-libdav1d --disable-vulkan --enable-gpl --enable-version3 \
        --disable-stripping --disable-doc --disable-programs --disable-muxers --disable-encoders --disable-devices \
        --enable-encoder=mjpeg,png --enable-muxer=mov,matroska,mpegts >/dev/null \
        && make -j"$JOBS" libavcodec/libavcodec.so >/dev/null)
    # mpv-android builds unversioned sonames (libavcodec.so); check before shipping.
    "$TC/llvm-readelf" -d "$WORK/ffmpeg-$abi/libavcodec/libavcodec.so" | grep -q 'SONAME.*\[libavcodec.so\]' \
        || { echo "$abi: unexpected SONAME" >&2; exit 1; }
}

# clang wrapper names carry the API level; arm32 uses armv7a- for clang and arm-…-androideabi- for binutils.
build_abi arm64-v8a   aarch64-linux-android     aarch64-linux-android$API-clang     aarch64 armv8-a aarch64 ""
build_abi armeabi-v7a arm-linux-androideabi     armv7a-linux-androideabi$API-clang  arm     armv7-a arm     "-mfpu=neon -mcpu=cortex-a8"

rm -rf "$WORK/aar" && mkdir -p "$WORK/aar" && (cd "$WORK/aar" && unzip -q "$STOCK_AAR")
rm -rf "$WORK/aar/jni/x86" "$WORK/aar/jni/x86_64"
for abi in arm64-v8a armeabi-v7a; do
    so="$WORK/ffmpeg-$abi/libavcodec/libavcodec.so"
    if [ -n "$SYMBOLS" ]; then mkdir -p "$SYMBOLS/$abi" && cp "$so" "$SYMBOLS/$abi/libavcodec.so"; fi
    "$TC/llvm-strip" --strip-unneeded -o "$WORK/aar/jni/$abi/libavcodec.so" "$so"
done
# Reproducible zip: fixed timestamps, sorted entries.
find "$WORK/aar" -exec touch -t 198001010000 {} +
rm -f "$OUT_AAR"
(cd "$WORK/aar" && find . -type f | sed 's|^\./||' | LC_ALL=C sort | zip -q -X -D "$OUT_AAR" -@)
shasum -a 256 "$OUT_AAR"
