package kizzy.gateway

import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.domain.interfaces.NoOpLogger
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.headers
import io.ktor.http.HttpHeaders
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readReason
import io.ktor.websocket.readText
import kizzy.gateway.entities.Heartbeat
import kizzy.gateway.entities.Identify
import kizzy.gateway.entities.Identify.Companion.toIdentifyPayload
import kizzy.gateway.entities.Identify.Companion.toMinimalIdentifyPayload
import kizzy.gateway.entities.OutgoingPayload
import kizzy.gateway.entities.Payload
import kizzy.gateway.entities.PayloadData
import kizzy.gateway.entities.Ready
import kizzy.gateway.entities.Resume
import kizzy.gateway.entities.SessionReplaceEntry
import kizzy.gateway.entities.op.OpCode
import kizzy.gateway.entities.op.OpCode.DISPATCH
import kizzy.gateway.entities.op.OpCode.HEARTBEAT
import kizzy.gateway.entities.op.OpCode.HEARTBEAT_ACK
import kizzy.gateway.entities.op.OpCode.HELLO
import kizzy.gateway.entities.op.OpCode.IDENTIFY
import kizzy.gateway.entities.op.OpCode.INVALID_SESSION
import kizzy.gateway.entities.op.OpCode.PRESENCE_UPDATE
import kizzy.gateway.entities.op.OpCode.RECONNECT
import kizzy.gateway.entities.op.OpCode.RESUME
import kizzy.gateway.entities.presence.Activity
import kizzy.gateway.entities.presence.ActivityButton
import kizzy.gateway.entities.presence.Assets
import kizzy.gateway.entities.presence.Metadata
import kizzy.gateway.entities.presence.Presence
import kizzy.gateway.entities.presence.Timestamps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.text.Charsets.UTF_8
import kotlin.time.Duration.Companion.milliseconds

/**
 * Discord Gateway WebSocket client implementing OP 2 IDENTIFY, presence updates,
 * heartbeats, session resume, and reconnection with exponential backoff.
 *
 * Best practices implemented here:
 *   1. Single source of truth for identity: [effectiveIdentifyProfile] is shared
 *      across User-Agent header, X-Super-Properties header, and IDENTIFY payload.
 *      Raw account tokens are normalized to a coherent web profile; OAuth2 Bearer
 *      tokens keep the caller-supplied profile. No synthetic flags or library leaks.
 *   2. Gate sends on readiness: [sendActivity] waits for socket connection
 *      (with timeout) before sending PRESENCE_UPDATE; drops updates if not
 *      connected within [CONNECT_WAIT_TIMEOUT_MS].
 *   3. Serialize writes: [sendMutex] guards all WebSocket send() calls so
 *      concurrent presence updates don't interleave or corrupt frames.
 *   4. Connection lifecycle mutex: [connectionMutex] guards connect/disconnect/
 *      reconnect transitions; never nested with [sendMutex] to avoid deadlock.
 *   5. Exponential backoff with jitter on reconnect: base delay doubles per
 *      attempt (capped at [RECONNECT_MAX_DELAY_MS]) plus up to
 *      [RECONNECT_JITTER_MAX_MS] jitter to avoid thundering herd.
 *   6. Cancellation safety: [CancellationException] is always rethrown inside
 *      suspending try/catch blocks; structured concurrency preserved.
 *   7. Heartbeat with zombie detection: if a heartbeat ACK isn't received
 *      before the next heartbeat is due, the connection is treated as zombie
 *      and reconnected.
 *   8. Session resume: [RESUME] is sent when sessionId + sequence are available;
 *      [IDENTIFY] is sent for fresh or non-resumable sessions.
 *   9. Non-resumable close codes (4004, 4010–4014) trigger deliberate close
 *      with LOGIN_REJECTED event instead of infinite reconnect loops.
 *   10. Generation-based stale connection replacement: connect() increments a
 *       generation counter; superseded connection jobs are detected and
 *       discarded via `gen != generation` checks.
 *
 * NOTE ON PLATFORM COMPATIBILITY:
 *   This class references only kotlin.io.encoding.Base64 (multiplatform) and
 *   does NOT use android.os.Build, making it usable from pure-JVM test targets.
 *   ClientIdentityProfile values are injected by the DI layer (GatewayModule)
 *   which supplies device-specific strings on Android and defaults in tests.
 */
sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data object Connecting : ConnectionState
    data class Reconnecting(val attempt: Int) : ConnectionState
    data object Connected : ConnectionState
}

/**
 * Discord Gateway WebSocket client handling IDENTIFY/RESUME, heartbeats with zombie detection,
 * presence dispatch, generation-guarded reconnection, and non-resumable close codes[cite: 5].
 */
