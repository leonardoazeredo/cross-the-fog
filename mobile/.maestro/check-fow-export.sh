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
# A missing file makes ls fail, which under pipefail would end the script before the message below.
zips="$(adb_ shell 'ls /sdcard/Download/fog-of-world-export-*.zip' 2>/dev/null | tr -d '\r' || true)"
[ -n "$zips" ] || { echo "no fog-of-world-export-*.zip in /sdcard/Download" >&2; exit 1; }
[ "$(printf '%s\n' "$zips" | wc -l)" -eq 1 ] || { echo "more than one export in /sdcard/Download; clear them first" >&2; exit 1; }
adb_ pull "$zips" "$tmp/export.zip" >/dev/null
adb_ shell rm -f "$zips"
# grep -c exits 1 on a count of 0, which would skip the message below.
n="$(unzip -Z1 "$tmp/export.zip" | grep -c '^Sync/' || true)"
echo "$(date +%H:%M:%S) fow export holds $n tile files (expected $expected)"
[ "$n" -eq "$expected" ] || { echo "expected $expected tile files in the export, found $n" >&2; exit 1; }
