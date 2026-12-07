package kizzy.gateway

import kizzy.gateway.entities.presence.Presence
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Legacy fan-out WebSocket: one logical [DiscordWebSocket] that dispatches to one real
 * [DiscordWebSocketImpl] per parallel RPC instance.
 *
 * @Deprecated/unwired in production — MultiRpcManager creates one transport per session.
 * Kept correct for anyone who wires it later:
 *  - no duplicate throttler/debounce (KizzyRPC owns rate limiting in the live pipeline);
 *  - each socket is gated on its own READY state;
 *  - deduplication is computed on the FINAL per-socket payload, after applicationId/name
 *    mutation, so two distinct socket payloads can never collide on a pre-mutation hash.
 */
@Deprecated("Unwired legacy fan-out: MultiRpcManager creates one DiscordWebSocket per session")
class BroadcastDiscordWebSocket : DiscordWebSocket {

    override val coroutineContext = SupervisorJob() + Dispatchers.IO

    private class Entry(
        val instanceId: String,
        val appId: String,
        val socket: DiscordWebSocketImpl,
        val nameSuffix: String,
    )

    /** Standalone lock object: never lock on boxed primitives or value classes (ART). */
    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val json = Json { encodeDefaults = true }
    private val lastSentBySocket = HashMap<String, String>()

    override var onPresenceDropped: (() -> Unit)? = null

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
            lastSentBySocket.remove(instanceId)
        }
    }

    fun removeSocket(instanceId: String) {
        val removed = synchronized(lock) {
            lastSentBySocket.remove(instanceId)
            entries.remove(instanceId)
        }
        removed?.socket?.close()
    }

    fun socketCount(): Int = synchronized(lock) { entries.size }

    fun hasSocket(instanceId: String): Boolean = synchronized(lock) { entries.containsKey(instanceId) }

    fun hasConnectedSocket(): Boolean = synchronized(lock) {
        entries.values.any { it.socket.isWebSocketConnected() }
    }

    private fun snapshot(): List<Entry> = synchronized(lock) { entries.values.toList() }

    override suspend fun connect() {
        snapshot().forEach { entry ->
            launch { entry.socket.connect() }
        }
    }

    /** Pure fan-out: upstream KizzyRPC already owns coalescing, rate limit and dedupe. */
    override suspend fun sendActivity(presence: Presence): Boolean = sendNow(presence)

    private suspend fun sendNow(presence: Presence): Boolean {
        val sockets = snapshot()
        if (sockets.isEmpty()) return false
        val results = sockets.map { entry ->
            async {
                if (!entry.socket.isWebSocketConnected()) return@async false
                val finalPresence = presence.copy(
                    activities = presence.activities?.map { activity ->
                        activity?.copy(
                            applicationId = entry.appId.ifBlank { activity.applicationId },
                            // Discord de-duplicates activities with the same name, so a clone
                            // needs its own display name.
                            name = if (entry.nameSuffix.isBlank()) activity.name
                            else listOfNotNull(activity.name, entry.nameSuffix).joinToString(" • "),
                        )
                    },
                )
                // Best practice: dedupe on the EFFECTIVE payload for THIS socket.
                val effectiveJson = json.encodeToString(finalPresence)
                val alreadySent = synchronized(lock) { lastSentBySocket[entry.instanceId] == effectiveJson }
                if (alreadySent) return@async false
                val sent = runCatching { entry.socket.sendActivity(finalPresence) }.getOrDefault(false)
                if (sent) synchronized(lock) { lastSentBySocket[entry.instanceId] = effectiveJson }
                sent
            }
        }.awaitAll()
        return results.any { it }
    }

    override fun isWebSocketConnected(): Boolean = hasConnectedSocket()

    override fun getSessionId(): String? = synchronized(lock) {
        entries.values.firstOrNull { it.socket.isWebSocketConnected() }?.socket?.getSessionId()
    }

    override fun close() {
        synchronized(lock) { lastSentBySocket.clear() }
        val sockets = synchronized(lock) {
            val all = entries.values.toList()
            entries.clear()
            all
        }
        sockets.forEach { it.socket.close() }
    }
}
