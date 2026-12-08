package com.example.runningapp.hub

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.runningapp.runningAppContainer
import java.util.concurrent.TimeUnit

/**
 * One [HubSync.run] in the background (summaries, then Run detail files). Only a fault that may pass is retried (WorkManager's backoff);
 * a sign-in failure, a hub needing an update or no credentials end the work, so a dead token never
 * burns the battery.
 */
class HubSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        if (applicationContext.runningAppContainer().hubSync.run() == SyncRun.RetryLater) Result.retry() else Result.success()
}

/**
 * When the app sends Runs to the hub (#564): at once when a Run finishes, the app opens, a Run is
 * deleted or marked a Walk, credentials are saved or "Send everything again" is pressed; and once a
 * day. Every request waits for a network, so a Run finished with no signal goes when it comes back.
 */
object HubSyncSchedule {
    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun now(context: Context) {
        val request = OneTimeWorkRequestBuilder<HubSyncWorker>()
            .setConstraints(online)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, request)
    }

    /** The daily attempt; calling it again keeps the one already scheduled. */
    fun daily(context: Context) {
        val request = PeriodicWorkRequestBuilder<HubSyncWorker>(1, TimeUnit.DAYS).setConstraints(online).build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(DAILY, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    private const val NOW = "hub-sync-now"
    private const val DAILY = "hub-sync-daily"
}
