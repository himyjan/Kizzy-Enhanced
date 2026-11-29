package com.my.kizzy.enhanced.rpc.pause

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Contract implemented by RPC services capable of hiding presence and notifications
 * when media pauses, and restoring them deterministically on resume or replay.
 */
interface RpcTargetHost {
    fun isMediaRpcRunning(): Boolean
    suspend fun pauseMediaRpcForPause()
    suspend fun resumeMediaRpcAfterPause()

    fun isManualRpcRunning(): Boolean
    suspend fun pauseManualRpcForMedia()
    suspend fun resumeManualRpcAfterMedia()

    fun getActiveClonedInstanceIds(): Set<String>
    suspend fun pauseClonedRpcForMedia(instanceId: String)
    suspend fun resumeClonedRpcAfterMedia(instanceId: String)
}

/**
 * Coordinates pause-hide and resume/replay restoration for a single [RpcTargetHost].
 * All state mutations and reads are serialized behind [mutex].
 */
class ManualAndClonedRpcController(
    private val context: Context,
    val host: RpcTargetHost,
) {
    private val mutex = Mutex()
    private var mediaHiddenByPause: Boolean = false
    private var manualHiddenByPause: Boolean = false
    private val hiddenCloneIds = linkedSetOf<String>()

    /**
     * Returns a thread-safe snapshot of whether any RPC target is currently hidden by pause.
     */
    suspend fun isCurrentlyHidingAny(): Boolean = mutex.withLock {
        mediaHiddenByPause || manualHiddenByPause || hiddenCloneIds.isNotEmpty()
    }

    /**
     * Hides active Media RPC, Manual RPC, and (optionally) cloned RPCs—including their notifications.
     */
    suspend fun hideManualAndCloned(includeClones: Boolean = true) = mutex.withLock {
        if (host.isMediaRpcRunning() && !mediaHiddenByPause) {
            mediaHiddenByPause = true
            host.pauseMediaRpcForPause()
        }

        if (host.isManualRpcRunning() && !manualHiddenByPause) {
            manualHiddenByPause = true
            host.pauseManualRpcForMedia()
        }

        if (includeClones) {
            for (instanceId in host.getActiveClonedInstanceIds()) {
                if (hiddenCloneIds.add(instanceId)) {
                    host.pauseClonedRpcForMedia(instanceId)
                }
            }
        }
    }

    /**
     * Restores Media, Manual, and Cloned RPCs (and their notifications) that were hidden by pause.
     */
    suspend fun restoreIfHiddenByPause() = mutex.withLock {
        if (!mediaHiddenByPause && !manualHiddenByPause && hiddenCloneIds.isEmpty()) return@withLock

        val restoreMedia = mediaHiddenByPause
        val restoreManual = manualHiddenByPause
        val clonesToRestore = hiddenCloneIds.toList()

        // Reset flags first so re-entrant callbacks observe a clean restored state.
        mediaHiddenByPause = false
        manualHiddenByPause = false
        hiddenCloneIds.clear()

        if (restoreMedia) {
            host.resumeMediaRpcAfterPause()
        }
        if (restoreManual) {
            host.resumeManualRpcAfterMedia()
        }
        for (instanceId in clonesToRestore) {
            host.resumeClonedRpcAfterMedia(instanceId)
        }
    }
}