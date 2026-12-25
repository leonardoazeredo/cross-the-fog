#!/usr/bin/env bash
set -euo pipefail

APK="${1:?Usage: $0 <path-to.apk>}"

ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BUILD_TOOLS_DIR="$(ls -d "$ANDROID_HOME/build-tools"/* 2>/dev/null | sort -V | tail -1)"
AAPT2="$BUILD_TOOLS_DIR/aapt2"
ZIPALIGN="$BUILD_TOOLS_DIR/zipalign"

NDK_DIR="$(ls -d "$ANDROID_HOME/ndk"/* 2>/dev/null | sort -V | tail -1)"
LLVM_READELF="$NDK_DIR/toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-readelf"

fail() { echo "FAIL $1"; exit 1; }

BADGING="$("$AAPT2" dump badging "$APK")"

# 1. Permissions: exactly these four. androidx.core adds the one other name, the app's own receiver permission.
APP_ID="$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<<"$BADGING")"
WANT="android.permission.ACCESS_NETWORK_STATE android.permission.CAMERA android.permission.CHANGE_WIFI_MULTICAST_STATE android.permission.INTERNET"
PERMS="$("$AAPT2" dump permissions "$APK" | sed -n "s/^uses-permission[^:]*: name='\([^']*\)'.*/\1/p" |
  { grep -vxF "$APP_ID.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION" || true; } | LC_ALL=C sort -u | paste -sd ' ' -)"
[[ "$PERMS" == "$WANT" ]] || fail "permissions (want: $WANT; found: $PERMS)"
echo "OK permissions: $PERMS"

# A camera feature that is required, by itself or because the permission implies it, hides the app in the Play
# Store from devices without one.
CAMERA_FEATURES="$(sed -n "s/^ *\(uses-[a-z-]*feature[a-z-]*: name='android\.hardware\.camera[^']*'\).*/\1/p" <<<"$BADGING" | LC_ALL=C sort -u)"
WANT_FEATURES="uses-feature-not-required: name='android.hardware.camera'
uses-feature-not-required: name='android.hardware.camera.autofocus'"
[[ "$CAMERA_FEATURES" == "$WANT_FEATURES" ]] || fail "camera features (want: $WANT_FEATURES; found: $CAMERA_FEATURES)"
echo "OK camera features not required: android.hardware.camera android.hardware.camera.autofocus"

# 2. Target SDK must be 36
grep -q "targetSdkVersion:'36'" <<<"$BADGING" || fail "targetSdk (want 36)"
echo "OK targetSdk"

# 3. Zip alignment at 16 KB pages
"$ZIPALIGN" -c -P 16 -v 4 "$APK" >/dev/null 2>&1 || fail "zipalign"
echo "OK zipalign"

# 4. 16 KB ELF LOAD segment alignment in all .so files
TMPDIR_EXTRACT="$(mktemp -d)"
trap 'rm -rf "$TMPDIR_EXTRACT"' EXIT

unzip -q "$APK" "lib/arm64-v8a/*.so" "lib/x86_64/*.so" -d "$TMPDIR_EXTRACT" 2>/dev/null ||
  # No library for one of the two.
  [[ $? == 11 ]] || fail "16k-elf (the libraries could not be unpacked)"

LIBRARIES=0
UNALIGNED=""
for so in "$TMPDIR_EXTRACT"/lib/*/*.so; do
  [[ -f "$so" ]] || continue
  LIBRARIES=$((LIBRARIES + 1))
  NAME="${so#"$TMPDIR_EXTRACT"/}"
  # The last word of a LOAD line is the segment's alignment, in hex.
  ALIGNS="$("$LLVM_READELF" -lW "$so" | awk '$1 == "LOAD" { print $NF }')" || fail "16k-elf ($NAME could not be read)"
  [[ -n "$ALIGNS" ]] || fail "16k-elf ($NAME has no LOAD segment)"
  while read -r align; do
    ((align >= 0x4000)) || UNALIGNED+=" $NAME:$align"
  done <<<"$ALIGNS"
done
((LIBRARIES > 0)) || fail "16k-elf (no .so for arm64-v8a or x86_64)"
[[ -z "$UNALIGNED" ]] || fail "16k-elf (want 0x4000 or more; found:$UNALIGNED)"
echo "OK 16k-elf: $LIBRARIES libraries"
