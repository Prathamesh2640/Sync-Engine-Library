package io.github.prathamesh2640.sync.core.internal

import io.github.prathamesh2640.sync.core.adapter.NetworkResult
import io.github.prathamesh2640.sync.core.adapter.SyncNetworkAdapter
import io.github.prathamesh2640.sync.core.engine.SyncEngineConfig
import io.github.prathamesh2640.sync.core.model.SyncCounts
import io.github.prathamesh2640.sync.core.model.SyncMetadata
import io.github.prathamesh2640.sync.core.model.SyncState
import io.github.prathamesh2640.sync.core.result.SyncError
import io.github.prathamesh2640.sync.core.result.SyncResult
import io.github.prathamesh2640.sync.core.store.LocalSyncStore
import io.github.prathamesh2640.sync.core.testing.Note
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the storage-backed engine path added in Commit 7: the engine seeds its
 * queue from a [LocalSyncStore], writes each entity's outcome back, and purges
 * expired tombstones once per run. Uses an in-memory fake store — no Android or
 * Room needed, so these stay JVM unit tests.
 */
class SyncEngineImplStoreTest {

    private fun note(id: String, lastModified: Long = 0L) = Note(id = id, title = "t-$id", lastModified = lastModified)

    /** In-memory [LocalSyncStore] that records the writes the engine makes. Seeds every entity PENDING. */
    private class FakeStore(initial: List<Note> = emptyList()) : LocalSyncStore<Note> {
        private val rows = LinkedHashMap<String, Note>().apply { initial.forEach { put(it.id, it) } }
        private val metadata = LinkedHashMap<String, SyncMetadata>().apply {
            initial.forEach { put(it.id, SyncMetadata(syncState = SyncState.PENDING)) }
        }

        val stateWrites = mutableListOf<Pair<String, SyncState>>()
        var purgeCalls = 0
            private set
        var lastPurgeRetentionDays: Int? = null
            private set

        var lastPendingLimit: Int? = null
            private set

        override suspend fun getPending(limit: Int): List<Note> {
            lastPendingLimit = limit
            return rows.values.filter { metadata[it.id]?.syncState == SyncState.PENDING }.take(limit)
        }

        override suspend fun getByIds(ids: List<String>): Map<String, Note> =
            ids.mapNotNull { id -> rows[id]?.let { id to it } }.toMap()

        override suspend fun getMetadataByIds(ids: List<String>): Map<String, SyncMetadata> =
            ids.mapNotNull { id -> metadata[id]?.let { id to it } }.toMap()

        override suspend fun counts(): SyncCounts = SyncCounts(
            pending = metadata.values.count { it.syncState == SyncState.PENDING },
            failed = metadata.values.count { it.syncState == SyncState.FAILED },
            conflict = metadata.values.count { it.syncState == SyncState.CONFLICT },
        )

        override suspend fun upsert(entities: List<Note>) {
            entities.forEach { rows[it.id] = it }
        }

        override suspend fun getTombstones(): List<Note> = rows.values.filter { metadata[it.id]?.isDeleted == true }

        override suspend fun markSyncState(id: String, state: SyncState) {
            stateWrites += id to state
            metadata[id] = metadata[id]?.copy(syncState = state) ?: SyncMetadata(syncState = state)
        }

        // Real guard (unlike LocalSyncStore's unconditional default): only stamps
        // SYNCED if the row's current lastModified still matches what was pushed.
        override suspend fun markSyncedIfUnchanged(id: String, lastModified: Long) {
            if (rows[id]?.lastModified == lastModified) markSyncState(id, SyncState.SYNCED)
        }

        /** Current metadata state, independent of whether a write actually landed. */
        fun currentState(id: String): SyncState? = metadata[id]?.syncState

        override suspend fun markDeleted(id: String) {
            metadata[id] = SyncMetadata(syncState = SyncState.PENDING, isDeleted = true)
        }

        override suspend fun hardDelete(ids: List<String>) {
            ids.forEach { rows.remove(it); metadata.remove(it) }
        }

        override suspend fun purgeExpiredTombstones(retentionDays: Int): Int {
            purgeCalls++
            lastPurgeRetentionDays = retentionDays
            return 0
        }

        /** Convenience for assertions: the state a given id was last written to. */
        fun stateOf(id: String): SyncState? = stateWrites.lastOrNull { it.first == id }?.second
    }

    private class SuccessAdapter : SyncNetworkAdapter<Note> {
        var pushCount = 0
            private set

        override suspend fun push(payload: List<Note>): NetworkResult<Unit> {
            pushCount += payload.size
            return NetworkResult.Success(Unit)
        }

        override suspend fun pull(since: Long): NetworkResult<List<Note>> =
            NetworkResult.Success(emptyList())

        override suspend fun delete(ids: List<String>): NetworkResult<Unit> =
            NetworkResult.Success(Unit)
    }

