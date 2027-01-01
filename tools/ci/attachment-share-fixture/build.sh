#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
sdkmanager "platforms;android-34" "build-tools;34.0.0"
sdk="$ANDROID_HOME/platforms/android-34/android.jar"
tools="$ANDROID_HOME/build-tools/34.0.0"
mkdir "$out/classes" "$out/dex"
javac -source 8 -target 8 -classpath "$sdk" -d "$out/classes" "$here"/*.java
"$tools/d8" --min-api 23 --lib "$sdk" --output "$out/dex" $(find "$out/classes" -name '*.class')
"$tools/aapt" package -f -M "$here/AndroidManifest.xml" -I "$sdk" -F "$out/unsigned.apk"
(cd "$out/dex" && zip -q "$out/unsigned.apk" classes.dex)
"$tools/zipalign" -f 4 "$out/unsigned.apk" "$out/aligned.apk"
keytool -genkeypair -keystore "$out/key.jks" -storepass throwaway -keypass throwaway -alias test -dname CN=QA -keyalg RSA -validity 2 >/dev/null 2>&1
"$tools/apksigner" sign --ks "$out/key.jks" --ks-pass pass:throwaway --out "$out/fixture.apk" "$out/aligned.apk"
adb install "$out/fixture.apk"
