package com.himyjan.kizzy.enhanced.rpc.pause

import java.util.concurrent.CopyOnWriteArraySet

/**
 * App-scoped registry of active [RpcTargetHost] services.
 *
 * Services register when alive and unregister on destroy so workers and coordinators
 * never hold direct Android `Service` references.
 */
object PauseRpcHostRegistry {
    private val hosts = CopyOnWriteArraySet<RpcTargetHost>()

    /** Registers an active [RpcTargetHost]. */
    fun register(newHost: RpcTargetHost) {
        hosts.add(newHost)
    }

    /** Unregisters a stopping or destroyed [RpcTargetHost]. */
    fun unregister(oldHost: RpcTargetHost) {
        hosts.remove(oldHost)
    }

    /**
     * Returns the current [RpcTargetHost], or a composite delegate when multiple services are active.
     */
    fun current(): RpcTargetHost? {
        val snapshot = hosts.toList()
        return when (snapshot.size) {
            0 -> null
            1 -> snapshot.first()
            else -> CompositeRpcTargetHost(snapshot)
        }
    }
}

/**
 * Composite [RpcTargetHost] across multiple concurrently registered services (e.g., Media + Manual).
 */
internal class CompositeRpcTargetHost(
    private val delegates: List<RpcTargetHost>,
) : RpcTargetHost {

    override fun isMediaRpcRunning(): Boolean =
        delegates.any { it.isMediaRpcRunning() }

    override suspend fun pauseMediaRpcForPause() {
        delegates.forEach { if (it.isMediaRpcRunning()) it.pauseMediaRpcForPause() }
    }

    override suspend fun resumeMediaRpcAfterPause() {
        // Skip delegates that are already running so idle hosts are not resumed redundantly.
        delegates.forEach { if (!it.isMediaRpcRunning()) it.resumeMediaRpcAfterPause() }
    }

    override fun isManualRpcRunning(): Boolean =
        delegates.any { it.isManualRpcRunning() }

    override suspend fun pauseManualRpcForMedia() {
        delegates.forEach { if (it.isManualRpcRunning()) it.pauseManualRpcForMedia() }
    }

    override suspend fun resumeManualRpcAfterMedia() {
        // Skip delegates that are already running so idle hosts are not resumed redundantly.
        delegates.forEach { if (!it.isManualRpcRunning()) it.resumeManualRpcAfterMedia() }
    }

    override fun getActiveClonedInstanceIds(): Set<String> =
        delegates.flatMapTo(linkedSetOf()) { it.getActiveClonedInstanceIds() }

    override suspend fun pauseClonedRpcForMedia(instanceId: String) {
        delegates.forEach {
            if (instanceId in it.getActiveClonedInstanceIds()) {
                it.pauseClonedRpcForMedia(instanceId)
            }
        }
    }

    override suspend fun resumeClonedRpcAfterMedia(instanceId: String) {
        delegates.forEach {
            if (instanceId in it.getActiveClonedInstanceIds()) {
                it.resumeClonedRpcAfterMedia(instanceId)
            }
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CompositeRpcTargetHost) return false
        // Order-independent set comparison avoids spurious controller recreation on set reordering.
        return delegates.toSet() == other.delegates.toSet()
    }

    override fun hashCode(): Int = delegates.toSet().hashCode()
}