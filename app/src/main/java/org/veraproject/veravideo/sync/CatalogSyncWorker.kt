package org.veraproject.veravideo.sync

import android.content.Context
import android.util.Log
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import org.veraproject.veravideo.data.CatalogRepository
import org.veraproject.veravideo.data.SyncResult

/**
 * Periodic catalog refresh.
 *
 * The catalog changes a few times a day at most (the backend crawls on a 6-hour
 * cadence), so this runs daily and is cheap when nothing changed — the stored
 * ETag turns an unchanged catalog into a 304.
 */
@HiltWorker
class CatalogSyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val catalogRepository: CatalogRepository,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = when (val result = catalogRepository.sync()) {
        is SyncResult.Updated -> {
            Log.i(TAG, "catalog synced: ${result.upserted} upserted, ${result.removed} removed")
            Result.success()
        }

        SyncResult.NotModified, SyncResult.Skipped -> Result.success()

        // Retry rather than fail: the usual cause is no connectivity, and
        // WorkManager backs off on our behalf. But not forever: a failure that
        // survives several backed-off attempts (a misconfigured URL, a backend
        // returning 4xx) will not fix itself, so this period gives up and the
        // next scheduled run tries again.
        is SyncResult.Failed -> if (runAttemptCount < MAX_ATTEMPTS) {
            Log.w(TAG, "catalog sync failed, will retry", result.cause)
            Result.retry()
        } else {
            Log.w(TAG, "catalog sync failed $MAX_ATTEMPTS times, waiting for the next period", result.cause)
            Result.failure()
        }
    }

    companion object {
        const val TAG = "CatalogSyncWorker"
        private const val MAX_ATTEMPTS = 5
    }
}
