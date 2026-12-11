#!/bin/bash
# Fails when ART rejects any class in a release APK.
#
# TV 1.30.0 shipped an R8 miscompile of the Live Guide: ART's verifier rejected the class
# ("type Conflict unexpected as arg to if-eqz/if-nez") and every Live Guide open crashed with a
# VerifyError on every device. JVM tests never load dex, so nothing caught it before users did.
# dex2oat verifies every class at install and logs each hard failure, so an install is the test.
#
# Usage: scripts/verify-release-dex.sh <app.apk> [serial]
#   serial defaults to $ANDROID_SERIAL, else the only attached device. Any API 24+ emulator works
#   (the same verifier rejected 1.30.0 on Android 7 through 16). The APK is uninstalled afterwards.
set -euo pipefail
apk="${1:?usage: $0 <app.apk> [serial]}"
serial="${2:-${ANDROID_SERIAL:-}}"
adb="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}/platform-tools/adb"
aapt="$(ls -d "${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"/build-tools/* | sort -V | tail -1)/aapt2"
dev=(); [ -n "$serial" ] && dev=(-s "$serial")

pkg=$("$aapt" dump packagename "$apk")
"${adb}" "${dev[@]}" uninstall "$pkg" >/dev/null 2>&1 || true
"${adb}" "${dev[@]}" logcat -c
"${adb}" "${dev[@]}" install "$apk" >/dev/null
sleep 2
failures=$("${adb}" "${dev[@]}" logcat -d -s dex2oat:W dex2oat64:W dex2oat32:W | grep -E "Verification error in|Verifier rejected|failed to verify" || true)
"${adb}" "${dev[@]}" uninstall "$pkg" >/dev/null 2>&1 || true

if [ -n "$failures" ]; then
  echo "FAIL: ART rejects classes in $pkg ($(basename "$apk")):"
  echo "$failures" | sed 's/^.*dex2oat[0-9]*: */  /' | cut -c1-400
  exit 1
fi
echo "OK: ART verified every class in $pkg ($(basename "$apk"))"
