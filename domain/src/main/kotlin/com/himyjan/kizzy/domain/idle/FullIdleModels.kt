package com.himyjan.kizzy.domain.idle

import kotlinx.coroutines.flow.StateFlow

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
    val widgetSyncWasActive: Boolean = false,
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
