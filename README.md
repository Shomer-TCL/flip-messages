# Flip Messages

A messaging app for keypad (flip) phones: texts and picture messages, fully usable
with just the D-pad. It is a fork of
[NovaLox](https://github.com/theOnionsAreWatching/NovaLox) by theOnionsAreWatching.
Kotlin, Gradle, minSdk 23.

## What this fork adds on top of NovaLox

- **Auto-reply** and **quick replies**.
- **Hold to record** voice messages.
- D-pad navigation work throughout the app.
- A navy and teal theme in both light and night mode (the Settings accent picker still
  offers the other colors).

Identity: package `io.github.fliptools.messages`, label **Flip Messages**. The
debug build installs as `io.github.fliptools.messages.debug`. The Kotlin namespace is
still upstream's (`io.github.theonionsarewatching.nova`).

## Building

```
./gradlew assembleRelease        # or assembleDebug
```

Needs JDK 17 and the Android SDK (compileSdk 34). Release signing reads
`SIGNING_KEYSTORE_PATH`, `SIGNING_KEYSTORE_PASSWORD`, `SIGNING_KEY_ALIAS` and
`SIGNING_KEY_PASSWORD` from the environment; without them the release build is
signed with the debug key.

The in-app update checker is off unless you pass the GitHub repo that publishes
releases:

```
./gradlew assembleRelease -PupdateRepo=owner/repo
```

The release workflow in `.github/workflows/` passes its own repository, and expects
a release asset named `FlipMessages-vX.Y.Z.apk`.

## What was removed

This app came out of a ROM where it obeyed a device-management agent. That link is
gone; the app now behaves as if everything is allowed:

- The policy client (a content provider lookup, the policy-changed broadcast
  receiver, the refresh at startup) and its manifest permission.
- Incoming filters: the SMS filter (one-time codes only / whitelist) and the MMS
  refusal before download.
- Outgoing gates: per-recipient SMS and MMS checks in the sender, the respond-via-message
  service and the compose screen, and the group MMS block.
- The auto-reply and scheduled-send switch (scheduled sends were cancelled, the
  schedule option refused).
- The "one-time codes only" conversation list and the hidden compose button.

## Credits and license

Based on NovaLox, (c) theOnionsAreWatching. Licensed under the PolyForm
Noncommercial License 1.0.0 (see `LICENSE.md`). The upstream README is kept as
`UPSTREAM-README.md`, and the original design notes live in `docs/`.
