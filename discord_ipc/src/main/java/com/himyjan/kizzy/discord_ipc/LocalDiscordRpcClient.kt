package com.himyjan.kizzy.discord_ipc

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import com.discord.socialsdk.rpc.IDiscordRpcCallback
import com.discord.socialsdk.rpc.IDiscordRpcConnection
import com.discord.socialsdk.rpc.IDiscordRpcService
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

/** Explicit connection state exposed to callers. */
enum class RpcConnectionState {
    DISCONNECTED,
    BINDING,
    CONNECTING,
    READY,
}

/** Thrown when the local Discord RPC handshake or send fails. */
class LocalRpcException(message: String, val code: Int? = null) : Exception(message)

/** Outcome returned by [LocalDiscordRpcClient.awaitReady]. */
sealed interface LocalRpcReadyResult {
    /** Discord emitted READY and the connection can send frames. */
    data object Ready : LocalRpcReadyResult

    /** Discord closed or disconnected before READY (e.g., code=1000 reason=Not authenticated). */
    data class Disconnected(val code: Int, val reason: String?) : LocalRpcReadyResult

    /** Timed out waiting for READY after the handshake succeeded. */
    data object Timeout : LocalRpcReadyResult
}

/**
 * Pure-Kotlin client for Discord's local Social SDK RPC (binder IPC).
 *
 * Lifecycle is bound to [close]: the coroutine scope is cancelled and the service
 * is unbound, so it can be held as a singleton without leaking a binder connection.
 *
 * @param context application context used to resolve and bind Discord's RPC service
 */
