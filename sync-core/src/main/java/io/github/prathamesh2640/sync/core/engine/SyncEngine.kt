package io.github.prathamesh2640.sync.core.engine

import io.github.prathamesh2640.sync.core.adapter.ConflictResolver
import io.github.prathamesh2640.sync.core.adapter.SyncNetworkAdapter
import io.github.prathamesh2640.sync.core.internal.SyncEngineImpl
import io.github.prathamesh2640.sync.core.model.SyncState
import io.github.prathamesh2640.sync.core.model.SyncStats
import io.github.prathamesh2640.sync.core.model.SyncableEntity
import io.github.prathamesh2640.sync.core.result.SyncError
import io.github.prathamesh2640.sync.core.result.SyncResult
import io.github.prathamesh2640.sync.core.store.LocalSyncStore
import kotlinx.coroutines.flow.StateFlow
import java.io.Closeable

/**
 * The main entry point host apps hold onto to drive offline-first sync.
 *
 * An engine owns a coroutine scope and observes/mutates the sync state of the
 * entities registered with it. Host apps interact only with this interface —
 * the implementation is `internal` and is obtained from [create].
 *
 * [SyncEngine] extends [Closeable]: call [close] (or use Kotlin's `use { }` /
 * Java try-with-resources) to cancel the engine's scope and release resources.
 * A closed engine must not be reused.
 *
 * ```kotlin
 * val engine = SyncEngine.create(adapter, store = store)
 * engine.syncState
 *     .onEach { state -> updateUi(state) }
 *     .launchIn(uiScope)
 *
 * when (val result = engine.triggerSync()) {
 *     is SyncResult.Success        -> { /* ... */ }
 *     is SyncResult.PartialFailure -> { /* ... */ }
 *     is SyncResult.Failure        -> { /* ... */ }
 * }
 * ```
 */
public interface SyncEngine : Closeable {

    /**
     * The current, observable sync state, hot and conflated.
     *
     * Reflects the engine's overall position in the lifecycle
     * ([SyncState.PENDING] when idle with queued work, [SyncState.SYNCING] while
     * a run is in flight, and so on). Collect it to drive reactive UI. Always
     * holds a value; new collectors immediately receive the latest.
     */
    public val syncState: StateFlow<SyncState>

    /**
     * Observability beyond the single [syncState] enum — pending/failed/conflict
     * counts, when the last run finished, and its first error, if any.
     *
     * Backed by [io.github.prathamesh2640.sync.core.store.LocalSyncStore.counts]
     * (all zero without a store); see [SyncStats] for exactly when
     * each field updates. Hot and conflated, like [syncState].
     */
    public val stats: StateFlow<SyncStats>

    /**
     * Run a sync now and suspend until it completes.
     *
     * A run pulls first. If that fails, nothing is pushed or deleted remotely and the
     * run returns [SyncResult.Failure]; local changes stay queued for the next run. See
     * [SyncEngineConfig.pushOnPullFailure] to change that.
     *
     * Safe to call from any dispatcher. Does not throw — every outcome is
     * returned as a [SyncResult]. Calling this on a closed engine returns
     * [SyncResult.Failure].
     *
     * @return the outcome of the run.
     */
    public suspend fun triggerSync(): SyncResult

    /**
     * Settle an unresolved conflict with [entity], the version the host or user chose.
     *
     * For an entity reported as [SyncError.ConflictUnresolvable]. Calling
     * [LocalSyncStore.enqueue] is not enough there: the remote version is still unseen as
     * far as the engine knows, so the next run reports the same conflict again. This
     * persists [entity], queues it, and records the remote version that caused the conflict
     * as seen, so that the next [triggerSync] pushes [entity] over it. If the remote has
     * changed again by then, that is a new conflict.
     *
     * Build [entity] from the current remote version, and give it a new
     * [SyncableEntity.lastModified]. It must have the type this engine syncs.
     *
     * Conflicts are remembered in memory only. After a process restart, run [triggerSync]
     * once before resolving, and push the resolution before the process ends, or the
     * conflict is reported again. Suspends while a run is in progress, so do not call it
     * from an adapter or a store.
     *
     * The default implementation only reports failure, so that other implementations of this
     * interface (test fakes, for example) keep compiling.
     *
     * @param entity the resolved version, with the id of the entity in conflict.
     * @return [SyncResult.Success] with a `conflictCount` of 1 once [entity] is queued, or
     *   [SyncResult.Failure] with nothing written: [SyncError.ConflictUnresolvable] if this
     *   engine knows of no conflict for that id or the local row was deleted or edited
     *   during the call, [SyncError.StorageError] if the store failed, the type is wrong or
     *   the engine is closed.
     */
    public suspend fun resolveConflict(entity: SyncableEntity): SyncResult =
        SyncResult.Failure(SyncError.StorageError(UnsupportedOperationException("resolveConflict is not implemented")))

    /**
     * Cancel the engine's coroutine scope and release its resources.
     *
     * Idempotent — calling it more than once has no additional effect. After
     * close, [triggerSync] returns [SyncResult.Failure] and [syncState] stops
     * emitting new values.
     */
    override fun close()

    public companion object {

        /**
         * Create a ready-to-use [SyncEngine].
         *
         * The engine is constructed from its collaborators directly — it takes
         * **no Android `Context`**, which keeps `:sync-core` framework-free and
         * fully JVM-testable (see ADL-006). Host apps that use Room/WorkManager
         * wire those in through the `adapter` and `store`; this module never touches
         * `android.*`.
         *
         * Construction is cheap and does no I/O — nothing is synced until the
         * first call to [triggerSync].
         *
         * ```kotlin
         * val engine = SyncEngine.create(
         *     adapter = myNetworkAdapter,
         *     config = SyncEngineConfig { batchSize = 100 },
         *     store = myRoomSyncAdapter,
         *     resolver = ConflictResolver { local, remote ->  // optional: two-way sync
         *         if (local.lastModified >= remote.lastModified) local else remote
         *     },
         * )
         * engine.use {
         *     val result = it.triggerSync()
         * }
         * ```
         *
         * @param adapter the host app's [SyncNetworkAdapter]; the engine calls it
         *   to move entities across the network and never talks to the network
         *   directly.
         * @param config tuning parameters. Defaults to [SyncEngineConfig] with
         *   every option at its default.
         * @param store the durable [LocalSyncStore] (e.g. `RoomSyncAdapter` from
         *   `:sync-storage-room`) holding the entities to sync. **Always pass one.** The
         *   parameter is nullable only for source compatibility: local changes are
         *   queued through the store, so an engine without one has nothing to sync and
         *   [triggerSync] does nothing.
         * @param resolver optional [ConflictResolver] applied during the pull phase
         *   when a locally-pending entity also changed on the remote. Requires
         *   [store] (there is nothing to pull into without one). When omitted, a
         *   detected conflict leaves the entity in [SyncState.CONFLICT] and is
         *   reported as [SyncError.ConflictUnresolvable]; settle it with [resolveConflict].
         * @return a new engine. Remember to [close] it (or use `use { }`) to
         *   release its coroutine scope.
         */
        @JvmStatic
        @JvmOverloads
        public fun <T : SyncableEntity> create(
            adapter: SyncNetworkAdapter<T>,
            config: SyncEngineConfig = SyncEngineConfig {},
            store: LocalSyncStore<T>? = null,
            resolver: ConflictResolver<T>? = null,
        ): SyncEngine = SyncEngineImpl(adapter = adapter, config = config, store = store, resolver = resolver)
    }
}
