package kizzy.gateway

import kizzy.gateway.entities.presence.Presence
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One logical WebSocket that fans every operation out to real, independent
 * [DiscordWebSocketImpl] connections - one per parallel RPC instance.
 *
 * Each socket carries its own token, application ID, sequence and heartbeat.
 * Presence is throttled dynamically: real changes and timeline jumps go out
 * quickly, identical updates are held until the maximum interval.
 */
class BroadcastDiscordWebSocket : DiscordWebSocket {

    override val coroutineContext = SupervisorJob() + Dispatchers.IO

    private class Entry(
        val instanceId: String,
        val appId: String,
        val socket: DiscordWebSocketImpl,
        val nameSuffix: String,
    )

    /**
     * Single standalone lock object guarding the following shared mutable state:
     *   - [entries] : active WebSocket connection instance map (CRUD)
     *   - [throttler] : [PresenceThrottler] last send time and presence snapshot
     *   - [pendingPresence] : pending Presence update awaiting dispatch
     *   - [flushJob] : deferred send coroutine job
     *
     * Android 18 (API 38) best practice:
     *   - Locks on a standalone [Any()] object; never locks on boxed primitive wrappers
     *     (Integer, Boolean, etc.) or Kotlin [value class], to avoid ART throwing on
     *     value-type synchronization in the new runtime.
     *   - Critical section performs in-memory state reads/writes only (Map CRUD, flag flips).
     *     **No network I/O, disk I/O, suspend calls, or [delay] inside the lock**, to avoid
     *     blocking concurrent access.
     *   - This class has only this single lock; no lock nesting, no deadlock.
     */
    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val throttler = PresenceThrottler()
    private var pendingPresence: Presence? = null
    private var flushJob: Job? = null

    override var onPresenceDropped: (() -> Unit)? = null

    /**
     * Add or replace the WebSocket connection for [instanceId].
     *
     * Lock scope: [entries] Map CRUD plus the socket's [onPresenceDropped] callback.
     * Critical section performs memory operations only; no network I/O.
     */
    fun addSocket(
        instanceId: String,
        appId: String,
        socket: DiscordWebSocketImpl,
        nameSuffix: String = "",
    ) {
        val callback: () -> Unit = { onPresenceDropped?.invoke() }
        synchronized(lock) {
            entries.remove(instanceId)?.socket?.close()
            socket.onPresenceDropped = callback
            entries[instanceId] = Entry(instanceId, appId, socket, nameSuffix)
        }
    }

    /**
     * Remove and close the WebSocket connection for [instanceId].
     *
     * Lock scope: [entries] Map removal only. The actual socket [close()] runs outside
     * the lock to avoid network I/O blocking concurrent access.
     */
    fun removeSocket(instanceId: String) {
        val removed = synchronized(lock) { entries.remove(instanceId) }
        removed?.socket?.close()
    }

    /** Return the number of active sockets. Lock scope: [entries] Map read-only query. */
    fun socketCount(): Int = synchronized(lock) { entries.size }

    /** Check whether [instanceId] has an active socket. Lock scope: [entries] Map read-only query. */
    fun hasSocket(instanceId: String): Boolean = synchronized(lock) { entries.containsKey(instanceId) }

    /** Check whether any socket is connected. Lock scope: [entries] Map read-only traversal. */
    fun hasConnectedSocket(): Boolean = synchronized(lock) {
        entries.values.any { it.socket.isWebSocketConnected() }
    }

    /** Snapshot all active entries for concurrent Presence dispatch. Lock scope: [entries] Map read-only snapshot. */
    private fun snapshot(): List<Entry> = synchronized(lock) { entries.values.toList() }

    override suspend fun connect() {
        snapshot().forEach { entry ->
            launch { entry.socket.connect() }
        }
    }

    override suspend fun sendActivity(presence: Presence): Boolean {
        val now = System.currentTimeMillis()
        // Best practice: all documented guarded fields are actually mutated under `lock`.
        // Previously throttler/pendingPresence/flushJob were touched unsynchronized.
        val waitMs = synchronized(lock) {
            val delayNeeded = throttler.delayFor(now, presence)
            pendingPresence = presence
            flushJob?.cancel()
            delayNeeded
        }
        if (waitMs <= 0L) {
            synchronized(lock) { flushJob = null }
            return sendNow(presence, now)
        }
        val job = launch {
            delay(waitMs)
            val pending = synchronized(lock) { pendingPresence }
            if (pending != null) sendNow(pending, System.currentTimeMillis())
            synchronized(lock) { flushJob = null }
        }
        synchronized(lock) { flushJob = job }
        return true
    }

    private suspend fun sendNow(presence: Presence, now: Long): Boolean {
        val sockets = snapshot()
        if (sockets.isEmpty()) return false
        val results = sockets.map { entry ->
            async {
                runCatching {
                    entry.socket.sendActivity(
                        presence.copy(
                            activities = presence.activities?.map { activity ->
                                activity?.copy(
                                    applicationId = entry.appId.ifBlank { activity.applicationId },
                                    // Discord de-duplicates activities with the same
                                    // name, so a clone needs its own display name.
                                    name = if (entry.nameSuffix.isBlank()) activity.name
                                    else listOfNotNull(activity.name, entry.nameSuffix)
                                        .joinToString(" • "),
                                )
                            },
                        ),
                    )
                }.getOrDefault(false)
            }
        }.awaitAll()
        // Best practice: throttle state is shared mutable state — mutate under the same lock.
        synchronized(lock) { throttler.markSent(now, presence) }
        return results.any { it }
    }

    override fun isWebSocketConnected(): Boolean = hasConnectedSocket()

    /**
     * Return the Session ID of the currently connected socket.
     *
     * Lock scope: [entries] Map read-only traversal and socket state query.
     * The returned [sessionId] is socket internal state; lock is released immediately after read.
     */
    override fun getSessionId(): String? = synchronized(lock) {
        entries.values.firstOrNull { it.socket.isWebSocketConnected() }?.socket?.getSessionId()
    }

    override fun close() {
        flushJob?.cancel()
        flushJob = null
        // Extract all socket snapshots and clear the Map inside the lock; actual
        // socket.close() runs outside the lock to avoid network I/O blocking concurrent access.
        val sockets = synchronized(lock) {
            val all = entries.values.toList()
            entries.clear()
            all
        }
        sockets.forEach { it.socket.close() }
    }
}