class LocalDiscordRpcClient(
    context: Context,
    private val logTag: String = "LocalDiscordAppRPC",
) : AutoCloseable {

    private val appContext = context.applicationContext
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val handlers = mutableListOf<RpcEventHandler>()

    private val _state = MutableStateFlow(RpcConnectionState.DISCONNECTED)
    val state: StateFlow<RpcConnectionState> = _state.asStateFlow()

    // Stores the latest close code/reason so callers can inspect rejections like Not authenticated.
    private val _lastClose = MutableStateFlow<Pair<Int, String?>?>(null)
    val lastClose: StateFlow<Pair<Int, String?>?> = _lastClose.asStateFlow()

    // User identity delivered with the DISPATCH/READY event. Local IPC needs no
    // OAuth token, so this is the only way the UI can show a logged-in profile.
    private val _user = MutableStateFlow<RpcUser?>(null)
    val user: StateFlow<RpcUser?> = _user.asStateFlow()

    @Volatile
    private var rpcService: IDiscordRpcService? = null

    @Volatile
    private var rpcConnection: IDiscordRpcConnection? = null

    @Volatile
    private var isBound = false

    @Volatile
    private var pendingApplicationId: Long? = null

    @Volatile
    private var readyTimeout: Job? = null

    @Volatile
    private var destroyPending = false

    // Nonce -> callback registry (pure, Android-free); safe across binder and coroutine threads.
    private val callbacks = RpcCallbackRegistry()

    // Outbound frames queued while the connection is not yet READY.
    private val pendingFrames = ArrayDeque<String>()

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Log.d(logTag, "onServiceConnected: name=$name")
            if (destroyPending) {
                unbindSafely()
                return
            }

            rpcService = IDiscordRpcService.Stub.asInterface(service)
            val applicationId = pendingApplicationId
            if (applicationId == null) {
                Log.w(logTag, "Service connected but no application id was requested")
                return
            }

            startReadyTimeout()
            try {
                val connection = rpcService?.connect(
                    applicationId,
                    SocialSdkConsts.RPC_VERSION,
                    rpcCallback,
                )
                if (connection == null) {
                    fail("Discord rejected the RPC handshake", SocialSdkConsts.CLOSE_ABNORMAL)
                    return
                }
                rpcConnection = connection
                _state.value = RpcConnectionState.CONNECTING
                Log.d(logTag, "RPC handshake accepted, state=CONNECTING")
                notifyConnected()
            } catch (e: RemoteException) {
                fail("Failed to connect to Discord: ${e.message}", SocialSdkConsts.CLOSE_ABNORMAL)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.d(logTag, "onServiceDisconnected: name=$name")
            handleDisconnected(SocialSdkConsts.CLOSE_ABNORMAL, "Discord service disconnected")
        }
    }

    private val rpcCallback = object : IDiscordRpcCallback.Stub() {
        override fun onFrame(frame: String?) {
            if (frame.isNullOrBlank()) return
            Log.d(logTag, "onFrame: $frame")
            try {
                val payload = json.decodeFromString<RpcPayload>(frame)
                when (payload.command) {
                    RpcCommand.DISPATCH -> if (payload.event == RpcEvent.READY) {
                        _user.value = extractReadyUser(frame)
                        onReady()
                    }
                    RpcCommand.SET_ACTIVITY -> {
                        val nonce = payload.nonce
                        if (payload.event == RpcEvent.ERROR) {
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
                            complete(nonce, Result.success(Unit))
                            notifyActivityResult(true, null)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(logTag, "Failed to decode frame: ${e.message}")
            }
        }

        override fun onClose(code: Int, reason: String?) {
            Log.d(logTag, "Discord onClose: code=$code reason=$reason")
            handleDisconnected(code, reason)
        }
    }

    /** Whether a Discord package exposing the RPC service is installed and resolvable. */
    fun isDiscordInstalled(): Boolean = resolveServiceIntent() != null

    fun addHandler(handler: RpcEventHandler) {
        synchronized(handlers) { handlers.add(handler) }
    }

    fun removeHandler(handler: RpcEventHandler) {
        synchronized(handlers) { handlers.remove(handler) }
    }

    /**
     * Binds to Discord and opens an RPC connection for [applicationId].
     * Safe to call repeatedly while already connected for the same id.
     */
    fun connect(applicationId: Long) {
        if (destroyPending) {
            throw LocalRpcException("LocalDiscordRpcClient is closed", SocialSdkConsts.CLOSE_ABNORMAL)
        }
        if (_state.value == RpcConnectionState.READY && rpcConnection != null) return
        if (isBound && _state.value != RpcConnectionState.DISCONNECTED) {
            pendingApplicationId = applicationId
            return
        }

        // Unbind any stale connection before initiating a fresh bind.
        if (isBound && _state.value == RpcConnectionState.DISCONNECTED) {
            unbindSafely()
            Log.d(logTag, "Unbound stale connection before reconnect")
        }

        val intent = resolveServiceIntent() ?: throw LocalRpcException(
            "Discord app not installed or RPC service not available",
            SocialSdkConsts.INVALID_CLIENT_ID,
        )
        Log.d(logTag, "Resolved Discord RPC service intent: $intent")

        _lastClose.value = null
        pendingApplicationId = applicationId
        _state.value = RpcConnectionState.BINDING

        val bindResult = try {
            appContext.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) {
            pendingApplicationId = null
            _state.value = RpcConnectionState.DISCONNECTED
            Log.e(logTag, "bindService exception: ${e.message}")
            throw LocalRpcException("bindService exception: ${e.message}", SocialSdkConsts.CLOSE_ABNORMAL)
        }

        Log.d(logTag, "bindService result: $bindResult")
        isBound = bindResult
        if (!isBound) {
            pendingApplicationId = null
            _state.value = RpcConnectionState.DISCONNECTED
            throw LocalRpcException("Failed to bind to Discord RPC service", SocialSdkConsts.CLOSE_ABNORMAL)
        }
    }

    /** Convenience overload accepting a numeric application id string. */
    fun connect(applicationId: String) {
        val numeric = applicationId.toLongOrNull()
            ?: throw LocalRpcException("Application id must be numeric", SocialSdkConsts.INVALID_CLIENT_ID)
        connect(numeric)
    }

    /**
     * Suspends until the client reaches [RpcConnectionState.READY], failing fast as soon as
     * [RpcEventHandler.onDisconnected] fires (such as `code=1000 reason=Not authenticated`).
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
                // Complete once with Ready; subsequent events are ignored.
                deferred.complete(LocalRpcReadyResult.Ready)
            }

            override fun onDisconnected(code: Int, reason: String?) {
                // Fail fast on terminal close events instead of waiting for timeoutMs.
                deferred.complete(LocalRpcReadyResult.Disconnected(code, reason))
            }
        }

        addHandler(listener)
        try {
            // Re-check state after adding the listener to prevent missing an immediate event.
            if (_state.value == RpcConnectionState.READY) {
                return LocalRpcReadyResult.Ready
            }
            if (_state.value == RpcConnectionState.DISCONNECTED) {
                val last = _lastClose.value
                return LocalRpcReadyResult.Disconnected(
                    code = last?.first ?: SocialSdkConsts.CLOSE_ABNORMAL,
                    reason = last?.second ?: "Disconnected before READY",
                )
            }

            return withTimeoutOrNull(timeoutMs) {
                deferred.await()
            } ?: LocalRpcReadyResult.Timeout
        } finally {
            // Always clean up the temporary handler so it does not leak across retries.
            removeHandler(listener)
        }
    }

    /**
     * Sets the current activity, or clears it when [activity] is null.
     *
     * Best practice: returns the nonce so a caller that times out waiting for the
     * acknowledgement can unregister its callback instead of leaking it forever.
     */
    fun setActivity(activity: Activity?, callback: ((Result<Unit>) -> Unit)? = null): String? {
        val nonce = if (callback != null) callbacks.register(callback) else null

        val payload = RpcPayload(
            command = RpcCommand.SET_ACTIVITY,
            nonce = nonce,
            args = ActivityArguments(pid = android.os.Process.myPid(), activity = activity),
        )
        val frame = try {
            json.encodeToString(payload)
        } catch (e: Exception) {
            complete(nonce, Result.failure(LocalRpcException("Failed to encode frame: ${e.message}")))
            return nonce
        }

        if (!sendFrame(frame)) {
            // Queue outbound activity frames while the connection is not yet READY.
            synchronized(pendingFrames) {
                if (pendingFrames.size >= SocialSdkConsts.FRAME_QUEUE_CAPACITY) {
                    pendingFrames.removeFirstOrNull()
                }
                pendingFrames.addLast(frame)
            }
        }
        return nonce
    }

    /**
     * Extracts the user object from a DISPATCH/READY frame. The typed [RpcPayload]
     * models `data` as an error, so parse the JSON tree directly and stay defensive
     * against payload variations across Discord versions.
     */
    private fun extractReadyUser(frame: String): RpcUser? = runCatching {
        val root = json.parseToJsonElement(frame)
        val obj = root as? kotlinx.serialization.json.JsonObject ?: return null
        val userElement = obj["data"]?.let { dataObj ->
            (dataObj as? kotlinx.serialization.json.JsonObject)?.get("user")
        } ?: return null
        json.decodeFromJsonElement(RpcUser.serializer(), userElement)
    }.getOrNull()

    /** Removes a pending callback (e.g. after the caller's ack timeout). */
    fun forgetCallback(nonce: String?) = callbacks.forget(nonce)

    fun clearActivity() = setActivity(null)

    fun disconnect() {
        if (!isBound && rpcConnection == null && _state.value == RpcConnectionState.DISCONNECTED) return
        handleDisconnected(SocialSdkConsts.CLOSE_ABNORMAL, "Client disconnected")
    }

    /** Releases all resources. The client cannot be reused afterwards. */
    override fun close() {
        if (destroyPending) return
        destroyPending = true
        disconnect()
        readyTimeout?.cancel()
        callbacks.clear()
        synchronized(pendingFrames) { pendingFrames.clear() }
        synchronized(handlers) { handlers.clear() }
        scope.cancel()
    }

    private fun sendFrame(frame: String): Boolean {
        val connection = rpcConnection ?: return false
        if (_state.value != RpcConnectionState.READY) return false
        return try {
            connection.sendFrame(frame)
            true
        } catch (e: RemoteException) {
            Log.e(logTag, "Failed to send frame: ${e.message}")
            false
        }
    }

    private fun onReady() {
        readyTimeout?.cancel()
        _state.value = RpcConnectionState.READY
        Log.d(logTag, "RPC READY - Discord local connection established")
        notifyReady()

        // Flush frames that were queued before the handshake completed.
        scope.launch {
            while (true) {
                val frame = synchronized(pendingFrames) { pendingFrames.removeFirstOrNull() }
                    ?: break
                if (!sendFrame(frame)) {
                    synchronized(pendingFrames) { pendingFrames.addFirst(frame) }
                    break
                }
            }
        }
    }

    private fun startReadyTimeout() {
        readyTimeout?.cancel()
        readyTimeout = scope.launch {
            delay(SocialSdkConsts.RPC_READY_TIMEOUT_MS)
            if (_state.value != RpcConnectionState.READY) {
                fail("Timed out waiting for Discord RPC to become ready", SocialSdkConsts.CLOSE_ABNORMAL)
            }
        }
    }

    private fun fail(message: String, code: Int) {
        Log.w(logTag, "$code - $message")
        handleDisconnected(code, message)
    }

    private fun handleDisconnected(code: Int, reason: String?) {
        readyTimeout?.cancel()
        _lastClose.value = code to reason

        try {
            rpcConnection?.disconnect()
        } catch (_: RemoteException) {
        }
        rpcConnection = null
        rpcService = null
        pendingApplicationId = null
        _state.value = RpcConnectionState.DISCONNECTED
        _user.value = null

        unbindSafely()

        // Fail all pending callbacks so callers never hang.
        callbacks.failAll(LocalRpcException(reason ?: "Disconnected", code))
        callbacks.clear()
        notifyDisconnected(code, reason)
    }

    private fun unbindSafely() {
        if (!isBound) return
        try {
            appContext.unbindService(serviceConnection)
        } catch (e: IllegalArgumentException) {
            Log.w(logTag, "Service already unbound: ${e.message}")
        } finally {
            isBound = false
            Log.d(logTag, "Unbound from Discord RPC service")
        }
    }

    private fun complete(nonce: String?, result: Result<Unit>) {
        callbacks.complete(nonce, result)
    }

    private fun resolveServiceIntent(): Intent? {
        for (pkg in SocialSdkConsts.DISCORD_PACKAGES) {
            val intent = Intent(SocialSdkConsts.INTENT_ACTION).apply { setPackage(pkg) }
            val service = appContext.packageManager.resolveService(intent, 0)
            Log.d(logTag, "Checking Discord package: $pkg, service found: ${service != null}")
            if (service != null) {
                Log.d(logTag, "Using Discord package: $pkg")
                return intent
            }
        }
        Log.w(logTag, "No Discord package exposes RPC service: ${SocialSdkConsts.DISCORD_PACKAGES.joinToString(",")}")
        return null
    }

    private fun notifyConnected() = synchronized(handlers) { handlers.toList() }
        .forEach { safeCall { it.onConnected() } }

    private fun notifyReady() = synchronized(handlers) { handlers.toList() }
        .forEach { safeCall { it.onReady() } }

    private fun notifyActivityResult(success: Boolean, message: String?) =
        synchronized(handlers) { handlers.toList() }
            .forEach { safeCall { it.onActivityResult(success, message) } }

    private fun notifyDisconnected(code: Int, reason: String?) =
        synchronized(handlers) { handlers.toList() }
            .forEach { safeCall { it.onDisconnected(code, reason) } }

    private inline fun safeCall(block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.w(logTag, "Handler callback failed: ${e.message}")
        }
    }

}