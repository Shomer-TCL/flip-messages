# Flip Messages daily-driver gate

The source review, host tests, and APK builds do not replace tests using the actual Flip 2, firmware, SIMs, and carrier. Run the following as a single acceptance pass on a spare device, with disposable test conversations and a verified backup. Do not use a daily-driver database or real recipients to exercise failure paths.

| Workflow | Automated evidence to check | Device gate |
| --- | --- | --- |
| Receive, read, notify | Exact provider identity/read snapshots; notification privacy; bounded MMS leases; no reply from bulk import | Deliver single-part and multipart SMS plus MMS on each SIM; test first unlock, role changes, disabled notifications, and MMS on poor service. Compare the provider and conversation after a read. |
| Send, retry, schedule | Durable claims, old callback isolation, forward journal, late-send cutoff, rearm failures | Check dual SIM selection, unavailable SIM, interrupted group forward, canceled/rearmed schedule, and startup after missing the send time. Verify no silent resend. |
| Backup, restore, retention | Archive size/entry/record parity, foreign-key checks, exact restore matching, observer/retention barrier | Round-trip a mixed test archive with unread MMS, duplicate SMS, locked rows, drafts and media. Cancel at a controlled checkpoint and retry. Confirm existing hidden settings and local-only notes survive. |
| Compose and share | Bounded token handoffs, attachment ownership, draft generation checks, camera size admission | Share long text and multiple attachments from another app, switch conversations, cancel the share, and recreate the activity while the camera is open. Confirm old drafts and correct attachment ownership. |
| Browse and play | Visible-row checks, bounded search, historical viewport, guarded media keys, stale player callback handling | With keypad only, move through long threads and search, rotate/recreate or flip closed, interrupt playback with audio route changes, and verify focus returns without stale content. |
| Release | Complete debug unit suite; debug package and signature; unsigned no-key release; lint results reviewed separately | Verify a signed build using the owner-managed key before distribution. Run the [detailed Flip 2 checklist](FLIP2-ACCEPTANCE.md); no publishing or signing is implied by the automated build. |

**Stop repeating broad source scans when they stop changing the release decision.** Resolve confirmed data loss, unintended send, cross-conversation disclosure, and day-to-day keypad blockers. Track remaining lower-risk findings separately. Repeat the device scenarios affected by a later change, rather than treating a higher unit-test count as coverage of the phone.

## Recovery and race extensions

- Start an MMS with two small attachments. Simulate an incomplete provider stream on a disposable test profile. The partial message must show its recovery state; repair must not create another message or announce completion before the missing bytes are readable.
- Attempt archive restore while a native provider row cannot be written. Check the top-level partial result and counts, then retry with the provider available. During an isolated validation run, deliver a matching test message while the restore inventories candidates; preserve legitimate repeated messages and report anything uncertain.
- Turn the clock backwards after scheduling a test message. A previously queued early callback must register a future alarm without sending. While a delayed auto-reply is pending, manually reply in the relevant chat and verify no stale automatic reply queues.
- Open a hidden thread and its media, then inspect task previews. Rotate an external share containing long text; the share must restore without replacing an unrelated draft. Hold Record, then release while the recorder is opening: no late recording or attachment may start.
- Use a test conversation with tens of thousands of old records, same-date rows, unread and locked messages, and a provider that refuses one deletion. Retention should continue in bounded pages and leave ineligible messages intact. Restore a test item while a stale bin-cleanup list exists; completion of cleanup must not delete the restored item.
