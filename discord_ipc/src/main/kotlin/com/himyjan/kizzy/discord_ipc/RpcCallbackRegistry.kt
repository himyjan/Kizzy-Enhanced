package com.himyjan.kizzy.discord_ipc

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure (Android-free) correlation nonce-to-callback registry for `SET_ACTIVITY` responses.
 *
 * Bounded by [SocialSdkConsts.NONCE_CACHE_SIZE] to prevent unbounded growth if
 * acknowledgements are never returned by the remote service.
 */
internal class RpcCallbackRegistry {

    private val lock = Any()
    private val insertionOrder = ArrayDeque<String>()
    private val callbacks = ConcurrentHashMap<String, (Result<Unit>) -> Unit>()

    /** Returns a fresh nonce without registering a callback (fire-and-forget frames). */
    fun newNonce(): String = UUID.randomUUID().toString()

    /** Registers [callback] and returns a unique nonce for the outbound RPC frame. */
    fun register(callback: (Result<Unit>) -> Unit): String {
        val nonce = newNonce()
        synchronized(lock) {
            while (insertionOrder.size >= SocialSdkConsts.NONCE_CACHE_SIZE) {
                val evicted = insertionOrder.removeFirstOrNull() ?: break
                callbacks.remove(evicted)?.invoke(
                    Result.failure(LocalRpcException("RPC callback evicted due to cache limit")),
                )
            }
            insertionOrder.addLast(nonce)
            callbacks[nonce] = callback
        }
        return nonce
    }

    /** Completes a registered callback once and removes it from the registry. */
    fun complete(nonce: String?, result: Result<Unit>): Boolean {
        if (nonce == null) return false
        val callback = synchronized(lock) {
            insertionOrder.remove(nonce)
            callbacks.remove(nonce)
        } ?: return false
        callback(result)
        return true
    }

    /** Removes a callback without invoking it (e.g., after a caller timeout). */
    fun forget(nonce: String?) {
        if (nonce == null) return
        synchronized(lock) {
            insertionOrder.remove(nonce)
            callbacks.remove(nonce)
        }
    }

    /** Clears all pending callbacks without invoking them. */
    fun clear() {
        synchronized(lock) {
            insertionOrder.clear()
            callbacks.clear()
        }
    }

    /** Fails every pending callback with [error] and clears the registry. */
    fun failAll(error: Throwable) {
        val pending: List<Pair<String, (Result<Unit>) -> Unit>>
        synchronized(lock) {
            pending = insertionOrder.mapNotNull { nonce ->
                callbacks.remove(nonce)?.let { nonce to it }
            }
            insertionOrder.clear()
        }
        pending.forEach { (_, callback) ->
            callback(Result.failure(error))
        }
    }

    /** Returns the number of currently registered callbacks awaiting completion. */
    fun pendingCount(): Int = callbacks.size
}