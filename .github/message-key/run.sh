#!/usr/bin/env bash
# run.sh <messages.apk> <phone.apk> <contacts.apk> <outdir>: a throwaway Android 11 phone of the flip phone's size with
# the three apps and made-up people; message_key.py then presses the Messages key everywhere and keeps pictures.
set -euo pipefail
trap 'echo "run.sh: line $LINENO failed: $BASH_COMMAND" >&2' ERR
out=$4 here=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$out"
image='system-images;android-30;default;x86_64'
sdkmanager 'emulator' "$image" >/dev/null
echo no | avdmanager create avd --name key --package "$image" --device pixel_2 --force
sudo rm -rf /usr/share/dotnet /opt/ghc /usr/local/.ghcup /usr/local/share/boost "$AGENT_TOOLSDIRECTORY/CodeQL"
sudo chgrp "$(id -gn)" /dev/kvm; sudo chmod g+rw /dev/kvm
emulator -avd key -port 5554 -accel on -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect -memory 2048 \
  -no-snapshot -wipe-data >"$out/emulator.log" 2>&1 &
emulator_pid=$!
trap 'timeout 20 adb logcat -d -b crash > "$out/crash.log" || true; timeout 20 adb logcat -d > "$out/logcat.log" || true; kill $emulator_pid 2>/dev/null || true' EXIT
booted() { for ((try=0; try<120; try++)); do [[ $(adb shell getprop sys.boot_completed | tr -d '\r') == 1 ]] && return; sleep 2; done; return 1; }
timeout 180s adb wait-for-device; booted
adb root; sleep 3; timeout 60s adb wait-for-device
# real keys, so no bar of on-screen buttons
adb shell 'setprop qemu.hw.mainkeys 1; setprop sys.boot_completed 0; stop; start'; booted
steady=0; was=''
for ((try=0; try<60 && steady<6; try++)); do
  now=$(adb shell pidof system_server | tr -d '\r' || true)
  if [[ -n $now && $now == "$was" ]]; then steady=$((steady+1)); else steady=0; fi
  was=$now; sleep 5
done
adb shell input keyevent KEYCODE_WAKEUP; adb shell wm dismiss-keyguard
adb shell wm size 240x320; adb shell wm density 120
for setting in window_animation_scale transition_animation_scale animator_duration_scale; do adb shell settings put global "$setting" 0; done
adb shell settings put secure show_ime_with_hard_keyboard 0
for apk in "$1" "$2" "$3"; do adb install -g "$apk"; done
adb shell cmd role add-role-holder android.app.role.DIALER com.shomer.phone
adb shell cmd role add-role-holder android.app.role.SMS com.shomer.messages
# on the phone only Shomer Messages answers the key
for app in com.android.dialer com.android.contacts com.android.messaging com.android.email; do adb shell pm disable-user --user 0 "$app" || true; done
for ime in $(adb shell ime list -s | tr -d '\r'); do adb shell ime disable "$ime"; done
raw=content://com.android.contacts/raw_contacts data=content://com.android.contacts/data
row() { adb shell "content insert --uri $data --bind raw_contact_id:i:$1 --bind mimetype:s:vnd.android.cursor.item/$2 $3"; }
person() { # name number [second number]
  adb shell "content insert --uri $raw --bind account_type:n: --bind account_name:n:"
  id=$(adb shell "content query --uri $raw --projection _id" | grep -o '_id=[0-9]*' | cut -d= -f2 | sort -n | tail -1)
  row "$id" name "--bind data1:s:$1"; row "$id" phone_v2 "--bind data1:s:$2 --bind data2:i:2"
  [[ -z ${3:-} ]] || row "$id" phone_v2 "--bind data1:s:$3 --bind data2:i:3"
}
person Aaron 2025550101 2025550109; person Berel 2025550102; person Chaim 2025550103; person Dovid 2025550104
adb shell "content update --uri $raw --bind starred:i:1 --where _id=2"
adb shell "content insert --uri content://com.android.contacts/groups --bind title:s:Family --bind account_type:n: --bind account_name:n:"
group=$(adb shell "content query --uri content://com.android.contacts/groups --projection _id:title" | grep Family | grep -o '_id=[0-9]*' | cut -d= -f2 | tail -1)
row 2 group_membership "--bind data1:i:$group"; row 4 group_membership "--bind data1:i:$group"
now=$(adb shell date +%s)
call() { adb shell "content insert --uri content://call_log/calls --bind number:s:$1 --bind presentation:i:1 --bind type:i:$2 --bind date:l:$(( (now - $3 * 60) * 1000 )) --bind duration:i:20 --bind new:i:0 --bind is_read:i:1"; }
call 2025550102 1 5; call 2025550199 2 40; call 2025550104 2 60
# Complete the real fresh-install onboarding before any cross-app Back assertions.
# AOSP lacks the TCL physical key layout; the app legitimately offers Skip/Back
# on the first-install capture wizard. The normal default mapping is 1/2.
adb shell dumpsys deviceidle whitelist +com.shomer.messages
prefs=/data/data/com.shomer.messages/shared_prefs/com.shomer.messages_preferences.xml
adb shell am start -W -n com.shomer.messages/.ui.MainActivity
setup_done() { adb shell cat "$prefs" 2>/dev/null | grep -q 'name="softkey_setup_done" value="true"'; }
for ((try=0; try<40; try++)); do
  if setup_done; then break; fi
  focus="$(adb shell dumpsys window | grep 'mCurrentFocus' | tail -1 || true)"
  if [[ "$focus" == *com.shomer.messages*SoftkeyConfigActivity* ]]; then
    adb shell input keyevent KEYCODE_BACK
  fi
  sleep 1
