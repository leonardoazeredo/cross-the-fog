#!/bin/bash
# usage: link/emulator-run.sh <phone-emulator> <watch-emulator> [--installed]
#
# Runs the link between two emulators: they pair, then have one normal session with a route and a walk. Each half is an
# instrumented test (LinkEmulatorRunTest in the phone's :platform module and in the watch app); this joins them with two
# `adb forward`s, tells each half when the other listens, and fails when either fails. The serials are those of
# `adb devices` (emulator-5554). About 2 minutes with a build, 10 s with --installed, which runs what is on the emulators.
#
# The QR text holds the pairing code. It goes from one app's private folder to the other's through a pipe, never through
# a variable, an argument or a file of this machine: `am instrument -e` would show it in `ps` and in the device's log.
set +xv
set -uo pipefail

PHONE=${1:-} WATCH=${2:-} INSTALLED=${3:-}
ROOT=$(cd "$(dirname "$0")/.." && pwd) || exit 1
export ANDROID_HOME=${ANDROID_HOME:-$HOME/Library/Android/sdk}
ADB=$ANDROID_HOME/platform-tools/adb
PHONE_PKG=codes.madera.crossfog.platform.test
WATCH_PKG=codes.madera.crossfog.watch
PHONE_TEST=codes.madera.crossfog.platform.LinkEmulatorRunTest
WATCH_TEST=codes.madera.crossfog.watch.link.LinkEmulatorRunTest
RUNNER=androidx.test.runner.AndroidJUnitRunner
DIR=files/link-emulator-run

# A descriptor of its own, as an interrupt can find stdout redirected. Whoever reads it may be gone (`| tee` dies of the
# same Ctrl-C), and that must stop nothing, the cleanup least of all: hence no SIGPIPE, and a failed write is let go.
# In a subshell, because bash 3.2 keeps what it could not write and puts it in front of the next output, a $(...) too.
trap '' PIPE
exec 3>&1
say() { (echo "$(date +%T) link-run: $*" >&3) 2>/dev/null || :; }
die() { say "FAILED: $*"; exit 1; }

# Ends a command that hangs: macOS has no timeout(1), and an alarm survives the exec. Without descriptor 3, which an adb
# server or a Gradle daemon started here would keep open, and a `| tee` waiting, for ever.
bounded() { perl -e 'alarm shift; exec @ARGV or exit 127' "$@" 3>&-; }
phone() { bounded 15 "$ADB" -s "$PHONE" "$@"; }
watch() { bounded 15 "$ADB" -s "$WATCH" "$@"; }

# 10.0.2.2 is this machine only as an emulator sees it, and a test build does not belong on a real device.
[[ $PHONE == emulator-* && $WATCH == emulator-* && $PHONE != "$WATCH" && ($INSTALLED == "" || $INSTALLED == --installed) ]] ||
  { sed -n 's/^# usage: /usage: /p' "$0" >&2; exit 2; }
for serial in "$PHONE" "$WATCH"; do
  [[ $(bounded 15 "$ADB" -s "$serial" get-state 2>/dev/null) == device ]] || die "$serial is not attached"
done

TMP=$(mktemp -d "${TMPDIR:-/tmp}/link-run.XXXXXX") || exit 1
PHONE_FORWARD="" WATCH_FORWARD="" PHONE_PID="" WATCH_PID="" STARTED="" PASSED=""

# instrument <phone|watch> <seconds> <mode> [-e name value]...: one half's test, its raw status on stdout.
instrument() {
  local half=$1 seconds=$2 mode=$3
  shift 3
  if [[ $half == phone ]]; then
    bounded "$seconds" "$ADB" -s "$PHONE" shell am instrument -w -r -e class "$PHONE_TEST" -e linkEmulatorRun "$mode" "$@" "$PHONE_PKG/$RUNNER"
  else
    bounded "$seconds" "$ADB" -s "$WATCH" shell am instrument -w -r -e class "$WATCH_TEST" -e linkEmulatorRun "$mode" "$@" "$WATCH_PKG.test/$RUNNER"
  fi </dev/null 2>&1
}

