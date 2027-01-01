package io.github.prathamesh2640.sync.core.internal

import io.github.prathamesh2640.sync.core.adapter.ConflictResolver
import io.github.prathamesh2640.sync.core.adapter.NetworkResult
import io.github.prathamesh2640.sync.core.adapter.SyncNetworkAdapter
import io.github.prathamesh2640.sync.core.engine.LogLevel
import io.github.prathamesh2640.sync.core.engine.SyncEngine
import io.github.prathamesh2640.sync.core.engine.SyncEngineConfig
import io.github.prathamesh2640.sync.core.model.SyncCounts
import io.github.prathamesh2640.sync.core.model.SyncMetadata
import io.github.prathamesh2640.sync.core.model.SyncState
import io.github.prathamesh2640.sync.core.model.SyncStats
import io.github.prathamesh2640.sync.core.model.SyncableEntity
import io.github.prathamesh2640.sync.core.result.SyncError
import io.github.prathamesh2640.sync.core.result.SyncResult
import io.github.prathamesh2640.sync.core.store.LocalSyncStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Default [SyncEngine] implementation.
 *
 * Deliberately `internal`: host apps depend only on the [SyncEngine] interface,
 * obtained from [SyncEngine.create]. This class is free to change without
 * breaking consumers.
 *
 * ### What a run does
 * On [triggerSync] the engine, in order:
 * 1. **Pulls** remote changes (storage-backed engines only). It calls
 *    [SyncNetworkAdapter.pull] since the last watermark and reconciles each remote
 *    entity with local state (see [reconcile]). A brand-new or non-dirty remote
 *    entity is applied and marked `SYNCED`; when a locally-pending entity also
 *    changed remotely the [ConflictResolver] picks the winner, which is persisted
 *    `PENDING` so the push phase sends it back so both sides converge; a conflict
 *    with no resolver leaves the entity `CONFLICT`. If the pull itself fails, steps 2
 *    and 3 are skipped unless [SyncEngineConfig.pushOnPullFailure] is set: local
 *    changes sent without it could overwrite remote ones.
 * 2. **Pushes** the next batch (see [nextBatch]), read fresh from the
 *    [LocalSyncStore] when one is configured and from the in-memory [SyncQueue]
 *    otherwise. Each entity goes through the injected [SyncNetworkAdapter], at
 *    most [SyncEngineConfig.maxConcurrentPushes] at a time. Items are pushed
 *    inside a [supervisorScope] so one item's failure never cancels its siblings
 *    (F-08); a failed item is written back as `FAILED` and retried on subsequent
 *    runs. More than [SyncEngineConfig.maxRetries] consecutive failures leave it
 *    `FAILED` until it is edited or a new engine instance starts; transient
 *    failures (see [isTransient]) do not count.
 * 3. **Confirms deletions** (storage-backed engines only). A tombstone is never
 *    pushed as content — it is confirmed directly against
 *    [SyncNetworkAdapter.delete] and hard-deleted locally once the remote
 *    confirms it. A confirmation the server refuses is left `FAILED` so the purge
 *    step below can eventually reclaim it; after any other failure it stays
 *    `PENDING`, which the purge never touches. Either way the error is reported.
 * 4. **Purges** expired tombstones once per run (SEC-10 / GDPR).
 *
 * Without a [store] steps 1, 3 and 4 are skipped, and only the internal [enqueue] can
 * supply entities. That mode serves the tests; hosts always need a store.
 *
 * ### Concurrency & lifecycle guarantees
 * - **Single in-flight run** (SEC-11): [triggerSync] is guarded by [syncMutex];
 *   a call made while a run is already in progress is a no-op returning
 *   `Success(0, 0)` rather than starting a second concurrent run.
 * - **No leaks** (SEC-04): all work runs on [engineScope], which [close] cancels.
 * - **Never throws across the boundary** (SEC-12): every outcome — including a
 *   misbehaving adapter/store/resolver that throws, or the engine being closed
 *   mid-run — is returned as a [SyncResult].
 *
 * @param adapter moves entities across the network.
 * @param config engine tuning (batch size, retention, etc.).
 * @param dispatcher the dispatcher the engine's scope runs on. Injectable so
 *   tests can supply a deterministic test dispatcher; defaults to
 *   [Dispatchers.Default].
 * @param queue the pending-entity queue. Injectable for tests; defaults to a
 *   fresh in-memory [SyncQueue].
 * @param stateMachine the guarded state holder. Injectable for tests; defaults
 *   to a fresh machine starting at [SyncState.PENDING].
 * @param store optional durable local store. When non-null the engine seeds its
 *   queue from it, writes outcomes back, and performs the pull/delete/purge
 *   phases; when null (the default) the engine is push-only. Declared before
 *   [resolver] so existing positional constructions stay source-compatible.
 * @param resolver optional conflict-resolution strategy for the pull phase.
 * @param clock supplies "now" in epoch ms for [SyncStats.lastSyncTimestamp]; injectable for
 *   deterministic tests. Defaults to [System.currentTimeMillis].
 */