done
setup_done || { echo "Fresh-install softkey onboarding was not completed"; exit 1; }
adb shell am force-stop com.shomer.messages
# Keep the existing synthetic emulator bar override, but avoid duplicate XML keys.
adb shell cat "$prefs" > "$RUNNER_TEMP/message-key-prefs.xml"
python3 - "$RUNNER_TEMP/message-key-prefs.xml" <<'PREFS'
import sys
import xml.etree.ElementTree as ET
p=sys.argv[1]
root=ET.parse(p).getroot()
assert root.tag=="map" and any(e.tag=="boolean" and e.get("name")=="softkey_setup_done" and e.get("value")=="true" for e in root)
for e in list(root):
    if e.get("name")=="softkey_mode": root.remove(e)
ET.SubElement(root,"string",{"name":"softkey_mode"}).text="always"
ET.ElementTree(root).write(p,encoding="utf-8",xml_declaration=True)
PREFS
adb push "$RUNNER_TEMP/message-key-prefs.xml" /data/local/tmp/message-key-prefs.xml >/dev/null
adb shell "cat /data/local/tmp/message-key-prefs.xml > $prefs"
adb shell am start -W -n com.shomer.messages/.ui.MainActivity
# Confirm the actual default SMS conversation list is visible before injecting test texts.
for ((try=0; try<30; try++)); do
  focus="$(adb shell dumpsys window | grep 'mCurrentFocus' | tail -1 || true)"
  if [[ "$focus" == *com.shomer.messages*MainActivity* ]]; then
    adb shell 'rm -f /sdcard/message-key-ready.xml; uiautomator dump /sdcard/message-key-ready.xml >/dev/null 2>&1' || true
    if adb shell cat /sdcard/message-key-ready.xml 2>/dev/null | grep -q 'com.shomer.messages:id/convoList'; then break; fi
  fi
  sleep 1
done
(( try < 30 )) || { echo "Messages conversation list never became ready"; exit 1; }
for text in One Two Three Four Five Six Seven Eight; do adb emu sms send 2025550102 "$text unread"; sleep 1; done
sleep 3
python3 "$here/message_key.py" "$out"
