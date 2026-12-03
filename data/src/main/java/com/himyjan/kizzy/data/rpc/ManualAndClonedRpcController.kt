package com.himyjan.kizzy.enhanced.rpc.pause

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
     * Hides only the Media RPC (and its notification) when media pauses.
     */
    suspend fun hideMediaOnly() = mutex.withLock {
        hideMediaLocked()
    }

    /**
     * Hides only Manual RPC and (optionally) cloned RPCs (and their notifications) when media pauses.
     */
    suspend fun hideManualAndClonesOnly(includeClones: Boolean = true) = mutex.withLock {
        hideManualAndClonesLocked(includeClones)
    }

    /**
     * Hides Media RPC, Manual RPC, and (optionally) cloned RPCs—including their notifications.
     * Kept for backward compatibility; equivalent to calling [hideMediaOnly] then
     * [hideManualAndClonesOnly].
     */
    suspend fun hideManualAndCloned(includeClones: Boolean = true) = mutex.withLock {
        hideMediaLocked()
        hideManualAndClonesLocked(includeClones)
    }

    /**
     * Restores only the Media RPC (and its notification) that was hidden by pause.
     */
    suspend fun restoreMediaOnly() = mutex.withLock {
        restoreMediaLocked()
    }

    /**
     * Restores only Manual RPC and (optionally) cloned RPCs (and their notifications)
     * that were hidden by pause.
     */
    suspend fun restoreManualAndClonesOnly() = mutex.withLock {
        restoreManualAndClonesLocked()
    }

    /**
     * Restores Media RPC, Manual RPC, and Cloned RPCs (and their notifications)
     * that were hidden by pause.
     */
    suspend fun restoreIfHiddenByPause() = mutex.withLock {
        if (!mediaHiddenByPause && !manualHiddenByPause && hiddenCloneIds.isEmpty()) return@withLock

        restoreMediaLocked()
        restoreManualAndClonesLocked()
    }

    // Internal helpers assume `mutex` is already held (kotlinx.coroutines.Mutex is non-reentrant).
    private suspend fun hideMediaLocked() {
        if (host.isMediaRpcRunning() && !mediaHiddenByPause) {
            mediaHiddenByPause = true
            host.pauseMediaRpcForPause()
        }
    }

    private suspend fun hideManualAndClonesLocked(includeClones: Boolean) {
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

    private suspend fun restoreMediaLocked() {
        if (mediaHiddenByPause) {
            mediaHiddenByPause = false
            host.resumeMediaRpcAfterPause()
        }
    }

    private suspend fun restoreManualAndClonesLocked() {
        if (!manualHiddenByPause && hiddenCloneIds.isEmpty()) return

        val restoreManual = manualHiddenByPause
        val clonesToRestore = hiddenCloneIds.toList()

        manualHiddenByPause = false
        hiddenCloneIds.clear()

        if (restoreManual) {
            host.resumeManualRpcAfterMedia()
        }
        for (instanceId in clonesToRestore) {
            host.resumeClonedRpcAfterMedia(instanceId)
        }
    }
}