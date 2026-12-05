#!/usr/bin/env bash
# Run after fow-export.yaml: counts the files in the zip it saved to the device's Downloads, removes it (a leftover
# file in Downloads gets in the way of the flows that use the system picker) and fails unless the count is the
# fixture fog's 2 tiles. Usage: check-fow-export.sh [adb serial]
set -euo pipefail
serial="${1:-emulator-5554}"
expected=2
adb_() { adb -s "$serial" "$@"; }
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
zips="$(adb_ shell 'ls /sdcard/Download/fog-of-world-export-*.zip' | tr -d '\r')"
[ -n "$zips" ] || { echo "no fog-of-world-export-*.zip in /sdcard/Download" >&2; exit 1; }
[ "$(printf '%s\n' "$zips" | wc -l)" -eq 1 ] || { echo "more than one export in /sdcard/Download; clear them first" >&2; exit 1; }
adb_ pull "$zips" "$tmp/export.zip" >/dev/null
adb_ shell rm -f "$zips"
n="$(unzip -Z1 "$tmp/export.zip" | grep -c '^Sync/')"
echo "$(date +%H:%M:%S) fow export holds $n tile files (expected $expected)"
[ "$n" -eq "$expected" ]
