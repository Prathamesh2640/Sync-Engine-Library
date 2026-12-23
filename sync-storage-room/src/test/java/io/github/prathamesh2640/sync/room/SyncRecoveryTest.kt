package io.github.prathamesh2640.sync.room

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.prathamesh2640.sync.core.adapter.ConflictResolver
import io.github.prathamesh2640.sync.core.adapter.NetworkResult
import io.github.prathamesh2640.sync.core.adapter.SyncNetworkAdapter
import io.github.prathamesh2640.sync.core.engine.SyncEngine
import io.github.prathamesh2640.sync.core.engine.SyncEngineConfig
import io.github.prathamesh2640.sync.core.model.SyncState
import io.github.prathamesh2640.sync.core.result.SyncError
import io.github.prathamesh2640.sync.core.result.SyncResult
import io.github.prathamesh2640.sync.core.store.LocalSyncStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The engine running over a real [RoomSyncAdapter] through failures, restarts and
 * concurrent edits: no local edit or deletion may be lost, and none may be undone.
 */
@RunWith(AndroidJUnit4::class)
class SyncRecoveryTest {

    private lateinit var db: TestDatabase
    private lateinit var store: RoomSyncAdapter<TestNote>
    private val server = FakeServer()
    private val engines = mutableListOf<SyncEngine>()

    private val now = 1_700_000_000_000L
    private var clock = now

    /** Every call answers with its `*Result`; `on*` hooks run while the call is in flight. */
    private class FakeServer : SyncNetworkAdapter<TestNote> {
        var pushResult: NetworkResult<Unit> = OK
        var remote: List<TestNote> = emptyList()
        var onPush: suspend () -> Unit = {}
        var onDelete: suspend () -> Unit = {}
        var deleteResult: (List<String>) -> NetworkResult<Unit> = { OK }
        val pushed = CopyOnWriteArrayList<TestNote>()
        val deleted = CopyOnWriteArrayList<String>()

        override suspend fun push(payload: List<TestNote>): NetworkResult<Unit> {
            onPush()
            if (pushResult is NetworkResult.Success) pushed += payload
            return pushResult
        }

        override suspend fun pull(since: Long): NetworkResult<List<TestNote>> = NetworkResult.Success(remote)

