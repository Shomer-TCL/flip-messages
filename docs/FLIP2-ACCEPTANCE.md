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
- **OK in the text box:** a short press takes the T9 word being typed, and with no
  word in progress starts a new line. A long press records and does neither.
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

## Follow-up regression checks

Use a spare device and known test conversations; do not test outbound flows with real contacts.

- **Restore:** Archive two otherwise identical texts and unread SMS/MMS. Restore onto an empty test profile and restore the same archive again. The two texts must remain two, and unread originals must stay unread. Round-trip a cursor in a thread draft, an attachment-only draft, and a New Message draft. Confirm an existing unrelated draft is not lost.
- **History and media:** Use a long chat and jump well into older history. Add/read/delete in another surface, return, and keep the same visible focused message when it still exists. Repeat a held arrow across page boundaries in both directions. A deleted or keyword-blocked exact message/part must be unavailable, not replaced by a different attachment. Exercise media with a canceled press and flip-close/reopen between DOWN and UP.
- **Forward and retry:** Use a batch with one unqueueable destination and one controlled accepted destination. Confirm the report distinguishes accepted from delivered; retry only pairs explicitly not queued. Reboot with a user-armed retry and no service, then restore the original SIM service. Also test cancel-before-claim and a missing SIM without falling back to another line.
- **Date and reminders:** At a late wall-clock time, make sure Today stays today and the preview matches the selected date. Exercise DST gap/overlap if practical. Disable reminder notifications, let a reminder go overdue, then re-enable and reopen; the reminder must remain recoverable. Delete or hide a target before tapping a previously posted notification.
- **Storage and notifications:** With automatic history trimming enabled, retain an old unread incoming message even above the configured history count. Compress a staged video, then confirm the durable compressed copy remains playable and the unreferenced source is removed only after the draft releases it. Disabling one notification family's entries must not dismiss another family's posts.

## Database, forwarding and export follow-up

- **Database upgrade and import:** On a disposable profile, upgrade representative supported databases and confirm that app-only notes, drafts and the outgoing queue survive. For an unsupported database version, confirm Messages reports recovery without replacing the database. For a denied or interrupted phone-store read, check that the import reports partial/canceled rather than complete.
- **Restore and read state:** Restore an archive made before a thread was hidden or muted; local hidden and notification-blocked state must not be relaxed. Interrupt a restore after a phone-store write, retry it, and confirm no duplicate or assignment of delivery metadata to a different row. Mark a test message read as the default SMS app and check the exact SMS or completed MMS row, with no extra carrier receipt unless independently opted in.
- **Forward and schedule:** In disposable test chats, interrupt forwarding before queueing and after the first accepted item. Open the original chat: accepted items must not be offered for retry, unknown results must require inspection, and only explicitly retried unsubmitted/failed pairs may queue. Cancel the inbox time picker, return to the edit dialog, and check unchanged text. With exact alarms disabled on a newer Android, confirm the warning makes the timing uncertainty clear.
- **Exports and contacts:** Export the same attachment twice and verify both complete files have distinct names. Reject or disconnect storage before publish; there must be no successful-save report for a partial file. Share a contact with multiple numbers, notes and a photo, and confirm the default includes only the explicitly selected number or name.
- **Read position and MMS:** Open old history, rotate or recreate, and check that the visible row and vertical offset restore if the message still exists. Start a manual test MMS download while a different MMS in the same chat arrives; only the tapped retrieval may suppress its duplicate alert.

## Release, input and recovery follow-up

- **Missed alarms:** Schedule controlled test SMS for just inside and just outside the 15-minute grace window. After restart or delayed delivery, a late message beyond the window must remain unsent until explicitly sent. For reminders, simulate alarm registration failure and verify that the saved item is shown as pending, with retry available.
- **Backup safeguards:** Import an archive whose automation/retention settings differ from local settings; the local settings must remain unchanged. Verify that malformed IDs and missing attachment ownership fail before phone-store writes, and that a normal backup creates a new file rather than truncating a chosen document.
- **Search, camera and forward:** While Search is active, hide or delete a matching result and check that its old snippet clears. Rotate while the external camera is open, then verify the result belongs to the original composer. Forward a long test selection to a new recipient after recreation; the compose screen should show complete content without replacing a different New Message draft.
- **Video and media:** Open a changed attachment with the same database ID and verify that the viewer shows its current content. Trim/compress a clip with audio, including one with a track the device cannot encode; a candidate that has lost audio must not replace the original.
- **First unlock:** Follow the separately documented [first-unlock SMS and MMS check](FIRST-UNLOCK-DELIVERY.md). Keep carrier and device testing separate from the no-key unsigned release build.

