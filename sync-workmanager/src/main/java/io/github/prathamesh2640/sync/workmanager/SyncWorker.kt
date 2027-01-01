package io.github.prathamesh2640.sync.workmanager

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.prathamesh2640.sync.core.result.SyncError
import io.github.prathamesh2640.sync.core.result.SyncResult

/**
 * The background job that syncs until the pending backlog is sent.
 *
 * Internal by design (module-guide): host apps schedule sync through
 * [WorkManagerSyncScheduler] and never reference or subclass this worker. Its
 * `inputData` carries which registered engine to use ([KEY_ENGINE_KEY]), so it
 * resolves the right [io.github.prathamesh2640.sync.core.engine.SyncEngine] from
 * [SyncEngineRegistry] and maps the [SyncResult] onto a WorkManager [Result]:
 *
 * - [SyncResult.Success] → [Result.success]
 * - [SyncResult.PartialFailure] / [SyncResult.Failure] → [Result.retry] (WorkManager
 *   applies the request's exponential backoff) — **except** when every error present
 *   is [SyncError.ConflictUnresolvable]: an unresolvable conflict is a terminal state
 *   (the entity sits in `CONFLICT` until the host resolves it) that retrying cannot
 *   fix, so that case maps to [Result.success] instead of retrying forever on
 *   backoff. The conflict is still visible via `SyncEngine.stats`/`syncState`.
 *
 * One engine run pushes at most one batch, so a run that ends in success is repeated while
 * entities are still pending and their number keeps falling, up to [MAX_RUNS] times. A run
 * with an error worth retrying ends the job at once: repeating it here would use up the
 * engine's retries without any backoff.
 *
 * If no engine is registered for the run's key (e.g. the app process was
 * recreated without re-registering), it returns [Result.failure] rather than
 * crashing.
 *
 * As a [CoroutineWorker], `doWork` already runs off the main thread and honours
 * cancellation; besides the engine key it carries no payload, so no credentials
 * or entity data ever enter a WorkManager `Data` object (SEC-01).
 */
internal class SyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val key = inputData.getString(KEY_ENGINE_KEY) ?: DEFAULT_ENGINE_KEY
        val engine = SyncEngineRegistry.acquire(key) ?: return Result.failure()
        var pending = Int.MAX_VALUE
        repeat(MAX_RUNS) {
            if (engine.triggerSync().needsRetry()) return Result.retry()
            val left = engine.stats.value.pending
            if (left == 0 || left >= pending) return Result.success()
            pending = left
        }
        return Result.success() // the next scheduled job takes the rest
    }

    private fun SyncResult.needsRetry(): Boolean = when (this) {
        is SyncResult.Success -> false
        is SyncResult.Failure -> error !is SyncError.ConflictUnresolvable
        is SyncResult.PartialFailure -> errors.any { it !is SyncError.ConflictUnresolvable }
    }

    companion object {
        /** Most engine runs per job, so that a large backlog stays within WorkManager's 10-minute limit. */
        const val MAX_RUNS: Int = 20

        /**
         * Unique-work-name prefix; the real unique name is scoped per engine key
         * via [uniqueWorkName] so more than one engine can be scheduled in the
         * same process without colliding.
         */
        const val UNIQUE_WORK_NAME_PREFIX: String = "io.github.prathamesh2640.sync.periodic"

        /** `inputData` key carrying which registered engine this run should use. */
        const val KEY_ENGINE_KEY: String = "io.github.prathamesh2640.sync.engineKey"

        /** [SyncEngineRegistry] key used when a host schedules only one engine. */
        const val DEFAULT_ENGINE_KEY: String = "default"

        /** The WorkManager unique-work name for the periodic job scheduled under [engineKey]. */
        fun uniqueWorkName(engineKey: String): String = "$UNIQUE_WORK_NAME_PREFIX:$engineKey"
    }
}
