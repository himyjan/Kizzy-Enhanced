package kizzy.gateway

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import kotlin.random.Random

/**
 * Gateway connection state machine. The gateway socket client (e.g. DiscordWebSocketImpl)
 * is the single source of truth; this coordinator mirrors its state so presence updates
 * are never sent into a closed or not-yet-ready socket.
 */
enum class GatewayConnectionState {
    DISCONNECTED,
    CONNECTING,
    IDENTIFYING,
    READY,
}

/**
 * Coordinates presence updates with a single source of truth for connection state,
 * coalescing rapid updates and deduplicating identical payloads per session.
 *
 * Usage:
 *   1. Call [onConnecting], [onIdentifying], [onReady], [onDisconnected] from the
 *      WebSocket lifecycle callbacks.
 *   2. Call [submitPresence] whenever a new presence payload is ready.
 *   3. The coordinator will debounce rapid updates, deduplicate identical payloads,
 *      and only send when the gateway is [READY].
 */
class PresenceGatewayCoordinator<TPresence : Any>(
    private val scope: CoroutineScope,
    private val serialize: (TPresence) -> String,
    private val coalesceDelayMs: Long = 200L,
    private val sendPresence: suspend (presence: TPresence) -> Boolean,
    private val ensureConnected: suspend () -> Unit,
) {

    private val _connectionState = MutableStateFlow(GatewayConnectionState.DISCONNECTED)
    val connectionState: StateFlow<GatewayConnectionState> = _connectionState.asStateFlow()

    private val mutex = Mutex()
    private var pendingPresence: TPresence? = null
    private var lastSentPayloadJson: String? = null
    private var sessionId: String? = null
    private var flushJob: kotlinx.coroutines.Job? = null
    private var reconnectAttempts = 0

    fun onConnecting() {
        _connectionState.value = GatewayConnectionState.CONNECTING
    }

    fun onIdentifying() {
        _connectionState.value = GatewayConnectionState.IDENTIFYING
    }

    fun onReady(newSessionId: String?) {
        reconnectAttempts = 0
        if (newSessionId != null && newSessionId != sessionId) {
            sessionId = newSessionId
            lastSentPayloadJson = null
        }
        _connectionState.value = GatewayConnectionState.READY
        scheduleFlush(delayMs = 0L)
    }

    fun onDisconnected() {
        _connectionState.value = GatewayConnectionState.DISCONNECTED
    }

    /**
     * Submit a presence object. Only the latest payload is kept; rapid
     * submissions coalesce into a single send after [coalesceDelayMs].
     */
    suspend fun submitPresence(presence: TPresence) {
        mutex.withLock {
            pendingPresence = presence
        }
        scheduleFlush(delayMs = coalesceDelayMs)
    }

    private fun scheduleFlush(delayMs: Long) {
        flushJob?.cancel()
        flushJob = scope.launch {
            if (delayMs > 0L) {
                delay(delayMs)
            }
            flushPendingIfReady()
        }
    }

    /**
     * Flush the pending payload if the gateway is ready. Returns true if sent.
     */
    private suspend fun flushPendingIfReady(): Boolean {
        mutex.withLock {
            val presence = pendingPresence ?: return false
            val encoded = serialize(presence)

            // Deduplicate: skip if identical to last sent.
            if (encoded == lastSentPayloadJson) {
                pendingPresence = null
                return false
            }

            // If not ready, attempt to connect (unless already connecting/identifying).
            if (_connectionState.value != GatewayConnectionState.READY) {
                if (_connectionState.value == GatewayConnectionState.DISCONNECTED) {
                    try {
                        ensureConnected()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        scheduleReconnectWithBackoff()
                    }
                }
                return false
            }

            val sent = try {
                sendPresence(presence)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onDisconnected()
                scheduleReconnectWithBackoff()
                false
            }

            if (sent) {
                lastSentPayloadJson = encoded
                pendingPresence = null
                return true
            }
            return false
        }
    }

    private fun scheduleReconnectWithBackoff() {
        reconnectAttempts += 1
        val baseDelayMs = min(30_000L, 1_000L * (1L shl min(reconnectAttempts, 5)))
        val jitterMs = Random.nextLong(0L, 500L)
        scope.launch {
            delay(baseDelayMs + jitterMs)
            if (_connectionState.value == GatewayConnectionState.DISCONNECTED && pendingPresence != null) {
                flushPendingIfReady()
            }
        }
    }

    fun shutdown() {
        flushJob?.cancel()
        flushJob = null
        _connectionState.value = GatewayConnectionState.DISCONNECTED
    }
}