## Draft exit and return follow-up

Use synthetic drafts and an isolated profile. This remains a device acceptance
gate; the host tests cover only when draft-save warnings are shown.

- With synthetic unsent text and an attachment, make a second editor own the
  regular draft slot, or replace the stored baseline before saving. Back and
  Save & Exit should each warn once, keep the original editor open, and never
  overwrite the current owner’s draft. Repeat with a successful save to check
  that each action leaves without a warning or a duplicate write.
- For the same rejected regular save, background and return to the same
  editor. The background transition should be quiet; the editor warns once
  upon return. After recreation, verify which draft is recovered and that
  the newer saved draft is still intact.
- Hold a synthetic shared attachment in its recovery screen. Back should
  background the recoverable task; returning should not discard the share
  or overwrite a regular draft. Repeat with the flip lid and physical Back.

## Onboarding, number picker, and chat pictures

- On a fresh test profile, request the SMS role with and without a working
  modern chooser. A legacy chooser may be offered if the modern one cannot
  launch. When neither can open, a visible message should point to Default apps.
  Accept or deny the initial permissions, including with the app recreated
  while the permission prompt is open. The battery and softkey setup should
  not open over the permission prompt. Continue through Later or an
  unavailable battery settings activity.
- Open a number-list editor with synthetic entries and delay the contacts
  query. Focus an existing Remove row or the manually typed Add row before
  contacts arrive. Confirm that the same row still owns Center afterward,
  and that contact matches are appended for the current query. Dismiss
  before the query returns; reopening must start a separate picker.
- Select a chat picture from the inbox context menu. Recreate the inbox
  with the picker open and return its result; only that chat should change.
  Select dark-theme pictures from the inbox, the thread and Settings.
  Check that the normal picture remains separate. Try an unavailable,
  interrupted, non-image, or oversized file with a valid picture already
  set. The previous picture should remain and the failed choice should
  report a warning. None of these checks needs a live message or contact.
- Choose a restore file from a deliberately slow test document provider, but
  cancel or leave Settings before its display name returns. The window should
  remain responsive and no stale confirmation should appear over the next
  screen. Verify an available file still opens the normal confirmation for
  the selected restore type; do not start a restore for this UI check.

## Panel release, search notice, and custom tone

- In a synthetic conversation, open the forward chooser and tick two test
  conversations, but do not submit. Releasing a soft key after focus has
  left the chooser, after another dialog opens, or with no matching press in
  the chooser should not confirm the selection. In the media picker, a
  separate fresh soft-key tap should still attach the selected test photo to
  the unsent draft. Verify touch labels and physical Back still behave as before.
- Submit an over-limit search, then edit the query without submitting again.
  The warning for the old input should disappear. Submit a valid query and
  verify normal results; changing it again should not leave old snippets visible.
- From both app-wide and per-chat tone settings, choose disposable test audio
  with and without a provider's persistable read grant. On failure the old
  tone must remain, with no success message. If the activity was recreated
  during selection and no longer owns the request, don't change any tone.
  A successfully saved test tone should still be playable after restarting.

## Pickerless browsing and restore cancellation handoff

- On a test profile without a system picker, open the attachment file browser
  on a slow or unavailable folder. The loading dialog should stay responsive to
  Back and Cancel, and no folder list should appear after dismissal or leaving
  the screen. Verify folders sort before matching files and an unavailable
  folder is distinct from an empty one. Use a known test backup folder for
  the restore fallback and confirm Up stops at the chosen folder.
- With a disposable restore fixture, pause the provider at the boundary
  between copying and finishing. If Cancel was accepted before finishing
  began, keep only rows already written and report the normal cancelled
  outcome. If the finishing phase already owns the operation, Cancel must
  be unavailable and the task must complete using the existing merge and
  recovery rules. Check that the keypad can still reach Run in background.

## Live attachment and delivery-label updates

- With synthetic attachments, use Repair on an incomplete test MMS while its
  chat remains open. If the restored file keeps the same attachment ID,
  confirm the preview, filename, aspect ratio and incomplete label update
  without reopening the chat. Scroll fast through other test rows while the
  decode completes; no row should gain the other file's preview or dimensions.
