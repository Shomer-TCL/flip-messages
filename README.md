# Shomer Messages

The SMS/MMS app of the Shomer ROM for the TCL Flip 2 (4058G, Android 11): texts and
picture messages, fully usable with the D-pad and softkeys. It is a modified version of
[NovaLox](https://github.com/theOnionsAreWatching/NovaLox) (D-SMS) by theOnionsAreWatching.

- Package name: `com.shomer.messages` (debug build: `com.shomer.messages.debug`)
- Kotlin, Gradle, minSdk 23, compileSdk/targetSdk 34

## What this version adds to NovaLox

- Auto-reply and quick replies
- Hold OK to record a voice message, with an on-screen indicator
- "Remind me": snooze a text so it comes back at a set time
- Forward a whole message from its menu
- Import of the phone's existing messages that runs in the background, can be re-run
  and shows a progress notification
- Navy and teal default theme

The device-management link of the build this came from (policy client, incoming SMS/MMS
filters, outgoing per-recipient gates) was removed; the app behaves as if everything is
allowed.

## Building

Needs JDK 17 and the Android SDK.

```
./gradlew assembleRelease        # app/build/outputs/apk/release/app-release.apk
./gradlew assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
```

Release signing reads `SIGNING_KEYSTORE_PATH`, `SIGNING_KEYSTORE_PASSWORD`,
`SIGNING_KEY_ALIAS` and `SIGNING_KEY_PASSWORD` from the environment; without them the
release build is signed with the debug key. The in-app update checker is off unless you
pass `-PupdateRepo=owner/repo` (a GitHub repo whose releases carry the APK).

Design notes from upstream are in `docs/`.

## Credits and license

Based on [NovaLox](https://github.com/theOnionsAreWatching/NovaLox), copyright
theOnionsAreWatching, modified by Shomer in 2026. Licensed under the
[PolyForm Noncommercial License 1.0.0](LICENSE.md): use, copying and changes are allowed
for noncommercial purposes only. See [NOTICE](NOTICE) and
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

Required Notice: Copyright theOnionsAreWatching (https://github.com/theOnionsAreWatching/NovaLox)
