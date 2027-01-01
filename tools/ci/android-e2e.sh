#!/usr/bin/env bash
set -euo pipefail
trap 'echo "android-e2e.sh: line $LINENO failed: $BASH_COMMAND" >&2' ERR

# Use a fresh, non-Google AOSP device. Do not point this check at a physical phone.
image='system-images;android-30;default;x86_64'
sdkmanager 'emulator' "$image"
echo no | avdmanager create avd --name shomer-e2e --package "$image" --device pixel_2 --force
# Runner disks vary (4-7 GB free) and the emulator needs about 7.4 GB for its default
# data partition; drop preinstalled toolchains this job never uses.
sudo rm -rf /usr/share/dotnet /opt/ghc /usr/local/.ghcup /usr/local/share/boost "$AGENT_TOOLSDIRECTORY/CodeQL"; df -h /
test -c /dev/kvm
sudo chgrp "$(id -gn)" /dev/kvm
sudo chmod g+rw /dev/kvm

export ANDROID_SERIAL=emulator-5554
emulator -avd shomer-e2e -port 5554 -accel on -no-window -no-audio -no-boot-anim \
  -gpu swiftshader_indirect -memory 2048 -no-snapshot -wipe-data >"$RUNNER_TEMP/emulator.log" 2>&1 &
emulator_pid=$!
diagnostics() {
  status=$?
  trap - EXIT
  if [[ $status != 0 ]]; then
    tail -n 100 "$RUNNER_TEMP/emulator.log" >&2 || true
    timeout 10s adb logcat -d -t 200 AndroidRuntime:E '*:S' >&2 || true
    echo "system process at the end: $(timeout 10s adb shell pidof system_server || true)" >&2
    timeout 10s adb logcat -d -b crash -t 80 >&2 || true
    timeout 10s adb logcat -d Watchdog:W Zygote:E DEBUG:F libc:F '*:S' 2>/dev/null | tail -n 60 >&2 || true
  fi
  kill "$emulator_pid" 2>/dev/null || true
  exit "$status"
}
trap diagnostics EXIT

timeout 180s adb wait-for-device
for ((try=0; try<120; try++)); do
  if [[ $(adb shell getprop sys.boot_completed | tr -d '\r') == 1 ]]; then
    break
  fi
  sleep 2
done
[[ $(adb shell getprop sys.boot_completed | tr -d '\r') == 1 ]]
# Android's own system process can still die and start over right after its first boot.
# Go on only when the same one has been running for 30 seconds.
system_pid() { adb shell pidof system_server | tr -d '\r' || true; }
steady=0; was=''
for ((try=0; try<60 && steady<6; try++)); do
  now=$(system_pid)
  if [[ -n $now && $now == "$was" ]]; then steady=$((steady+1)); else steady=0; echo "system process: ${now:-none}"; fi
  was=$now
  sleep 5
done
(( steady == 6 ))
[[ $(adb shell getprop sys.boot_completed | tr -d '\r') == 1 ]]
[[ $(adb shell getprop ro.build.version.sdk | tr -d '\r') == 30 ]]
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb shell wm size 240x320
adb shell wm density 160
for setting in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb shell settings put global "$setting" 0
done

shard="${SHOMER_SMOKE_SHARD:-}"
# Only the groups that use the ROM keyboard need to install it.
if [[ -z "$shard" || "$shard" == keys || "$shard" == quick-keys || "$shard" == quick-last ]]; then
# The ROM's own keyboard, to see what OK does with it. Its voice part is ARM code only, which this
# x86 image refuses to install; typing needs none of it, so here it goes without, signed with a throwaway key.
kbd="$RUNNER_TEMP/kbd"; mkdir -p "$kbd"
keyboard_cache="$HOME/.cache/shomer-keyboard/shomer-keyboard-0.1.2.apk"
mkdir -p "$(dirname "$keyboard_cache")"
keyboard_sha='0b96b0fca420648ade17e0683ab42fd0ebbf16aa6f58d1f7c863178b2cc30c4b'
if ! echo "$keyboard_sha  $keyboard_cache" | sha256sum -c >/dev/null 2>&1; then
  curl -fsSL --retry 3 -o "$kbd/download.apk" \
    https://github.com/Shomer-TCL/releases/releases/download/com.shomer.keyboard-0.1.2/shomer-keyboard-0.1.2.apk
  echo "$keyboard_sha  $kbd/download.apk" | sha256sum -c
  cp "$kbd/download.apk" "$keyboard_cache"
