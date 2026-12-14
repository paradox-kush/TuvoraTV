#!/bin/bash
# Native regression test for TUVORA-ANDROID-TV-Z (SIGABRT in ass_msg_buffer_begin).
# Builds Laskco's libass for this Mac with ASS_EVENT_THREADS and asserts ON, then renders
# a script whose heavy blurred line is deferred to the owner after a parallel events job.
# Usage: run.sh <libass source dir> [build dir]   (needs meson, ninja, pkg-config,
#        brew freetype fribidi harfbuzz fontconfig). Exit 0 = pass, 134 = the abort.
set -euo pipefail
SRC=$(cd "$1" && pwd); B=${2:-$(mktemp -d)/libass-host}
HERE=$(cd "$(dirname "$0")" && pwd)
[ -d "$B" ] || meson setup "$B" "$SRC" -Ddefault_library=static -Dbuildtype=release -Db_ndebug=false \
  -Dc_args="-DASS_EVENT_THREADS -DASS_FONTCONFIG_ATOMIC_REFS=1" \
  -Dtest=disabled -Dcompare=disabled -Dprofile=disabled -Dfuzz=disabled -Dcheckasm=disabled >/dev/null
ninja -C "$B" >/dev/null
mkdir -p "$B/inc/ass" && cp "$SRC/libass/ass.h" "$SRC/libass/ass_types.h" "$B/inc/ass/"
cc -O1 -I"$B/inc" "$HERE/worker_msg_test.c" "$B/libass/libass.a" "$B/libass/libass_asm.a" \
  $(pkg-config --libs freetype2 fribidi harfbuzz fontconfig) -lpthread -liconv \
  -framework CoreText -framework CoreFoundation -o "$B/worker_msg_test"
# The trigger is timing-based (heavy line >= 10 ms); run a few passes.
for i in 1 2 3 4 5; do "$B/worker_msg_test" >/dev/null; done
echo "PASS: 5 runs, no abort"
