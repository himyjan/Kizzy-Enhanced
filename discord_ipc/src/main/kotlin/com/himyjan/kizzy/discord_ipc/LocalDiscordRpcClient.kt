package com.himyjan.kizzy.discord_ipc

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Process
import android.os.RemoteException
import com.discord.socialsdk.rpc.IDiscordRpcCallback
import com.discord.socialsdk.rpc.IDiscordRpcConnection
import com.discord.socialsdk.rpc.IDiscordRpcService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Explicit connection lifecycle state exposed to callers. */
enum class RpcConnectionState {
    DISCONNECTED,
    BINDING,
    CONNECTING,
    READY,
}

/** Thrown when the local Discord RPC handshake, frame encoding, or send fails. */
class LocalRpcException(message: String, val code: Int? = null) : Exception(message)

/** Outcome returned by [LocalDiscordRpcClient.awaitReady]. */
sealed interface LocalRpcReadyResult {
    /** Discord emitted `READY` and the connection is ready to send frames. */
    data object Ready : LocalRpcReadyResult

    /** Discord closed or disconnected before `READY` (e.g., `code=1000 reason=Not authenticated`). */
    data class Disconnected(val code: Int, val reason: String?) : LocalRpcReadyResult

    /** Timed out waiting for `READY` after binding/handshake. */
    data object Timeout : LocalRpcReadyResult
}

/**
 * Pure-Kotlin client for Discord's local Social SDK RPC (Android binder IPC).
 *
 * Thread-safe across binder threads, caller threads, and background coroutines using
 * [stateLock] and a monotonically increasing [connectionGeneration] token so stale
 * callbacks or timeouts from superseded attempts never corrupt active state.
 *
 * @param context Application context used to resolve and bind Discord's RPC service.
 * @param logTag Tag used for Android [Log] output.
 */