# `am instrument` exits 0 on a failed test, and a skipped one is "OK" in its summary: only the status codes tell.
passed() {
  [[ $(grep -c '^INSTRUMENTATION_STATUS_CODE: 0' "$1") == 1 ]] &&
    ! grep -q '^INSTRUMENTATION_STATUS_CODE: -' "$1" && grep -q '^INSTRUMENTATION_CODE: -1' "$1"
}

# Why a half failed: the first line of its failure, which the tests keep to fixed words and class names. What adb and
# `am` say can hold an argument or an address, so of theirs only the kind is given.
why() {
  local text
  text=$(tr -d '\r' <"$1" | sed -n -E -e 's/^INSTRUMENTATION_STATUS: stack=//p' -e 's/^INSTRUMENTATION_RESULT: shortMsg=/it crashed: /p' \
    -e 's/^INSTRUMENTATION_STATUS: Error=Unable to find instrumentation.*/its test APK is not installed/p' \
    -e 's/^INSTRUMENTATION_(FAILED|ABORTED).*/Android could not run its test/p' \
    -e 's/^(adb|error): .*(not found|no devices|offline|unauthorized).*/adb has lost the emulator/p' \
    -e 's/^(adb|error): .*/adb failed/p' | head -1)
  echo "${text:-it gave no result}"
}

# Ends a half that still runs and removes its folder, on both.
stop_and_clear() {
  local ok=0
  phone shell am force-stop "$PHONE_PKG" && phone shell run-as "$PHONE_PKG" rm -rf "$DIR" || ok=1
  watch shell am force-stop "$WATCH_PKG" && watch shell run-as "$WATCH_PKG" rm -rf "$DIR" || ok=1
  return $ok
} >/dev/null 2>&1

finish() {
  local status=$? half left=""
  trap '' INT TERM HUP
  [[ -z $WATCH_FORWARD ]] || watch forward --remove "tcp:$WATCH_FORWARD" >/dev/null 2>&1 || left+=" the forward to the watch."
  [[ -z $PHONE_FORWARD ]] || phone forward --remove "tcp:$PHONE_FORWARD" >/dev/null 2>&1 || left+=" the forward to the phone."
  if [[ -n $STARTED ]]; then
    if [[ -z $PASSED ]]; then
      say "stopping both halves and removing what they made (about 10 s)"
      kill $PHONE_PID $WATCH_PID 2>/dev/null
      # By itself first: the QR file must go also when the test that removes the rest cannot run.
      stop_and_clear
      for half in phone watch; do instrument $half 60 clean >"$TMP/clean-$half"; done
    fi
    for half in phone watch; do
      instrument $half 60 check >"$TMP/check-$half"
      passed "$TMP/check-$half" || left+=" $half: $(why "$TMP/check-$half")."
    done
  fi
  if [[ -n $left ]]; then
    say "FAILED: something may be left:$left"
    status=1
  elif [[ -n $STARTED ]]; then
    say "no forward, file, pin or key is left"
  fi
  rm -rf "$TMP"
  exit $status
}
# build <folder> <task>...: Gradle, heard only when it fails. Its file watcher can miss an edit made just before, and this
# would then pass on the old code.
build() {
  local folder=$1
  shift
  (cd "$folder" && bounded 1800 ./gradlew -q --no-watch-fs --max-workers=2 "$@") >"$TMP/build" 2>&1 || { tail -40 "$TMP/build" >&3 2>/dev/null; return 1; }
}

trap finish EXIT
# Deaf to a second one from the first line on: it would end the cleanup.
trap 'trap "" INT TERM HUP; say "interrupted"; exit 130' INT
trap 'trap "" INT TERM HUP; say "interrupted"; exit 143' TERM HUP