- Change a test group-delivery count without changing the message body, and
  change a test contact's display name while the thread is open. Verify each
  affected label refreshes in place. A status-only update should not flash
  the attachment; a changed empty-MMS status should refresh the body label.

## Voice attachment keypad and seek

- In an offline test conversation with a disposable voice clip, open the
  player with a keypad press that begins in the thread. An orphan release
  must neither start playback nor toggle route. Repeat while the Options
  dialog owns focus and while leaving/returning to the player. A fresh OK,
  Left/Right, or soft-key press should still act once; touch controls and
  Back remain usable.
- Pause near the middle of a longer test clip and tap Forward several times
  before the decoder settles. The taps should accumulate, including after
  reversing direction or reaching the start/end. Change route during the
  seek; confirm the new decoder uses the latest target and the old decoder
  does not change the UI. A stuck seek must not leave the dialog indefinitely
  pretending to respond. Confirm normal audio focus loss still pauses.

## Emoji and Quick Reply draft editing

- Open Emoji from an unsent test draft. An OK press begun in the previous
  window, or released after its page or highlighted emoji changed, must not
  toggle another item. No row should be selected if the grid has no resolved
  highlight. Verify a fresh OK chooses exactly one item. Back in the grid
  still returns to categories with picks intact, and explicit Done or Back
  from categories still inserts the chosen emoji in the draft without sending.
- Select a draft range in both directions and insert an emoji. It should
  replace the same range, with the cursor after the text actually inserted.
  Near the forwarded-draft length limit, pick a canned reply in the middle
  of the draft. It should insert only what fits and leave the existing suffix
  alone; an entirely rejected insertion should not advance the cursor.

## SIM chooser and media tab keypad navigation

- On a spare dual-SIM test profile, open SIM messages, focus a known fixture
  row, choose Reload, then press Back from the SIM chooser. The app should
  freshly read only the previously selected SIM and restore focus only if
  that same unambiguous record still exists. Repeating while the old SIM has
  disappeared or lost access should show the read failure, not old contents
  or a different SIM's records. Initial Cancel with no prior SIM should
  return a clear Reload hint. Do not perform any deletion for this check.
- In the attachment picker with synthetic fixtures, press 0 and leave the
  window or change focus before releasing. An unmatched release must not
  switch Photos/Videos. A fresh 0 press in either tab or the grid should
  switch once; D-pad tab navigation and the selected items must still work.
  Closing Done or Back must still follow its existing attachment behavior.

## Picker permission return and empty audio list

- On a disposable test profile, open the in-app attachment picker and request
  its existing media or contacts permission. Recreate the editor while the
  permission sheet is open, then return. A result from the old instance must
  not open another picker. A matching grant in a still-open editor should
  open only the requested picker once. Denial should still offer the normal
  explanation and Settings button; no additional permission should be asked.
- On a test profile with media read access but no stored audio rows, open
  Attach audio. The empty message and a working Record button should both
  be visible; Cancel should simply close the chooser. With a synthetic
  audio row available, the existing list and Record row should still work.
  For this picker UI check, stop at opening the recorder; do not record a
  real message or send anything.

## Compose Back and long-reader command ownership

- Show recipient suggestions in a synthetic new draft and press Back once.
  Suggestions should hide and focus should return to the recipient field; the
  remaining held repeats/release must not leave the editor. A new Back press
  should follow ordinary draft exit. In the standalone recipient picker,
  a Back release begun in a different window must not leave the picker.
  A new clean Back press still leaves through its existing guarded path.
- Open a long synthetic message. Hold Page, OK, or the links/menu key, then
  switch focus away and return before releasing. That release must not page,
  close the reader or open links. Starting a line-scroll gesture likewise
  abandons the older action. Fresh Page, OK, and links actions, default Back,
  and held vertical scroll should still work. Do not open or dial any real
  link/number for this check.

## Settings row refresh during a keypad press

- On a disposable test profile, open Keywords, Hidden conversations, or
  Blocked messages with synthetic rows. Focus a row and hold OK while the
  list refreshes, shortens, or moves focus; also try leaving and returning to
  the window before releasing. The old release must not open the item that
  replaced it. A fresh OK should still open the highlighted row, including
  when two rows have the same visible title. Do not choose destructive row
  actions for this keypad check. Verify an ordinary touch on a current row
  still opens its own options.
