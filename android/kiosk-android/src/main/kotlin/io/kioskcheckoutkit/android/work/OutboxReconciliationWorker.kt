package io.kioskcheckoutkit.android.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.kioskcheckoutkit.core.outbox.OutboxReconciler
import java.util.concurrent.TimeUnit

/**
 * WorkManager [CoroutineWorker] driving [OutboxReconciler] when network connectivity is available.
 * Returns [Result.retry] if transient failures remain, and [Result.success] when all due items settle.
 */
class OutboxReconciliationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val reconciler = reconcilerProvider?.invoke(applicationContext)
            ?: return Result.failure()

        return try {
            val report = reconciler.reconcileDue(clockMs())
            if (report.rescheduledCount > 0 || report.skippedNotDueCount > 0) {
                Result.retry()
            } else {
                Result.success()
            }
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        @Volatile
        var reconcilerProvider: ((Context) -> OutboxReconciler)? = null

        @Volatile
        var clockMs: () -> Long = System::currentTimeMillis
    }
}

/**
 * Factory and enqueue helper for unique network-constrained [OutboxReconciliationWorker] jobs.
 */
object OutboxWorkScheduler {
    const val UNIQUE_WORK_NAME = "kiosk_checkout_outbox_reconciliation"

    fun buildOneTimeRequest(backoffDelaySeconds: Long = 30L): OneTimeWorkRequest {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        return OneTimeWorkRequestBuilder<OutboxReconciliationWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                maxOf(10L, backoffDelaySeconds),
                TimeUnit.SECONDS
            )
            .build()
    }

    fun enqueueUnique(context: Context, backoffDelaySeconds: Long = 30L) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            buildOneTimeRequest(backoffDelaySeconds)
        )
    }
}
