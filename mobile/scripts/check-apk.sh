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

# 1. Permissions: exactly these two. androidx.core adds the one other name, the app's own receiver permission.
APP_ID="$(sed -n "s/^package: name='\([^']*\)'.*/\1/p" <<<"$BADGING")"
WANT="android.permission.CAMERA android.permission.INTERNET"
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

unzip -q "$APK" "lib/arm64-v8a/*.so" "lib/x86_64/*.so" -d "$TMPDIR_EXTRACT" 2>/dev/null || true

for so in "$TMPDIR_EXTRACT"/lib/*/*.so; do
  [[ -f "$so" ]] || continue
  # strtonum is GNU awk only; use python3 for portable hex comparison.
  BAD_SEGS="$("$LLVM_READELF" -lW "$so" | awk '/LOAD/{if (NF>=6) print FILENAME" "$NF}' | \
    python3 -c '
import sys
for line in sys.stdin:
  parts = line.strip().split()
  if len(parts) == 2:
    fname, align = parts
    if int(align, 16) < 0x4000:
      print(fname + ": " + align)
')"
  [[ -z "$BAD_SEGS" ]] || fail "16k-elf ($BAD_SEGS)"
done
echo "OK 16k-elf"
