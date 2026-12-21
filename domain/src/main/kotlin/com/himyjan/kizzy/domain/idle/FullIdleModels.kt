package com.himyjan.kizzy.domain.idle

import kotlinx.coroutines.flow.StateFlow

/**
 * Names of the recurring WorkManager jobs that Full Idle pauses and restores.
 *
 * WorkManager adds each unique work name as a tag, so these double as the tags used for
 * cancellation. One-shot jobs (RPC recovery, hide-on-pause, clone, model install) are
 * intentionally excluded: they must never be auto-restarted when background activity resumes.
 */
object FullIdleWorkNames {
    const val RPC_SYNC = "kizzy_work_rpc_sync"
    const val LOG_CLEANUP = "kizzy_work_log_cleanup"
    const val APP_DETECTION = "kizzy_work_app_detection"

    val managed: List<String> = listOf(RPC_SYNC, LOG_CLEANUP, APP_DETECTION)
}

/** Which RPC services were alive when the user entered Full Idle. */
enum class RpcServiceKind {
    APP_DETECTION,
    MANUAL,
    MEDIA,
}

/**
 * Snapshot of background work captured on entering Full Idle so exiting restores only
 * what was actually running. A one-shot model install is never part of this snapshot.
 */
data class FullIdleSnapshot(
    val appDetectionRunning: Boolean = false,
    val manualRpcRunning: Boolean = false,
    val mediaRpcRunning: Boolean = false,
    /** Persisted for backward compatibility; work restore now uses [activeWorkNames]. */
    val widgetSyncWasActive: Boolean = false,
    /** Exact recurring WorkManager jobs that were active, so exit restores only those. */
    val activeWorkNames: Set<String> = emptySet(),
)

data class FullIdleUiState(
    val isFullIdle: Boolean = false,
    val activeServiceCount: Int = 0,
    val queuedWorkCount: Int = 0,
    val hasActiveDownload: Boolean = false,
    val showConfirmDialog: Boolean = false,
    val lastSnapshot: FullIdleSnapshot = FullIdleSnapshot(),
)

sealed interface FullIdleEffect {
    data class ShowMessage(val message: String) : FullIdleEffect
}

/**
 * Persistence contract for Full Idle. Implemented with a dedicated DataStore file so it
 * never shares keys, files, or compilation units with widget preference storage.
 */
interface FullIdlePreferences {
    val isFullIdle: StateFlow<Boolean>
    val lastSnapshot: StateFlow<FullIdleSnapshot>

    suspend fun setFullIdle(paused: Boolean)
    suspend fun saveSnapshot(snapshot: FullIdleSnapshot)
}
