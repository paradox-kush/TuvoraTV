# nuvio-libass (patched)

`app/libs/nuvio-libass-release.aar` is upstream's
[NuvioMedia/nuvio-libass](https://github.com/NuvioMedia/nuvio-libass) **v0.0.17**
(`3eee31d`), rebuilt with one patch on its `libass` submodule
([Laskco/mpvNova-libass](https://github.com/Laskco/mpvNova-libass) `6dc26f5`).

## Why

Sentry `TUVORA-ANDROID-TV-Z`: SIGABRT in `ass_msg_buffer_begin` on `AssLibassThread`
(onn 4K Pro, 1.30.1). In Laskco's threaded renderer each worker buffers its log lines
during a job; `ass_msg_buffer_begin()` asserts the buffer is empty. Laskco `bd5e1e7`
(2026-12-07, "unblock 4-core blur slicing") removed the drains from
`ass_run_blur_slices()` / `ass_run_vertical_filter()` and added a "dominant event"
path that renders the heavy line on the owner — slicing its blur across the workers —
*before* the events job's messages are drained. Almost every worker render buffers
something (e.g. a DBG2 "line break at"), so a heavy blurred line (>= 10 ms) right after a
parallel frame aborts the app. Slow devices hit the 10 ms bar easily.

`patches/0001-drain-worker-messages-before-reuse.patch` restores the invariant
"worker buffers are empty whenever the pool is `JOB_IDLE`": drain after both blur
runners, and drain the events job before the dominant event.

Mobile ships v0.0.15 (Laskco `2598476`), which predates `bd5e1e7`: not affected.

## Test

`test/run.sh <libass source>` builds libass for the Mac (threads + asserts on) and
renders a script that takes the dominant-event path. Stock `6dc26f5` aborts (exit 134);
patched passes.

`test/run-android.sh <extracted libass-android package>` runs the same test on an arm64
device against the shipped prebuilt (asserts on, as in the app). On the arm64 TV
emulator (2026-12-14): v0.0.17's `libass-android-0.17.5-laskco-6dc26f5.zip` (sha256
`d488abe0…`, the one the AAR pins) aborted 3/3 with the onn's assertion; the patched
package passed 3/3.

## Rebuild the AAR

```bash
git clone https://github.com/NuvioMedia/nuvio-libass && cd nuvio-libass
git checkout v0.0.17 && git submodule update --init
git -C libass apply ../path/to/patches/0001-drain-worker-messages-before-reuse.patch
git -C libass commit -am "drain worker messages whenever the pool goes idle"
ANDROID_NDK_HOME=$ANDROID_HOME/ndk/29.0.14206865 bash scripts/libass/build-android.sh
# point src/main/cpp/CMakeLists.txt LIBASS_VERSION/LIBASS_SHA256 at the new
# build/libass-dist zip, pre-extract it into build/libass-prebuilt, then:
./gradlew assembleRelease   # -> build/outputs/aar/nuvio-libass-release.aar
```

## Upstream AAR updates (sync 21, 2026-12-17)

Upstream `245ad4bf2` replaced the AAR with a newer `classes.jar` only (external ASS track API:
`setExternalTrack` / `hasExternalTrack` / `clearExternalTrack`); its `jni/*/*.so` were byte-identical
to v0.0.17. The shipped AAR is therefore upstream's newer `classes.jar` and manifest plus **our patched
`jni/*/libasskt.so`**. On the next upstream AAR bump: if upstream's natives changed, rebuild with the
patch as above; if only `classes.jar` changed, re-compose the same way (unzip both, copy our
`jni/*/libasskt.so` over theirs, re-zip).

Drop this patch when upstream (Laskco / nuvio-libass) ships the fix.
