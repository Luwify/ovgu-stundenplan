# Data (:app)

- The format (`StoredData`, `MyShare`, `Migrations`, backup envelope `BackupFormat`, `StoreOps`) is in `:core` `store/`
  (shared with the web app); `:app` keeps the I/O, `BackupCodec` (theme mapping) and the repository.
- `:app`: `data/PlanRepository` (the edits themselves are `:core` `StoreEdits`; the repository serializes and writes them,
  `edit { }`; one atomic JSON file `files/plans/data.json` + `me.ics`, `StoredData`
  with people/plans/courseSettings/friendSettings/share, import with undo, friend import/rename/delete,
  `shareIdentity`), `data/PersonIds`, `data/IcsSource` (uri -> bytes, text UTF-8/1252),
  `data/settings/ThemeSettings` (DataStore, Mensa MD keys).
- Automatic updates (`data/sync/`, rules in `:core` `sync/AutoUpdate`): `AutoSync` (process-wide in `AppContainer`,
  started by `StundenplanApp`'s ProcessLifecycleOwner: ON_START = upload if due + check friends' mailboxes that are
  due, ON_STOP = upload now; any change of the stored data schedules an upload check after 10 s; failed uploads back
  off and retry, offline doesn't count; 410 (the Worker's tombstone: deleted on another device) turns sending off
  (`sendStopped`, the page says why); every step is guarded, so nothing takes the app down; `enableSending`/`disableSending`/`resetAccess`, retired mailboxes deleted
  under the same lock as uploads; received blobs are opened, then applied inside `PlanRepository.edit` against the
  current data), `MailboxHttp` (`MailboxApi`: HttpURLConnection, no redirects, no caches, User-Agent like the updater,
  blob read capped at 64 KiB), `SyncStore` (`files/sync.json` = `SyncState`, device-local: checks, ETags,
  gone/broken, back-off; no keys; not in the backup; unreadable = start empty). Server per build: Gradle property
  `mailboxUrl` -> `BuildConfig.MAILBOX_URL` -> `buildMailboxServer` (src/release: that only; src/debug: optional
  `files/debug_mailbox_url`, e.g. `http://127.0.0.1:8787` with `adb reverse`). `AutoSyncTest`: two devices against an
  in-memory server with the Worker's rules.

## Persistence (user data must survive every update)
- Files in `files/plans/`: `data.json` (`StoredData`: people (list order = drawer order, me first; `Person.favorite`),
  plans, courseSettings, friendSettings, share, personalChanges, manualCourses, rhythms, addedEvents, hidden, autoUpdates,
  mailboxes, retiredMailboxes; field `version`, currently 9; step 2 -> 3 sorts friends
  by shown name, the order v2 displayed; step 3 -> 4 adds `personalChanges`; 4 -> 5 adds `manualCourses`; 5 -> 6 adds `rhythms` and `addedEvents` (.ics friends need no step: `ics-` ids); 6 -> 7 converts friends' plans from shares
  of apps before 1.2.2 (`LegacyShares`, see the share codec) and sets `Plan.legacyShare`; 7 -> 8 adds `hidden`
  (`CourseSetting.typeShortName`, `Plan.sharedHidden` have defaults);
  8 -> 9 adds `autoUpdates` (both off), `mailboxes`, `retiredMailboxes` (`MyShare.mailbox` has a default);
  versions 4 and 5 are on a real device, never change their meaning) and `me.ics` (raw import). The mailbox keys,
  including my write token, are in `data.json` and so in backups (decided: a restore keeps updating; the settings page
  warns that a backup holds them). `PlanRepository.replaceAll` (restore) and `restore` (undo) go through
  `AutoUpdate.keepingMailboxes`: this device's mailbox stays, a retired one never comes back. Theme: DataStore `settings` (key `schema_version`).
  `data/PlanStore` does the I/O: atomic writes (tmp + fsync + rename, `AtomicFiles`), a leftover `data.json.bak` from
  the old AtomicFile scheme is restored, an unreadable or too-new `data.json` is renamed to `data.json.broken[.n]`
  (never overwritten; the app shows a snackbar), an older version is migrated step by step (`core/store/Migrations`:
  `STEPS[n]` = n -> n+1) and the old file is kept as `data.json.v<n>`.
- **Any change to the stored format: raise `Migrations.CURRENT` (or `ThemeSettings.SCHEMA`), add the step, add a test
  in `PersistenceTest`.** Never drop or rename stored keys without a step.
- Backup (settings page): one versioned JSON (`BackupCodec` version 4: plan data incl. course settings and friends, raw
  .ics, theme, `language` (since 2: "system"/"de"/"en"), `updates` (since 3: autoCheck, skippedCode), `display` (since 4: fitLandscape); `upgrade` steps
  the envelope, missing parts of older files keep the current values on restore; undo restores them too), export via
  CreateDocument, import via OpenDocument with a confirmation dialog and undo (`Snapshot`). `allowBackup` cloud backup
  stays excluded (data_extraction_rules).
