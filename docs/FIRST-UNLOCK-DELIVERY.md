# First-unlock SMS and MMS check

The ordinary inbound receivers require credential-encrypted storage and are not advertised as Direct Boot aware. The app keeps no message bodies, WAP payloads, or PDUs in device-protected storage. In AOSP, the telephony layer defers ordinary SMS and MMS WAP pushes until the first unlock. See [the locked-state delivery path](https://android.googlesource.com/platform/frameworks/opt/telephony/+/8033cae230e96e312642b859b19ab626a724a9fe/src/java/com/android/internal/telephony/InboundSmsHandler.java#848) and [the first-unlock rescan](https://android.googlesource.com/platform/frameworks/opt/telephony/+/refs/heads/android12-release/src/java/com/android/internal/telephony/SmsBroadcastUndelivered.java#99). The app also reconciles recent public phone-store rows after opening its database. An OEM that does not retain and replay a locked delivery, and does not persist it in the phone store, cannot be repaired through the app's supported APIs.

On a spare Flip 2 (carrier and software version recorded):

1. Set Messages as the default SMS app and confirm one ordinary SMS and one picture MMS arrive normally. Enable a PIN if the test device does not already have one. Keep a second phone handy.
2. Reboot and stop at the first credential prompt without unlocking. After cellular service returns, send unique single-part and long multipart test texts and a small picture MMS from the second phone.
3. Unlock once. Check the Messages inbox without manually importing. Each text should appear once; the multipart text should be complete and in order. With auto-download off, expect a single tappable MMS stub; with it on, expect one download. Repeat on each supported receive SIM.
4. Repeat with the screen locked after an earlier unlock. This differs from Direct Boot: normal delivery should work without re-entering the PIN. Check notification privacy separately.
5. If any messages don't appear, record only the test labels, timestamps, firmware/carrier and whether the native phone store had the rows. Do not capture any real message bodies or PDUs. A missing native row and absent redelivery is a carrier/OEM test failure, not grounds for assuming an app-side spool would have been safe.

For bulk import, keep automatic MMS enabled and insert a pending MMS stub on a test profile. Start phone-store import and verify it creates or retains the stub without initiating carrier retrieval from the import. Do not tap Download until the import has finished.
