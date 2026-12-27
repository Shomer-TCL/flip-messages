#!/usr/bin/env bash
# Boots a throwaway Android 11 phone of the flip phone's size, installs one APK and takes the
# pictures of .github/theme/plan.json in light and dark.  emulator.sh <package> <apk> <outdir>
set -euo pipefail
trap 'echo "emulator.sh: line $LINENO failed: $BASH_COMMAND" >&2' ERR
pkg=$1 apk=$2 out=$3
image='system-images;android-30;default;x86_64'
sdkmanager 'emulator' "$image" >/dev/null
echo no | avdmanager create avd --name shomer-pics --package "$image" --device pixel_2 --force
sudo rm -rf /usr/share/dotnet /opt/ghc /usr/local/.ghcup /usr/local/share/boost "$AGENT_TOOLSDIRECTORY/CodeQL"
test -c /dev/kvm
sudo chgrp "$(id -gn)" /dev/kvm
sudo chmod g+rw /dev/kvm
export ANDROID_SERIAL=emulator-5554
emulator -avd shomer-pics -port 5554 -accel on -no-window -no-audio -no-boot-anim \
  -gpu swiftshader_indirect -memory 2048 -no-snapshot -wipe-data ${EMU_ARGS:-} >"$RUNNER_TEMP/emulator.log" 2>&1 &
emulator_pid=$!
trap 'status=$?; [[ $status == 0 ]] || { tail -n 60 "$RUNNER_TEMP/emulator.log"; timeout 10s adb logcat -d -b crash -t 80; } >&2 || true; kill $emulator_pid 2>/dev/null || true; exit $status' EXIT
timeout 180s adb wait-for-device
for ((try=0; try<120; try++)); do
  [[ $(adb shell getprop sys.boot_completed | tr -d '\r') == 1 ]] && break
  sleep 2
done
# The flip phone has real keys, so no bar of on-screen buttons over the bottom of the apps.
adb root; sleep 3; timeout 60s adb wait-for-device
adb shell 'setprop qemu.hw.mainkeys 1; setprop sys.boot_completed 0; stop; start'
for ((try=0; try<120; try++)); do
  [[ $(adb shell getprop sys.boot_completed | tr -d '\r') == 1 ]] && break
  sleep 2
done
# Android's own system process can die and start over right after its first boot: wait for a steady one.
steady=0; was=''
for ((try=0; try<60 && steady<6; try++)); do
  now=$(adb shell pidof system_server | tr -d '\r' || true)
  if [[ -n $now && $now == "$was" ]]; then steady=$((steady+1)); else steady=0; fi
  was=$now; sleep 5
done
(( steady == 6 ))
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell wm size 240x320
adb shell wm density "${DENSITY:-160}"
for setting in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb shell settings put global "$setting" 0
done
adb shell settings put secure show_ime_with_hard_keyboard 0
adb install -g "$apk"
[[ ! -f .github/theme/seed.sh ]] || bash .github/theme/seed.sh "$pkg"
python3 .github/theme/theme_pics.py "$pkg" .github/theme/plan.json "$out"
