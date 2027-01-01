#!/usr/bin/env bash
set -euo pipefail
# The emulator-runner action invokes each script line in a separate /usr/bin/sh;
# keep the complete bounded boot/root sequence in one Bash process.
test "${ANDROID_SERIAL:-}" = emulator-5554
out="${RUNNER_TEMP:?}/profile-comparison"
mkdir -p "$out"
failure_evidence() {
  status=$?
  trap - EXIT
  if (( status != 0 )); then
    timeout 20 adb logcat -d > "$out/failure-logcat.txt" 2>&1 || true
    timeout 15 adb exec-out screencap -p > "$out/failure.png" 2>/dev/null || true
    timeout 15 adb shell dumpsys activity activities > "$out/failure-activities.txt" 2>&1 || true
  fi
  exit "$status"
}
trap failure_evidence EXIT
get() { timeout 8 adb shell "$@" 2>/dev/null | tr -d '\r' || true; }
stable_boot() {
  local last='' steady=0 pid i
  for i in $(seq 1 24); do
    pid=$(get pidof system_server)
    if [[ -n "$pid" && "$pid" == "$last" && "$(get getprop sys.boot_completed)" == 1 ]]; then
      steady=$((steady+1))
    else
      steady=0
    fi
    last="$pid"
    if (( steady >= 5 )); then return 0; fi
    sleep 3
  done
  echo "AOSP system_server did not stabilize" >&2
  return 1
}
stable_boot
test "$(get getprop ro.kernel.qemu)" = 1
test "$(get getprop ro.build.type)" = userdebug
test "$(get getprop ro.build.version.sdk)" = 30
for i in $(seq 1 6); do
  [[ "$(get id -u)" == 0 ]] && break
  timeout 20 adb root || true
  sleep 3
  timeout 20 adb wait-for-device || true
done
test "$(get id -u)" = 0
# adbd may reconnect before system services settle.
stable_boot
test "$(get id -u)" = 0
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
python3 tools/perf/compare.py candidate/old.apk candidate/release.apk
