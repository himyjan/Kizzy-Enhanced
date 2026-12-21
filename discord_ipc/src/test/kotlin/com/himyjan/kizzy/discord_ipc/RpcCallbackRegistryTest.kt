package com.himyjan.kizzy.discord_ipc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for Binder SET_ACTIVITY nonce correlation, timeout cleanup and disconnect
 * fail-all behavior. The Android Binder transport itself stays in LocalDiscordRpcClient.
 */
class RpcCallbackRegistryTest {

    @Test
    fun completeInvokesRegisteredCallbackExactlyOnce() {
        val registry = RpcCallbackRegistry()
        var received: Result<Unit>? = null
        val nonce = registry.register { received = it }

        assertTrue(registry.complete(nonce, Result.success(Unit)))
        assertEquals(0, registry.pendingCount())
        assertTrue(received!!.isSuccess)

        // Late/duplicate frame must not invoke anything.
        assertFalse(registry.complete(nonce, Result.success(Unit)))
    }

    @Test
    fun forgetAfterAckTimeoutPreventsLateSuccess() {
        val registry = RpcCallbackRegistry()
        var invoked = false
        val nonce = registry.register { invoked = true }

        // Simulate caller timeout (LocalDiscordWebSocket's bounded ACK withTimeout path).
        registry.forget(nonce)
        assertFalse(registry.complete(nonce, Result.success(Unit)))
        assertFalse(invoked)
        assertEquals(0, registry.pendingCount())
    }

    @Test
    fun failAllDeliversErrorsToEveryPendingCallback() {
        val registry = RpcCallbackRegistry()
        val results = mutableListOf<Result<Unit>>()
        val first = registry.register { results.add(it) }
        val second = registry.register { results.add(it) }

        registry.failAll(IllegalStateException("Not authenticated"))

        assertEquals(2, results.size)
        assertTrue(results.all { it.isFailure })
        assertEquals(0, registry.pendingCount())
        assertFalse(registry.complete(first, Result.success(Unit)))
        assertFalse(registry.complete(second, Result.success(Unit)))
    }

    @Test
    fun fireAndForgetFramesGetUniqueUntrackedNonces() {
        // Fire-and-forget SET_ACTIVITY (boost / clear) must still carry a nonce so it
        // cannot be confused with the null-nonce ACK path that jams correlation.
        val registry = RpcCallbackRegistry()
        val first = registry.newNonce()
        val second = registry.newNonce()

        assertNotEquals(first, second)
        assertEquals(0, registry.pendingCount())
        assertFalse(registry.complete(first, Result.success(Unit)))
        assertFalse(registry.complete(second, Result.success(Unit)))
    }

    @Test
    fun nullNonceIsIgnored() {
        val registry = RpcCallbackRegistry()
        assertFalse(registry.complete(null, Result.success(Unit)))
        registry.forget(null)
        assertEquals(0, registry.pendingCount())
    }
}
