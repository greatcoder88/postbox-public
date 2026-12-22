# Safe SMS restore: implementation notes

Status: experimental work in progress, not safe for release. Restore orchestration is not connected to the Drive or local restore paths.\n\nThe branch contains version 2 backup metadata, subscription handling for new SMS, and experimental provider reconciliation, a private journal and Room linking. These changes require successful tests and real-provider verification. The existing restore still replaces Room data and does not restore the Android SMS provider. Do not distribute an APK from this branch as a completed restore.\n\nAOSP may assign the default SMS subscription when sub_id is omitted. The experimental insert explicitly uses INVALID_SUBSCRIPTION_ID and stops for review if the provider nevertheless attributes a SIM. Device-specific behavior must be tested. Legacy backups that lack a reliable SMS/MMS discriminator and direction cannot safely create provider rows without additional evidence.

## Scope

Restore missing SMS into Android's shared SMS provider and reconcile PostBox's
own data without deleting messages that arrived after the backup. Keep legacy
backups readable and never silently classify an unknown direction or SIM.

## Current findings

- BackupDocument format 1 does not serialize isOutgoing, subscriptionId, dateSent,
  or a reliable SMS-versus-MMS discriminator. The old id and threadId are local
  to the source database and must not be treated as Android provider IDs.
- BackupManager.importFrom currently deletes and replaces Room rows for messages,
  accounts, transactions, reminders, user rules and pins. Transactions and
  reminders refer to message ids. A merge must remap all relationships instead
  of restoring those ids on another device.
- DriveBackupService takes a pre-restore Room/settings recovery copy. That copy
  cannot by itself roll back inserts already committed in Android's SMS provider.
- Provider insert and Room commits are separate operations; process death can
  occur between them. A user arriving SMS and the normal importer can run while
  a restore is underway. Recovery must not erase unrelated new messages.
- Android subscription ids are device-local identifiers, not SIM slot numbers.
  Save known source metadata separately from current-device assignments. Unknown
  data must stay unknown; do not guess, and do not rely on source subscription id
  matching a new device. Do not collect or log card identifiers or phone numbers
  for matching.

## Implementation gates

1. Introduce versioned, backward-compatible message metadata with a nullable
   direction, message transport, and available SIM information. Distinguish
   unknown from incoming. Obtain source data from matching provider records
   when possible; avoid claiming that previously defaulted values are known.
   Backups from older versions remain readable.
2. Verify default SMS role immediately before provider operations. Stage and
   validate all inputs before writes. Preserve existing provider records.
   Restore only eligible sent/received SMS; never dispatch a message, never
   restore drafts or MMS as received SMS, never emit new-message notifications.
3. Reconcile using provider row identity only within the same device, and use
   content, address, time, direction and multiplicity with care across devices.
   Ambiguous matches must not silently collapse or duplicate real messages.
   Persist a recovery journal, handle cancellation and provider failure, and
   explicitly report incomplete or uncertain items.
4. Coordinate the Room database, WorkManager, sync/importer and message receiver;
   remap all backup-local references, handle arrivals during restore, and avoid
   blindly replaying inserts after a crash. A duplicate indistinguishable from
   a pre-existing legitimate SMS cannot always be resolved automatically:
   surface ambiguity instead of claiming exactly-once guarantees.
5. Define and implement recovery for both Room and provider state. Never delete
   a row unless the restore can prove it inserted that exact row and it has not
   been modified; if that cannot be proven, retain it and report partial recovery.
6. Determine current SIM slot using Android subscription APIs with granted
   permissions, but preserve source and current context separately. If slot or
   historical correspondence is unavailable, show unknown instead of guessing.
   Do not request or export sensitive SIM identifiers to force a match.

## Verification

Use synthetic data only. Test clean-device restore, existing Android backups,
identical duplicate messages, old format with unknown direction, send and receive
history, default-role loss, provider/Room errors, process death on both sides
of insert/journal writes, concurrent arrival, repeat restore, relationships,
SIM absent/reordered/replaced, invalid subscription id, large datasets, and
privacy (no message content in logs). Test on an Android emulator and verify
that messages appear in a second SMS app. Do not claim device interoperability
or SIM preservation until verified. Retain and independently validate a
separate backup before any real-device restore.
