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
 * Best practices implemented here:
 *   1. Single source of truth for identity & connection state.
 *      Connection state transitions (CONNECTING -> IDENTIFYING -> READY -> DISCONNECTED)
 *      are the gatekeeper for all presence sends.
 *   2. Gate sends on readiness. Presence is only dispatched when the gateway is [READY].
 *      If not ready, the update is buffered and retried once READY.
 *   3. Serialize writes. A [Mutex] guards pending presence state so concurrent
 *      submitPresence() calls from multiple services/threads don't race.
 *   4. Debounce + coalesce bursts. Rapid submitPresence() calls within
 *      [coalesceDelayMs] collapse into a single send, preventing UI/media metadata
 *      ticks from flooding the socket.
 *   5. Deduplicate identical payloads. The serialized payload is compared against
 *      [lastSentPayloadJson]; identical consecutive payloads are skipped.
 *   6. Session-aware reset. On new session ID (fresh READY after reconnect),
 *      [lastSentPayloadJson] is cleared so the first presence on the new session
 *      is always sent.
 *   7. Bounded exponential backoff with jitter on reconnect. Prevents tight retry
 *      loops during prolonged outages.
 *   8. Cancellation safety. CancellationException is always rethrown inside
 *      suspending try/catch blocks.
 *
 * Usage:
 *   1. Call [onConnecting], [onIdentifying], [onReady], [onDisconnected] from the
 *      WebSocket lifecycle callbacks.
 *   2. Call [submitPresence] whenever a new presence payload is ready.
 *   3. Call [shutdown] when the service/activity is torn down.
 *
 * Tuning notes:
 *   - coalesceDelayMs (default 200ms): Balance UI snappiness vs. socket chatter.
 *     Lower = faster presence updates; higher = fewer sends during rapid metadata
 *     changes (track switches, seeks, pauses). 150–300 ms is a practical range.
 *   - The deduplication window is unbounded per session; it resets only on new
 *     session ID via [onReady].
 */
@Deprecated("Unwired legacy duplicate: KizzyRPC owns gating/throttle/dedupe, DiscordWebSocketImpl owns READY gating and serialized writes")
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

    /**
     * Called when the gateway reaches READY with a (possibly new) session ID.
     * Resets the deduplication cache on session change so the first presence on
     * the new session is always transmitted. Schedules an immediate flush of any
     * buffered presence.
     */
    fun onReady(newSessionId: String?) {
        reconnectAttempts = 0
        sessionId = newSessionId
        // Best practice: clear dedupe state on EVERY READY/RESUMED, not just when the
        // session ID changes, so the first presence after a reconnect is never dropped.
        lastSentPayloadJson = null
        _connectionState.value = GatewayConnectionState.READY
        scheduleFlush(delayMs = 0L)
    }

    fun onDisconnected() {
        _connectionState.value = GatewayConnectionState.DISCONNECTED
        // Best practice: stale dedupe/pending state must not survive a disconnect.
        lastSentPayloadJson = null
        pendingPresence = null
        sessionId = null
        flushJob?.cancel()
        flushJob = null
    }

    /**
     * Submit a presence object. Only the latest payload is retained; rapid
     * submissions coalesce into a single send after [coalesceDelayMs].
     * Cancellation-safe: CancellationException propagates from the flush job.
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
     *
     * Cancellation boundaries: CancellationException is rethrown; other exceptions
     * trigger reconnect-with-backoff and return false.
     */
    private suspend fun flushPendingIfReady(): Boolean {
        mutex.withLock {
            val presence = pendingPresence ?: return false
            val encoded = serialize(presence)

            // Deduplicate: skip if identical to last sent payload on this session.
            if (encoded == lastSentPayloadJson) {
                pendingPresence = null
                return false
            }

            // If not ready, buffer the presence and attempt to connect only if
            // fully disconnected (not already connecting/identifying).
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

    /**
     * Schedules reconnection with bounded exponential backoff plus jitter.
     * Base delay doubles per attempt (1s, 2s, 4s, 8s, 16s, 32s), capped at
     * [RECONNECT_MAX_DELAY_MS], plus up to 500 ms jitter to avoid thundering
     * herd when multiple clients recover simultaneously.
     */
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

    /** Cancels pending flush jobs and resets connection state to DISCONNECTED. */
    fun shutdown() {
        flushJob?.cancel()
        flushJob = null
        _connectionState.value = GatewayConnectionState.DISCONNECTED
    }
}
