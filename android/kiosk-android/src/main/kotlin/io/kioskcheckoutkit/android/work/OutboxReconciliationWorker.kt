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
import kotlinx.coroutines.CancellationException

/**
 * WorkManager [CoroutineWorker] driving [OutboxReconciler] when network connectivity is available.
 *
 * Applications using the default [WorkerFactory] must register [reconcilerProvider] inside
 * `Application.onCreate()` so background retries survive process death.
 */
class OutboxReconciliationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val reconciler = reconcilerProvider?.invoke(applicationContext)
            ?: return if (runAttemptCount < MAX_PROVIDER_RETRY_ATTEMPTS) Result.retry() else Result.failure()

        return try {
            val report = reconciler.reconcileDue(clockMs())
            if (report.rescheduledCount > 0 || report.skippedNotDueCount > 0) {
                Result.retry()
            } else {
                Result.success()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            if (runAttemptCount < MAX_UNEXPECTED_RETRY_ATTEMPTS) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val MAX_PROVIDER_RETRY_ATTEMPTS = 3
        private const val MAX_UNEXPECTED_RETRY_ATTEMPTS = 5

        @Volatile
        var reconcilerProvider: ((Context) -> OutboxReconciler)? = null

        @Volatile
        var clockMs: () -> Long = System::currentTimeMillis
    }
}

/**
 * Factory and enqueue helper for unique network-constrained [OutboxReconciliationWorker] jobs.
 * Uses [ExistingWorkPolicy.APPEND_OR_REPLACE] so transactions enqueued during an active run are
 * never dropped.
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
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            buildOneTimeRequest(backoffDelaySeconds)
        )
    }
}
