package com.boox.day.devicesync

import android.content.Context
import com.boox.day.diagnostics.Log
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
import com.boox.day.BuildConfig
import java.util.concurrent.TimeUnit

/**
 * One-time network-constrained flush worker enqueued on `MainActivity.onStop` and after offline
 * edits so pending ops push cleanly before BOOX freezes the app or turns Wi-Fi off (§9).
 */
class DeviceSyncPushWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!BuildConfig.MULTI_DEVICE_SYNC_ENABLED) return Result.success()
        val store = DeviceIdentityStore.get(applicationContext)
        if (!store.syncEnabled || store.pausedReason != SyncPausedReason.NONE) {
            return Result.success()
        }
        return when (val res = DeviceSyncRuntime.syncNow(applicationContext)) {
            is SyncRunResult.Success, is SyncRunResult.Paused, is SyncRunResult.UnsupportedAccount -> Result.success()
            is SyncRunResult.Failed -> {
                Log.w(TAG, "Push worker failed (attempt=$runAttemptCount): ${res.cause?.javaClass?.simpleName ?: res.message}")
                if (runAttemptCount < 3) Result.retry() else Result.success()
            }
        }
    }

    companion object {
        private const val TAG = "DeviceSyncPushWorker"
        const val UNIQUE_WORK_NAME = "booxday_device_sync_push"
    }
}

/**
 * Periodic Multi-Device Sync worker (user-selectable `1h` / `4h` interval; canceled when `0` manual, §9).
 */
class DeviceSyncPeriodicWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (!BuildConfig.MULTI_DEVICE_SYNC_ENABLED) return Result.success()
        val store = DeviceIdentityStore.get(applicationContext)
        if (!store.syncEnabled || store.pausedReason != SyncPausedReason.NONE) {
            return Result.success()
        }
        return when (val res = DeviceSyncRuntime.syncNow(applicationContext)) {
            is SyncRunResult.Success, is SyncRunResult.Paused, is SyncRunResult.UnsupportedAccount -> Result.success()
            is SyncRunResult.Failed -> {
                Log.w(TAG, "Periodic worker failed (attempt=$runAttemptCount): ${res.cause?.javaClass?.simpleName ?: res.message}")
                if (runAttemptCount < 2) Result.retry() else Result.success()
            }
        }
    }

    companion object {
        private const val TAG = "DeviceSyncPeriodicWorker"
        const val UNIQUE_WORK_NAME = "booxday_device_sync_periodic"
    }
}

/** Schedules and cancels Multi-Device Sync WorkManager jobs safely on BOOX devices. */
object DeviceSyncScheduler {
    private val networkConstraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .build()

    fun enqueueOneTimeFlush(context: Context) {
        if (!BuildConfig.MULTI_DEVICE_SYNC_ENABLED) return
        val req = OneTimeWorkRequestBuilder<DeviceSyncPushWorker>()
            .setConstraints(networkConstraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        runCatching {
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(DeviceSyncPushWorker.UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, req)
        }
    }

    fun updatePeriodicSchedule(context: Context, enabled: Boolean, intervalHours: Int) {
        val wm = runCatching { WorkManager.getInstance(context.applicationContext) }.getOrNull() ?: return
        if (!BuildConfig.MULTI_DEVICE_SYNC_ENABLED || !enabled || intervalHours <= 0) {
            wm.cancelUniqueWork(DeviceSyncPeriodicWorker.UNIQUE_WORK_NAME)
            return
        }
        val hours = intervalHours.coerceAtLeast(1).toLong()
        val req = PeriodicWorkRequestBuilder<DeviceSyncPeriodicWorker>(hours, TimeUnit.HOURS)
            .setInitialDelay(hours, TimeUnit.HOURS)
            .setConstraints(networkConstraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .build()
        wm.enqueueUniquePeriodicWork(
            DeviceSyncPeriodicWorker.UNIQUE_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            req
        )
    }

    fun cancelAll(context: Context) {
        runCatching {
            val wm = WorkManager.getInstance(context.applicationContext)
            wm.cancelUniqueWork(DeviceSyncPushWorker.UNIQUE_WORK_NAME)
            wm.cancelUniqueWork(DeviceSyncPeriodicWorker.UNIQUE_WORK_NAME)
        }
    }
}
