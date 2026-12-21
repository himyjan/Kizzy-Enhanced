package com.himyjan.kizzy.feature_home.idle

import android.content.Context
import android.content.Intent
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import com.himyjan.kizzy.data.work.WorkManagerHelper
import com.himyjan.kizzy.domain.idle.FullIdleSnapshot
import com.himyjan.kizzy.domain.idle.FullIdleWorkNames
import com.himyjan.kizzy.domain.idle.RpcServiceKind
import com.himyjan.kizzy.feature_rpc_base.AppUtils
import com.himyjan.kizzy.feature_rpc_base.services.AppDetectionRpcService
import com.himyjan.kizzy.feature_rpc_base.services.ManualRpcService
import com.himyjan.kizzy.feature_rpc_base.services.MediaRpcService
import com.himyjan.kizzy.preference.Prefs
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single owner of Full Idle service teardown and restoration.
 *
 * Widget sync is paused through the global master flag that WidgetUpdater already
 * short-circuits on — no WidgetPrefs.kt code is touched. Recurring WorkManager tags are
 * cancelled; completed/cancelled one-shot model installs are never auto-restarted.
 */
@Singleton
class IdleBackgroundController @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val workManager: WorkManager = WorkManager.getInstance(context)
    // Use the real unique work names (also WorkManager tags). Hard-coded short tags used to
    // match nothing, so Full Idle never actually paused the recurring jobs it claimed to.
    private val managedWorkNames = FullIdleWorkNames.managed

    private val activeWorkQuery = WorkQuery.Builder
        .fromStates(listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))
        .build()

    private fun activeWorkFlow() = workManager.getWorkInfosFlow(activeWorkQuery)

    /** Live count of ENQUEUED/RUNNING work across all tags (no tag changes required). */
    fun observeActiveWorkCount(): Flow<Int> =
        activeWorkFlow().map { it.size }

    /**
     * The managed recurring jobs that are actually enqueued/running right now. Used to
     * snapshot exactly what Full Idle paused so exit restores the same set instead of
     * leaving the status count permanently at zero.
     */
    fun observeActiveWorkNames(): Flow<Set<String>> =
        activeWorkFlow().map { infos ->
            val tags = infos.flatMap { it.tags }.toSet()
            tags.intersect(managedWorkNames.toSet())
        }

    /**
     * True while a model download job is enqueued/running. One-shot installs are never
     * restarted on Full Idle exit; they only trigger the confirmation dialog on entry.
     */
    fun observeActiveDownloads(): Flow<Boolean> =
        activeWorkFlow().map { infos ->
            infos.any { info ->
                info.tags.any { tag -> tag.startsWith("gemma_4_e2b_model_download") }
            }
        }

    /** Snapshot of currently running RPC services, polled at a low rate. */
    fun observeActiveRpcServices(): Flow<Set<RpcServiceKind>> = flow {
        while (true) {
            val running = mutableSetOf<RpcServiceKind>()
            if (AppUtils.appDetectionRunning()) running += RpcServiceKind.APP_DETECTION
            if (AppUtils.manualRpcRunning()) running += RpcServiceKind.MANUAL
            if (AppUtils.mediaRpcRunning()) running += RpcServiceKind.MEDIA
            emit(running)
            delay(1_000L)
        }
    }

    fun enterFullIdle(snapshot: FullIdleSnapshot, hardCancelAllWork: Boolean = false) {
        listOf(
            AppDetectionRpcService::class.java,
            ManualRpcService::class.java,
            MediaRpcService::class.java,
        ).forEach { serviceClass ->
            try {
                context.stopService(Intent(context, serviceClass))
            } catch (_: Throwable) {
            }
        }

        // Pause widget/board PATCH loops via the flag WidgetUpdater already checks.
        Prefs[Prefs.ENABLE_PROFILE_WIDGETS] = false

        if (hardCancelAllWork) {
            workManager.cancelAllWork()
        } else {
            // One-shot jobs (recovery/hide/clone/model install) are left alone; only the
            // recurring sync/cleanup jobs are paused and restored on exit.
            managedWorkNames.forEach { name -> workManager.cancelAllWorkByTag(name) }
        }
        AppUtils.invalidateRunningServicesCache()
    }

    fun exitFullIdle(snapshot: FullIdleSnapshot) {
        if (snapshot.appDetectionRunning) start(AppDetectionRpcService::class.java)
        if (snapshot.manualRpcRunning) start(ManualRpcService::class.java)
        if (snapshot.mediaRpcRunning) start(MediaRpcService::class.java)
        AppUtils.invalidateRunningServicesCache()

        // Restore exactly the recurring jobs that were active before Full Idle, using the
        // original cadence/constraints. This makes the status count reflect reality again.
        snapshot.activeWorkNames.forEach { name ->
            WorkManagerHelper.restoreRecurringWork(context, name)
        }

        // Restore only the widget loop that was actually active before Full Idle.
        Prefs[Prefs.ENABLE_PROFILE_WIDGETS] = snapshot.widgetSyncWasActive
    }

    private fun start(serviceClass: Class<out android.app.Service>) {
        val intent = Intent(context, serviceClass)
        try {
            context.startForegroundService(intent)
        } catch (_: Throwable) {
            try {
                context.startService(intent)
            } catch (_: Throwable) {
            }
        }
    }
}
