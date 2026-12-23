# Status

## Last clean check

**2026-12-24, commit `561540c` (version 0.3.0, not yet published)**, each run in a fresh clone on Windows, JDK 17:

| Run | Command | Result |
|---|---|---|
| 1 | `./gradlew test assembleDebug :sample-app:assembleRelease assembleRelease lint --no-build-cache` | passed, 199 tests |
| 2 | `./gradlew test publishToMavenLocal --no-build-cache --rerun-tasks` | passed, 199 tests; five AARs with sources, javadoc and POM |

Tests by module: core 118, storage-room 51, workmanager 9, sample-app 8, network-retrofit 7, ui-dashboard 6.

**Not checked:** nothing ran on a device or emulator, signing and the upload to Maven Central (they run
only on the release tag), and GitHub CI for these commits (not pushed at the time of the check).

## What 0.3.0 changes

Fixes for lost or resurrected edits and deletions across failed calls and app restarts. See
[`CHANGELOG.md`](CHANGELOG.md). No database migration is needed for library users.

## Open limits

- After an app restart, a server returning an earlier version of a record that was edited again looks like
  a conflict. Last-write-wins handles it; server-wins discards the newer edit. Fixing it needs a new
  metadata column, so a migration in every host app.
- Deletions made on other devices are not synced; `pull` has no way to report them.
- A server that filters `pull(since)` by the entity's `lastModified` can skip another device's late upload.
- An edit saved in the instant between the pull reading a row and writing the server's copy can be
  overwritten. Closing this needs a transactional apply method on `LocalSyncStore`.

## Device scenarios never run

Run these when a device is available, especially after changes to `:sync-storage-room`,
`:sync-workmanager` or a `consumer-rules.pro`:

- Airplane mode while idle, during a push, and reconnect firing the WorkManager job.
- Edit offline, force-stop the app, reopen online: the edit must sync. Same for a deletion.
- `kill -9` during a push; rotation and memory trim during a sync.
- `batchSize = 1000`, `maxConcurrentPushes = 1`, 10+ simultaneous conflicts.
- No request bodies or auth headers in `[SyncEngine]` logs; 24-hour soak.

## Updating this file

After a clean check, replace the date, commit, table and "Not checked" line.