open class DiscordWebSocketImpl(
    private var token: String,
    private val logger: Logger = NoOpLogger,
    private var identifyProfile: ClientIdentityProfile = ClientIdentityProfile.desktopDefault(
        clientVersion = DEFAULT_CLIENT_VERSION,
        clientBuildNumber = DEFAULT_CLIENT_BUILD_NUMBER,
    ),
    externalScope: CoroutineScope? = null,
    private val isOnlineState: StateFlow<Boolean>? = null,
    private val trackAsPrimaryInstance: Boolean = true,
    private val logTag: String = "Gateway",
) : DiscordWebSocket {

    companion object {
        @Volatile
        var instance: DiscordWebSocketImpl? = null

        /**
         * Shared, process-wide auth gate. A token rejected with 4004 latches here so every
         * gateway instance stops opening sockets with that credential until a different token
         * is saved. Transport actions are already owned by each [DiscordWebSocketImpl] (its own
         * close/reconnect handling), so the gate's transport is a no-op.
         */
        private val authGate = GatewayAuthGate(
            transport = object : GatewayTransport {
                override fun cancelReconnectJobs() = Unit
                override fun closeSocket(code: Int, reason: String) = Unit
                override fun scheduleReconnect(delayMs: Long, allowResume: Boolean) = Unit
            },
            clearResumeCursor = {},
            onStateChanged = {},
        )

        /** Sanitizes a token for the terminal-rejection check. */
        internal fun sanitizeToken(raw: String?): String? = GatewayAuthGate.sanitizeToken(raw)

        /**
         * Fingerprints already reported via [RpcEvent.LOGIN_REJECTED]. Upper layers poll
         * `connect()` on every media tick; reporting once per rejected credential prevents
         * the terminal 4004 state from repeatedly spamming logs / quarantine callbacks.
         */
        private val reportedRejectedTokenFingerprints = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        /** Clears the terminal-auth latch when the user switches connection method. */
        fun clearAuthLatchForMethodSwitch() {
            authGate.onConnectionMethodChanged()
            reportedRejectedTokenFingerprints.clear()
        }

        private const val GATEWAY_URL = "wss://gateway.discord.gg/?v=10&encoding=json"
        private const val DEFAULT_CLIENT_VERSION = IdentityProfileMatrix.DESKTOP_CLIENT_VERSION
        private const val DEFAULT_CLIENT_BUILD_NUMBER = IdentityProfileMatrix.DESKTOP_CLIENT_BUILD_NUMBER

        // Coherent web-client build for raw user/self-bot account tokens. It is kept for
        // consistency validation only: account-token IDENTIFY and X-Super-Properties emit
        // upstream Kizzy's minimal `{os, browser, device}` block (no version/build spoofing).
        private const val ACCOUNT_WEB_CLIENT_BUILD_NUMBER = IdentityProfileMatrix.ACCOUNT_WEB_CLIENT_BUILD_NUMBER

        /**
         * Canonical client identity for raw user/self-bot account tokens obtained from
         * WebView / pasted account-token login.
         *
         * Upstream Kizzy sends only `{os, browser, device}` for account tokens and does
         * not get 4004. Kizzy-Enhanced's Platform Spoofer previously sent a fabricated
         * hybrid ("Discord Android" + desktop/iOS `16.3.8` / `16388`), which Discord's
         * gateway anti-abuse rejects with 4004 Authentication failed. Normalizing to
         * this coherent web profile (and emitting minimal properties with no library
         * name or version/build leak) fixes that while leaving OAuth2 Bearer and local
         * Discord IPC completely untouched.
         */
        internal val ACCOUNT_TOKEN_IDENTITY_PROFILE: ClientIdentityProfile =
            IdentityProfileMatrix.ACCOUNT_TOKEN

        private const val HANDSHAKE_TIMEOUT_MS = 30_000L
        private const val STUCK_CONNECT_MS = 45_000L
        private const val CONNECT_WAIT_TIMEOUT_MS = 15_000L
        private const val INVALID_SESSION_RESUME_MIN_MS = 1_000L
        private const val INVALID_SESSION_RESUME_MAX_MS = 5_000L
        private const val INVALID_SESSION_IDENTIFY_DELAY_MS = 150L
        private const val RECONNECT_BASE_DELAY_MS = 2_000L
        private const val RECONNECT_MAX_DELAY_MS = 60_000L
        private const val RECONNECT_JITTER_MAX_MS = 1_000L
        private const val RECONNECT_MAX_BACKOFF_SHIFT = 5
        private const val CLOSE_RECONNECT_CODE: Short = 4000
        private const val CUSTOM_STATUS_TYPE = 4
        /** Minimum gap between two SESSIONS_REPLACE-driven re-applies (avoids ping-pong). */
        private const val PRESENCE_DROP_REAPPLY_COOLDOWN_MS = 2_000L

        private val NON_RESUMABLE_CLOSE_CODES = setOf(4004, 4010, 4011, 4012, 4013, 4014)
        /**
         * Discord allows only `max_concurrency` IDENTIFYs per 5-second window (typically 1 for
         * user/self-bot account tokens). Pacing multiple self-bot RPC sessions faster than that
         * triggers OP 9 Invalid Session -> re-IDENTIFY storms and 4004 Authentication failed.
         * OAuth2 Bearer sessions keep the original cadence so their startup is unchanged.
         */
        internal const val ACCOUNT_IDENTIFY_MIN_GAP_MS = 5_000L
        private const val ACCOUNT_IDENTIFY_JITTER_MIN_MS = 250L
        private const val ACCOUNT_IDENTIFY_JITTER_MAX_MS = 1_000L
        internal const val OAUTH2_IDENTIFY_MIN_GAP_MS = 1_800L
        private const val OAUTH2_IDENTIFY_JITTER_MAX_MS = 600L

        /**
         * Process-wide IDENTIFY rate limiter shared by all gateway sockets.
         *
         * Uses a monotonic clock (`System.nanoTime`) so wall-clock adjustments cannot shorten
         * or inflate the cooldown, and holds [mutex] across the wait so concurrent sessions
         * are serialized through one bucket rather than all sleeping in parallel.
         */
        private object IdentifyGate {
            private val mutex = Mutex()
            private var lastIdentifyAtNanos: Long = 0L

            suspend fun pace(isAccountToken: Boolean, onBeforeDelay: () -> Unit = {}) {
                val minGapMs = if (isAccountToken) ACCOUNT_IDENTIFY_MIN_GAP_MS else OAUTH2_IDENTIFY_MIN_GAP_MS
                val jitterMs = if (isAccountToken) {
                    // Account tokens need a strictly >5s gap (plus jitter) to stay outside the
                    // 5-second session-start bucket even with network/scheduling variance.
                    Random.nextLong(ACCOUNT_IDENTIFY_JITTER_MIN_MS, ACCOUNT_IDENTIFY_JITTER_MAX_MS + 1)
                } else {
                    Random.nextLong(0L, OAUTH2_IDENTIFY_JITTER_MAX_MS + 1)
                }
                mutex.lock()
                try {
                    val now = System.nanoTime()
                    val earliestNext = lastIdentifyAtNanos + (minGapMs + jitterMs) * 1_000_000L
                    val waitMs = ((earliestNext - now).coerceAtLeast(0L)) / 1_000_000L
                    if (waitMs > 0L) {
                        onBeforeDelay()
                        delay(waitMs)
                    }
                    lastIdentifyAtNanos = System.nanoTime()
                } finally {
                    mutex.unlock()
                }
            }
        }
    }

    override var onPresenceDropped: (() -> Unit)? = null

    override var onCustomStatusChanged: ((String?) -> Unit)? = null

    override var onLoginRejected: (() -> Unit)? = null

    /** Last time a dropped activity triggered a re-apply, guarded by cooldown. */
    @Volatile
    internal var lastPresenceDropReapplyMs = 0L

    @Volatile
    internal var lastSentActivityApplicationId: String? = null

    @Volatile
    internal var lastSentActivityName: String? = null

    /**
     * Ktor HTTP client used for the WebSocket connection.
     * Uses OkHttp engine with WebSockets plugin installed.
     * Timeouts are conservative to handle mobile network variability.
     */
    private val client: HttpClient = HttpClient(OkHttp) {
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            requestTimeoutMillis = 30_000
            socketTimeoutMillis = 30_000
        }
        install(WebSockets)
        engine {
            config {
                followRedirects(true)
                retryOnConnectionFailure(true)
            }
        }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val scopeJob = SupervisorJob(externalScope?.coroutineContext?.get(Job))
    override val coroutineContext: CoroutineContext = scopeJob + Dispatchers.Default

    /**
     * Coroutine mutex guarding the WebSocket connection lifecycle.
     *
     * Protects: websocket, sequence, sessionId, resumeGatewayUrl, connected,
     * deliberateClose, reconnectAttempts, reconnectScheduled, awaitingHeartbeatAck,
     * connectionJob, reconnectJob, heartbeatJob, generation.
     *
     * Lock holds memory state reads/writes and coroutine start/cancel only —
     * NO network I/O or long blocking operations. Not nested with sendMutex.
     */
    private val connectionMutex = Mutex()

    /**
     * Coroutine mutex guarding WebSocket message sending.
     *
     * Protects: websocket.isActive and websocket.send() calls.
     * Not nested with connectionMutex — single lock level, no deadlock.
     */
    private val sendMutex = Mutex()

    @Volatile
    private var websocket: DefaultClientWebSocketSession? = null

    @Volatile
    private var sequence = 0

    @Volatile
    private var sessionId: String? = null

    @Volatile
    private var resumeGatewayUrl: String? = null

    @Volatile
    private var connected = false

    @Volatile
    private var deliberateClose = false
    /** Last reported non-retryable profile error; suppressed on subsequent ticks. */
    private var invalidProfileReported: String? = null

    @Volatile
    private var reconnectAttempts = 0

    @Volatile
    private var reconnectScheduled = false

    @Volatile
    private var awaitingHeartbeatAck = false

    @Volatile
    private var connectionJob: Job? = null

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var heartbeatJob: Job? = null

    @Volatile
    private var generation = 0

    @Volatile
    private var connectStartedAtNanos = 0L

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _gatewayEvents = MutableSharedFlow<Payload>(replay = 1, extraBufferCapacity = 64)
    val gatewayEvents: SharedFlow<Payload> = _gatewayEvents.asSharedFlow()

    /**
     * Returns the single profile that drives all three outbound identity representations
     * (User-Agent, X-Super-Properties, IDENTIFY properties) for this socket.
     *
     * Raw account tokens use [ACCOUNT_TOKEN_IDENTITY_PROFILE] with minimal properties;
     * OAuth2 Bearer/Bot tokens keep the caller-supplied [identifyProfile] unchanged.
     */
    internal fun effectiveIdentifyProfile(): ClientIdentityProfile =
        effectiveIdentifyProfileFor(token)

    private fun effectiveIdentifyProfileFor(rawToken: String?): ClientIdentityProfile {
        val sanitized = GatewayAuthGate.sanitizeToken(rawToken)
        val shape = if (sanitized == null) IdentifyTokenShape.RAW_OTHER else identifyTokenShape(sanitized)
        return if (shape.hasAuthPrefix) identifyProfile else ACCOUNT_TOKEN_IDENTITY_PROFILE
    }

    private fun isAccountTokenFor(rawToken: String?): Boolean =
        !identifyTokenShape(GatewayAuthGate.sanitizeToken(rawToken).orEmpty()).hasAuthPrefix

    /**
     * Builds base64-encoded X-Super-Properties from [effectiveIdentifyProfile].
     * Account tokens use upstream Kizzy's minimal `{os, browser, device}` block so the
     * header never contradicts the minimal IDENTIFY properties.
     */
    private fun buildSuperPropertiesBase64(): String {
        val profile = effectiveIdentifyProfile()
        return if (isAccountTokenFor(token)) {
            profile.encodeMinimalSuperPropertiesBase64(json)
        } else {
            profile.encodeSuperPropertiesBase64(json)
        }
    }

    private fun buildUserAgent(): String {
        val profile = effectiveIdentifyProfile()
        return if (isAccountTokenFor(token)) profile.buildMinimalUserAgent() else profile.buildUserAgent()
    }

    override suspend fun connect() {
        if (isOnlineState?.value == false) {
            logger.w(logTag, "Connect skipped: device is offline")
            return
        }
        // Refuse to open a socket with a credential Discord already rejected (4004/4014).
        // Only a genuinely different saved token clears this latch.
        // Fail fast before opening a socket if the selected identity profile is invalid.
        // Otherwise Discord replies to HELLO with heartbeats only and never sends READY,
        // leaving a zombie socket that stalls presence for 15s per tick.
        val connectProfile = effectiveIdentifyProfile()
        val connectIssue = IdentityProfileMatrix.validate(connectProfile)
        if (connectIssue != null) {
            if (invalidProfileReported != connectIssue) {
                invalidProfileReported = connectIssue
                logger.e(logTag, "Refusing gateway connect with inconsistent client profile: $connectIssue")
                emitEvent(RpcEvent.INVALID_CLIENT_PROFILE, "Invalid client identity: $connectIssue")
            }
            _connectionState.value = ConnectionState.Disconnected
            return
        }
        // Refuse to open a socket with a credential Discord already rejected (4004/4014).
        // Only a genuinely different saved token clears this latch.
        if (!authGate.canOpenSocket(token)) {
            val sanitized = sanitizeToken(token)
            val present = sanitized != null
            val state = authGate.currentState()
            if (present &&
                (state is GatewaySessionState.NeedsReauth || state is GatewaySessionState.ConfigError) &&
                reportedRejectedTokenFingerprints.add(GatewayAuthGate.fingerprintOf(sanitized))
            ) {
                // First time this credential is reported after rejection: emit the user-facing
                // login-required signal once, then stop re-emitting on every media tick / retry.
                logger.w(logTag, "Connect skipped: token unusable or rejected " +
                    "(tokenPresent=$present, state=$state)")
                emitEvent(RpcEvent.LOGIN_REJECTED, "Authentication required. Please log in again.")
            } else {
                // Latched credential already reported — only debug-log so media ticks don't
                // repeatedly print LOGIN_REJECTED / spam MultiRpcManager quarantine callbacks.
                logger.d(logTag, "Connect skipped: token rejected and already reported " +
                    "(tokenPresent=$present, state=$state)")
            }
            return
        }
        authGate.onConnecting()
        if (isWebSocketConnected()) {
            logger.d(logTag, "Connect called while already connected; keeping it")
            return
        }

        connectionMutex.withLock {
            if (trackAsPrimaryInstance) {
                instance = this
            }
            deliberateClose = false

            val live = connectionJob
            if (live != null && live.isActive) {
                val ageMs = (System.nanoTime() - connectStartedAtNanos) / 1_000_000L
                if (connected || ageMs < STUCK_CONNECT_MS) {
                    logger.i(logTag, "Connect called while a connection is already open or opening (${ageMs}ms); keeping it")
                    return
                }
                logger.w(logTag, "Connection stuck for ${ageMs}ms; replacing it")
                generation++
                live.cancel()
                closeSocketQuietly(websocket, CLOSE_RECONNECT_CODE, "Replacing stuck connection")
                websocket = null
                connected = false
            }

            _connectionState.value = ConnectionState.Connecting
            cancelReconnectJob()
            reconnectAttempts = 0
            startConnectionLocked()
        }
    }

    private fun startConnectionLocked() {
        val gen = ++generation
        connectStartedAtNanos = System.nanoTime()
        // Raw user/self-bot account tokens use upstream Kizzy's bare WebSocket handshake
        // (no synthetic X-Super-Properties / User-Agent), while OAuth2 Bearer keeps the
        // coherent profile headers that its presence flow requires.
        val isAccountToken = isAccountTokenFor(token)
        val superProps = if (isAccountToken) null else buildSuperPropertiesBase64()
        val userAgent = if (isAccountToken) null else buildUserAgent()

        connectionJob = launch {
            try {
                val wsUrl = resumeGatewayUrl ?: GATEWAY_URL
                logger.i(logTag, "Opening gateway connection: $wsUrl (accountToken=$isAccountToken)")
                val session = withTimeout(HANDSHAKE_TIMEOUT_MS) {
                    client.webSocketSession(wsUrl) {
                        if (superProps != null) {
                            headers {
                                append("X-Super-Properties", superProps)
                                append(HttpHeaders.UserAgent, userAgent!!)
                            }
                        }
                    }
                }

                if (gen != generation || deliberateClose) {
                    closeSocketQuietly(session, CLOSE_RECONNECT_CODE, "Superseded connection")
                    return@launch
                }

                websocket = session

                session.incoming.receiveAsFlow().collect { frame ->
                    if (gen != generation) return@collect
                    when (frame) {
                        is Frame.Text -> onMessage(frame.readText(), gen)
                        is Frame.Close -> {
                            val reason = frame.readReason()
                            logger.w(
                                logTag,
                                "WebSocket close frame: code=${reason?.code}, reason=${reason?.message ?: "none"}"
                            )
                        }
                        else -> {}
                    }
                }

                if (gen == generation) {
                    handleClose(session, gen)
                } else {
                    logger.i(logTag, "Replaced connection finished")
                }
            } catch (e: CancellationException) {
                // Always rethrow cancellation so structured concurrency is preserved.
                throw e
            } catch (e: Exception) {
                if (gen != generation) return@launch
                logger.e(logTag, e.message ?: "Gateway connection error")
                emitEvent(RpcEvent.ERROR, e.message ?: "Gateway connection error")
                scheduleReconnect(gen)
            }
        }
    }

    private suspend fun scheduleReconnect(expectedGen: Int) {
        // Pause reconnect loops while offline; resume only after isOnlineState transitions back to true.
        if (isOnlineState?.value == false || deliberateClose || reconnectScheduled || expectedGen != generation) return
        reconnectScheduled = true
        cancelHeartbeatJob()
        connected = false

        reconnectJob = launch {
            val attempt = reconnectAttempts++
            val backoff = (RECONNECT_BASE_DELAY_MS shl attempt.coerceAtMost(RECONNECT_MAX_BACKOFF_SHIFT))
                .coerceAtMost(RECONNECT_MAX_DELAY_MS)
            val jitter = Random.nextLong(0L, RECONNECT_JITTER_MAX_MS)
            val totalDelay = backoff + jitter

            logger.w(logTag, "Reconnecting in ${totalDelay}ms (attempt ${attempt + 1})")
            emitEvent(RpcEvent.RECONNECTING, "Reconnecting to gateway")
            delay(totalDelay)

            connectionMutex.withLock {
                reconnectScheduled = false
                if (deliberateClose || expectedGen != generation) return@launch
                _connectionState.value = ConnectionState.Reconnecting(attempt + 1)
                if (connectionJob?.isActive == true) {
                    logger.i(logTag, "Reconnect skipped: a connection is already open or opening")
                    return@launch
                }
                startConnectionLocked()
            }
        }
    }

    private suspend fun onMessage(jsonString: String, gen: Int) {
        if (gen != generation) return
        val payload = json.decodeFromString<Payload>(jsonString)
        logger.d(logTag, "Received op:${payload.op}, seq:${payload.s}, event:${payload.t}")

        payload.s?.let { sequence = it }
        _gatewayEvents.tryEmit(payload)

        when (payload.op) {
            DISPATCH -> {
                payload.handleDispatch(jsonString)
                if (payload.t == "SESSIONS_REPLACE") {
                    handleSessionsReplace(jsonString)
                }
            }
            HEARTBEAT -> sendHeartBeat()
            RECONNECT -> reconnectWebSocket()
            INVALID_SESSION -> handleInvalidSession(jsonString, gen)
            HELLO -> handleHello(jsonString, gen)
            HEARTBEAT_ACK -> {
                awaitingHeartbeatAck = false
                logger.d(logTag, "Heartbeat ACK received")
            }
            else -> {}
        }
    }

    open fun Payload.handleDispatch(jsonString: String) {
        when (this.t.toString()) {
            "READY" -> {
                val ready = decodePayloadData<Ready>(jsonString) ?: return
                sessionId = ready.sessionId
                resumeGatewayUrl = ready.resumeGatewayUrl
                    ?.takeIf { it.isNotBlank() }
                    ?.let { "$it/?v=10&encoding=json" }
                logger.i(logTag, "resume_gateway_url updated to $resumeGatewayUrl")
                logger.i(logTag, "session_id updated to $sessionId")
                connected = true
                reconnectAttempts = 0
                _connectionState.value = ConnectionState.Connected
                onPresenceDropped?.invoke()
            }
            "RESUMED" -> {
                logger.i(logTag, "Session Resumed")
                connected = true
                reconnectAttempts = 0
                _connectionState.value = ConnectionState.Connected
                // A resumed session usually lost its activity; restore it.
                onPresenceDropped?.invoke()
            }
            else -> {}
        }
    }

    private suspend fun handleInvalidSession(jsonString: String, gen: Int) {
        val resumable = runCatching {
            json.decodeFromString<PayloadData<Boolean>>(jsonString).d
        }.getOrNull() ?: false

        if (isOnlineState?.value == false || gen != generation || deliberateClose) return

        if (resumable && sequence > 0 && !sessionId.isNullOrBlank()) {
            logger.i(logTag, "Invalid session (resumable) — resuming")
            delay(Random.nextLong(INVALID_SESSION_RESUME_MIN_MS, INVALID_SESSION_RESUME_MAX_MS))
            if (gen == generation && !deliberateClose) sendResume()
        } else {
            logger.i(logTag, "Invalid session (not resumable) — identifying again")
            resetSessionState()
            delay(INVALID_SESSION_IDENTIFY_DELAY_MS + Random.nextLong(0L, 1_200L))
            if (gen == generation && !deliberateClose) sendIdentify()
        }
    }

    private suspend fun handleHello(jsonString: String, gen: Int) {
        if (gen != generation || deliberateClose) return
        if (sequence > 0 && !sessionId.isNullOrBlank()) {
            sendResume()
        } else {
            sendIdentify()
        }
        val interval = decodePayloadData<Heartbeat>(jsonString)?.heartbeatInterval ?: return
        logger.i(logTag, "Setting heartbeatInterval=$interval")
        startHeartbeatJob(interval, gen)
    }

    /**
     * Handles a SESSIONS_REPLACE dispatch. If Discord dropped our activity, ask the
     * owner to re-apply it — rate-limited so multiple local gateway sessions cannot
     * ping-pong presence updates indefinitely.
     */
    internal fun handleSessionsReplace(jsonString: String) {
        val sessions = runCatching {
            json.decodeFromString<PayloadData<List<SessionReplaceEntry>>>(jsonString).d
        }.getOrNull()
        if (sessions != null) {
            // Diagnostic: list every activity Discord currently holds for this account. If
            // only one of several RPC sessions appears, Discord is evicting the others on
            // SESSIONS_REPLACE rather than us failing to send SET_ACTIVITY.
            val visibleActivities = sessions.asSequence()
                .flatMap { it.activities.asSequence() }
                .filter { it.type != CUSTOM_STATUS_TYPE }
                .map { a -> "${a.applicationId ?: "?"}:${a.name ?: "?"}" }
                .toList()
            logger.d(logTag, "SESSIONS_REPLACE visibleActivities=$visibleActivities")
            val customStatus = sessions
                .filter { it.sessionId != "all" }
                .ifEmpty { sessions }
                .asSequence()
                .flatMap { it.activities.asSequence() }
                .firstOrNull { it.type == CUSTOM_STATUS_TYPE && !it.state.isNullOrBlank() }
                ?.state
            onCustomStatusChanged?.invoke(customStatus)
        }
        if (isOurActivityPresent(jsonString)) {
            logger.d(logTag, "SESSIONS_REPLACE still contains our activity")
            return
        }
        logger.d(logTag, "SESSIONS_REPLACE missing activity; sentAppId=$lastSentActivityApplicationId sentName=$lastSentActivityName raw=${jsonString.take(1500)}")
        // Bearer OAuth2 tokens do not publish user presence into SESSIONS_REPLACE; skip re-apply to prevent a loop.
        if (token.trim().startsWith("Bearer ", ignoreCase = true)) {
            logger.d(logTag, "Skipping SESSIONS_REPLACE presence re-apply for Bearer token")
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastPresenceDropReapplyMs >= PRESENCE_DROP_REAPPLY_COOLDOWN_MS) {
            lastPresenceDropReapplyMs = now
            logger.i(logTag, "SESSIONS_REPLACE no longer contains our activity — re-applying presence")
            onPresenceDropped?.invoke()
        } else {
            logger.d(logTag, "SESSIONS_REPLACE no longer contains our activity — re-apply within cooldown")
        }
    }

    internal fun isOurActivityPresent(jsonString: String): Boolean {
        val appId = lastSentActivityApplicationId
        val name = lastSentActivityName
        if (appId == null && name == null) return false

        val sessions = runCatching {
            json.decodeFromString<PayloadData<List<SessionReplaceEntry>>>(jsonString).d
        }.getOrNull() ?: run {
            logger.w(logTag, "SESSIONS_REPLACE decode failed: ${jsonString.take(500)}")
            return false
        }

        return sessions.any { session ->
            session.activities.any { activity ->
                activity.type != CUSTOM_STATUS_TYPE &&
                    ((appId != null && activity.applicationId == appId) ||
                        (name != null && activity.name == name))
            }
        }
    }

    protected fun decodeReady(jsonString: String): Ready? = decodePayloadData(jsonString)

    private inline fun <reified T> decodePayloadData(jsonString: String): T? =
        json.decodeFromString<PayloadData<T>>(jsonString).d

    private suspend fun sendHeartBeat() {
        logger.i(logTag, "Sending $HEARTBEAT with seq: $sequence")
        send(
            op = HEARTBEAT,
            d = if (sequence == 0) "null" else sequence.toString(),
        )
    }

    private suspend fun handleClose(session: DefaultClientWebSocketSession, gen: Int) {
        cancelHeartbeatJob()
        connected = false
        val closeReason = session.closeReason.await()
        val code = closeReason?.code?.toInt() ?: -1

        if (deliberateClose || gen != generation) return

        logger.w(logTag, "WebSocket closed: code=$code, reason=${closeReason?.message ?: "none"}")
        if (code in NON_RESUMABLE_CLOSE_CODES) {
            logger.e(logTag, "Non-resumable close ($code): authentication failed, not reconnecting")
            // Latch this credential so no instance reopens a socket with it until the user
            // saves a different token. The gate owns the terminal-vs-transient policy.
            authGate.onClose(code, closeReason?.message ?: "")
            resetSessionState()
            deliberateClose = true
            _connectionState.value = ConnectionState.Disconnected
            emitEvent(RpcEvent.LOGIN_REJECTED, "Authentication failed ($code). Please log in again.")
            return
        }
        scheduleReconnect(gen)
    }

    private suspend fun reconnectWebSocket() {
        try {
            websocket?.close(
                CloseReason(
                    code = CLOSE_RECONNECT_CODE,
                    message = "Attempting to reconnect"
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.e(logTag, "Error closing socket for reconnect: ${e.message ?: ""}")
            scheduleReconnect(generation)
        }
    }

    /**
     * Redacted token-shape classification for diagnostics and rate-limit selection.
     * Never expose the raw token in logs — only its shape and length.
     */
    private enum class IdentifyTokenShape(val hasAuthPrefix: Boolean) {
        BEARER(true),
        BOT(true),
        RAW_ACCOUNT(false),
        RAW_OTHER(false),
    }

    private fun identifyTokenShape(cleanToken: String): IdentifyTokenShape = when {
        cleanToken.startsWith("Bearer ", ignoreCase = true) -> IdentifyTokenShape.BEARER
        cleanToken.startsWith("Bot ", ignoreCase = true) -> IdentifyTokenShape.BOT
        cleanToken.count { it == '.' } >= 2 -> IdentifyTokenShape.RAW_ACCOUNT
        else -> IdentifyTokenShape.RAW_OTHER
    }

    /**
     * Sends OP 2 IDENTIFY after verifying identity consistency, sanitizing the credential,
     * and passing the shared process-wide IDENTIFY rate limiter.
     *
     * Refusing to send an empty/invalid token is critical: Discord answers with 4004
     * Authentication failed, which latches the credential in [GatewayAuthGate] and blocks
     * every other RPC session sharing that token (including healthy Gateway logins).
     */
    internal suspend fun sendIdentify() {
        // Strip surrounding quotes and whitespace before IDENTIFY. Keep a "Bearer " prefix
        // when present: OAuth2 RPC sessions authenticate with a Bearer token on the gateway.
        val cleanToken = GatewayAuthGate.sanitizeToken(token)
        if (cleanToken == null) {
            // A blank credential is a missing configuration (ERROR); a non-blank value that
            // sanitizes to empty is a malformed stored token (LOGIN_REJECTED). Avoid emitting
            // LOGIN_REJECTED for blank tokens so healthy OAuth2 credentials are not quarantined.
            val malformed = token.isNotBlank()
            logger.w(logTag, "Refusing $IDENTIFY without a usable token (malformed=$malformed)")
            emitEvent(
                event = if (malformed) RpcEvent.LOGIN_REJECTED else RpcEvent.ERROR,
                message = "Authentication required. Please log in again.",
            )
            return
        }
        val tokenShape = identifyTokenShape(cleanToken)
        // Raw legacy tokens without Bearer/Bot/auth prefix and without 2+ dot segments are
        // malformed account credentials: refuse them locally instead of sending an incomplete
        // IDENTIFY that Discord would reject with 4004 and latch.
        if (tokenShape == IdentifyTokenShape.RAW_OTHER) {
            logger.w(logTag, "Refusing $IDENTIFY: legacy/malformed account token (RAW_OTHER)")
            emitEvent(RpcEvent.LOGIN_REJECTED, "Authentication required. Please log in again.")
            return
        }
        val profile = effectiveIdentifyProfile()
        val issue = IdentityProfileMatrix.validate(profile)
        if (issue != null) {
            // Terminal local config error: close the socket and stop reconnect loops instead
            // of heartbeating a half-open connection that can never reach READY.
            logger.e(logTag, "Refusing IDENTIFY with inconsistent client profile: $issue")
            if (invalidProfileReported != issue) {
                invalidProfileReported = issue
                emitEvent(RpcEvent.INVALID_CLIENT_PROFILE, "Invalid client identity: $issue")
            }
            deliberateClose = true
            cancelHeartbeatJob()
            cancelReconnectJob()
            closeSocketQuietly(websocket, CLOSE_RECONNECT_CODE, "Invalid client profile")
            websocket = null
            connected = false
            _connectionState.value = ConnectionState.Disconnected
            return
        }
        IdentifyGate.pace(isAccountToken = !tokenShape.hasAuthPrefix) {
            logger.d(logTag, "Pacing $IDENTIFY across active gateway sessions")
        }
        logger.i(logTag, "Sending $IDENTIFY (tokenPresent=true " +
            "tokenLength=${cleanToken.length} tokenShape=$tokenShape browser=${profile.browser})")
        send(
            op = IDENTIFY,
            d = buildIdentifyPayload(cleanToken, tokenShape, profile)
        )
    }

    /**
     * Builds the OP 2 IDENTIFY payload, routing by [IdentifyTokenShape]:
     * - raw user/self-bot account tokens: minimal `{os, browser, device}` properties
     *   matching upstream Kizzy (no version/build spoofing, no library leak);
     * - OAuth2 Bearer / Bot tokens: caller-supplied extended [IdentifyClientProperties].
     */
    private fun buildIdentifyPayload(
        cleanToken: String,
        tokenShape: IdentifyTokenShape,
        profile: ClientIdentityProfile,
    ): Identify = if (tokenShape.hasAuthPrefix) {
        cleanToken.toIdentifyPayload(profile.toIdentifyProperties(), json)
    } else {
        cleanToken.toMinimalIdentifyPayload(profile.toMinimalIdentifyProperties(), json)
    }

    /** Deterministic hook for unit tests asserting the serialized IDENTIFY properties. */
    internal fun buildIdentifyPayloadForTest(
        token: String,
        profile: ClientIdentityProfile = effectiveIdentifyProfileFor(token),
    ): Identify {
        val cleanToken = GatewayAuthGate.sanitizeToken(token) ?: error("Blank token")
        val shape = identifyTokenShape(cleanToken)
        val effective = if (shape.hasAuthPrefix) profile else ACCOUNT_TOKEN_IDENTITY_PROFILE
        require(effective.consistencyCheck() == null) { "Inconsistent profile: ${effective.consistencyCheck()}" }
        return buildIdentifyPayload(cleanToken, shape, effective)
    }

    /**
     * Sends OP 6 RESUME with the same token hygiene as [sendIdentify]. A missing token
     * cannot be resumed, so clear the resume cursor and surface the auth error instead of
     * sending an empty token that would trigger 4004 and poison the shared auth gate.
     */
    private suspend fun sendResume() {
        val cleanToken = GatewayAuthGate.sanitizeToken(token)
        if (cleanToken == null) {
            logger.w(logTag, "Refusing $RESUME without a token")
            resetSessionState()
            emitEvent(RpcEvent.LOGIN_REJECTED, "Authentication required. Please log in again.")
            return
        }
        logger.i(logTag, "Sending $RESUME")
        send(
            op = RESUME,
            d = Resume(
                seq = sequence,
                sessionId = sessionId,
                token = cleanToken
            )
        )
    }

    private fun startHeartbeatJob(interval: Long, gen: Int) {
        cancelHeartbeatJob()
        awaitingHeartbeatAck = false
        heartbeatJob = launch(Dispatchers.IO) {
            while (isActive && gen == generation) {
                if (awaitingHeartbeatAck) {
                    logger.w(logTag, "No heartbeat ACK — zombie connection, reconnecting")
                    reconnectWebSocket()
                    return@launch
                }
                awaitingHeartbeatAck = true
                sendHeartBeat()
                delay(interval)
            }
        }
    }

    private fun isSocketConnectedToAccount(): Boolean =
        connected && websocket?.isActive == true

    override fun isWebSocketConnected(): Boolean =
        connected && websocket?.isActive == true

    override fun getSessionId(): String? = sessionId

    private suspend inline fun <reified T> sendLocked(op: OpCode, d: T?): Boolean {
        val socket = websocket
        if (socket == null || !socket.isActive) return false
        val encoded = json.encodeToString(
            OutgoingPayload(
                op = op,
                d = d,
            )
        )
        if (op == PRESENCE_UPDATE) {
            logger.d(logTag, "Outgoing PRESENCE_UPDATE JSON: $encoded")
        }
        val activeSocket = websocket
        return if (activeSocket != null && activeSocket.isActive) {
            activeSocket.send(Frame.Text(encoded))
            true
        } else {
            false
        }
    }

    private suspend inline fun <reified T> send(op: OpCode, d: T?): Boolean {
        val socket = websocket
        if (socket == null || !socket.isActive) return false
        return sendMutex.withLock {
            sendLocked(op = op, d = d)
        }
    }

    private fun cancelHeartbeatJob() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        awaitingHeartbeatAck = false
    }

    private fun cancelReconnectJob() {
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectScheduled = false
    }

    /**
     * Clears only the resumable session cursor (`session_id`, `resume_gateway_url`, `seq`).
     *
     * The credential is identity state, not session state: OP 9 Invalid Session and
     * reconnectable closes call this before re-IDENTIFY / RESUME. Clearing `token` here
     * caused an empty-token IDENTIFY -> 4004 Authentication failed, which latched the
     * real credential in the shared [GatewayAuthGate] and blocked all self-bot RPC sessions.
     */
    internal fun resetSessionState() {
        sessionId = null
        resumeGatewayUrl = null
        sequence = 0
    }

    /** Exposes the current credential for deterministic JVM unit tests only. */
    internal val currentTokenForTest: String get() = token

    /**
     * Releases the plaintext token reference on permanent teardown ([close]).
     * Strings are immutable, so zero a defensive copy before dropping the reference.
     */
    private fun clearTokenForTeardown() {
        zeroOldToken(token)
        token = ""
    }

    /**
     * Zeroes the previous token's bytes before replacing it with [newToken].
     *
     * String is immutable so the old instance cannot be wiped in place; this overwrites
     * a defensive ByteArray copy to reduce the window the old plaintext sits in heap.
     *
     * This lives in [DiscordWebSocketImpl] (the `gateway` module) rather than using
     * [SecretBytes] from `common:preference` because `gateway` is a pure JVM/Kotlin
     * module with no Android dependency — it cannot import `common:preference`.
     *
     * Called by [refreshIdentifyProperties] on every token rotation, so the old
     * token's copy is zeroed before any reconnect frame can reference it.
     */
    private fun zeroOldToken(oldToken: String) {
        val bytes = oldToken.toByteArray(kotlin.text.Charsets.UTF_8)
        for (i in bytes.indices) bytes[i] = 0
    }

    private suspend fun closeSocketQuietly(
        socket: DefaultClientWebSocketSession?,
        code: Short = CloseReason.Codes.NORMAL.code,
        message: String = "Closing",
    ) {
        if (socket == null) return
        try {
            socket.close(CloseReason(code = code, message = message))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.d(logTag, "Ignoring socket close error: ${e.message ?: ""}")
        }
    }

    private suspend fun stopConnectionInternally() {
        cancelHeartbeatJob()
        cancelReconnectJob()
        connectionJob?.cancel()
        connectionJob = null
        closeSocketQuietly(websocket, CloseReason.Codes.NORMAL.code, "Gateway stopped")
        websocket = null
        connected = false
        resetSessionState()
        _connectionState.value = ConnectionState.Disconnected
    }

    override fun close() {
        deliberateClose = true
        connected = false
        cancelHeartbeatJob()
        cancelReconnectJob()
        connectionJob?.cancel()
        connectionJob = null
        _connectionState.value = ConnectionState.Disconnected
        launch {
            try {
                connectionMutex.withLock {
                    stopConnectionInternally()
                    clearTokenForTeardown()
                }
                client.close()
                logger.i(logTag, "Connection to gateway closed")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w(logTag, "Error during gateway close: ${e.message ?: ""}")
            } finally {
                scopeJob.cancel()
            }
        }
    }

    override suspend fun sendActivity(presence: Presence): Boolean {
        // Skip outbound RPC while completely offline (airplane mode / no Wi-Fi, cellular, or USB link).
        if (isOnlineState?.value == false) {
            logger.d(logTag, "Skipping presence update while offline")
            return false
        }
        val connectedInTime = withTimeoutOrNull(CONNECT_WAIT_TIMEOUT_MS) {
            while (!isSocketConnectedToAccount()) {
                delay(250.milliseconds)
            }
            true
        }
        if (connectedInTime != true) {
            logger.w(logTag, "Socket not connected within timeout — dropping presence update")
            return false
        }

        return sendMutex.withLock {
            if (!isSocketConnectedToAccount()) {
                logger.w(logTag, "Socket disconnected while waiting to send presence")
                return@withLock false
            }
            logger.i(logTag, "Sending $PRESENCE_UPDATE")
            val sent = try {
                sendLocked(op = PRESENCE_UPDATE, d = presence)
            } catch (e: CancellationException) {
                // Never swallow coroutine cancellation.
                throw e
            } catch (e: Exception) {
                logger.e(logTag, "Failed to send presence: ${e.message ?: ""}")
                false
            }

            if (sent) {
                val primary = presence.activities?.firstOrNull()
                lastSentActivityApplicationId = primary?.applicationId
                lastSentActivityName = primary?.name
            }
            sent
        }
    }

    suspend fun updatePresence(
        name: String,
        details: String? = null,
        state: String? = null,
        largeImageKey: String? = null,
        largeText: String? = null,
        smallImageKey: String? = null,
        smallText: String? = null,
        startTime: Long? = null,
        endTime: Long? = null,
        status: String = "online",
        afk: Boolean = false,
        buttons: List<ActivityButton>? = null,
    ) {
        if (!isSocketConnectedToAccount()) {
            logger.w(logTag, "Socket not connected — cannot update presence")
            return
        }

        val timestamps = if (startTime != null || endTime != null) {
            Timestamps(start = startTime, end = endTime)
        } else {
            null
        }

        val assets = if (largeImageKey != null || smallImageKey != null) {
            Assets(
                largeImage = largeImageKey,
                smallImage = smallImageKey,
                largeText = largeText,
                smallText = smallText,
            )
        } else {
            null
        }

        val btnLabels = buttons?.map { it.label }
        val btnMetadata = buttons?.let { Metadata(buttonUrls = it.map { b -> b.url }) }

        val activity = Activity(
            name = name,
            type = 0,
            state = state,
            details = details,
            timestamps = timestamps,
            assets = assets,
            buttons = btnLabels,
            metadata = btnMetadata,
        )

        val presence = Presence(
            activities = listOf(activity),
            status = status,
            afk = afk,
        )

        logger.i(logTag, "Sending $PRESENCE_UPDATE — name=$name, details=$details")
        if (send(op = PRESENCE_UPDATE, d = presence)) {
            lastSentActivityApplicationId = activity.applicationId
            lastSentActivityName = activity.name
        }
    }

    suspend fun clearPresence() {
        if (!isSocketConnectedToAccount()) return
        logger.i(logTag, "Clearing Rich Presence")
        if (send(
                op = PRESENCE_UPDATE,
                d = Presence(
                    activities = emptyList(),
                    status = "online",
                    afk = false,
                )
            )
        ) {
            lastSentActivityApplicationId = null
            lastSentActivityName = null
        }
    }

    suspend fun updateTokenAndReconnect(newToken: String) {
        // Only a genuinely different token clears a terminal-auth latch. If the gate rejects
        // this token (same one Discord already 4004'd, or blank), do not reopen the socket —
        // otherwise a preference reload recreates the rejected connection in a tight loop.
        if (!authGate.onTokenUpdated(newToken)) {
            logger.w(logTag, "Token update ignored: unchanged rejected token or blank " +
                "(state=${authGate.currentState()})")
            emitEvent(RpcEvent.LOGIN_REJECTED, "Authentication required. Please log in again.")
            return
        }
        logger.i(logTag, "Token updated — reconnecting with new credentials")
        connectionMutex.withLock {
            deliberateClose = false
            stopConnectionInternally()
            refreshIdentifyProperties(newToken, identifyProfile)
            reconnectAttempts = 0
            _connectionState.value = ConnectionState.Connecting
            startConnectionLocked()
        }
    }

    val currentIdentifyProfile: ClientIdentityProfile get() = identifyProfile

    fun refreshIdentifyProperties(
        token: String,
        profile: ClientIdentityProfile,
    ) {
        zeroOldToken(this.token)
        this.token = token
        this.identifyProfile = profile
        invalidProfileReported = null
    }

    // Tear down socket/timers on offline transition without latching authGate so reconnect can resume.
    fun onNetworkStateChanged(isOnline: Boolean) {
        if (!isOnline) {
            deliberateClose = true
            launch {
                try {
                    connectionMutex.withLock { stopConnectionInternally() }
                    logger.i(logTag, "Gateway paused: device is offline")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.w(logTag, "Error pausing gateway on offline transition: ${e.message ?: ""}")
                }
            }
        }
    }

    fun disconnect() {
        deliberateClose = true
        launch {
            try {
                connectionMutex.withLock {
                    stopConnectionInternally()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w(logTag, "Error during gateway disconnect: ${e.message ?: ""}")
            }
        }
    }

    enum class RpcEvent {
        CONNECTED,
        DISCONNECTED,
        RECONNECTING,
        ERROR,
        LOGIN_REJECTED,
        /** Non-retryable local profile misconfiguration; socket is closed before IDENTIFY. */
        INVALID_CLIENT_PROFILE,
    }

    private fun emitEvent(event: RpcEvent, message: String) {
        logger.i(logTag, "$event: $message")
        if (event == RpcEvent.LOGIN_REJECTED) {
            onLoginRejected?.invoke()
        }
    }
}