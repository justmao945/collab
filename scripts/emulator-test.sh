#!/usr/bin/env bash
# Runs Android instrumentation tests on the headless `craft` AVD, then stops the emulator.
# The emulator must not outlive the test run: with `-gpu host` it keeps host iGPU memory
# (about 15 GiB after a day) that neither RSS nor MemoryMax account for.
#
# Usage: scripts/emulator-test.sh [gradle args...]   (default task: :app:connectedDebugAndroidTest)
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
UNIT=collab-emulator.service
AVD=craft
SERIAL=emulator-5554
PACKAGE=app.collab
REMOTE_SCREEN=/sdcard/Android/media/$PACKAGE/files/screenshots
LOCAL_SCREEN=$ROOT/app/build/emulator/screenshots

export JAVA_HOME="${JAVA_HOME:-$HOME/.local/share/craft-toolchain/jdk}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/.local/share/craft-toolchain/android-sdk}"
export ANDROID_AVD_HOME="${ANDROID_AVD_HOME:-$HOME/.config/.android/avd}"
ADB=$ANDROID_HOME/platform-tools/adb

log() { echo "[emulator-test] $*" >&2; }

# Runs on every exit: keep screenshots, restore the settings the tests change, stop the emulator.
finish() {
  local status=$?
  trap - EXIT
  set +e
  if "$ADB" -s "$SERIAL" get-state >/dev/null 2>&1; then
    if "$ADB" -s "$SERIAL" shell test -d "$REMOTE_SCREEN" >/dev/null 2>&1; then
      mkdir -p "$LOCAL_SCREEN"
      "$ADB" -s "$SERIAL" pull "$REMOTE_SCREEN/." "$LOCAL_SCREEN/" >/dev/null 2>&1 \
        && log "screenshots: ${LOCAL_SCREEN#"$ROOT"/}"
    fi
    "$ADB" -s "$SERIAL" shell "settings put system font_scale 1.0; cmd uimode night no" >/dev/null 2>&1
    "$ADB" -s "$SERIAL" shell "cmd locale set-app-locales $PACKAGE --locales en-US" >/dev/null 2>&1
  fi
  if systemctl --user is-active --quiet "$UNIT"; then
    log "stopping $UNIT"
    systemctl --user stop "$UNIT"
  elif "$ADB" -s "$SERIAL" get-state >/dev/null 2>&1; then
    log "killing $SERIAL (not a systemd unit)"
    "$ADB" -s "$SERIAL" emu kill >/dev/null 2>&1
  fi
  exit "$status"
}
trap finish EXIT

if ! systemctl --user is-active --quiet "$UNIT" && ! "$ADB" -s "$SERIAL" get-state >/dev/null 2>&1; then
  log "starting $UNIT"
  systemctl --user reset-failed "$UNIT" >/dev/null 2>&1 || true
  systemd-run --user --unit="${UNIT%.service}" --collect \
    --property=MemoryMax=4G --property=CPUQuota=250% --property=CPUWeight=50 \
    --working-directory="$ROOT" \
    --setenv="ANDROID_AVD_HOME=$ANDROID_AVD_HOME" --setenv="ANDROID_HOME=$ANDROID_HOME" \
    "$ANDROID_HOME/emulator/emulator" -avd "$AVD" -port "${SERIAL#emulator-}" -no-window \
    -no-audio -no-boot-anim -no-snapshot-save -gpu host
fi

log "waiting for $SERIAL to boot"
deadline=$((SECONDS + 300))
until [ "$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '[:space:]')" = "1" ]; do
  if [ "$SECONDS" -ge "$deadline" ]; then log "$SERIAL did not boot within 300 s"; exit 1; fi
  sleep 2
done
log "$SERIAL booted"

cd "$ROOT"
if [ "$#" -eq 0 ]; then set -- :app:connectedDebugAndroidTest; fi
# Target only the headless emulator; never run instrumentation on a plugged-in phone.
ANDROID_SERIAL="$SERIAL" ./gradlew "$@"