if [[ -z $INSTALLED ]]; then
  [[ -x $ROOT/mobile/android/gradlew ]] || die "mobile/android is not generated; run pnpm test:android in mobile/ once"
  say "building the watch app and its tests (10 s warm, minutes cold)"
  build "$ROOT/watch" :app:assembleDebug :app:assembleDebugAndroidTest || die "the watch build"
  say "building the phone's tests (20 s warm, minutes cold)"
  build "$ROOT/mobile/android" :platform:assembleDebugAndroidTest || die "the phone build"
  say "installing (about 20 s)"
  for apk in debug/app-debug.apk androidTest/debug/app-debug-androidTest.apk; do
    bounded 180 "$ADB" -s "$WATCH" install -r -t "$ROOT/watch/app/build/outputs/apk/$apk" >/dev/null || die "installing on the watch"
  done
  bounded 180 "$ADB" -s "$PHONE" install -r -t "$ROOT/mobile/modules/platform/android/build/outputs/apk/androidTest/debug/platform-debug-androidTest.apk" >/dev/null ||
    die "installing on the phone"
fi

# Below the range Android gives out by itself. A port that is taken after all fails the half that listens on it.
WATCH_PORT=$((20000 + RANDOM % 5000)) PHONE_PORT=$((25000 + RANDOM % 5000))
# Port 0 has adb pick a free one here and print it.
WATCH_FORWARD=$(watch forward tcp:0 "tcp:$WATCH_PORT") || die "the forward to the watch"
PHONE_FORWARD=$(phone forward tcp:0 "tcp:$PHONE_PORT") || die "the forward to the phone"

# Fails as soon as a half has ended without passing: the other would only wait for it.
check_halves() {
  local half pid failed=""
  for half in phone watch; do
    [[ $half == phone ]] && pid=$PHONE_PID || pid=$WATCH_PID
    kill -0 "$pid" 2>/dev/null || passed "$TMP/$half" || failed+=" the $half half: $(why "$TMP/$half")."
  done
  [[ -z $failed ]] || die "${failed# }"
}

# await_file <phone|watch> <name> <what it says>: `adb forward` takes a connection even when nothing listens, so each half
# says by a file that it does.
await_file() {
  local half=$1 until=$((SECONDS + 45))
  while :; do
    if [[ $half == phone ]]; then
      phone shell run-as "$PHONE_PKG" ls "$DIR/$2" >/dev/null 2>&1 && return
    else
      watch shell run-as "$WATCH_PKG" ls "$DIR/$2" >/dev/null 2>&1 && return
    fi
    check_halves
    ((SECONDS < until)) || die "the $half half did not say in 45 s that $3"
    sleep 0.3
  done
}

STARTED=1
# A killed run leaves its files, and its halves running: neither may be taken for this run's.
stop_and_clear || die "clearing the folders of an earlier run; are both halves installed?"
say "starting both halves (up to 45 s until each is ready)"
instrument watch 240 run -e linkWatchPort "$WATCH_PORT" -e linkWatchForward "$WATCH_FORWARD" -e linkPhoneForward "$PHONE_FORWARD" >"$TMP/watch" &
WATCH_PID=$!
instrument phone 240 run -e linkPhonePort "$PHONE_PORT" >"$TMP/phone" &
PHONE_PID=$!
await_file watch qr "it listens"
await_file phone waiting-for-qr "it waits for the QR"

say "pairing: handing the QR to the phone"
# Under another name until it is whole.
watch exec-out run-as "$WATCH_PKG" cat "$DIR/qr" |
  phone shell -T "run-as $PHONE_PKG sh -c 'cat >$DIR/qr.part && mv $DIR/qr.part $DIR/qr'" >/dev/null 2>&1 || {
  # A half that has ended says more than this does.
  check_halves
  die "the QR did not reach the phone"
}
await_file phone listening "it listens"

say "a normal session: telling the watch to dial"
watch shell run-as "$WATCH_PKG" touch "$DIR/dial" >/dev/null 2>&1 || {
  check_halves
  die "the watch could not be told to dial"
}
# Ends by itself: `instrument` gives neither half more than its seconds.
while kill -0 "$PHONE_PID" 2>/dev/null || kill -0 "$WATCH_PID" 2>/dev/null; do
  check_halves
  sleep 0.3
done
check_halves
PASSED=1
say "passed: paired, and carried a route and a walk"
