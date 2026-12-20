package com.privatevpn.app.profiles.subscriptions

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.privatevpn.app.core.log.FieldLog
import com.privatevpn.app.profiles.db.PrivateVpnDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class SubscriptionUpdateWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val startNs = System.nanoTime()
        FieldLog.event("sub_worker_start", "attempt" to runAttemptCount)
        val database = PrivateVpnDatabase.shared(applicationContext)
        val repository = RoomSubscriptionRepository(
            database = database,
            appContext = applicationContext
        )

        return@withContext runCatching {
            val results = repository.refreshAllSubscriptions(force = false)
            val successCount = results.count { it.status != com.privatevpn.app.profiles.model.SubscriptionSyncStatus.ERROR }
            val errorCount = results.size - successCount
            val retry = results.isNotEmpty() && successCount == 0
            FieldLog.event("sub_worker_end", "total" to results.size, "success" to successCount,
                "failed" to errorCount, "retry" to retry, "elapsed_ms" to (System.nanoTime() - startNs) / 1_000_000L)
            if (retry) Result.retry() else Result.success()
        }.getOrElse { error ->
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            if (error is CancellationException) {
                FieldLog.event("sub_worker_cancelled", "elapsed_ms" to elapsedMs)
                throw error
            }
            FieldLog.failure("sub_worker_error", error, "retry" to true, "elapsed_ms" to elapsedMs)
            Result.retry()
        }
    }

    companion object {
        private const val WORK_NAME = "privatevpn_subscription_auto_update"
        private const val REPEAT_INTERVAL_MINUTES = 15L

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = PeriodicWorkRequestBuilder<SubscriptionUpdateWorker>(
                REPEAT_INTERVAL_MINUTES,
                TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    15,
                    TimeUnit.MINUTES
                )
                .addTag(WORK_NAME)
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
            FieldLog.event("sub_worker_scheduled", "minutes" to REPEAT_INTERVAL_MINUTES)
        }
    }
}