    /** Refuses every push and deletion; the pull works, so the run gets as far as pushing. */
    private class HttpErrorAdapter(private val code: Int) : SyncNetworkAdapter<Note> {
        override suspend fun push(payload: List<Note>): NetworkResult<Unit> =
            NetworkResult.HttpError(code, "boom")

        override suspend fun pull(since: Long): NetworkResult<List<Note>> =
            NetworkResult.Success(emptyList())

        override suspend fun delete(ids: List<String>): NetworkResult<Unit> =
            NetworkResult.HttpError(code, "boom")
    }

    // --- seeding + write-back --------------------------------------------------

    @Test
    fun `engine asks the store only for one batch worth of pending work`() = runTest {
        // Ten pending rows, batchSize 3: a run can only push 3, so pulling all ten
        // into memory to send 3 is exactly the backlog cost the limit exists to avoid.
        val store = FakeStore((0 until 10).map { note("n$it") })
        val engine = SyncEngineImpl(
            SuccessAdapter(),
            SyncEngineConfig { batchSize = 3 },
            UnconfinedTestDispatcher(testScheduler),
            store = store,
        )

        val result = engine.triggerSync()

        assertEquals(3, store.lastPendingLimit)
        assertEquals(SyncResult.Success(syncedCount = 3, conflictCount = 0), result)
        assertEquals("the other seven stay pending for the next run", 7, store.counts().pending)
    }

    @Test
    fun `engine seeds queue from store and marks every pushed entity SYNCED`() = runTest {
        val store = FakeStore(listOf(note("a"), note("b"), note("c")))
        val adapter = SuccessAdapter()
        // Queue is left empty — the batch must come entirely from the store.
        val engine = SyncEngineImpl(
            adapter,
            SyncEngineConfig {},
            UnconfinedTestDispatcher(testScheduler),
            store = store,
        )

        val result = engine.triggerSync()

        assertEquals(SyncResult.Success(syncedCount = 3, conflictCount = 0), result)
        assertEquals("all three pending rows should have been pushed", 3, adapter.pushCount)
        assertEquals(SyncState.SYNCED, store.stateOf("a"))
        assertEquals(SyncState.SYNCED, store.stateOf("b"))
        assertEquals(SyncState.SYNCED, store.stateOf("c"))
        assertEquals(SyncState.SYNCED, engine.syncState.value)
    }

    @Test
    fun `stats reflect store counts and the last run's timestamp after a successful sync`() = runTest {
        val store = FakeStore(listOf(note("a"), note("b")))
        val engine = SyncEngineImpl(
            SuccessAdapter(),
            SyncEngineConfig {},
            UnconfinedTestDispatcher(testScheduler),
            store = store,
            clock = { 42_000L },
        )

        engine.triggerSync()

        val stats = engine.stats.value
        assertEquals(0, stats.pending) // both pushed -> SYNCED
        assertEquals(0, stats.failed)
        assertEquals(0, stats.conflict)
        assertEquals(42_000L, stats.lastSyncTimestamp)
        assertEquals(null, stats.lastError)
    }

    @Test
    fun `stats report the first error and non-zero failed count after a failed sync`() = runTest {
        val store = FakeStore(listOf(note("a")))
        val engine = SyncEngineImpl(
            HttpErrorAdapter(500),
            SyncEngineConfig {},
            UnconfinedTestDispatcher(testScheduler),
            store = store,
            clock = { 99_000L },
        )

        engine.triggerSync()

        val stats = engine.stats.value
        assertEquals(1, stats.failed)
        assertEquals(99_000L, stats.lastSyncTimestamp)
        assertEquals(SyncError.HttpError(500), stats.lastError)
    }

    @Test
    fun `a rejected push marks the entity FAILED in the store`() = runTest {
        val store = FakeStore(listOf(note("a")))
        val engine = SyncEngineImpl(
            HttpErrorAdapter(500),
            SyncEngineConfig {},
            UnconfinedTestDispatcher(testScheduler),
            store = store,
        )

        val result = engine.triggerSync()

        assertTrue(result is SyncResult.Failure)
        assertEquals(SyncError.HttpError(500), (result as SyncResult.Failure).error)
        assertEquals(SyncState.FAILED, store.stateOf("a"))
        assertEquals(SyncState.FAILED, engine.syncState.value)
    }

    @Test
    fun `partial failure marks synced rows SYNCED and failed rows FAILED`() = runTest {
        // Succeeds for every id except "boom".
        val adapter = object : SyncNetworkAdapter<Note> {
            override suspend fun push(payload: List<Note>): NetworkResult<Unit> =
                if (payload.single().id == "boom") NetworkResult.HttpError(500, "boom")
                else NetworkResult.Success(Unit)

            override suspend fun pull(since: Long): NetworkResult<List<Note>> =
                NetworkResult.Success(emptyList())

            override suspend fun delete(ids: List<String>): NetworkResult<Unit> =
                NetworkResult.Success(Unit)
        }
        val store = FakeStore(listOf(note("ok"), note("boom")))
        val engine = SyncEngineImpl(
            adapter,
            SyncEngineConfig {},
            UnconfinedTestDispatcher(testScheduler),
            store = store,
        )

        val result = engine.triggerSync()

        assertTrue("expected PartialFailure but was $result", result is SyncResult.PartialFailure)
        assertEquals(SyncState.SYNCED, store.stateOf("ok"))
        assertEquals(SyncState.FAILED, store.stateOf("boom"))
    }

