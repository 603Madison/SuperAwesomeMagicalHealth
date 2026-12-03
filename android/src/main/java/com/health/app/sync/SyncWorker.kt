package com.health.app.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.health.app.attempt
import com.health.app.container
import java.util.concurrent.TimeUnit
import com.health.app.net.NetworkClass

/** Syncs the data sources in the background, about once an hour. */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val c = applicationContext.container
        if (!c.settings.value.signedIn) return Result.success()
        attempt { c.flushDoses() }
        attempt { c.flushLogs() }
        c.sync.sync()
        return Result.success()
    }

    companion object {
        private const val NAME = "sync"

        /** Schedules (or, with [enabled] off, stops) the hourly sync. */
        fun schedule(context: Context, enabled: Boolean, wifiOnly: Boolean) {
            val work = WorkManager.getInstance(context)
            if (!enabled) {
                work.cancelUniqueWork(NAME)
                return
            }
            // A satellite link counts (it's small and important: what was logged, readings, alerts),
            // so the request leaves out "not bandwidth-constrained", which Android 16 adds by default.
            val type = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
            val network = attempt { if (wifiOnly) NetworkClass.unmeteredRequest() else NetworkClass.request() }.getOrNull()
            val request = PeriodicWorkRequestBuilder<SyncWorker>(1, TimeUnit.HOURS, 20, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .apply { if (network != null) setRequiredNetworkRequest(network, type) else setRequiredNetworkType(type) }
                        .setRequiresBatteryNotLow(true)
                        .build(),
                )
                .build()
            work.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}
