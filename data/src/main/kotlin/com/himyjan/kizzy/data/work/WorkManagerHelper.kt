package com.himyjan.kizzy.data.work

import android.content.Context
import android.os.Build
import androidx.work.Constraints
import com.himyjan.kizzy.domain.idle.FullIdleWorkNames
import com.himyjan.kizzy.preference.Prefs
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * Helper object for scheduling, querying, and cancelling WorkManager tasks used by Kizzy.
 *
 * Always resolves [Context.applicationContext] so short-lived [android.app.Service] or
 * [android.app.Activity] instances are never retained by WorkManager requests.
 */
object WorkManagerHelper {

    private const val WORK_RPC_SYNC = FullIdleWorkNames.RPC_SYNC
    private const val WORK_LOG_CLEANUP = FullIdleWorkNames.LOG_CLEANUP
    private const val WORK_APP_DETECTION = FullIdleWorkNames.APP_DETECTION
    private const val WORK_RPC_RECOVERY = "kizzy_work_rpc_recovery"
    private const val WORK_HIDE_RPC_ON_PAUSE = "kizzy_work_hide_rpc_on_pause"
    private const val WORK_CLONE_RPC = "kizzy_work_clone_rpc"

    // AndroidX WorkManager enforces a minimum interval of 15 minutes for periodic work.
    private const val MIN_PERIODIC_MINUTES = 15L

    /** Re-enqueues a paused recurring job with its original cadence and constraints. */
    fun restoreRecurringWork(context: Context, workName: String) {
        when (workName) {
            WORK_RPC_SYNC -> scheduleRpcSync(context)
            WORK_LOG_CLEANUP -> scheduleDailyCleanup(context)
            WORK_APP_DETECTION -> scheduleAppDetection(context)
        }
    }

