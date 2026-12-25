# Status

## Last clean check

**2026-12-24, commit `349a19f` (version 0.3.0, published to Maven Central on 2026-12-24)**, in a separate clone on Windows, JDK 17,
without the build cache:

| Check | Result |
|---|---|
| `./gradlew test` | passed, 209 tests |
| `./gradlew assembleDebug` | passed |
| `./gradlew assembleRelease :sample-app:assembleRelease` | passed on the second try; the first hit a Windows file lock |
| `./gradlew lint` | passed |
| `./gradlew publishToMavenLocal` | passed, five AARs with sources, javadoc and POM |
| A separate app using all five published modules, AGP 9.2.1, release build with R8, no Compose BOM of its own | passed |

Tests by module: core 120, storage-room 57, network-retrofit 9, workmanager 9, sample-app 8, ui-dashboard 6.

**Not checked:** nothing ran on a device or emulator; a release build of an app on AGP 8 (only compilation,
with AGP 8.13 and Kotlin 2.1.20). Signing and the upload ran later, on the release tag, and passed.

## What 0.3.0 changes

Fixes for lost or resurrected edits and deletions across failed calls and app restarts. See
[`CHANGELOG.md`](CHANGELOG.md). No database migration is needed for library users.

## Open limits

- After an app restart, a server returning an earlier version of a record that was edited again looks like
  a conflict. Last-write-wins handles it; server-wins discards the newer edit. Fixing it needs a new
  metadata column, so a migration in every host app.
- Deletions made on other devices are not synced; `pull` has no way to report them.
- A server that filters `pull(since)` by the entity's `lastModified` can skip another device's late upload.
- If the server alters a pushed entity, that version coming back after a newer local edit goes to the
  conflict resolver. It cannot be told apart from another device's merge under the same timestamp.
- `pull` has no paging, so a first sync loads everything in one response.
- The in-memory `SyncQueue` is reachable only from tests. Remove it in the next breaking release.

## Device scenarios never run

Run these when a device is available, especially after changes to `:sync-storage-room`,
`:sync-workmanager` or a `consumer-rules.pro`:

- Airplane mode while idle, during a push, and reconnect firing the WorkManager job.
- Edit offline, force-stop the app, reopen online: the edit must sync. Same for a deletion.
- `kill -9` during a push; rotation and memory trim during a sync.
- `batchSize = 1000`, `maxConcurrentPushes = 1`, 10+ simultaneous conflicts.
- No request bodies or auth headers in `[SyncEngine]` logs; 24-hour soak.

## Updating this file

After a clean check, replace the date, commit, table and "Not checked" line. Include an app outside this
repository that uses the published artifacts: `sample-app` builds against the sources, so it cannot reveal a
broken POM.
