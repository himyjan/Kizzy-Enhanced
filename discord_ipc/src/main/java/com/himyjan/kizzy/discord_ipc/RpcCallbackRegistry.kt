package com.himyjan.kizzy.discord_ipc

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure (Android-free) nonce → callback registry for SET_ACTIVITY acknowledgements.
 *
 * Best practice: extracted from LocalDiscordRpcClient so nonce correlation, timeout
 * cleanup and disconnect fail-all semantics can be unit-tested on the JVM. The client
 * and its timeout wrapper only deal with transport concerns.
 */
internal class RpcCallbackRegistry {

    private val callbacks = ConcurrentHashMap<String, (Result<Unit>) -> Unit>()

    /** Registers a callback and returns the nonce to put on the outbound frame. */
    fun register(callback: (Result<Unit>) -> Unit): String {
        val nonce = UUID.randomUUID().toString()
        callbacks[nonce] = callback
        return nonce
    }

    /** Completes a pending callback exactly once. Returns false when unknown/already completed. */
    fun complete(nonce: String?, result: Result<Unit>): Boolean {
        if (nonce == null) return false
        return callbacks.remove(nonce)?.let { callback ->
            callback(result)
            true
        } ?: false
    }

    /** Drops a callback (e.g. after the caller's ack timeout) so it cannot fire later. */
    fun forget(nonce: String?) {
        if (nonce != null) callbacks.remove(nonce)
    }

    fun clear() = callbacks.clear()

    /** Fails every pending callback on disconnect/close so callers never hang. */
    fun failAll(error: Throwable) {
        val pending = callbacks.keys.toList()
        pending.forEach { nonce -> complete(nonce, Result.failure(error)) }
    }

    fun pendingCount(): Int = callbacks.size
}
