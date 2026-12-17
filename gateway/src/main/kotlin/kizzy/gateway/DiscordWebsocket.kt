package kizzy.gateway

import kizzy.gateway.entities.presence.Presence
import kotlinx.coroutines.CoroutineScope

/**
 * Contract for a Discord Gateway WebSocket session capable of managing connection lifecycle,
 * sending presence updates, and notifying callers when active presence is lost or replaced.
 */
interface DiscordWebSocket : CoroutineScope {
    /**
     * Opens or re-opens the gateway connection.
     */
    suspend fun connect()

    /**
     * Sends a presence update over the active gateway session.
     *
     * @return `true` when the payload was handed to an active socket, or `false` when the
     *         connection was not ready (the caller should retain state and retry).
     */
    suspend fun sendActivity(presence: Presence): Boolean

    /**
     * Returns `true` when the underlying WebSocket session is open and writable.
     */
    fun isWebSocketConnected(): Boolean

    /**
     * Returns the current gateway `session_id` if one has been established, or `null` otherwise.
     */
    fun getSessionId(): String?

    /**
     * Intentionally closes the gateway session and clears any active presence if configured.
     */
    fun close()

    /**
     * Invoked when an active presence is dropped due to connection loss, session invalidation,
     * or a `SESSIONS_REPLACE` dispatch where our activity is no longer present.
     */
    var onPresenceDropped: (() -> Unit)?

    var onCustomStatusChanged: ((String?) -> Unit)?

    var onLoginRejected: (() -> Unit)?
}