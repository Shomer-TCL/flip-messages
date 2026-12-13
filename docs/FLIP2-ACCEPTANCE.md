# Flip 2 Messages acceptance

Use a spare handset, test SIMs where available, and synthetic messages and
contacts. Don't test an upgrade or restore against your only phone or only copy
of an address book. This checklist is not evidence that device checks ran.

- **New Message and drafts:** open a chat that already has text and attachments;
  nothing should be cleared. Leave and reopen a draft after Home, a picker,
  and process recreation. Cancel video trim and cancel the schedule picker;
  the original draft stays available. Send while a picker is still staging a
  file, double-tap Send, and make the attachment unavailable before sending.
- **Recipients and search:** use one contact with two numbers, two people with
  the same name, and international numbers with matching suffixes. Confirm
  the intended recipient before Send. An old international thread must stay
  intact. Type and erase a query rapidly; hidden threads don't appear.
- **Send and retry:** on a test line, compare offline, single-part, multipart,
  and group broadcast. Retry a failed message whose text matches a nearby
  successful one. Confirm no other bubble disappears and a successful group
  recipient isn't sent a second copy. Verify optional Android delivery
  receipts instead of treating the sending callback as a delivery receipt.
- **Voice notes:** tap vs. hold OK with soft keys on and off. Try Back, Home,
  lid close, loss of window focus, denied mic permission, holding past the
  cap, and a fresh hold after interruption. Only a valid recording should be
  staged, never sent without a separate Send. Play and remove a staged note
  by keypad.
- **Keypad:** hold Up and Down through tall messages, page during an incoming
  update, reverse direction quickly, and return to the composer mid-jump.
  Verify action menus, focus indicators and no surprise focus theft.
- **System sharing and MMS:** share text, one photo and mixed media from
  standard Android apps. Check incoming and outgoing MMS on the actual test
  carrier after making Messages default. Verify permission and default-app
  changes return a usable, truthful state.
- **Backup/restore:** import synthetic messages twice, with a future and an
  overdue scheduled item on the source phone. Neither restored item should
  send automatically. Check explicit export separately from Android automatic
  backup, large input rejection, cancellation, and low storage.
- **Notification privacy:** use the OS lock-screen and notification settings
  with a standard notification and a hidden chat. If comparing two SIMs, confirm
  which carrier/default line actually sent and test any scheduled sends too.

Report the matching APK version, device firmware, carriers, and which rows
were verified. Keep logs redacted; screenshots should use synthetic data.

### Interrupted sends, incoming MMS, and recreation

- On a spare phone, interrupt an outgoing send before radio handoff and again after
  the radio accepts a submission but before the app sees a callback. Reopen. Only
  the first case may offer a normal resend; the uncertain one must never retry
  automatically. If a real callback arrives later, the displayed status should
  update without creating a second message.
- Schedule a message for later. Press Send now from the bubble and from Message
  options in separate runs. It must send once immediately; the old alarm must not
  resend it. Race Send now with the due alarm on a spare device.
- Receive two test MMS in close succession, including one with an older PDU date.
  Each conversation should get the right attachment and only its own notification.
  Include a manual download and a failed/malformed download; failure must not send
  a retrieval acknowledgment. Verify with the same SIM that received the push.
- Scroll to an earlier message which has a later reaction, with an unread text
  between the two. Only the viewed message and the eligible reaction should be
  marked read.
- Share two attachments from a test provider, slow the second, and recreate
  Compose with the first staged. Verify one copy of each and that edited text is
  preserved. During a long contact list jump, change the query, press Back, or
  leave the window; no delayed focus jump should pull focus away.

### Storage settings

- Have a received MMS with an attachment, a draft with a photo or voice note,
  an outgoing attachment and a scheduled or failed send. Run Clear MMS cache.
  Reopen the received photo from the thread and full-screen viewer, then reopen
  the draft. Only the verified local copy of the received attachment can be
  cleared; no carrier connection should be needed to restore it.
- Set Keep per chat to a small number and test both Apply now and ordinary
  arrival of new messages. Locked and unresolved sends must remain available,
  including scheduled, failed, canceled, and unconfirmed rows. The history
  limit only counts received and successfully sent messages.

### Final release checks

- With a received MMS whose local copy has been cleared, export a backup and
  restore it on a spare. Then clear the cache again, delete that MMS and undo
  the deletion; the original attachment should remain usable. Try forwarding
  a message with an unavailable attachment; no accidental text-only copy
  should be sent.
- Start Repair chats with a draft and its attachment, a hidden conversation,
  a locked message and a pending send. The repair should only recover missing
  phone-store history. Interrupt the repair and rerun it; existing messages,
  settings, draft files, and pending sends should not be wiped or duplicated.
- Leave a public preview in the notification shade. Hide the chat or block
  its notifications without reading the message. Check per-chat and combined
  notification modes, including an incoming message racing the setting change;
  the old action and text should no longer be reachable from the shade.
- Receive an MMS while data is unavailable. Restore data; the app should
  either recover automatically or leave a visible retry. If the handset has
  two SIMs, confirm retrieval and the delivery acknowledgment stay on the SIM
  that received the push.
- Hold Up to fetch older rows, then immediately move into Reply while an MMS
  arrives. The reply field and caret must stay put unless you move them.

### Keypad, identity, and send-state regression pass

These are regression checks for the existing app. This section does not add a
feature, require a real contact, or establish hardware behavior from host tests.

- With a draft and a partly entered recipient, open suggestions and press the
  physical Send soft key without choosing a number. Nothing should be queued.
  Start a key press in an Options or search state and release it in a Send state.
  Repeats or releases from the previous window must not submit a draft.
- Hold OK on a message while an incoming update rebinds rows, while opening a
  dialog, and while leaving the window. Only the same stable message may get a
  menu, and no orphaned release may click another message. With Send-on-left,
  Down must not land on an empty soft-key label. Back from a notification-launched
  thread should behave the same on the header and the physical key.
- Jump to older history from Search while newer items are unread. Only eligible
  bubbles sufficiently visible in the focused window count as read. A hidden or
  keyword-blocked MMS must not send a read receipt. Exercise receipt opt-in/off,
  two SIMs, original line removed, and a repeat attempt for the same provider row.
- Import and sync two distinct provider SMS rows with the same text in quick
  succession, and two photos sharing a caption but different carrier IDs.
  Keep both. Compare repeated imports of the same exact rows and a provider
  rebuild with stale numeric IDs. The other row must not inherit status, be
  hidden, or be deleted. Keep an unmatched email-gateway error visible without
  changing an unrelated outgoing message.
- Queue a synthetic test from an identified line. Change the default SIM and try
  Retry and a due schedule; never switch to the other number silently. Revoke
  the default SMS role mid-flow. Withhold a radio callback without closing the
  process: status becomes unconfirmed, never an automatic second send.
- Confirm Delete thread separately from Cancel/Keep locked with an existing
  body, attachment and cursor. A confirmed deletion must not resurrect the old
  draft from a closing editor; an incomplete message deletion should not erase
  an unrelated draft. Do not check these flows against the only copy of a
  conversation.
- On confirmed target firmware, test the existing outer-screen alert for one
  SMS, one MMS, and two threads while closed; read one and then both. Hide or mute
  a chat, clear the shade, and change the SMS role. Distinguish the generic cover
  notification count from the dedicated stock envelope. A stock-system package
  check is not a reason for Messages to spoof a package or broadcast content.
