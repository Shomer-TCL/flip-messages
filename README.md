# Shomer Messages

The SMS/MMS app of the Shomer ROM for the TCL Flip 2 (4058G, Android 11): texts and
picture messages, fully usable with the D-pad and softkeys. It is a modified version of
[NovaLox](https://github.com/theOnionsAreWatching/NovaLox) (D-SMS) by theOnionsAreWatching.

- Package name: `com.shomer.messages` (debug build: `com.shomer.messages.debug`)
- Kotlin, Gradle, minSdk 23, compileSdk/targetSdk 34

## What this version adds to NovaLox

- Auto-reply and quick replies
- Hold OK in the text box to record a voice message, with an on-screen indicator; a short OK
  takes the keyboard's word or starts a new line
- Left soft key in a chat: one Menu with everything, "Clear text" (with undo) included
- "Remind me": snooze a text so it comes back at a set time
- Forward a whole message from its menu
- Import of the phone's existing messages that runs in the background, can be re-run
  and shows a progress notification
- Navy and teal default theme

The old remote device-management link was removed. The local password-protected
Chat filter independently controls incoming visibility and outgoing SMS/MMS admission.
Whitelist mode can optionally show only the extracted verification code from other
chats; their original history stays stored. Recognition supports qualified verification
labels, bracketed and grouped tokens, longer SMS text, and multiple languages,
including Hebrew and Yiddish. It does not authenticate senders; conflicting
code candidates and unrelated message text remain hidden. Blacklist mode blocks the listed chats,
including individual blacklisted group recipients. An explicitly whitelisted group
is its own allowed chat. The separate blocked-chat auto-reply is off by default and
is the only automatic exception; short codes require separate opt-in.
Archived unmuted chats return to the inbox for genuine visible new messages;
archived muted chats remain there. Search runs as you type. Scheduled normal
auto-replies use a keypad editor for start/end time, daily, selected weekdays,
one-time dates, or monthly days (including last day). They select the reply
text during the chosen local window; they do not send messages on their own.
Existing reply eligibility, rate limits, and blocked-chat settings still apply.

## ROM requirements

- Install identity: `com.shomer.messages` (debug: `com.shomer.messages.debug`). No platform signing or app-specific `privapp-permissions` XML entry is required for the normal app. Keep Android Telephony, its SMS/MMS provider, and a supported carrier or test SIM available for real delivery.
- Choose Shomer Messages as Android's default SMS app (`android.app.role.SMS` on Android 10+) for carrier send/receive, provider writes, and full message restore. Android delivers SMS/MMS to the role holder through sender-protected receivers; their `BROADCAST_SMS` and `BROADCAST_WAP_PUSH` gates are not grants for this app or reasons to loosen the ROM's permissions. Do not pregrant protected capabilities to arbitrary packages.
- Contacts access supplies names; newer Android versions need notification permission for alerts, and scheduled sends may require Android's exact-alarm access. Keep the document picker available for backup and restore. MMS still depends on the SIM, APN and carrier; an emulator cannot validate production delivery.
- Notifications use Android's notification channels. Any outer-screen notification presentation is an OEM/SystemUI function, not something this APK renders. Verify Flip 2 keypad, carrier and cover behavior on the physical target.

## Backup and restore

Use **Settings > Backup & restore** to pick a backup ZIP or a settings JSON
(or a ZIP with settings) through the system file picker. Only the chosen file
is opened. On keypad ROMs without a document picker, Messages lists
accessible backups and lets you browse a selected backup folder. It does not
scan the phone or ask for all-files access to restore. Older backups that
Android does not let the fallback open can be selected through a document
picker that has access to the file.

Message restore requires Messages to be Android's default SMS app;
settings-only restore does not. Backups save as before. If you cancel during
message writing, messages already added to Android remain, but Messages
does not clear its database or apply settings from the backup. Keep a current
backup before completing a restore: the existing rebuild can replace app-only
state. See [backup format and limits](docs/BACKUP-FORMAT.md#restore-phases).

## Building

Needs JDK 17 and the Android SDK.

```
./gradlew assembleRelease        # app-release-unsigned.apk when no release key is configured
./gradlew assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
```

Set all four environment variables for a signed release: `SIGNING_KEYSTORE_PATH`,
`SIGNING_KEYSTORE_PASSWORD`, `SIGNING_KEY_ALIAS`, and `SIGNING_KEY_PASSWORD`.
With none set, the release APK is unsigned. An incomplete configuration fails
rather than signing with the debug key. The app has no in-app updater; Shomer
updates come from the phone's own updater.

**Android end-to-end checks** runs the debug unit suite, installs the resulting APK on a fresh Android 11 AOSP emulator, then opens an external compose request and checks that the synthetic recipient and body appear without sending anything. Run it manually from Actions. The workflow has read-only repository access and does not sign a release, upload APKs, or publish. Release preparation stays manual.

Design notes from upstream are in `docs/`.

## Credits and license

Based on [NovaLox](https://github.com/theOnionsAreWatching/NovaLox), copyright
theOnionsAreWatching, modified by Shomer in 2026. Licensed under the
[PolyForm Noncommercial License 1.0.0](LICENSE.md): use, copying and changes are allowed
for noncommercial purposes only. See [NOTICE](NOTICE) and
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

Required Notice: Copyright theOnionsAreWatching (https://github.com/theOnionsAreWatching/NovaLox)
