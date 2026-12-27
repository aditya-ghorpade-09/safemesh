package com.safemesh.app.safetimer

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Deferred network reconciliation worker for recovering Safe Timer state once
 * connectivity becomes available after an offline expiry or device reboot.
 * Never used as the primary mechanism for the 30-second PIN deadline.
 */
class SafeTimerReconcileWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : Worker(appContext, workerParams) {

    override fun doWork(): Result {
        val coordinator = SafeTimerRuntime.createCoordinator(applicationContext)
        return when (coordinator.handleSystemRecovery()) {
            is CoordinatorOutcome.DeferredForRetry -> Result.retry()
            else -> Result.success()
        }
    }
}

class WorkManagerReconcileScheduler(
    context: Context,
) : ReconcileWorkScheduler {
    private val appContext = context.applicationContext

    override fun enqueueDeferredReconcile() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = OneTimeWorkRequestBuilder<SafeTimerReconcileWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .build()

        WorkManager.getInstance(appContext).enqueueUniqueWork(
            UNIQUE_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    override fun cancelDeferredReconcile() {
        WorkManager.getInstance(appContext).cancelUniqueWork(UNIQUE_WORK_NAME)
    }

    private companion object {
        const val UNIQUE_WORK_NAME = "safemesh_safe_timer_reconcile"
    }
}
