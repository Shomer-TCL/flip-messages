# Backup format (v3)

Zip: `data.json` + `parts/<file>` attachments.

data.json (JsonWriter, unknown names must be skipValue'd by readers):
- `version` (2)
- `conversations[]`: convoKey, addresses, cachedNames, cachedPhotoUri,
  isGroup, groupMode, customName, snippet*, unreadCount, pinned, archived,
  muted, notifBlocked, hidden, draft, customTone, vibrateMode
- `messages[]`: address, body, date, isMine, status, read, locked,
  deletedAt?, isMms, subId, scheduledAt?, blockedByKeyword,
  recipientStatuses, deliveryDebug?, elementsExtracted, telephonyId?,
  telephonyIsMms
- `parts[]`: messageId, mimeType, fileName, storedName, size
- `keywords[]`: plain strings (kept so OLD readers don't crash)
- `keywords2[]`: {keyword, mode, numbers, caseSensitive} (preferred)
- `broadcastCopies`: the registry string

## Restore phases
1. Require the Android default-SMS role and read the relevant message tables
   before writing (per-recipient SMS rows; MMS via `insertSystemMms`). A
   confirmed SMS match uses the full date, address, body and direction. If a
   provider reports a partial batch write, re-read the affected rows before
   attempting individual inserts. The restore does not delete existing
   system messages. SMS metadata is reconciled to the provider row IDs.
2. Merge `broadcastCopies` into the live registry (BEFORE re-import — on a
   same-phone restore the old fan-out rows survive and need their entries),
   wipe the app DB, `importFromTelephony` re-derives everything. Part
   dimensions and message elements REGENERATE here — they're intentionally
   not in the backup.
3. Re-apply app-only knowledge by captured row id: locked, recipientStatuses,
   deliveryDebug, status lift (Sent → Delivered/Read/Failed, upward only),
   conversation settings + customName, keywords, scheduled messages
   (+ `rescheduleAllAlarms`).

The file picker grants access to one file. On ROMs without a picker, the
fallback lists accessible known backup locations or opens one user-selected
folder, not a recursive scan of the phone. An old backup that scoped storage
hides from this fallback needs an Android document picker or a readable copy.
Restore does not prompt for all-files access; the legacy permission remains
available for existing ROM/direct-save use. Settings-only files never require
the default-SMS role.

Cancellation during the write phase keeps completed provider writes, uses an
additive import rather than wiping the app database, and skips importing saved
settings. It is not a rollback of provider writes and there is no guarantee of
an atomic restore after process death or during the later rebuild. A retry
checks which SMS rows already exist. A completed restore can replace app-only
data not in the selected backup (drafts, scheduled messages, flags, and bin
contents). Keep a backup of the current phone before restoring.

Known limitation: restored broadcast SMS may re-import as per-member 1:1
messages. The registry cannot reference app messages that do not exist
mid-restore. A two-pass link is tracked in ROADMAP-REFACTORS.md.


## v3

Backward compatible: v2 readers only open `data.json` and `parts/`, and
skipValue unknown names, so they restore a v3 zip unchanged (an SMS-only or
MMS-only zip just has fewer messages). v3 readers still restore v1/v2 zips
(no manifest, no settings: treated as `content = all`, settings untouched).

New zip entries (written first / after data.json):
- `manifest.json`: `{format:"nova-backup", version:3, content:"all|sms|mms",
  created:<ms>, app:"<versionName>", hasSettings:true}`
- `settings.json`: same format as a stand-alone settings file (below).

New data.json field: `content` ("all" / "sms" / "mms").
- `sms`: messages with isMms=0 only; `parts[]` is empty and no `parts/` files.
- `mms`: messages with isMms=1, their parts and files.
- `conversations[]` and keywords are always written in full.
- `elements[]` are limited to the chosen kind.

Export streams: messages, parts and elements are read in pages of 500 rows
(keyset by id) and written with JsonWriter straight into the zip. Nothing is
loaded whole.

Restore of a partial backup: Phase 1 only ADDS rows to the system store and
Phase 2 rebuilds the app DB from the whole system store, so the kind not in
the zip stays as it is on the phone. Caveat: app-only state of the other kind
(locked flag, per-recipient status, bin, scheduled) is not in the zip and is
lost by the Phase 2 wipe.

MMS duplicate detection is approximate: the provider stores MMS dates at
one-second precision. Restore counts existing MMS with parts per
`(dateSec, box)` and skips a backup MMS only while that count lasts. A distinct
message in the same second and box can still be mistaken for a match. Repeats
inside the backup are checked separately. Zero-part rows already in the
provider are not deleted or treated as completed restores. An interrupted MMS
that already has at least one part may still be counted as complete.
Carrier/stock-app compatibility still needs device verification.

If `settings.json` is present it is applied after Phase 3.

## Settings file (`nova-settings-YYYYMMDD-HHmm.json`, also `settings.json` in the zip)

```
{ "format": "nova-settings", "version": 1, "app": "<versionName>", "saved": <ms>,
  "prefs": { "<key>": { "t": "b|i|l|f|s|ss", "v": <value> } } }
```
`ss` = string set (array). Applying writes the listed keys only (others are
left alone). Not saved: first-run / migration flags, update-check state,
learned own numbers, retry queue, broadcast registry (it is in data.json),
drafts and per-chat backgrounds (keyed by conversation ids that change), and
any value pointing into app-private storage (the picture isn't in the file).
