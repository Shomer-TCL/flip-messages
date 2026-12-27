#!/usr/bin/env bash
# Made-up chats, so that the pictures show both kinds of bubbles.
set -euo pipefail
pkg=$1
now=$(($(date +%s) * 1000))
say() { # number, 1 received / 2 sent, minutes ago, text
  adb shell "content insert --uri content://sms --bind address:s:$1 --bind type:i:$2 --bind read:i:1 --bind seen:i:1 --bind date:l:$((now - $3 * 60000)) --bind body:s:'$4'"
}
say 2025550111 1 300 'Are you coming for Shabbos?'
say 2025550111 2 290 'Yes, we leave at two'
say 2025550111 1 280 'Good, see https://example.com for the way'
say 2025550111 2 270 'Thank you'
say 2025550122 1 200 'The order is ready'
say 2025550133 2 100 'Call me later please'
adb shell content query --uri content://sms --projection address:type:body
adb shell cmd role add-role-holder android.app.role.SMS "$pkg"
adb shell dumpsys deviceidle whitelist +"$pkg" >/dev/null
for ime in $(adb shell ime list -s | tr -d '\r'); do adb shell ime disable "$ime"; done
adb shell am start -W -n "$pkg/com.shomer.messages.ui.MainActivity"; sleep 8
adb shell input keyevent KEYCODE_BACK; sleep 2
adb emu sms send 2025550122 'Synthetic unread text'; sleep 4
adb shell am force-stop "$pkg"