class LocalDiscordRpcClient(
    context: Context,
    private val logTag: String = "LocalDiscordAppRPC",
) : AutoCloseable {

    private val appContext: Context = context.applicationContext
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    /**
     * Stable per-client identity used only for diagnostics. Each RPC instance owns its own
     * [LocalDiscordRpcClient], so this lets logcat correlate every SET_ACTIVITY reply with the
     * exact session that sent it (even when several share the same application id or pid).
     */
    private val clientId: String = java.util.UUID.randomUUID().toString().take(8)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Guards handlers list access and iteration snapshots.
    private val handlersLock = Any()
    private val handlers = mutableListOf<RpcEventHandler>()

    // Guards all connection state, binder handles, timeouts, and queued frames.
    private val stateLock = Any()
    private var connectionGeneration: Long = 0L

    private val _state = MutableStateFlow(RpcConnectionState.DISCONNECTED)
    val state: StateFlow<RpcConnectionState> = _state.asStateFlow()

    // Stores the most recent close code and reason (e.g., auth failure or abnormal close).
    private val _lastClose = MutableStateFlow<Pair<Int, String?>?>(null)
    val lastClose: StateFlow<Pair<Int, String?>?> = _lastClose.asStateFlow()

    // User profile delivered with DISPATCH/READY; local IPC requires no OAuth token.
    private val _user = MutableStateFlow<RpcUser?>(null)
    val user: StateFlow<RpcUser?> = _user.asStateFlow()

    private var rpcService: IDiscordRpcService? = null
    private var rpcConnection: IDiscordRpcConnection? = null
    private var isBound = false
    private var pendingApplicationId: Long? = null
    private var readyTimeout: Job? = null
    private var closed = false

    // Pure nonce -> callback registry for SET_ACTIVITY acknowledgements.
    private val callbacks = RpcCallbackRegistry()

    // Outbound frames queued while binding/connecting before READY is reached.
    private val pendingFrames = ArrayDeque<String>()

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            LocalRpcLog.d(logTag, "onServiceConnected: name=$name")
            val gen: Long
            val applicationId: Long?
            val serviceInterface = IDiscordRpcService.Stub.asInterface(service)

            synchronized(stateLock) {
                if (closed || _state.value == RpcConnectionState.DISCONNECTED) {
                    unbindSafelyLocked()
                    return
                }
                gen = connectionGeneration
                applicationId = pendingApplicationId
                rpcService = serviceInterface
            }

            if (applicationId == null) {
                LocalRpcLog.w(logTag, "Service connected but no application id was requested")
                return
            }

            startReadyTimeout(gen)
            try {
                val connection = serviceInterface?.connect(
                    applicationId,
                    SocialSdkConsts.RPC_VERSION,
                    rpcCallback,
                )
                if (connection == null) {
                    failIfCurrent(gen, "Discord rejected the RPC handshake", SocialSdkConsts.CLOSE_ABNORMAL)
                    return
                }

                val shouldNotifyConnected = synchronized(stateLock) {
                    if (closed || gen != connectionGeneration) {
                        try {
                            connection.disconnect()
                        } catch (_: RemoteException) {
                        }
                        false
                    } else {
                        rpcConnection = connection
                        _state.value = RpcConnectionState.CONNECTING
                        true
                    }
                }

                if (shouldNotifyConnected) {
                    notifyConnected()
                }
            } catch (e: RemoteException) {
                failIfCurrent(gen, "Failed to connect to Discord: ${e.message}", SocialSdkConsts.CLOSE_ABNORMAL)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            LocalRpcLog.d(logTag, "onServiceDisconnected: name=$name")
            handleDisconnected(
                code = SocialSdkConsts.CLOSE_ABNORMAL,
                reason = "Discord service disconnected",
                forceNotify = false,
            )
        }
    }

    private val rpcCallback = object : IDiscordRpcCallback.Stub() {
        override fun onFrame(frame: String?) {
            if (frame.isNullOrBlank()) return
            LocalRpcLog.d(logTag, "onFrame: $frame")
            try {
                val payload = json.decodeFromString<RpcPayload>(frame)
                when (payload.command) {
                    RpcCommand.DISPATCH -> if (payload.event == RpcEvent.READY) {
                        val readyUser = extractReadyUser(frame)
                        val shouldNotifyReady = synchronized(stateLock) {
                            if (closed || _state.value == RpcConnectionState.DISCONNECTED) {
                                false
                            } else {
                                readyTimeout?.cancel()
                                readyTimeout = null
                                _user.value = readyUser
                                _state.value = RpcConnectionState.READY
                                true
                            }
                        }
                        if (shouldNotifyReady) {
                            LocalRpcLog.i(
                                logTag,
                                "READY client=$clientId appId=$pendingApplicationId " +
                                    "connId=${rpcConnection?.let { System.identityHashCode(it).toString(16) }} " +
                                    "userId=${readyUser?.id}",
                            )
                            notifyReady()
                            flushPendingFramesAsync()
                        }
                    }

                    RpcCommand.SET_ACTIVITY -> {
                        val nonce = payload.nonce
                        if (payload.event == RpcEvent.ERROR) {
                            // Diagnostic: an explicit error reply is the clearest signal that
                            // Discord rejected the activity for this session.
                            LocalRpcLog.w(
                                logTag,
                                "SET_ACTIVITY_REPLY client=$clientId appId=$pendingApplicationId " +
                                    "nonce=$nonce ERROR code=${payload.data?.code} msg=${payload.data?.message}",
                            )
                            complete(
                                nonce,
                                Result.failure(
                                    LocalRpcException(
                                        payload.data?.message ?: "Failed to set activity",
                                        payload.data?.code,
                                    ),
                                ),
                            )
                        } else {
                            LocalRpcLog.d(
                                logTag,
                                "SET_ACTIVITY_REPLY client=$clientId appId=$pendingApplicationId " +
                                    "nonce=$nonce ACK",
                            )
                            complete(nonce, Result.success(Unit))
                            notifyActivityResult(true, null)
                        }
                    }
                }
            } catch (e: Exception) {
                LocalRpcLog.e(logTag, "Failed to decode frame: ${e.message}")
            }
        }

        override fun onClose(code: Int, reason: String?) {
            LocalRpcLog.d(logTag, "Discord onClose: code=$code reason=$reason")
            handleDisconnected(code = code, reason = reason, forceNotify = false)
        }
    }

    /** Returns `true` if a supported Discord package exposing the RPC service is installed. */
    fun isDiscordInstalled(): Boolean = resolveServiceIntent() != null

    /** Registers an [RpcEventHandler] to receive connection, readiness, activity, and close events. */
    fun addHandler(handler: RpcEventHandler) {
        synchronized(handlersLock) {
            if (!handlers.contains(handler)) {
                handlers.add(handler)
            }
        }
    }

    /** Unregisters a previously added [RpcEventHandler]. */
    fun removeHandler(handler: RpcEventHandler) {
        synchronized(handlersLock) {
            handlers.remove(handler)
        }
    }

    /**
     * Binds to Discord's local RPC service and initiates a connection for [applicationId].
     * Safe to call repeatedly when already connected or connecting.
     */
    fun connect(applicationId: Long) {
        val intent = resolveServiceIntent() ?: throw LocalRpcException(
            "Discord app not installed or RPC service not available",
            SocialSdkConsts.INVALID_CLIENT_ID,
        )

        synchronized(stateLock) {
            if (closed) {
                throw LocalRpcException("LocalDiscordRpcClient is closed", SocialSdkConsts.CLOSE_ABNORMAL)
            }
            if (_state.value == RpcConnectionState.READY && rpcConnection != null) {
                return
            }
            if (isBound && _state.value != RpcConnectionState.DISCONNECTED) {
                pendingApplicationId = applicationId
                return
            }

            // Tear down any leftover binding from a prior disconnected attempt.
            if (isBound) {
                unbindSafelyLocked()
            }

            connectionGeneration++
            _lastClose.value = null
            pendingApplicationId = applicationId
            _state.value = RpcConnectionState.BINDING

            LocalRpcLog.d(logTag, "Resolved Discord RPC service intent: $intent")
            val bindResult = try {
                appContext.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
            } catch (e: Exception) {
                pendingApplicationId = null
                _state.value = RpcConnectionState.DISCONNECTED
                LocalRpcLog.e(logTag, "bindService exception: ${e.message}")
                throw LocalRpcException(
                    "bindService exception: ${e.message}",
                    SocialSdkConsts.CLOSE_ABNORMAL,
                )
            }

            LocalRpcLog.d(logTag, "bindService result: $bindResult")
            isBound = bindResult
            if (!isBound) {
                pendingApplicationId = null
                _state.value = RpcConnectionState.DISCONNECTED
                throw LocalRpcException(
                    "Failed to bind to Discord RPC service",
                    SocialSdkConsts.CLOSE_ABNORMAL,
                )
            }
        }
    }

    /** Convenience overload accepting a numeric Discord application ID string. */
    fun connect(applicationId: String) {
        val numeric = applicationId.trim().toLongOrNull()
            ?: throw LocalRpcException(
                "Application id must be numeric",
                SocialSdkConsts.INVALID_CLIENT_ID,
            )
        connect(numeric)
    }

    /**
     * Suspends until [RpcConnectionState.READY] or until a terminal disconnect/timeout occurs.
     */
    suspend fun awaitReady(
        timeoutMs: Long = SocialSdkConsts.RPC_READY_TIMEOUT_MS,
    ): LocalRpcReadyResult {
        if (_state.value == RpcConnectionState.READY) {
            return LocalRpcReadyResult.Ready
        }

        val deferred = CompletableDeferred<LocalRpcReadyResult>()
        val listener = object : RpcEventHandler() {
            override fun onReady() {
                deferred.complete(LocalRpcReadyResult.Ready)
            }

            override fun onDisconnected(code: Int, reason: String?) {
                // Fail fast on close events instead of waiting for the full timeout.
                deferred.complete(LocalRpcReadyResult.Disconnected(code, reason))
            }
        }

        addHandler(listener)
        try {
            // Re-check state after registration to avoid missing an event that raced with addHandler.
            when (_state.value) {
                RpcConnectionState.READY -> return LocalRpcReadyResult.Ready
                RpcConnectionState.DISCONNECTED -> {
                    val last = _lastClose.value
                    return LocalRpcReadyResult.Disconnected(
                        code = last?.first ?: SocialSdkConsts.CLOSE_ABNORMAL,
                        reason = last?.second ?: "Disconnected before READY",
                    )
                }
                else -> Unit
            }

            return withTimeoutOrNull(timeoutMs) {
                deferred.await()
            } ?: LocalRpcReadyResult.Timeout
        } finally {
            removeHandler(listener)
        }
    }

    /**
     * Sends an activity update or clears the active presence when [activity] is `null`.
     *
     * Every frame gets a unique nonce, even fire-and-forget calls without a callback:
     * an un-nonced SET_ACTIVITY can collide with pending ACK tracking in the client and
     * makes Discord reply with nonce=null, which jams correlation of later frames.
     *
     * @return The correlation nonce for the outbound RPC frame.
     */
    fun setActivity(activity: Activity?, callback: ((Result<Unit>) -> Unit)? = null): String {
        val nonce = if (callback != null) callbacks.register(callback) else callbacks.newNonce()

        // Discord's local Social SDK binds SET_ACTIVITY to the calling process. A synthetic
        // pid is ACKed but never rendered on the real account — always advertise the actual
        // process pid so the activity is associated with a live, verifiable client.
        val pid = Process.myPid()
        // Diagnostic: correlate the outbound frame with this session, the pid it advertises,
        // and the activity's own application id. Distinct pid per session is required so
        // Discord keeps every concurrent activity instead of collapsing them into one slot.
        LocalRpcLog.d(
            logTag,
            "SET_ACTIVITY_SEND client=$clientId pid=$pid requestedAppId=$pendingApplicationId " +
                "activityAppId=${activity?.applicationId} name=${activity?.name} nonce=$nonce",
        )
        val payload = RpcPayload(
            command = RpcCommand.SET_ACTIVITY,
            nonce = nonce,
            args = ActivityArguments(pid = pid, activity = activity),
        )
        val frame = try {
            json.encodeToString(payload)
        } catch (e: Exception) {
            complete(nonce, Result.failure(LocalRpcException("Failed to encode frame: ${e.message}")))
            return nonce
        }

        if (!sendFrame(frame)) {
            val superseded = mutableListOf<String>()
            synchronized(stateLock) {
                if (!closed && _state.value != RpcConnectionState.DISCONNECTED) {
                    // Only the newest queued activity is useful. Drop older SET_ACTIVITY
                    // frames so a burst before READY does not flush several presence
                    // updates back-to-back and jam ACK correlation on the fresh socket.
                    if (isSetActivityFrame(frame)) {
                        val iterator = pendingFrames.iterator()
                        while (iterator.hasNext()) {
                            val older = iterator.next()
                            if (isSetActivityFrame(older)) {
                                iterator.remove()
                                frameNonce(older)?.let(superseded::add)
                            }
                        }
                    }
                    if (pendingFrames.size >= SocialSdkConsts.FRAME_QUEUE_CAPACITY) {
                        pendingFrames.removeFirstOrNull()?.let { evicted ->
                            frameNonce(evicted)?.let(superseded::add)
                        }
                    }
                    pendingFrames.addLast(frame)
                }
            }
            // Complete superseded callbacks outside stateLock: a callback must never
            // resume a continuation while the connection lock is held.
            superseded.forEach { oldNonce ->
                callbacks.complete(
                    oldNonce,
                    Result.failure(LocalRpcException("Superseded by newer SET_ACTIVITY")),
                )
            }
        }
        return nonce
    }

    /**
     * Parses `data.user` from a `DISPATCH/READY` JSON frame without relying on [RpcPayload.data].
     */
    private fun extractReadyUser(frame: String): RpcUser? = runCatching {
        val root = json.parseToJsonElement(frame) as? JsonObject ?: return null
        val dataObj = root["data"] as? JsonObject ?: return null
        val userElement = dataObj["user"] ?: return null
        json.decodeFromJsonElement(RpcUser.serializer(), userElement)
    }.getOrNull()

    /** Unregisters a pending acknowledgement callback (e.g., on caller timeout). */
    fun forgetCallback(nonce: String?) = callbacks.forget(nonce)

    private fun isSetActivityFrame(frame: String): Boolean =
        frame.contains("\"cmd\":\"${RpcCommand.SET_ACTIVITY.name}\"")

    private fun frameNonce(frame: String): String? =
        Regex("\"nonce\":\"([^\"]+)\"").find(frame)?.groupValues?.getOrNull(1)

    /**
     * Clears the currently displayed Discord Rich Presence activity (`data: null`).
     * The clear frame carries a unique nonce just like any other SET_ACTIVITY, so its
     * ACK is correlated normally and cannot be mistaken for an un-nonced frame.
     */
    fun clearActivity(): String = setActivity(null)

    /** Disconnects from Discord and unbinds the RPC service if currently bound or active. */
    fun disconnect() {
        val shouldDisconnect = synchronized(stateLock) {
            isBound || rpcConnection != null || _state.value != RpcConnectionState.DISCONNECTED
        }
        if (!shouldDisconnect) return
        handleDisconnected(
            code = SocialSdkConsts.CLOSE_ABNORMAL,
            reason = "Client disconnected",
            forceNotify = false,
        )
    }

    /** Permanently closes the client, cancels coroutines, and releases binder resources. */
    override fun close() {
        synchronized(stateLock) {
            if (closed) return
            closed = true
            connectionGeneration++
            readyTimeout?.cancel()
            readyTimeout = null
            pendingFrames.clear()
        }
        disconnect()
        callbacks.clear()
        synchronized(handlersLock) { handlers.clear() }
        scope.cancel()
    }

    private fun sendFrame(frame: String): Boolean {
        val connection: IDiscordRpcConnection?
        val isReady: Boolean
        synchronized(stateLock) {
            connection = rpcConnection
            isReady = !closed && _state.value == RpcConnectionState.READY
        }
        if (!isReady || connection == null) return false

        return try {
            connection.sendFrame(frame)
            true
        } catch (e: RemoteException) {
            LocalRpcLog.e(logTag, "Failed to send frame: ${e.message}")
            false
        }
    }

    private fun flushPendingFramesAsync() {
        scope.launch {
            try {
                while (true) {
                    val frame = synchronized(stateLock) {
                        if (closed || _state.value != RpcConnectionState.READY) {
                            null
                        } else {
                            pendingFrames.removeFirstOrNull()
                        }
                    } ?: break

                    if (!sendFrame(frame)) {
                        synchronized(stateLock) {
                            if (!closed && pendingFrames.size < SocialSdkConsts.FRAME_QUEUE_CAPACITY) {
                                pendingFrames.addFirst(frame)
                            }
                        }
                        break
                    }
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    private fun startReadyTimeout(generation: Long) {
        synchronized(stateLock) {
            readyTimeout?.cancel()
            readyTimeout = scope.launch {
                try {
                    delay(SocialSdkConsts.RPC_READY_TIMEOUT_MS)
                    val timedOut = synchronized(stateLock) {
                        !closed &&
                            generation == connectionGeneration &&
                            _state.value != RpcConnectionState.READY &&
                            _state.value != RpcConnectionState.DISCONNECTED
                    }
                    if (timedOut) {
                        failIfCurrent(
                            generation = generation,
                            message = "Timed out waiting for Discord RPC to become ready",
                            code = SocialSdkConsts.CLOSE_ABNORMAL,
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                }
            }
        }
    }

    private fun failIfCurrent(generation: Long, message: String, code: Int) {
        val isCurrent = synchronized(stateLock) { !closed && generation == connectionGeneration }
        if (!isCurrent) return
        LocalRpcLog.w(logTag, "$code - $message")
        handleDisconnected(code = code, reason = message, forceNotify = false)
    }

    private fun handleDisconnected(code: Int, reason: String?, forceNotify: Boolean) {
        val connToClose: IDiscordRpcConnection?
        val shouldNotify: Boolean

        synchronized(stateLock) {
            val wasActive = isBound || rpcConnection != null || _state.value != RpcConnectionState.DISCONNECTED
            if (!wasActive && !forceNotify && _state.value == RpcConnectionState.DISCONNECTED) {
                return
            }

            readyTimeout?.cancel()
            readyTimeout = null
            connToClose = rpcConnection
            rpcConnection = null
            rpcService = null
            pendingApplicationId = null
            pendingFrames.clear()

            _lastClose.value = code to reason
            _state.value = RpcConnectionState.DISCONNECTED
            _user.value = null

            unbindSafelyLocked()
            shouldNotify = wasActive || forceNotify
        }

        if (connToClose != null) {
            try {
                connToClose.disconnect()
            } catch (_: RemoteException) {
            }
        }

        callbacks.failAll(LocalRpcException(reason ?: "Disconnected", code))
        callbacks.clear()
        if (shouldNotify) {
            notifyDisconnected(code, reason)
        }
    }

    private fun unbindSafelyLocked() {
        if (!isBound) return
        try {
            appContext.unbindService(serviceConnection)
        } catch (e: IllegalArgumentException) {
            LocalRpcLog.w(logTag, "Service already unbound: ${e.message}")
        } finally {
            isBound = false
        }
    }

    private fun complete(nonce: String?, result: Result<Unit>) {
        callbacks.complete(nonce, result)
    }

    // Cache last resolved Discord package to avoid repeated PackageManager queries and log spam.
    @Volatile
    private var cachedDiscordPackage: String? = null

    private fun resolveServiceIntent(): Intent? {
        val cachedPkg = cachedDiscordPackage
        if (cachedPkg != null) {
            val cachedIntent = Intent(SocialSdkConsts.INTENT_ACTION).apply { setPackage(cachedPkg) }
            if (appContext.packageManager.resolveService(cachedIntent, 0) != null) {
                return cachedIntent
            }
            cachedDiscordPackage = null
        }
        for (pkg in SocialSdkConsts.DISCORD_PACKAGES) {
            val intent = Intent(SocialSdkConsts.INTENT_ACTION).apply { setPackage(pkg) }
            if (appContext.packageManager.resolveService(intent, 0) != null) {
                cachedDiscordPackage = pkg
                return intent
            }
        }
        LocalRpcLog.w(
            logTag,
            "No Discord package exposes RPC service: ${SocialSdkConsts.DISCORD_PACKAGES.joinToString(",")}",
        )
        return null
    }

    private fun notifyConnected() = synchronized(handlersLock) { handlers.toList() }
        .forEach { safeCall { it.onConnected() } }

    private fun notifyReady() = synchronized(handlersLock) { handlers.toList() }
        .forEach { safeCall { it.onReady() } }

    private fun notifyActivityResult(success: Boolean, message: String?) =
        synchronized(handlersLock) { handlers.toList() }
            .forEach { safeCall { it.onActivityResult(success, message) } }

    private fun notifyDisconnected(code: Int, reason: String?) =
        synchronized(handlersLock) { handlers.toList() }
            .forEach { safeCall { it.onDisconnected(code, reason) } }

    private inline fun safeCall(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            LocalRpcLog.w(logTag, "Handler callback failed: ${e.message}")
        }
    }
}