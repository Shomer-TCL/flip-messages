#!/usr/bin/env bash
# Made-up chats, so that the pictures show both kinds of bubbles.
set -euo pipefail
pkg=$1
now=$(($(date +%s) * 1000))
# Straight into the phone's message database: the provider drops what a program that isn't the
# message app writes, without a word.
db=/data/data/com.android.providers.telephony/databases/mmssms.db
adb shell content query --uri content://sms >/dev/null
sql=$(mktemp)
n=0
for number in 2025550111 2025550122 2025550133; do
  n=$((n+1))
  echo "INSERT INTO canonical_addresses(_id,address) VALUES($n,'$number');"
  echo "INSERT INTO threads(_id,recipient_ids,date,message_count,read) VALUES($n,'$n',$now,5,1);"
  m=0
  for line in '1|Are you coming for Shabbos?' '2|Yes, we leave at two' '1|Good. The way is on www.example.com' '2|Thank you, see you there' '1|The order is ready'; do
    m=$((m+1))
    echo "INSERT INTO sms(thread_id,address,date,date_sent,read,seen,status,type,body) VALUES($n,'$number',$((now - (30 - m) * 600000)),$((now - (30 - m) * 600000)),1,1,-1,${line%%|*},'${line#*|}');"
  done
done >"$sql"
adb push "$sql" /data/local/tmp/seed.sql >/dev/null
adb shell "sqlite3 $db < /data/local/tmp/seed.sql"
adb shell "chown radio:radio $db*; restorecon $db*"
rows=$(adb shell content query --uri content://sms --projection address:type:body)
echo "$rows"
grep -q 'type=2' <<<"$rows"
adb shell cmd role add-role-holder android.app.role.SMS "$pkg"
adb shell dumpsys deviceidle whitelist +"$pkg" >/dev/null
for ime in $(adb shell ime list -s | tr -d '\r'); do adb shell ime disable "$ime"; done
adb shell am start -W -n "$pkg/com.shomer.messages.ui.MainActivity"; sleep 8
adb shell input keyevent KEYCODE_BACK; sleep 2
adb emu sms send 2025550122 'Synthetic unread text'; sleep 4
adb shell am force-stop "$pkg"; sleep 2
prefs=/data/data/$pkg/shared_prefs/${pkg}_preferences.xml
adb shell "grep -q softkey_mode $prefs || sed -i 's#</map>#<string name=\"softkey_mode\">always</string></map>#' $prefs; cat $prefs"