fi
cp "$keyboard_cache" "$kbd/released.apk"
echo "$keyboard_sha  $kbd/released.apk" | sha256sum -c
tools=$(ls -d "$ANDROID_HOME"/build-tools/*/ | sort -V | tail -n 1)
cp "$kbd/released.apk" "$kbd/stripped.apk"
zip -q -d "$kbd/stripped.apk" 'lib/*' 'META-INF/*.SF' 'META-INF/*.RSA' 'META-INF/MANIFEST.MF' || [[ $? == 12 ]]
"$tools/zipalign" -f -p 4 "$kbd/stripped.apk" "$kbd/keyboard.apk"
keytool -genkeypair -keystore "$kbd/throwaway.jks" -storepass throwaway -alias test -dname CN=test -keyalg RSA -validity 2 2>/dev/null
"$tools/apksigner" sign --ks "$kbd/throwaway.jks" --ks-pass pass:throwaway "$kbd/keyboard.apk"
export SHOMER_KEYBOARD_APK="$kbd/keyboard.apk" SHOMER_KEYBOARD_RELEASED="$kbd/released.apk"
python3 -c 'import os; assert os.path.getsize(os.environ["SHOMER_KEYBOARD_APK"]) > 1000000'
fi

shopt -s nullglob
if [[ -n "${SHOMER_EXACT_RELEASE_APK:-}" ]]; then
  [[ -n "$shard" ]]
  export SHOMER_TARGET_PACKAGE=com.shomer.messages
  target_pkg="$SHOMER_TARGET_PACKAGE"
  apks=("$SHOMER_EXACT_RELEASE_APK")
  test -s "${apks[0]}"
  [[ "$shard" != native && "$shard" != incoming-mms && "$shard" != routes-media ]]
  test_apk=""
elif [[ -n "${SHOMER_R8_DEBUG_APK:-}" ]]; then
  [[ "$shard" == native || "$shard" == incoming-mms || "$shard" == routes-media ]]
  export SHOMER_TARGET_PACKAGE=com.shomer.messages.debug
  target_pkg="$SHOMER_TARGET_PACKAGE"
  apks=("$SHOMER_R8_DEBUG_APK")
  test_apk="${SHOMER_R8_DEBUG_TEST_APK:?Optimized debug instrumentation requires matching test APK}"
  test -s "${apks[0]}" && test -s "$test_apk"
else
  target_pkg=com.shomer.messages.debug
  apks=(app/build/outputs/apk/debug/*.apk)
  (( ${#apks[@]} == 1 ))
  test_apks=(app/build/outputs/apk/androidTest/debug/*.apk)
  test_apk="${test_apks[0]:-}"
fi
adb shell svc data disable
adb shell svc wifi disable
adb install "${apks[0]}"
if [[ "$shard" == launch && -n "${SHOMER_EXACT_RELEASE_APK:-}" ]]; then
  for action in android.intent.action.SEND android.intent.action.SEND_MULTIPLE; do
    for type in application/pdf application/zip application/vnd.openxmlformats-officedocument.wordprocessingml.document image/jpeg text/plain; do
      adb shell cmd package query-activities --brief -a "$action" -t "$type" -p "$target_pkg" | grep -F "$target_pkg/" | grep -F 'ExternalComposeActivity'
    done
  done
  echo "PASS: real Android resolver recognizes Messages for PDF, Office, ZIP, image and text sharing"
  bash tools/ci/attachment-share-fixture/build.sh
fi
if [[ "$shard" == routes-media ]]; then
  # Same keypad-only AOSP fixture used by android_smoke.py::hide_soft_keyboard.
  # The Flip 2 has no full-screen soft keyboard; the stock AOSP IME otherwise
  # can intercept Back while the restored draft has focus. The separate keys
  # shard still exercises the actual pinned ROM keyboard.
  adb shell settings put secure show_ime_with_hard_keyboard 0
  while IFS= read -r ime; do
    [[ -z "$ime" ]] || adb shell ime disable "$ime"
  done < <(adb shell ime list -s | tr -d '\r')
  remaining_imes=$(adb shell ime list -s | tr -d '\r')
  [[ -z "$remaining_imes" ]]
  echo 'Routes-media hardware-keypad fixture: no enabled AOSP input methods'
  adb install "$test_apk"
  adb shell cmd role add-role-holder android.app.role.SMS "$target_pkg"
  adb shell pm grant "$target_pkg" android.permission.READ_CONTACTS
  adb shell pm grant "$target_pkg" android.permission.READ_PHONE_STATE
  adb shell am instrument -w -e class com.shomer.messages.ui.ChatRouteMediaDeviceTest \
    "${target_pkg}.test/androidx.test.runner.AndroidJUnitRunner" | tee "$RUNNER_TEMP/route-media.txt"
  grep -q '^OK (2 tests)' "$RUNNER_TEMP/route-media.txt"
  adb uninstall "${target_pkg}.test"
  echo "PASS: Android 11 shard routes-media"
  exit 0
fi
if [[ "$shard" == incoming-mms ]]; then
  # Dedicated disposable emulator; fake held carrier is installed only by the
  # instrumentation class and remains isolated until this process is discarded.
  adb shell cmd role add-role-holder android.app.role.SMS "$target_pkg"
  adb shell pm grant "$target_pkg" android.permission.READ_PHONE_STATE
  adb shell pm grant "$target_pkg" android.permission.READ_CONTACTS
  adb install "$test_apk"
  adb shell am instrument -w -e class com.shomer.messages.data.IncomingMmsLifecycleDeviceTest \
    "${target_pkg}.test/androidx.test.runner.AndroidJUnitRunner" | tee "$RUNNER_TEMP/incoming-mms.txt"
  grep -q '^OK (1 test)' "$RUNNER_TEMP/incoming-mms.txt"
  echo "PASS: Android 11 shard incoming-mms"
  exit 0
fi
if [[ -z "$shard" || "$shard" == native || "$shard" == quick-* ]]; then
adb install "$test_apk"
adb shell am instrument -w -e class com.shomer.messages.util.VerificationCodesTest \
  "${target_pkg}.test/androidx.test.runner.AndroidJUnitRunner" | tee "$RUNNER_TEMP/codes.txt"
grep -q '^OK (8 tests)' "$RUNNER_TEMP/codes.txt"
echo "PASS: exact code projection and ambiguity on Android 11"
adb shell am instrument -w -e class com.shomer.messages.data.OtpProjectionDbTest \
  "${target_pkg}.test/androidx.test.runner.AndroidJUnitRunner" | tee "$RUNNER_TEMP/projection.txt"
grep -q '^OK (2 tests)' "$RUNNER_TEMP/projection.txt"
echo "PASS: Room code projection and bounded thread snapshot regression"
adb shell am instrument -w -e class com.shomer.messages.util.AutoReplyScheduleStoreTest \
  "${target_pkg}.test/androidx.test.runner.AndroidJUnitRunner" | tee "$RUNNER_TEMP/schedule-store.txt"
grep -q '^OK (4 tests)' "$RUNNER_TEMP/schedule-store.txt"
echo "PASS: Android preserves legacy schedules and serializes recurrence safely"
adb shell am instrument -w -e class com.shomer.messages.data.AutoReplyAdmissionDbTest \
  "${target_pkg}.test/androidx.test.runner.AndroidJUnitRunner" | tee "$RUNNER_TEMP/auto-reply-admission.txt"
grep -q '^OK (1 test)' "$RUNNER_TEMP/auto-reply-admission.txt"
echo "PASS: real Room auto-reply ignores pending future schedules, not new actual traffic"
adb shell am instrument -w -e class com.shomer.messages.util.AutoReplyDecisionTest \
  "${target_pkg}.test/androidx.test.runner.AndroidJUnitRunner" | tee "$RUNNER_TEMP/auto-reply-decision.txt"
grep -q '^OK (3 tests)' "$RUNNER_TEMP/auto-reply-decision.txt"
echo "PASS: real Android preference rules enforce independent blocked and normal auto-replies"
adb shell am instrument -w -e class com.shomer.messages.data.ThreadAdmissionDeviceTest \
  "${target_pkg}.test/androidx.test.runner.AndroidJUnitRunner" | tee "$RUNNER_TEMP/thread-admission.txt"
grep -q '^OK (2 tests)' "$RUNNER_TEMP/thread-admission.txt"
echo "PASS: real thread journal and local queue fixture reject a stale editor without carrier use"
adb shell am instrument -w -e class com.shomer.messages.data.IncomingQueueDeviceTest \
  "${target_pkg}.test/androidx.test.runner.AndroidJUnitRunner" | tee "$RUNNER_TEMP/incoming-queue.txt"
grep -q '^OK (3 tests)' "$RUNNER_TEMP/incoming-queue.txt"
echo "PASS: durable ingress burst, exact legacy migration and privacy-safe provisional state"
adb shell am instrument -w -e class com.shomer.messages.data.OutgoingCopyDeletionDeviceTest \
  "${target_pkg}.test/androidx.test.runner.AndroidJUnitRunner" | tee "$RUNNER_TEMP/outgoing-copy-deletion.txt"
grep -q '^OK (1 test)' "$RUNNER_TEMP/outgoing-copy-deletion.txt"
echo "PASS: real Room retry ledger survives partial synthetic provider-copy deletion"
adb uninstall "${target_pkg}.test"
fi
if [[ "$shard" != native ]]; then
  python3 tools/ci/android_smoke.py
fi
echo "PASS: Android 11 shard ${shard:-serial}"
