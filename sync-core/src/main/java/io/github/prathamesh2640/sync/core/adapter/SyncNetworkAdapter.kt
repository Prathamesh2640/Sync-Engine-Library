package io.github.prathamesh2640.sync.core.adapter

import io.github.prathamesh2640.sync.core.model.SyncableEntity

/**
 * The bridge between the sync engine and a remote backend.
 *
 * Host apps implement this once for their API (or use a provided implementation
 * such as `RetrofitSyncAdapter`). The engine calls these methods to move data
 * across the network; it never talks to the network directly. This is what lets
 * the same engine drive Retrofit, Ktor, gRPC, or a fake in tests.
 *
 * ## Contract
 * - **Never throw.** Every outcome — success, HTTP error, lost connectivity —
 *   must be returned as a [NetworkResult]. An exception thrown here crosses the
 *   library boundary and crashes the host app with the library on the stack.
 * - **Idempotent.** Requests may be retried after a failure. Key server-side
 *   writes on [SyncableEntity.id] (a client-generated UUID) so a retried push
 *   does not create duplicates.
 * - **Suspending, dispatcher-agnostic.** Implementations must be safe to call
 *   from any dispatcher and should switch to their own I/O dispatcher internally.
 *
 * @param T the [SyncableEntity] subtype this adapter transfers.
 */
public interface SyncNetworkAdapter<T : SyncableEntity> {

    /**
     * Push locally-changed entities to the remote.
     *
     * The engine calls this once per entity (a single-element list) so that one
     * item's failure is attributed to that item alone. The parameter is a list so
     * hosts can also drive the adapter with real batches directly.
     *
     * @param payload the entities to upload. Never includes a tombstone — a
     *   pending deletion is confirmed exclusively through [delete], so [push]
     *   only ever sees live content.
     * @return [NetworkResult.Success] with [Unit] when the server accepted the
     *   batch, otherwise the matching error branch.
     */
    public suspend fun push(payload: List<T>): NetworkResult<Unit>

    /**
     * Pull entities changed on the remote since a given point in time.
     *
     * The server should compare [since] with the time it **received** each change, not with
     * the entity's own [SyncableEntity.lastModified]. Another device may upload an edit
     * long after making it; filtering on `lastModified` would skip that edit for every
     * device whose watermark has already moved past it. Allow a margin for differences
     * between the device and server clocks, since [since] comes from entity timestamps.
     * Returning an entity more than once within one app process is harmless, if its content
     * is unchanged. An entity whose content differs from what this device pushed (the server
     * trimmed a field, or a local-only field is missing) goes to the [ConflictResolver] when
     * it has been edited again since, because it could equally be another device's merge.
     *
     * Deletions made on other devices cannot be reported here: a pulled entity is always
     * live content.
     *
     * @param since Unix epoch milliseconds of the last successful pull. Pass `0`
     *   to fetch everything (initial sync).
     * @return [NetworkResult.Success] wrapping the changed entities, otherwise
     *   the matching error branch.
     */
    public suspend fun pull(since: Long): NetworkResult<List<T>>

    /**
     * Confirm hard-deletion of tombstoned entities on the remote.
     *
     * Must be idempotent: report success for an id the server does not have. An entity
     * created and deleted offline was never pushed, and a retried call may repeat ids.
     *
     * @param ids the [SyncableEntity.id] values to delete server-side.
     * @return [NetworkResult.Success] with [Unit] when the server confirmed the
     *   deletions, otherwise the matching error branch.
     */
    public suspend fun delete(ids: List<String>): NetworkResult<Unit>
}
