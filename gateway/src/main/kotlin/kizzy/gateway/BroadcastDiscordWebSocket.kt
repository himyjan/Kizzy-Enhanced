package kizzy.gateway

import java.util.concurrent.atomic.AtomicBoolean
import kizzy.gateway.entities.presence.Presence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Legacy fan-out WebSocket: dispatches a logical [DiscordWebSocket] call across multiple
 * underlying [DiscordWebSocketImpl] instances (one per parallel RPC instance)[cite: 3].
 *
 * Kept wired-ready while [com.himyjan.kizzy.data.rpc.MultiRpcManager] owns per-session
 * transports in production:
 * - No extra debounce/throttling here (upstream RPC owns pacing and rate limiting)[cite: 3].
 * - Each child socket is gated on its own connected/READY state[cite: 3].
 * - Deduplication runs on each socket's FINAL post-mutation payload so distinct clones never
 *   collide on a pre-mutation payload[cite: 3].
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

    // Standalone lock object: never synchronize on boxed primitives or value classes on ART[cite: 3].
    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val lastSentBySocket = HashMap<String, String>()
    private val closed = AtomicBoolean(false)

    // Compact JSON serializer for deterministic per-socket payload deduplication.
    private val dedupeJson = Json {
        ignoreUnknownKeys = true
    }

    override var onPresenceDropped: (() -> Unit)? = null

    override var onCustomStatusChanged: ((String?) -> Unit)? = null

    override var onLoginRejected: (() -> Unit)? = null

    /**
     * Registers or replaces a child [socket] for [instanceId], closing any previous socket
     * for that same instance outside the lock to avoid holding locks during I/O[cite: 3].
     */
    fun addSocket(
        instanceId: String,
        appId: String,
        socket: DiscordWebSocketImpl,
        nameSuffix: String = "",
    ) {
        if (closed.get()) {
            socket.close()
            return
        }

        val replacedSocket = synchronized(lock) {
            val previous = entries.remove(instanceId)?.socket
            lastSentBySocket.remove(instanceId)
            socket.onPresenceDropped = { onPresenceDropped?.invoke() }
            entries[instanceId] = Entry(
                instanceId = instanceId.trim(),
                appId = appId.trim(),
                socket = socket,
                nameSuffix = nameSuffix.trim(),
            )
            previous
        }
        replacedSocket?.close()
    }

    /**
     * Removes and closes the child socket associated with [instanceId][cite: 3].
     */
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
        if (closed.get()) return
        snapshot().forEach { entry ->
            launch {
                try {
                    entry.socket.connect()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Individual socket failures should not cancel sibling connections.
                }
            }
        }
    }

    override suspend fun sendActivity(presence: Presence): Boolean = sendNow(presence)

    private suspend fun sendNow(presence: Presence): Boolean {
        if (closed.get()) return false
        val sockets = snapshot()
        if (sockets.isEmpty()) return false

        val results = sockets.map { entry ->
            async {
                if (!entry.socket.isWebSocketConnected()) return@async false

                val suffix = entry.nameSuffix
                val finalPresence = presence.copy(
                    activities = presence.activities?.map { activity ->
                        if (activity == null) return@map null
                        val resolvedAppId = entry.appId.ifEmpty { activity.applicationId }
                        val resolvedName = formatCloneActivityName(activity.name, suffix)
                        activity.copy(
                            applicationId = resolvedAppId,
                            name = resolvedName,
                            statusDisplayType = activity.statusDisplayType ?: 0,
                        )
                    },
                )

                // Deduplicate against the final per-socket payload after appId and name mutation[cite: 3].
                val effectivePayload = dedupeJson.encodeToString(finalPresence)
                val alreadySent = synchronized(lock) {
                    lastSentBySocket[entry.instanceId] == effectivePayload
                }
                if (alreadySent) return@async false

                val sent = try {
                    entry.socket.sendActivity(finalPresence)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }

                if (sent) {
                    synchronized(lock) {
                        lastSentBySocket[entry.instanceId] = effectivePayload
                    }
                }
                sent
            }
        }.awaitAll()

        return results.any { it }
    }

    /**
     * Appends [nameSuffix] once so Discord does not collapse parallel clone activities
     * that share the same title[cite: 3].
     */
    private fun formatCloneActivityName(baseName: String?, suffix: String): String? {
        if (suffix.isEmpty()) return baseName
        val current = baseName.orEmpty()
        val formattedSuffix = " • $suffix"
        if (current.endsWith(formattedSuffix)) return current
        return if (current.isEmpty()) suffix else "$current$formattedSuffix"
    }

    override fun isWebSocketConnected(): Boolean = hasConnectedSocket()

    override fun getSessionId(): String? = synchronized(lock) {
        entries.values.firstOrNull { it.socket.isWebSocketConnected() }?.socket?.getSessionId()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val sockets = synchronized(lock) {
            lastSentBySocket.clear()
            val all = entries.values.toList()
            entries.clear()
            all
        }
        sockets.forEach { entry ->
            entry.socket.onPresenceDropped = null
            entry.socket.close()
        }
        coroutineContext.cancel()
    }
}