    /**
     * Constraints for periodic background work that fetches remote metadata.
     */
    val networkConstraints: Constraints = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.CONNECTED)
        .setRequiresBatteryNotLow(true)
        .build()

    /**
     * Constraints for periodic cache/log cleanup so it avoids active UI/battery strain.
     */
    val cleanupConstraints: Constraints = Constraints.Builder()
        .setRequiresDeviceIdle(true)
        .setRequiresBatteryNotLow(true)
        .build()

    private fun workManager(context: Context): WorkManager =
        WorkManager.getInstance(context.applicationContext)

    /**
     * Schedules periodic RPC catalog/metadata sync work.
     */
    fun scheduleRpcSync(context: Context, repeatIntervalHours: Long = 1) {
        val safeHours = repeatIntervalHours.coerceAtLeast(1L)
        val request = PeriodicWorkRequestBuilder<RpcSyncHiltWorker>(
            safeHours, TimeUnit.HOURS,
        )
            .setConstraints(networkConstraints)
            .build()

        // KEEP preserves existing cadence instead of resetting the schedule on repeated calls.
        workManager(context)
            .enqueueUniquePeriodicWork(WORK_RPC_SYNC, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /**
     * Schedules periodic cache and log directory cleanup work.
     */
    fun scheduleLogCleanup(context: Context, repeatIntervalHours: Long = 24) {
        val safeHours = repeatIntervalHours.coerceAtLeast(1L)
        val request = PeriodicWorkRequestBuilder<CleanupHiltWorker>(
            safeHours, TimeUnit.HOURS,
        )
            .setConstraints(cleanupConstraints)
            .build()

        workManager(context)
            .enqueueUniquePeriodicWork(WORK_LOG_CLEANUP, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /**
     * Schedules periodic background app/catalog detection work.
     */
    fun scheduleAppDetection(context: Context, repeatIntervalMinutes: Long = 30) {
        val safeMinutes = repeatIntervalMinutes.coerceAtLeast(MIN_PERIODIC_MINUTES)
        val request = PeriodicWorkRequestBuilder<AppDetectionHiltWorker>(
            safeMinutes, TimeUnit.MINUTES,
        )
            .setConstraints(networkConstraints)
            .build()

        workManager(context)
            .enqueueUniquePeriodicWork(WORK_APP_DETECTION, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /**
     * Convenience wrapper that schedules daily log and cache cleanup (every 24 hours).
     */
    fun scheduleDailyCleanup(context: Context) {
        scheduleLogCleanup(context, repeatIntervalHours = 24)
    }

    /**
     * Schedules immediate RPC recovery after process death or task removal.
     */
    fun scheduleRpcRecovery(context: Context) {
        // Do not resurrect RPC presence while a logout is tearing services down.
        // Service onDestroy/onTaskRemoved run asynchronously after logout's stop, so
        // without this guard the recovery worker rebuilds the token-less local IPC
        // session and the app appears to auto re-login right after logout.
        if (Prefs[Prefs.RPC_LOGOUT_SUPPRESSED, false]) {
            return
        }
        // Do not resurrect a presence the user explicitly turned off. Services tear down
        // asynchronously after the stop command, so their onDestroy/onTaskRemoved would
        // otherwise queue a recovery worker that rebuilds the "ghost" Custom RPC presence.
        if (Prefs[Prefs.RPC_MANUAL_STOP_SUPPRESSED, false]) {
            return
        }
        val request = OneTimeWorkRequestBuilder<RpcRecoveryHiltWorker>().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
        }.build()

        // REPLACE ensures the latest recovery request supersedes any stale queued run.
        workManager(context)
            .enqueueUniqueWork(
                WORK_RPC_RECOVERY,
                ExistingWorkPolicy.REPLACE,
                request,
            )
    }

    /**
     * Cancels any pending RPC recovery work so the worker doesn't auto-restart
     * the service after the user explicitly stops it.
     */
    fun cancelRpcRecovery(context: Context) {
        cancelWork(context, WORK_RPC_RECOVERY)
    }

    /**
     * Schedules the hide-on-pause worker after [delaySeconds] (or immediately/expedited when 0).
     */
    fun scheduleHideRpcOnPause(context: Context, delaySeconds: Long = 1L) {
        val safeDelay = delaySeconds.coerceAtLeast(0L)
        val request = OneTimeWorkRequestBuilder<HideRpcOnPauseHiltWorker>().apply {
            if (safeDelay > 0L) {
                setInitialDelay(safeDelay, TimeUnit.SECONDS)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
        }.build()

        workManager(context).enqueueUniqueWork(
            WORK_HIDE_RPC_ON_PAUSE,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    /**
     * Cancels any pending hide-on-pause work when media playback resumes or session ends.
     */
    fun cancelHideRpcOnPause(context: Context) {
        cancelWork(context, WORK_HIDE_RPC_ON_PAUSE)
    }

    /**
     * Schedules [CloneRpcHiltWorker] to restore persisted clone RPC instances.
     *
     * When [delaySeconds] is 0, requests expedited execution on Android 12+ (API 31+)
     * with fallback to standard work if expedited quota is unavailable.
     */
    fun scheduleCloneRpc(context: Context, delaySeconds: Long = 0L) {
        val safeDelay = delaySeconds.coerceAtLeast(0L)
        val request = OneTimeWorkRequestBuilder<CloneRpcHiltWorker>().apply {
            if (safeDelay > 0L) {
                setInitialDelay(safeDelay, TimeUnit.SECONDS)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
        }.build()

        workManager(context).enqueueUniqueWork(
            WORK_CLONE_RPC,
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }

    /**
     * Cancels any pending or running [CloneRpcHiltWorker] work.
     */
    fun cancelCloneRpc(context: Context) {
        cancelWork(context, WORK_CLONE_RPC)
    }

    /**
     * Cancels all WorkManager jobs for the application.
     */
    fun cancelAllWork(context: Context) {
        workManager(context).cancelAllWork()
    }

    /**
     * Cancels unique work by [workName] when non-blank.
     */
    fun cancelWork(context: Context, workName: String) {
        if (workName.isBlank()) return
        workManager(context).cancelUniqueWork(workName)
    }
}
