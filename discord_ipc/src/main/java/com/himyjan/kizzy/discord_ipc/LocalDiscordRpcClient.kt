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
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Explicit connection state exposed to callers. */
enum class RpcConnectionState {
    DISCONNECTED,
    BINDING,
    CONNECTING,
    READY,
}

/** Thrown when the local Discord RPC handshake or send fails. */
class LocalRpcException(message: String, val code: Int? = null) : Exception(message)

/**
 * Pure-Kotlin client for Discord's local Social SDK RPC (binder IPC).
 *
 * Unlike the gateway transport this needs no token or OAuth — only the Discord
 * app installed on the device. Lifecycle is bound to [close]: the coroutine
 * scope is cancelled and the service is unbound, so it is safe to hold as a
 * singleton and never leak a binder connection.
 *
 * @param context application context used to bind Discord's RPC service
 */
class LocalDiscordRpcClient(
    context: Context,
) : AutoCloseable {

    private val appContext = context.applicationContext
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val handlers = mutableListOf<RpcEventHandler>()

    private val _state = MutableStateFlow(RpcConnectionState.DISCONNECTED)
    val state: StateFlow<RpcConnectionState> = _state.asStateFlow()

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

    private var destroyPending = false

    // Nonce -> callback. ConcurrentHashMap is safe for binder + coroutine threads.
    private val callbacks = ConcurrentHashMap<String, (Result<Unit>) -> Unit>()

    // Frames queued until the connection becomes READY.
    private val pendingFrames = ArrayDeque<String>()

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Log.d(TAG, "onServiceConnected: name=$name")
            rpcService = IDiscordRpcService.Stub.asInterface(service)
            val applicationId = pendingApplicationId
            if (applicationId == null) {
                Log.w(TAG, "Service connected but no application id was requested")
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
                Log.d(TAG, "RPC handshake accepted, state=CONNECTING")
                notifyConnected()
            } catch (e: RemoteException) {
                fail("Failed to connect to Discord: " + e.message, SocialSdkConsts.CLOSE_ABNORMAL)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.d(TAG, "onServiceDisconnected: name=$name")
            handleDisconnected(SocialSdkConsts.CLOSE_ABNORMAL, "Discord service disconnected")
        }
    }

    private val rpcCallback = object : IDiscordRpcCallback.Stub() {
        override fun onFrame(frame: String?) {
            if (frame.isNullOrBlank()) return
            try {
                val payload = json.decodeFromString<RpcPayload>(frame)
                when (payload.command) {
                    RpcCommand.DISPATCH -> if (payload.event == RpcEvent.READY) onReady()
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
                Log.e(TAG, "Failed to decode frame: ${e.message}")
            }
        }

        override fun onClose(code: Int, reason: String?) {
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
        if (_state.value == RpcConnectionState.READY && rpcConnection != null) return
        if (isBound && _state.value != RpcConnectionState.DISCONNECTED) {
            pendingApplicationId = applicationId
            return
        }
        // If previously bound but disconnected, unbind first to allow clean reconnect
        if (isBound && _state.value == RpcConnectionState.DISCONNECTED) {
            try {
                appContext.unbindService(serviceConnection)
            } catch (_: IllegalArgumentException) {
            }
            isBound = false
            Log.d(TAG, "Unbound stale connection before reconnect")
        }

        val intent = resolveServiceIntent() ?: throw LocalRpcException(
            "Discord app not installed or RPC service not available",
            SocialSdkConsts.INVALID_CLIENT_ID,
        )
        Log.d(TAG, "Resolved Discord RPC service intent: " + intent.toString())

        // Start the Discord RPC service explicitly before binding
        val startResult = appContext.startService(intent)
        Log.d(TAG, "startService result: " + startResult)

        pendingApplicationId = applicationId
        _state.value = RpcConnectionState.BINDING
        val bindResult = try {
            appContext.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            pendingApplicationId = null
            Log.e(TAG, "bindService denied: " + e.message)
            throw LocalRpcException("bindService denied: " + e.message, SocialSdkConsts.CLOSE_ABNORMAL)
        }
        Log.d(TAG, "bindService result: " + bindResult)
        isBound = bindResult
        if (!isBound) {
            pendingApplicationId = null
            _state.value = RpcConnectionState.DISCONNECTED
            throw LocalRpcException("Failed to bind to Discord RPC service", SocialSdkConsts.CLOSE_ABNORMAL)
        }
        // startReadyTimeout() is called in onServiceConnected() after successful bind
    }

    /** Convenience overload accepting a numeric application id string. */
    fun connect(applicationId: String) {
        val numeric = applicationId.toLongOrNull()
            ?: throw LocalRpcException("Application id must be numeric", SocialSdkConsts.INVALID_CLIENT_ID)
        connect(numeric)
    }

    /** Sets the current activity, or clears it when [activity] is null. */
    fun setActivity(activity: Activity?, callback: ((Result<Unit>) -> Unit)? = null) {
        val nonce = if (callback != null) UUID.randomUUID().toString() else null
        if (nonce != null && callback != null) callbacks[nonce] = callback

        val payload = RpcPayload(
            command = RpcCommand.SET_ACTIVITY,
            nonce = nonce,
            args = ActivityArguments(pid = android.os.Process.myPid(), activity = activity),
        )
        val frame = try {
            json.encodeToString(payload)
        } catch (e: Exception) {
            complete(nonce, Result.failure(LocalRpcException("Failed to encode frame: ${e.message}")))
            return
        }

        if (!sendFrame(frame)) {
            // Not ready yet — queue it so it is delivered after the handshake.
            synchronized(pendingFrames) { pendingFrames.addLast(frame) }
        }
    }

    fun clearActivity() = setActivity(null)

    fun disconnect() {
        if (!isBound && rpcConnection == null) return
        handleDisconnected(SocialSdkConsts.CLOSE_ABNORMAL, "Client disconnected")
        if (isBound) {
            try {
                appContext.unbindService(serviceConnection)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Service already unbound: ${e.message}")
            }
            isBound = false
        }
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
            Log.e(TAG, "Failed to send frame: ${e.message}")
            false
        }
    }

    private fun onReady() {
        readyTimeout?.cancel()
        _state.value = RpcConnectionState.READY
        Log.d(TAG, "RPC READY - Discord local connection established")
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
        Log.w(TAG, "$code - $message")
        handleDisconnected(code, message)
        pendingApplicationId = null
    }

    private fun handleDisconnected(code: Int, reason: String?) {
        readyTimeout?.cancel()
        try {
            rpcConnection?.disconnect()
        } catch (_: RemoteException) {
        }
        rpcConnection = null
        rpcService = null
        pendingApplicationId = null
        _state.value = RpcConnectionState.DISCONNECTED
        if (isBound) {
            try {
                appContext.unbindService(serviceConnection)
            } catch (_: IllegalArgumentException) {
            }
            isBound = false
            Log.d(TAG, "Unbound from Discord RPC service")
        }
        // Fail all pending callbacks so callers never hang.
        callbacks.values.forEach { it(Result.failure(LocalRpcException(reason ?: "Disconnected", code))) }
        callbacks.clear()
        notifyDisconnected(code, reason)
    }

    private fun complete(nonce: String?, result: Result<Unit>) {
        if (nonce == null) return
        callbacks.remove(nonce)?.invoke(result)
    }

    private fun resolveServiceIntent(): Intent? {
        for (pkg in SocialSdkConsts.DISCORD_PACKAGES) {
            val intent = Intent(SocialSdkConsts.INTENT_ACTION).apply { setPackage(pkg) }
            val service = appContext.packageManager.resolveService(intent, 0)
            Log.d(TAG, "Checking Discord package: $pkg, service found: ${service != null}")
            if (service != null) {
                Log.d(TAG, "Using Discord package: $pkg")
                return intent
            }
        }
        Log.w(TAG, "No Discord package exposes RPC service: ${SocialSdkConsts.DISCORD_PACKAGES.joinToString(",")}")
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
            Log.w(TAG, "Handler callback failed: ${e.message}")
        }
    }

    private companion object {
        const val TAG = "LocalDiscordRpc"
    }
}