    // --- write-back race (T2) --------------------------------------------------

    @Test
    fun `a concurrent edit during push is not clobbered by the write-back`() = runTest {
        val store = FakeStore(listOf(note("a")))
        // Simulates a host edit landing (via store.enqueue) while "a"'s push is in
        // flight: by the time push returns Success, the row's lastModified has moved
        // on and the row is PENDING again — the write-back must not stamp SYNCED over it.
        val adapter = object : SyncNetworkAdapter<Note> {
            override suspend fun push(payload: List<Note>): NetworkResult<Unit> {
                store.upsert(listOf(note("a", lastModified = 99L)))
                store.markSyncState("a", SyncState.PENDING)
                return NetworkResult.Success(Unit)
            }
            override suspend fun pull(since: Long): NetworkResult<List<Note>> = NetworkResult.Success(emptyList())
            override suspend fun delete(ids: List<String>): NetworkResult<Unit> = NetworkResult.Success(Unit)
        }
        val engine = SyncEngineImpl(adapter, SyncEngineConfig {}, UnconfinedTestDispatcher(testScheduler), store = store)

        engine.triggerSync()
        assertEquals("stale write-back must not clobber the concurrent edit", SyncState.PENDING, store.currentState("a"))

        // Second run: no further mutation, so this push's lastModified (99) matches
        // the row's current value and the guard lets the write-back through.
        val secondAdapter = SuccessAdapter()
        val secondEngine = SyncEngineImpl(secondAdapter, SyncEngineConfig {}, UnconfinedTestDispatcher(testScheduler), store = store)
        secondEngine.triggerSync()
        assertEquals(SyncState.SYNCED, store.currentState("a"))
    }

    // --- tombstone purge (SEC-10) ---------------------------------------------

    @Test
    fun `every run purges expired tombstones with the configured retention`() = runTest {
        val store = FakeStore(listOf(note("a")))
        val engine = SyncEngineImpl(
            SuccessAdapter(),
            SyncEngineConfig { tombstoneRetentionDays = 7 },
            UnconfinedTestDispatcher(testScheduler),
            store = store,
        )

        engine.triggerSync()

        assertEquals(1, store.purgeCalls)
        assertEquals(7, store.lastPurgeRetentionDays)
    }

    @Test
    fun `an empty store yields an empty success and still purges tombstones`() = runTest {
        val store = FakeStore(emptyList())
        val engine = SyncEngineImpl(
            SuccessAdapter(),
            SyncEngineConfig {},
            UnconfinedTestDispatcher(testScheduler),
            store = store,
        )

        val result = engine.triggerSync()

        assertEquals(SyncResult.Success(syncedCount = 0, conflictCount = 0), result)
        assertEquals(1, store.purgeCalls)
        assertNull("nothing was pushed, so no state write", store.stateOf("a"))
        assertEquals(SyncState.SYNCED, engine.syncState.value)
    }

    // --- LocalSyncStore default methods, as a custom store inherits them ----------

    @Test
    fun `default guarded writes leave a tombstone alone`() = runTest {
        val store = FakeStore(listOf(note("a", lastModified = 1L)))
        store.markDeleted("a") // this fake, like some custom stores, keeps lastModified

        store.markFailedIfUnchanged("a", 1L)
        val applied = store.applyIfUnchanged(note("a", lastModified = 2L), SyncState.SYNCED, 1L)

        assertEquals("FAILED would let it be purged", SyncState.PENDING, store.currentState("a"))
        assertEquals(false, applied)
        assertEquals(1L, store.getByIds(listOf("a")).getValue("a").lastModified)
    }

    @Test
    fun `default applyIfUnchanged writes only over the version that was read`() = runTest {
        val store = FakeStore(listOf(note("a", lastModified = 2L)))

        assertEquals(false, store.applyIfUnchanged(note("a", lastModified = 9L), SyncState.SYNCED, 1L))
        assertEquals(2L, store.getByIds(listOf("a")).getValue("a").lastModified)

        assertEquals(true, store.applyIfUnchanged(note("a", lastModified = 9L), SyncState.SYNCED, 2L))
        assertEquals(true, store.applyIfUnchanged(note("new", lastModified = 9L), SyncState.SYNCED, null))
        assertEquals(SyncState.SYNCED, store.currentState("a"))
        assertEquals(SyncState.SYNCED, store.currentState("new"))
    }
}
