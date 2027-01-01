#!/usr/bin/env bash
set -euo pipefail
pkg=com.shomer.messages
base_sha=62317b10ee0f510a69471286c02cd2afe6915921a1b84787a228b2989624f69a
out="${RUNNER_TEMP:?}/profile-capture"
mkdir -p "$out" "$RUNNER_TEMP/shots"
test "${ANDROID_SERIAL:-}" = emulator-5554
test "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
test "$(adb shell getprop ro.build.version.sdk | tr -d '\r')" = 30
test "$(adb shell getprop ro.build.type | tr -d '\r')" = userdebug
adb root && adb wait-for-device
test "$(adb shell id -u | tr -d '\r')" = 0
adb shell svc data disable
adb shell svc wifi disable
adb shell wm size 240x320
adb shell wm density 160
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
for setting in window_animation_scale transition_animation_scale animator_duration_scale; do adb shell settings put global "$setting" 0; done
capture_failure() {
    status=$?
    trap - EXIT
    adb logcat -d > "$out/logcat.txt" || true
    adb shell dumpsys activity activities > "$out/activities.txt" || true
    adb exec-out screencap -p > "$out/screen.png" || true
    exit "$status"
}
trap capture_failure EXIT
curl --fail --location --retry 3 -o "$out/released.apk" https://github.com/Shomer-TCL/flip-messages/releases/download/v0.2.3/shomer-messages-0.2.3.apk
printf '%s  %s\n' "$base_sha" "$out/released.apk" | sha256sum -c
adb install "$out/released.apk"
# ProfileInstaller is present in this exact APK. Official explicit skip-file
# broadcast must succeed before generation; no app data deletion afterward.
adb shell am broadcast -a androidx.profileinstaller.action.SKIP_FILE -e EXTRA_SKIP_FILE_OPERATION WRITE_SKIP_FILE -n "$pkg/androidx.profileinstaller.ProfileInstallReceiver" | tee "$out/skip-profile.txt"
grep -q 'result=10' "$out/skip-profile.txt"
adb shell am force-stop "$pkg"
adb shell cmd package compile --reset "$pkg"
# Cold verification: no prior learned/reference profile can contaminate this capture.
for file in "/data/misc/profiles/cur/0/$pkg/primary.prof" "/data/misc/profiles/ref/$pkg/primary.prof"; do
    adb shell "test ! -s '$file'"
done
python3 tools/perf/profile_journey.py | tee "$out/journey.txt"
pid=$(adb shell pidof "$pkg" | tr -d '\r')
[[ "$pid" =~ ^[0-9]+$ ]]
adb shell kill -USR1 "$pid"
sleep 3
adb shell am force-stop "$pkg"
profile="/data/misc/profiles/cur/0/$pkg/primary.prof"
adb shell "test -s '$profile'"
apk=$(adb shell pm path "$pkg" | tr -d '\r' | sed -n 's/^package://p')
[[ "$apk" == /data/app/*/base.apk && "$apk" != *$'\n'* ]]
adb shell profman --dump-classes-and-methods --profile-file="$profile" --apk="$apk" > "$out/observed.txt"
python3 tools/perf/filter_profile.py "$out/observed.txt" "$out/baseline-prof.txt" | tee "$out/filtered-counts.txt"
printf '%s\n' "$base_sha" > "$out/source-apk-sha256.txt"
git rev-parse HEAD > "$out/capture-source.txt"
sha256sum "$out/observed.txt" "$out/baseline-prof.txt" > "$out/profile.sha256"
rm "$out/released.apk"