internal class SyncEngineImpl<T : SyncableEntity>(
    private val adapter: SyncNetworkAdapter<T>,
    private val config: SyncEngineConfig,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val queue: SyncQueue<T> = SyncQueue(),
    private val stateMachine: SyncStateMachine = SyncStateMachine(),
    private val store: LocalSyncStore<T>? = null,
    private val resolver: ConflictResolver<T>? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) : SyncEngine {

    private val engineScope = CoroutineScope(SupervisorJob() + dispatcher)

    /** Guards against concurrent runs — held for the whole duration of a run. */
    private val syncMutex = Mutex()

    /**
     * Caps how many pushes are in flight at once within a batch. Without this, a
     * large [SyncEngineConfig.batchSize] would fan out one concurrent network call
     * per entity — a thundering herd against the host's own backend and a socket/
     * thread-exhaustion risk on the device.
     */
    private val pushSemaphore = Semaphore(config.maxConcurrentPushes)

    /**
     * Ids awaiting a retry, mapped to how many counted failures each has had since
     * its last success. Only touched while [syncMutex] is held, so it needs no
     * further synchronisation. An id whose count exceeds
     * [SyncEngineConfig.maxRetries] is dropped, which leaves the entity `FAILED`.
     * Connectivity failures keep the id here without raising its count.
     *
     * Only ids are kept, never entities: the content is re-read from [store] on each
     * attempt, so an entity edited, deleted or put in conflict since is never pushed
     * from a stale copy. Insertion order is retry order.
     *
     * In-memory by design. [failedRequeued] is what recovers `FAILED` entities after
     * a process restart, with a fresh retry budget.
     */
    private val retryCounts = LinkedHashMap<String, Int>()

    /**
     * Counted failures per tombstone id, under the same rule as [retryCounts]. Past
     * [SyncEngineConfig.maxRetries] the deletion is not sent again by this instance, so
     * one that can never succeed neither blocks newer ones nor fails every later run.
     */
    private val deleteAttempts = HashMap<String, Int>()

    /** Whether this instance has already returned earlier `FAILED` entities to `PENDING`. */
    private var failedRequeued = false

    /**
     * Versions this instance has sent per id: the last accepted one plus any later
     * attempt whose outcome is unknown. A pull returning one of them is the server
     * echoing our own write, not a remote change.
     *
     * ponytail: in-memory, so an echo arriving after a process restart still looks like
     * a conflict; persisting it needs a new column in the host's metadata table.
     */
    private val pushedVersions = HashMap<String, Set<Version>>()

    /** The last version reconciled by a pull per id, so a re-delivery is recognised. */
    private val pulledVersions = HashMap<String, Version>()

    /** The remote version behind each unresolved conflict, until [resolveConflict] or a later pull settles it. */
    private val conflictingVersions = HashMap<String, Version>()

    private val closed = AtomicBoolean(false)

    /**
     * Epoch-ms watermark of the last successful pull. Seeded once from
     * [LocalSyncStore.getWatermark] on the first [pullPhase] (see [watermarkLoaded]);
     * without a store, or with a store that doesn't override [LocalSyncStore.getWatermark],
     * it starts at 0 and stays in-memory only, so a fresh process re-pulls everything —
     * safe either way because [LocalSyncStore.upsert] is idempotent (keyed on id).
     */
    private val pullSince = AtomicLong(0L)

    /** Guards the one-time [LocalSyncStore.getWatermark] seed in [pullPhase]. */
    private val watermarkLoaded = AtomicBoolean(false)

    private val _stats = MutableStateFlow(SyncStats.INITIAL)

    override val syncState: StateFlow<SyncState> get() = stateMachine.state
    override val stats: StateFlow<SyncStats> get() = _stats

    init {
        // Best-effort initial counts so a freshly-constructed engine over a store
        // with pre-existing pending/failed/conflict work doesn't report all-zero
        // stats until the first triggerSync() happens. lastSyncTimestamp/lastError
        // stay null here — they only mean something once a run actually finishes.
        if (store != null) {
            engineScope.launch {
                // Best-effort really does mean best-effort: this runs in a root
                // coroutine, so an escaping throwable would reach Android's default
                // uncaught-exception handler and take the host process down at
                // engine-construction time — typically app startup. A store that
                // cannot answer here (missing metadata table, corrupt or locked
                // database) must leave stats at zero, not crash the host; the next
                // triggerSync surfaces the real problem as a SyncResult.
                val counts = try {
                    store.counts()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (throwable: Throwable) {
                    log(LogLevel.WARN) { "initial counts unavailable: ${throwable::class.simpleName}" }
                    return@launch
                }
                _stats.update { it.copy(pending = counts.pending, failed = counts.failed, conflict = counts.conflict) }
            }
        }
    }

    /**
     * Enqueue an entity for the next run. Internal seam used by tests to seed the
     * queue without a [LocalSyncStore]. Not part of the public API.
     */
    internal suspend fun enqueue(entity: T) {
        queue.enqueue(entity)
    }

    override suspend fun triggerSync(): SyncResult {
        if (closed.get()) return closedFailure()

        // SEC-11: only one run at a time. A second concurrent call is a no-op,
        // not a second sync. tryLock never suspends, so this stays cheap.
        if (!syncMutex.tryLock()) return SyncResult.Success(syncedCount = 0, conflictCount = 0)

        // The run belongs to the engine's scope (so close() can cancel it) and holds the
        // lock until it has really ended, including when it is cancelled before starting.
        val run = engineScope.async { runGuarded() }
        run.invokeOnCompletion { syncMutex.unlock() }
        return try {
            run.await()
        } catch (cancellation: CancellationException) {
            // If we were closed, the cancellation is expected — report a clean
            // failure instead of crashing the caller. Otherwise the *caller's*
            // coroutine was cancelled: honour structured concurrency and rethrow.
            if (closed.get()) {
                closedFailure()
            } else {
                run.cancel() // the caller gave up: stop the run too, or a hung call keeps the lock
                throw cancellation
            }
        }
    }

    override suspend fun resolveConflict(entity: SyncableEntity): SyncResult {
        if (closed.get()) return closedFailure()
        return try {
            syncMutex.withLock { settleConflict(entity) }
        } catch (throwable: Throwable) {
            currentCoroutineContext().ensureActive() // the caller was cancelled: rethrow that
            SyncResult.Failure(SyncError.StorageError(throwable))
        }
    }

    /** Only called with [syncMutex] held, which guards the version maps. */
    private suspend fun settleConflict(entity: SyncableEntity): SyncResult {
        val unresolved = SyncResult.Failure(SyncError.ConflictUnresolvable(entity.id))
        val remoteVersion = conflictingVersions[entity.id] ?: return unresolved
        val local = store?.getByIds(listOf(entity.id))?.get(entity.id) ?: return unresolved
        // SyncEngine is not generic, so the type can only be checked here.
        require(entity.javaClass == local.javaClass) {
            "expected ${local.javaClass.simpleName}, was ${entity.javaClass.simpleName}"
        }
        @Suppress("UNCHECKED_CAST")
        if (!store.applyIfUnchanged(entity as T, SyncState.PENDING, local.lastModified)) return unresolved
        conflictingVersions.remove(entity.id)
        pulledVersions[entity.id] = remoteVersion
        return SyncResult.Success(syncedCount = 0, conflictCount = 1)
    }

    /**
     * SEC-12: the store/adapter contracts forbid throwing, but defend the boundary — a
     * misbehaving collaborator must not crash the host app. The machine is settled
     * first, or `syncState` would report `SYNCING` until some later run finishes.
     */
    private suspend fun runGuarded(): SyncResult =
        try {
            runOnce()
        } catch (throwable: Throwable) {
            stateMachine.transitionTo(SyncState.FAILED)
            currentCoroutineContext().ensureActive() // closed: propagate the cancellation
            SyncResult.Failure(SyncError.StorageError(throwable))
        }

    override fun close() {
        // Idempotent: only the first close cancels the scope (SEC-04).
        if (closed.getAndSet(true)) return
        engineScope.cancel()
    }

    private suspend fun runOnce(): SyncResult {
        log(LogLevel.DEBUG) { "sync run starting (store=${store != null})" }
        moveToSyncing()

        if (store != null && !failedRequeued) {
            store.requeueFailed()
            failedRequeued = true
        }

        // Pull first so conflicts are detected while the local copy is still
        // PENDING; resolved winners are re-queued PENDING and pushed below.
        val pull = if (store != null) pullPhase() else PullOutcome.EMPTY
        // Without a pull, another device's change to the same entity would go unseen and be
        // overwritten, so local changes wait for the next run.
        val send = !pull.failed || config.pushOnPullFailure
        if (!send) log(LogLevel.INFO) { "pull failed: push and delete skipped" }
        val push = if (send) pushPhase() else PushOutcome(syncedCount = 0, errors = emptyList())
        var deleteErrors = emptyList<SyncError>()
        if (store != null) {
            if (send) deleteErrors = confirmDeletions(store)
            store.purgeExpiredTombstones(config.tombstoneRetentionDays)
        }

        // Conflicts go last: a Failure carries only errors.first(), and a scheduler does not
        // retry a conflict, so one listed first would hide a failure worth retrying.
        val errors = (push.errors + pull.errors + deleteErrors).sortedBy { it is SyncError.ConflictUnresolvable }
        val syncedCount = push.syncedCount + pull.downloadedCount

        return finish(errors = errors, syncedCount = syncedCount, conflictCount = pull.conflictCount)
    }

    // --- Push phase -----------------------------------------------------------

    private class PushOutcome(val syncedCount: Int, val errors: List<SyncError>)

    /**
     * The entities this run pushes, at most [SyncEngineConfig.batchSize].
     *
     * With a [store], new work comes first and retries fill what is left, so entities
     * that keep failing cannot hold up the rest of the backlog.
     */
    private suspend fun nextBatch(): List<T> {
        val store = this.store ?: return queue.drainBatch(config.batchSize)

        val pending = store.getPending(config.batchSize)
        // Pending again means edited or restored: an earlier deletion's failures no longer count.
        pending.forEach { deleteAttempts.remove(it.id) }
        val room = config.batchSize - pending.size
        if (room <= 0 || retryCounts.isEmpty()) return pending

        val metas = store.getMetadataByIds(retryCounts.keys.toList())
        // Synced, deleted or conflicted since it failed: no longer ours to retry.
        retryCounts.keys.retainAll { id ->
            val meta = metas[id]
            meta != null && !meta.isDeleted && (meta.syncState == SyncState.FAILED || meta.syncState == SyncState.PENDING)
        }
        val retryIds = retryCounts.keys.filter { metas[it]?.syncState == SyncState.FAILED }.take(room)
        if (retryIds.isEmpty()) return pending
        val retries = store.getByIds(retryIds)
        // The host removed the row itself: nothing to send, and it must not keep a retry slot.
        retryCounts.keys.removeAll(retryIds.filterNot { it in retries }.toSet())
        return pending + retries.values
    }

    private suspend fun pushPhase(): PushOutcome {
        val batch = nextBatch()
        if (batch.isEmpty()) return PushOutcome(syncedCount = 0, errors = emptyList())

        // Recorded before sending: a push whose response is lost may still have landed.
        for (entity in batch) {
            pushedVersions[entity.id] = pushedVersions[entity.id].orEmpty() + entity.version()
        }

        // Push each item concurrently, capped at config.maxConcurrentPushes in flight.
        // supervisorScope means one failing child does not cancel the others;
        // pushOne never throws, so awaitAll() only ever unwraps a real
        // CancellationException (engine closed / caller cancelled), which
        // triggerSync handles.
        val outcomes: List<Pair<T, NetworkResult<Unit>>> = supervisorScope {
            batch.map { entity -> async { entity to pushSemaphore.withPermit { pushOne(entity) } } }.awaitAll()
        }

        val failures = outcomes.filter { it.second !is NetworkResult.Success }
        val successes = outcomes.filter { it.second is NetworkResult.Success }

        // A success clears any accumulated retry count for that id.
        successes.forEach { (entity, _) ->
            retryCounts.remove(entity.id)
            pushedVersions[entity.id] = setOf(entity.version())
        }

        // Retry failed items on the next run — unless the server has now refused
        // them more than maxRetries times in a row. Being offline, an outage or a 401
        // says nothing about the entity, so those do not count (see isTransient).
        val exhausted = HashSet<String>()
        failures.forEach { (entity, result) ->
            // remove + put moves the id to the back of the retry order.
            val attempts = (retryCounts.remove(entity.id) ?: 0) + if (result.isTransient()) 0 else 1
            if (attempts <= config.maxRetries) {
                retryCounts[entity.id] = attempts
                if (store == null) queue.enqueue(entity)
            } else {
                exhausted += entity.id // give up; a future edit starts fresh
            }
        }
        if (exhausted.isNotEmpty()) {
            log(LogLevel.WARN) { "giving up after ${config.maxRetries} retries: ${exhausted.size} entit${if (exhausted.size == 1) "y" else "ies"}" }
        }

        // Persist each entity's outcome to the durable store: SYNCED for accepted
        // items, FAILED for the rest — unless it was edited meanwhile, in which case
        // it stays PENDING. No-op without a store.
        store?.let { s ->
            val failedIds = failures.mapTo(HashSet(failures.size)) { it.first.id }
            for ((entity, _) in outcomes) {
                if (entity.id in failedIds) {
                    s.markFailedIfUnchanged(entity.id, entity.lastModified)
                } else {
                    s.markSyncedIfUnchanged(entity.id, entity.lastModified)
                }
            }
        }

        return PushOutcome(
            syncedCount = outcomes.size - failures.size,
            errors = failures.map { it.second.toSyncError() },
        )
    }

    private suspend fun pushOne(entity: T): NetworkResult<Unit> = callAdapter { adapter.push(listOf(entity)) }

    /**
     * Run one adapter call. The contract forbids throwing, but defend the boundary.
     * Real cancellation propagates; a [CancellationException] raised while this
     * coroutine is still active came from inside the adapter (typically its own
     * `withTimeout`) and is an ordinary failure of that call.
     */
    private suspend fun <R> callAdapter(call: suspend () -> NetworkResult<R>): NetworkResult<R> =
        try {
            call()
        } catch (throwable: Throwable) {
            currentCoroutineContext().ensureActive()
            if (throwable is TimeoutCancellationException) NetworkResult.NetworkError(throwable)
            else NetworkResult.UnknownError(throwable)
        }

    // --- Pull phase -----------------------------------------------------------

    private class PullOutcome(
        val downloadedCount: Int,
        val conflictCount: Int,
        val errors: List<SyncError>,
        /** The remote could not be read at all, as opposed to read with unresolved conflicts. */
        val failed: Boolean = false,
    ) {
        companion object {
            val EMPTY = PullOutcome(downloadedCount = 0, conflictCount = 0, errors = emptyList())
        }
    }

    /**
     * Pull remote changes since the watermark and reconcile them into [store]
     * (guaranteed non-null by the caller).
     *
     * Downloaded entities (no local conflict) are persisted `SYNCED` and counted
     * as downloaded. Conflict winners are persisted `PENDING` so the following
     * push phase sends them back, converging both sides; they are counted via
     * [PullOutcome.conflictCount] and will be tallied as synced once pushed.
     */
    private suspend fun pullPhase(): PullOutcome {
        val store = this.store ?: return PullOutcome.EMPTY

        if (watermarkLoaded.compareAndSet(false, true)) {
            pullSince.set(store.getWatermark())
        }

        val since = pullSince.get()
        val remote = when (val result = callAdapter { adapter.pull(since) }) {
            is NetworkResult.Success -> result.data
            else -> return PullOutcome(
                downloadedCount = 0,
                conflictCount = 0,
                errors = listOf(result.toSyncError()),
                failed = true,
            )
        }
        if (remote.isEmpty()) return PullOutcome.EMPTY

        var downloaded = 0
        var resolved = 0
        val conflictErrors = ArrayList<SyncError>()
        var maxSeen = pullSince.get()
        // Lowest lastModified among this batch's Unresolvable/Skip entities, if
        // any. maxSeen must never reach or pass it: `pull(since)` only returns
        // entities strictly newer than `since`, so parking the watermark one
        // below this ceiling is what guarantees the stuck entity — and anything
        // else at/after it that a later batch might reorder in — is requested
        // again on the next pull instead of being silently skipped forever.
        // ponytail: this guarantee has one unavoidable hole — a stuck entity at
        // lastModified <= 0 would need a negative `since` to stay strictly below
        // it, and `since` is floored at 0 below (never sent negative to the
        // adapter). Real event timestamps are never <= 0, so this only bites
        // contrived/test data; if a host ever legitimately uses lastModified <= 0
        // (e.g. a logical clock starting at 0), it needs a different watermark
        // scheme.
        var watermarkCeiling = Long.MAX_VALUE

        val ids = remote.map { it.id }
        val localEntities = store.getByIds(ids)
        val localMetas = store.getMetadataByIds(ids)

        for (entity in remote) {
            when (val decision = settle(store, entity, localEntities[entity.id], localMetas[entity.id])) {
                is Reconciliation.Unresolvable -> {
                    store.markSyncState(entity.id, SyncState.CONFLICT)
                    conflictingVersions[entity.id] = entity.version()
                    conflictErrors += SyncError.ConflictUnresolvable(entity.id)
                    watermarkCeiling = minOf(watermarkCeiling, entity.lastModified)
                }
                Reconciliation.Skip -> watermarkCeiling = minOf(watermarkCeiling, entity.lastModified)
                else -> {
                    if (decision is Reconciliation.Apply) downloaded++
                    if (decision is Reconciliation.Resolved) resolved++
                    pulledVersions[entity.id] = entity.version()
                    conflictingVersions.remove(entity.id)
                    maxSeen = maxOf(maxSeen, plausibleWatermark(entity.lastModified))
                }
            }
        }
        if (watermarkCeiling != Long.MAX_VALUE) {
            maxSeen = minOf(maxSeen, watermarkCeiling - 1).coerceAtLeast(0)
        }

        pullSince.set(maxSeen)
        store.setWatermark(maxSeen)
        return PullOutcome(downloadedCount = downloaded, conflictCount = resolved, errors = conflictErrors)
    }

    /**
     * Reconcile [remote] and write the result, unless the host changed the row after it
     * was read. Then the decision was made on stale data, so read again and decide again.
     */
    private suspend fun settle(store: LocalSyncStore<T>, remote: T, readEntity: T?, readMeta: SyncMetadata?): Reconciliation<T> {
        var local = readEntity
        var meta = readMeta
        repeat(MAX_APPLY_ATTEMPTS) {
            val decision = reconcile(local, meta, remote)
            val written = when (decision) {
                is Reconciliation.Apply -> store.applyIfUnchanged(decision.winner, SyncState.SYNCED, local?.lastModified)
                is Reconciliation.Resolved -> store.applyIfUnchanged(decision.winner, SyncState.PENDING, local?.lastModified)
                else -> true
            }
            if (written) return decision
            local = store.getByIds(listOf(remote.id))[remote.id]
            meta = store.getMetadataByIds(listOf(remote.id))[remote.id]
        }
        return Reconciliation.Skip // edited faster than we can settle it: the next pull asks again
    }

    /**
     * Caps a remote entity's `lastModified` at "now" before it's allowed to move
     * the pull watermark. Without this, one entity with an implausible future
     * timestamp (attacker-tampered or clock-skewed server, per the same threat
     * [ConflictResolver] warns implementors about) would pin [pullSince] past
     * real time and starve every later pull for the life of the process. The
     * entity itself is still applied normally — only the watermark bookkeeping
     * is clamped.
     */
    private fun plausibleWatermark(lastModified: Long): Long = minOf(lastModified, clock())

    /**
     * Decide what to do with a single remote entity given its local counterpart.
     *
     * Conflict rule (generic, content-agnostic): a local row is "clean" only when
     * its [SyncMetadata.syncState] is [SyncState.SYNCED]; any other state
     * (PENDING/FAILED/CONFLICT) means it holds local changes the server has not
     * accepted. A remote change for a dirty local row is a genuine conflict,
     * resolved by the [resolver] if one is set — unless the "change" is a version this
     * device already sent or reconciled, or is identical to the local copy, neither of
     * which is a change at all. A clean local row (or none at all,
     * or one with no sync history yet) lets the remote copy win.
     */
    private fun reconcile(local: T?, localMeta: SyncMetadata?, remote: T): Reconciliation<T> = when {
        local == null || localMeta == null -> Reconciliation.Apply(remote)
        // A local, unconfirmed deletion wins until the server confirms it.
        localMeta.isDeleted -> Reconciliation.Skip
        // Clean local row → remote is authoritative.
        localMeta.syncState == SyncState.SYNCED -> Reconciliation.Apply(remote)
        // Dirty, but both sides already hold the same content (e.g. the push landed and
        // only its response was lost) → converged.
        // lastModified is checked too because a host's equals() may compare only the id.
        local.lastModified == remote.lastModified && local == remote -> Reconciliation.Apply(remote)
        // The version the local edit was made on top of → nothing new to reconcile.
        localMeta.syncState != SyncState.CONFLICT && isKnownVersion(remote) -> Reconciliation.AlreadyKnown
        // Dirty local row + remote change → conflict.
        else -> resolveConflict(local, remote)
    }

    private fun isKnownVersion(remote: T): Boolean =
        remote.version().let { it == pulledVersions[remote.id] || pushedVersions[remote.id]?.contains(it) == true }

    /**
     * Identifies one version of an entity. The content hash is needed because another
     * device's merge can carry new content under a timestamp this device already knows.
     */
    private data class Version(val lastModified: Long, val contentHash: Int)

    private fun T.version() = Version(lastModified, hashCode())

    private fun resolveConflict(local: T, remote: T): Reconciliation<T> {
        val resolver = this.resolver ?: return Reconciliation.Unresolvable
        return try {
            Reconciliation.Resolved(resolver.resolve(local, remote))
        } catch (throwable: Throwable) {
            // A resolver that throws or declines is treated as unresolvable — the
            // entity is flagged for manual handling rather than crashing the run.
            Reconciliation.Unresolvable
        }
    }

    private sealed interface Reconciliation<out T> {
        /** Apply [winner] as the authoritative version (no conflict). */
        data class Apply<out T>(val winner: T) : Reconciliation<T>
        /** A conflict the resolver settled; [winner] is the reconciled version. */
        data class Resolved<out T>(val winner: T) : Reconciliation<T>
        /** A conflict with no resolver (or the resolver failed). */
        data object Unresolvable : Reconciliation<Nothing>
        /** A version this device already sent or reconciled; the local edit on top of it stands. */
        data object AlreadyKnown : Reconciliation<Nothing>
        /** Leave local state untouched (e.g. a pending local deletion). */
        data object Skip : Reconciliation<Nothing>
    }

    // --- Delete-confirmation phase -------------------------------------------

    /**
     * Confirm and finalise deletions. A tombstone is never pushed as content — it is
     * confirmed directly against [SyncNetworkAdapter.delete] and hard-deleted locally
     * once the remote confirms it, capped at [SyncEngineConfig.batchSize] per run so a
     * large offline-deletion backlog doesn't load every tombstone into memory and issue
     * one oversized request at once (remaining tombstones drain on later runs).
     *
     * If the server rejects the batch, each id is tried alone so that one bad id
     * cannot block the others. An id that keeps failing is given up on, see
     * [deleteAttempts].
     *
     * @return one error per deletion that was not confirmed.
     */
    private suspend fun confirmDeletions(store: LocalSyncStore<T>): List<SyncError> {
        val gaveUp = deleteAttempts.filterValues { it > config.maxRetries }.keys
        val ids = store.getTombstones(config.batchSize + gaveUp.size)
            .map { it.id }
            .filterNot { it in gaveUp }
            .take(config.batchSize)
        if (ids.isEmpty()) return emptyList()

        val batchResult = callAdapter { adapter.delete(ids) }
        val results: List<Pair<String, NetworkResult<Unit>>> =
            if (ids.size > 1 && batchResult is NetworkResult.HttpError && !batchResult.isTransient()) {
                supervisorScope {
                    ids.map { id ->
                        async { id to pushSemaphore.withPermit { callAdapter { adapter.delete(listOf(id)) } } }
                    }.awaitAll()
                }
            } else {
                ids.map { it to batchResult }
            }

        // The host may have restored an entity (enqueue) while the call was in flight;
        // it is live again, so neither drop it nor overwrite its PENDING state.
        val metas = store.getMetadataByIds(ids)
        val stillDeleted = results.filter { (id, _) -> metas[id]?.isDeleted != false }

        val confirmed = stillDeleted.filter { it.second is NetworkResult.Success }.map { it.first }
        if (confirmed.isNotEmpty()) {
            store.hardDelete(confirmed)
            pushedVersions.keys.removeAll(confirmed.toSet())
            pulledVersions.keys.removeAll(confirmed.toSet())
            conflictingVersions.keys.removeAll(confirmed.toSet())
        }
        for ((id, result) in stillDeleted) {
            if (result is NetworkResult.Success) {
                deleteAttempts.remove(id)
                continue
            }
            if (!result.isTransient()) deleteAttempts[id] = (deleteAttempts[id] ?: 0) + 1
            // FAILED lets purgeExpiredTombstones reclaim a tombstone the server will never
            // confirm. Only a real refusal qualifies: after an outage or a login problem
            // the server still holds the record, so the tombstone must outlive it.
            store.markSyncState(id, if (result.isRefusal()) SyncState.FAILED else SyncState.PENDING)
        }
        return results.filter { it.second !is NetworkResult.Success }.map { it.second.toSyncError() }
    }

    /** A failure that says nothing about what was sent: it may well succeed unchanged later. */
    private fun NetworkResult<*>.isTransient(): Boolean =
        this is NetworkResult.NetworkError || (this is NetworkResult.HttpError && code in TRANSIENT_HTTP_CODES)

    /**
     * A 4xx rejecting this request for good. 403 is ambiguous (forbidden, or an expired
     * login on some servers): it uses up retries, but never lets a deletion be purged.
     */
    private fun NetworkResult<*>.isRefusal(): Boolean =
        this is NetworkResult.HttpError && code in 400..499 && code != 403 && !isTransient()

    // --- Result & state -------------------------------------------------------

    private suspend fun finish(errors: List<SyncError>, syncedCount: Int, conflictCount: Int): SyncResult {
        errors.forEach { log(LogLevel.ERROR) { "sync error: ${describe(it)}" } }
        val result = when {
            errors.isEmpty() -> {
                stateMachine.transitionTo(SyncState.SYNCED)
                log(LogLevel.INFO) { "sync finished: synced=$syncedCount conflicts=$conflictCount" }
                SyncResult.Success(syncedCount = syncedCount, conflictCount = conflictCount)
            }

            // Failures are all conflicts (nothing else went wrong) → CONFLICT,
            // which the host can surface distinctly from a transport/HTTP failure.
            errors.all { it is SyncError.ConflictUnresolvable } -> {
                stateMachine.transitionTo(SyncState.CONFLICT)
                log(LogLevel.INFO) { "sync finished: synced=$syncedCount conflicts=$conflictCount (unresolved conflicts present)" }
                if (syncedCount == 0) SyncResult.Failure(errors.first())
                else SyncResult.PartialFailure(syncedCount, errors.size, errors)
            }

            syncedCount == 0 -> {
                stateMachine.transitionTo(SyncState.FAILED)
                log(LogLevel.INFO) { "sync finished: synced=0 failed=${errors.size}" }
                SyncResult.Failure(errors.first())
            }

            else -> {
                stateMachine.transitionTo(SyncState.FAILED)
                log(LogLevel.INFO) { "sync finished: synced=$syncedCount failed=${errors.size}" }
                SyncResult.PartialFailure(syncedCount = syncedCount, failedCount = errors.size, errors = errors)
            }
        }
        updateStats(result)
        return result
    }

    private suspend fun updateStats(result: SyncResult) {
        val counts = store?.counts() ?: SyncCounts.ZERO
        _stats.value = SyncStats(
            pending = counts.pending,
            failed = counts.failed,
            conflict = counts.conflict,
            lastSyncTimestamp = clock(),
            lastError = when (result) {
                is SyncResult.Success -> null
                is SyncResult.PartialFailure -> result.errors.firstOrNull()
                is SyncResult.Failure -> result.error
            },
        )
    }

    /**
     * Normalise the state to [SyncState.SYNCING] using only legal transitions:
     * a terminal state (SYNCED/FAILED/CONFLICT) first returns to PENDING, then
     * PENDING advances to SYNCING. Because [syncMutex] serialises runs, the
     * machine is never already in SYNCING when this is called.
     */
    private suspend fun moveToSyncing() {
        when (stateMachine.current) {
            SyncState.SYNCED, SyncState.FAILED, SyncState.CONFLICT ->
                stateMachine.transitionTo(SyncState.PENDING)
            else -> Unit
        }
        if (stateMachine.current == SyncState.PENDING) {
            stateMachine.transitionTo(SyncState.SYNCING)
        }
    }

    private fun closedFailure(): SyncResult =
        SyncResult.Failure(SyncError.StorageError(IllegalStateException("SyncEngine has been closed")))

    // --- Diagnostics (SEC-06) --------------------------------------------------

    /**
     * Emit a diagnostic line iff [config]'s configured [LogLevel] is at least as
     * verbose as [level]. Never called with entity content, server response
     * bodies, or auth material — only sync-job identifiers (UUIDs), state names,
     * and error codes/types, per SEC-06. [message] is lazy so nothing is built
     * when logging is disabled (the default, [LogLevel.NONE]).
     */
    private inline fun log(level: LogLevel, message: () -> String) {
        if (level != LogLevel.NONE && config.logLevel.ordinal >= level.ordinal) {
            println("[SyncEngine] $level: ${message()}")
        }
    }

    /** A safe, non-PII description of [error] — codes/types/ids only, never a raw message or cause. */
    private fun describe(error: SyncError): String = when (error) {
        SyncError.NetworkUnavailable -> "NetworkUnavailable"
        is SyncError.HttpError -> "HttpError(code=${error.code})"
        is SyncError.ConflictUnresolvable -> "ConflictUnresolvable(id=${error.entityId})"
        is SyncError.StorageError -> "StorageError(${error.cause::class.simpleName})"
    }

    private companion object {
        /** Each further attempt needs another host edit of the same row within the same instant. */
        const val MAX_APPLY_ATTEMPTS = 3

        /** Unauthorized, timeout, too early, rate limited, and gateway or availability errors. */
        val TRANSIENT_HTTP_CODES = setOf(401, 408, 425, 429, 502, 503, 504)
    }
}

/**
 * Map a non-success [NetworkResult] (push, pull, or delete) onto the public
 * [SyncError] vocabulary.
 *
 * Note the imperfect fit for [NetworkResult.UnknownError]: the locked public
 * [SyncError] has no "unexpected" branch, so it is reported as
 * [SyncError.StorageError] carrying the original cause. Adding a dedicated branch
 * is a future, source-breaking change.
 */
private fun NetworkResult<*>.toSyncError(): SyncError = when (this) {
    is NetworkResult.Success -> error("Success is not an error outcome")
    is NetworkResult.HttpError -> SyncError.HttpError(code)
    is NetworkResult.NetworkError -> SyncError.NetworkUnavailable
    is NetworkResult.UnknownError -> SyncError.StorageError(cause)
}