        override suspend fun delete(ids: List<String>): NetworkResult<Unit> {
            onDelete()
            return deleteResult(ids).also { if (it is NetworkResult.Success) deleted += ids }
        }
    }

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), TestDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = RoomSyncAdapter(
            database = db,
            tableName = "notes",
            metadataTable = "notes_sync_meta",
            rawQuery = db.noteDao()::rawQuery,
            upsert = db.noteDao()::upsertAll,
            clock = { clock },
        )
    }

    @After
    fun tearDown() {
        engines.forEach { it.close() }
        db.close()
    }

    /** A new engine over the same database — what a process restart looks like. */
    private fun newEngine(
        resolver: ConflictResolver<TestNote>? = null,
        config: SyncEngineConfig = SyncEngineConfig {},
    ): SyncEngine = SyncEngine.create(server, config, store, resolver).also { engines += it }

    /** The store as the engine sees it when the user acts between its read and its write. */
    private fun storeInterruptedBy(userAction: suspend () -> Unit) = object : LocalSyncStore<TestNote> by store {
        private var done = false

        override suspend fun applyIfUnchanged(entity: TestNote, state: SyncState, expectedLastModified: Long?): Boolean {
            if (!done) { done = true; userAction() }
            return store.applyIfUnchanged(entity, state, expectedLastModified)
        }
    }

    private fun note(id: String = "a", lastModified: Long = now, title: String = "v1") = TestNote(id, title, lastModified)
    private suspend fun stateOf(id: String) = store.getMetadataByIds(listOf(id))[id]?.syncState

    // --- edits ------------------------------------------------------------------

    @Test
    fun an_edit_that_failed_before_a_restart_is_synced_after_it() = runBlocking {
        server.pushResult = OFFLINE
        store.enqueue(note())
        newEngine().triggerSync()
        assertEquals(SyncState.FAILED, stateOf("a"))

        server.pushResult = OK
        newEngine().triggerSync()

        assertEquals(listOf("a"), server.pushed.map { it.id })
        assertEquals(SyncState.SYNCED, stateOf("a"))
    }

    @Test
    fun being_offline_does_not_use_up_retries_but_a_refusal_does() = runBlocking {
        val engine = newEngine(config = SyncEngineConfig { maxRetries = 1 })
        store.enqueue(note())
        server.pushResult = OFFLINE
        repeat(5) { engine.triggerSync() }

        var attempts = 0
        server.onPush = { attempts++ }
        server.pushResult = NetworkResult.HttpError(500, "boom")
        repeat(5) { engine.triggerSync() }

        assertEquals("first attempt plus one retry", 2, attempts)
        assertEquals(SyncState.FAILED, stateOf("a"))
    }

    @Test
    fun an_edit_made_while_its_push_fails_is_synced() = runBlocking {
        val engine = newEngine()
        store.enqueue(note())
        server.pushResult = OFFLINE
        server.onPush = { store.enqueue(note(lastModified = now + 1, title = "v2")) }
        engine.triggerSync()
        assertEquals("the newer edit keeps its place in the queue", SyncState.PENDING, stateOf("a"))

        server.onPush = {}
        server.pushResult = OK
        engine.triggerSync()

        assertEquals("only the latest content is sent", listOf("v2"), server.pushed.map { it.title })
        assertEquals(SyncState.SYNCED, stateOf("a"))
    }

    @Test
    fun retries_do_not_hold_up_new_work_when_the_batch_is_full() = runBlocking {
        val engine = newEngine(config = SyncEngineConfig { batchSize = 1 })
        store.enqueue(note("bad", lastModified = now - 10))
        server.pushResult = OFFLINE
        engine.triggerSync()

        store.enqueue(note("new"))
        server.pushResult = OK
        engine.triggerSync()
        engine.triggerSync()

        assertEquals(listOf("new", "bad"), server.pushed.map { it.id })
    }

    // --- conflicts --------------------------------------------------------------

    @Test
    fun an_unresolved_conflict_does_not_overwrite_the_server() = runBlocking {
        val engine = newEngine()
        store.enqueue(note(lastModified = now - 10))
        server.pushResult = OFFLINE
        engine.triggerSync()

        server.pushResult = OK
        server.remote = listOf(note(lastModified = now - 5, title = "remote"))
        val result = engine.triggerSync()

        assertEquals(SyncResult.Failure(SyncError.ConflictUnresolvable("a")), result)
        assertTrue("pushed ${server.pushed}", server.pushed.isEmpty())
        assertEquals(SyncState.CONFLICT, stateOf("a"))
    }

    @Test
    fun the_server_returning_our_own_push_is_not_a_conflict() = runBlocking {
        // Server-wins would discard the newer edit if this were treated as a conflict.
        val engine = newEngine(resolver = { _, remote -> remote })
        store.enqueue(note())
        engine.triggerSync()

        server.remote = listOf(note())
        store.enqueue(note(lastModified = now + 1, title = "v2"))
        val result = engine.triggerSync()

        assertEquals(SyncResult.Success(syncedCount = 1, conflictCount = 0), result)
        assertEquals(listOf("v1", "v2"), server.pushed.map { it.title })
    }

    @Test
    fun editing_an_entity_the_server_keeps_returning_is_not_a_conflict() = runBlocking {
        val engine = newEngine()
        server.remote = listOf(note(title = "from another device"))
        engine.triggerSync()

        store.enqueue(note(lastModified = now + 1, title = "edited here"))
        val result = engine.triggerSync()

        assertTrue("got $result", result is SyncResult.Success)
        assertEquals("edited here", server.pushed.single().title)
    }

    @Test
    fun a_push_that_landed_but_lost_its_response_is_not_a_conflict() = runBlocking {
        server.pushResult = OFFLINE
        store.enqueue(note())
        newEngine().triggerSync()

        server.remote = listOf(note()) // it did reach the server
        val result = newEngine().triggerSync()

        assertTrue("got $result", result is SyncResult.Success)
        assertEquals(SyncState.SYNCED, stateOf("a"))
    }

    @Test
    fun a_real_remote_change_still_conflicts_after_our_own_push() = runBlocking {
        val engine = newEngine()
        store.enqueue(note())
        engine.triggerSync()

        server.remote = listOf(note(lastModified = now + 1, title = "remote"))
        store.enqueue(note(lastModified = now + 2, title = "v2"))

        assertEquals(SyncResult.Failure(SyncError.ConflictUnresolvable("a")), engine.triggerSync())
    }

    // --- deletions --------------------------------------------------------------

    @Test
    fun deleting_an_old_record_survives_a_refused_and_an_offline_attempt() = runBlocking {
        val engine = newEngine()
        store.enqueue(note(lastModified = now - 40 * DAY))
        engine.triggerSync()
        store.markDeleted("a")

        server.deleteResult = { NetworkResult.HttpError(500, "boom") }
        assertEquals(SyncResult.Failure(SyncError.HttpError(500)), engine.triggerSync())

        // Offline for longer than the retention window: still not dropped.
        clock = now + 60 * DAY
        server.deleteResult = { OFFLINE }
        assertEquals(SyncResult.Failure(SyncError.NetworkUnavailable), engine.triggerSync())

        server.deleteResult = { OK }
        engine.triggerSync()
        assertEquals(listOf("a"), server.deleted)
        assertTrue(store.getTombstones().isEmpty())
    }

    @Test
    fun a_deletion_the_server_keeps_refusing_is_dropped_after_retention() = runBlocking {
        val engine = newEngine()
        store.enqueue(note())
        store.markDeleted("a")
        server.deleteResult = { NetworkResult.HttpError(404, "missing") }
        engine.triggerSync()
        assertEquals(1, store.getTombstones().size)

        clock = now + 30 * DAY
        engine.triggerSync()
        assertTrue(store.getTombstones().isEmpty())
    }

    @Test
    fun a_record_deleted_after_a_failed_push_is_never_pushed_again() = runBlocking {
        val engine = newEngine()
        server.pushResult = OFFLINE
        store.enqueue(note())
        engine.triggerSync()

        store.markDeleted("a")
        server.pushResult = OK
        repeat(2) { engine.triggerSync() }

        assertEquals(listOf("a"), server.deleted)
        assertTrue("pushed ${server.pushed}", server.pushed.isEmpty())
    }

    @Test
    fun one_refused_id_does_not_block_other_deletions() = runBlocking {
        val engine = newEngine()
        for (id in listOf("a", "bad", "c")) {
            store.enqueue(note(id))
            store.markDeleted(id)
        }
        server.deleteResult = { ids -> if ("bad" in ids) NetworkResult.HttpError(422, "bad id") else OK }

        val result = engine.triggerSync()

        assertEquals(SyncResult.Failure(SyncError.HttpError(422)), result)
        assertEquals(setOf("a", "c"), server.deleted.toSet())
        assertEquals(listOf("bad"), store.getTombstones().map { it.id })
    }

    @Test
    fun a_long_pending_deletion_is_not_dropped_by_an_outage_or_an_expired_login() = runBlocking {
        val engine = newEngine()
        store.enqueue(note())
        engine.triggerSync()
        store.markDeleted("a")
        clock = now + 60 * DAY

        for (code in listOf(500, 401, 403, 503)) {
            server.deleteResult = { NetworkResult.HttpError(code, "not now") }
            assertEquals(SyncResult.Failure(SyncError.HttpError(code)), engine.triggerSync())
            assertEquals("dropped after HTTP $code", 1, store.getTombstones().size)
        }

        server.deleteResult = { OK }
        engine.triggerSync()
        assertEquals(listOf("a"), server.deleted)
    }

    @Test
    fun an_outage_does_not_use_up_retries() = runBlocking {
        val engine = newEngine(config = SyncEngineConfig { maxRetries = 1 })
        store.enqueue(note())
        for (code in listOf(503, 502, 504, 429, 401)) {
            server.pushResult = NetworkResult.HttpError(code, "not now")
            engine.triggerSync()
        }

        server.pushResult = OK
        engine.triggerSync()

        assertEquals(listOf("a"), server.pushed.map { it.id })
    }

    @Test
    fun a_deletion_that_keeps_failing_is_given_up_on_and_stops_blocking_newer_ones() = runBlocking {
        val engine = newEngine(config = SyncEngineConfig { batchSize = 1; maxRetries = 0 })
        for (id in listOf("forbidden", "ok")) {
            store.enqueue(note(id))
            store.markDeleted(id)
            clock++
        }
        server.deleteResult = { ids -> if ("forbidden" in ids) NetworkResult.HttpError(403, "no") else OK }

        assertEquals(SyncResult.Failure(SyncError.HttpError(403)), engine.triggerSync())
        assertEquals(SyncResult.Success(0, 0), engine.triggerSync())
        assertEquals(listOf("ok"), server.deleted)
        assertEquals("kept, not dropped", listOf("forbidden"), store.getTombstones().map { it.id })
    }

    @Test
    fun a_row_removed_by_the_app_does_not_keep_a_retry_slot() = runBlocking {
        val engine = newEngine(config = SyncEngineConfig { batchSize = 1 })
        server.pushResult = OFFLINE
        store.enqueue(note("gone", lastModified = now - 10))
        engine.triggerSync()
        store.enqueue(note("b"))
        engine.triggerSync()
        db.openHelper.writableDatabase.execSQL("DELETE FROM notes WHERE id = 'gone'")

        server.pushResult = OK
        repeat(2) { engine.triggerSync() }

        assertEquals(listOf("b"), server.pushed.map { it.id })
    }

    @Test
    fun failed_tombstones_left_by_an_older_version_are_not_purged_unsent() = runBlocking {
        // 0.2.0 marked a tombstone FAILED after any error and kept the last edit's timestamp.
        for (id in listOf("a", "b")) {
            db.noteDao().upsert(note(id, lastModified = now - 40 * DAY))
            db.openHelper.writableDatabase.execSQL(
                "INSERT INTO notes_sync_meta (id, syncState, isDeleted) VALUES (?, 'FAILED', 1)",
                arrayOf<Any?>(id),
            )
        }
        server.deleteResult = { OFFLINE }

        newEngine(config = SyncEngineConfig { batchSize = 1 }).triggerSync()

        assertEquals(2, store.getTombstones().size)
    }

    @Test
    fun enqueuing_a_deleted_record_restores_it() = runBlocking {
        val engine = newEngine()
        store.enqueue(note())
        store.markDeleted("a")
        store.enqueue(note(lastModified = now + 1, title = "restored"))
        engine.triggerSync()

        assertTrue(server.deleted.isEmpty())
        assertEquals("restored", server.pushed.single().title)
    }

    @Test
    fun a_record_restored_while_its_deletion_is_in_flight_is_kept() = runBlocking {
        val engine = newEngine()
        store.enqueue(note())
        store.markDeleted("a")
        server.onDelete = { store.enqueue(note(lastModified = now + 1, title = "restored")) }
        engine.triggerSync()

        assertEquals("restored", store.getByIds(listOf("a"))["a"]?.title)
        engine.triggerSync()
        assertEquals("sent back to the server, which had deleted it", "restored", server.pushed.single().title)
        assertNull(store.getTombstones().firstOrNull())
    }

    // --- known versions, races and reporting ------------------------------------

    @Test
    fun an_old_version_returned_again_after_an_empty_pull_is_not_a_conflict() = runBlocking {
        val engine = newEngine()
        server.remote = listOf(note())
        engine.triggerSync()
        server.remote = emptyList()
        engine.triggerSync()

        store.enqueue(note(lastModified = now + 1, title = "edited here"))
        server.remote = listOf(note())
        engine.triggerSync()

        assertEquals(SyncState.SYNCED, stateOf("a"))
        assertEquals("edited here", server.pushed.single().title)
    }

    @Test
    fun new_remote_content_under_a_known_timestamp_reaches_the_resolver() = runBlocking {
        val engine = newEngine(resolver = { local, remote -> local.copy(title = "${remote.title}+${local.title}") })
        server.remote = listOf(note())
        engine.triggerSync()

        store.enqueue(note(lastModified = now + 1, title = "mine"))
        server.remote = listOf(note(title = "merged elsewhere"))
        engine.triggerSync()

        assertEquals("merged elsewhere+mine", server.pushed.single().title)
    }

    @Test
    fun an_edit_made_while_a_pull_is_applied_is_reconciled_not_overwritten() = runBlocking {
        store.enqueue(note())
        store.markSyncState("a", SyncState.SYNCED)
        val racing = storeInterruptedBy { store.enqueue(note(lastModified = now + 2, title = "mine")) }
        val engine = SyncEngine.create(server, SyncEngineConfig {}, racing, ConflictResolver { local, remote ->
            local.copy(title = "${remote.title}+${local.title}")
        }).also { engines += it }
        server.remote = listOf(note(lastModified = now + 1, title = "theirs"))

        engine.triggerSync()

        assertEquals("both changes survive", "theirs+mine", server.pushed.single().title)
        assertEquals("theirs+mine", store.getByIds(listOf("a"))["a"]?.title)
        assertEquals(SyncState.SYNCED, stateOf("a"))
    }

    @Test
    fun an_edit_made_while_a_conflict_is_resolved_is_kept() = runBlocking {
        store.enqueue(note())
        val racing = storeInterruptedBy { store.enqueue(note(lastModified = now + 2, title = "newest")) }
        val engine = SyncEngine.create(server, SyncEngineConfig {}, racing, ConflictResolver { local, _ -> local })
            .also { engines += it }
        server.remote = listOf(note(lastModified = now + 1, title = "theirs"))

        engine.triggerSync()

        assertEquals("newest", server.pushed.single().title)
        assertEquals("newest", store.getByIds(listOf("a"))["a"]?.title)
    }

    @Test
    fun a_deletion_made_while_a_pull_is_applied_is_kept() = runBlocking {
        store.enqueue(note())
        store.markSyncState("a", SyncState.SYNCED)
        clock = now + 5
        val engine = SyncEngine.create(server, SyncEngineConfig {}, storeInterruptedBy { store.markDeleted("a") })
            .also { engines += it }
        server.remote = listOf(note(lastModified = now + 1, title = "theirs"))

        engine.triggerSync()

        assertEquals(listOf("a"), server.deleted)
        assertNull(store.getByIds(listOf("a"))["a"])
    }

    @Test
    fun a_failed_deletion_is_reported_ahead_of_a_conflict() = runBlocking {
        store.enqueue(note("c"))
        store.enqueue(note("d"))
        store.markDeleted("d")
        server.remote = listOf(note("c", lastModified = now + 1, title = "theirs"))
        server.deleteResult = { NetworkResult.HttpError(503, "down") }

        // SyncWorker does not retry a Failure that carries a conflict.
        assertEquals(SyncResult.Failure(SyncError.HttpError(503)), newEngine().triggerSync())
    }

    private companion object {
        const val DAY = 24L * 60L * 60L * 1000L
        val OK = NetworkResult.Success(Unit)
        val OFFLINE = NetworkResult.NetworkError(IOException("offline"))
    }
}
