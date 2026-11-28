package com.my.kizzy.enhanced.rpc.pause

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface RpcTargetHost {
    fun isManualRpcRunning(): Boolean
    fun pauseManualRpcForMedia()
    fun resumeManualRpcAfterMedia()

    fun getActiveClonedInstanceIds(): Set<String>
    fun pauseClonedRpcForMedia(instanceId: String)
    fun resumeClonedRpcAfterMedia(instanceId: String)
}

class ManualAndClonedRpcController(
    private val context: Context,
    private val host: RpcTargetHost
) {
    private val mutex = Mutex()
    private var manualHiddenByPause: Boolean = false
    private val hiddenCloneIds = linkedSetOf<String>()

    val isCurrentlyHidingAny: Boolean
        get() = manualHiddenByPause || hiddenCloneIds.isNotEmpty()

    suspend fun hideManualAndCloned(includeClones: Boolean = true) = mutex.withLock {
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

    suspend fun restoreIfHiddenByPause() = mutex.withLock {
        if (!manualHiddenByPause && hiddenCloneIds.isEmpty()) return@withLock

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