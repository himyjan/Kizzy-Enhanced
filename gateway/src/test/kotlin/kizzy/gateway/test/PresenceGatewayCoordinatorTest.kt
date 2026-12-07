package kizzy.gateway.test

import kizzy.gateway.GatewayConnectionState
import kizzy.gateway.PresenceGatewayCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class TestPresence(
    val name: String,
    val state: String?,
    val assets: Map<String, String>?,
) {
    override fun toString(): String = "Presence(name=$name, state=$state, assets=$assets)"
}

private fun serializePresence(p: TestPresence): String {
    return """{"name":"${p.name}","state":"${p.state}","assets":"${p.assets}"}"""
}

private class TestContext {
    val sentPayloads = mutableListOf<String>()
    var ensureConnectedCalls = 0

    fun sendPresence(presence: TestPresence): Boolean {
        sentPayloads.add(serializePresence(presence))
        return true
    }

    suspend fun ensureConnected() {
        ensureConnectedCalls++
    }
}

class PresenceGatewayCoordinatorTest {

    private val json = kotlinx.serialization.json.Json { encodeDefaults = true }

    @Test
    fun `submitPresence sends payload when gateway is READY`() = runBlocking {
        val ctx = TestContext()
        val coordinator = PresenceGatewayCoordinator<TestPresence>(
            scope = CoroutineScope(Dispatchers.IO),
            serialize = { serializePresence(it) },
            coalesceDelayMs = 50,
            sendPresence = { ctx.sendPresence(it) },
            ensureConnected = { ctx.ensureConnectedCalls++ },
        )

        coordinator.onReady("session_1")
        coordinator.submitPresence(TestPresence("Playing", "Listening to music", mapOf("large_image" to "cover_art")))

        Thread.sleep(200)

        assertEquals(1, ctx.sentPayloads.size)
        assertEquals(
            """{"name":"Playing","state":"Listening to music","assets":{"large_image":"cover_art"}}""",
            ctx.sentPayloads[0],
        )
    }

    @Test
    fun `submitPresence does not send when not READY`() = runBlocking {
        val ctx = TestContext()
        val coordinator = PresenceGatewayCoordinator<TestPresence>(
            scope = CoroutineScope(Dispatchers.IO),
            serialize = { serializePresence(it) },
            coalesceDelayMs = 50,
            sendPresence = { ctx.sendPresence(it) },
            ensureConnected = { ctx.ensureConnectedCalls++ },
        )

        // DISCONNECTED state - should not send
        coordinator.submitPresence(TestPresence("Playing", null, null))

        Thread.sleep(200)
        assertEquals(0, ctx.sentPayloads.size)
        assertEquals(0, ctx.ensureConnectedCalls)
    }

    @Test
    fun `submitPresence triggers connection when DISCONNECTED`() = runBlocking {
        val ctx = TestContext()
        val coordinator = PresenceGatewayCoordinator<TestPresence>(
            scope = CoroutineScope(Dispatchers.IO),
            serialize = { serializePresence(it) },
            coalesceDelayMs = 50,
            sendPresence = { ctx.sendPresence(it) },
            ensureConnected = { ctx.ensureConnectedCalls++ },
        )

        coordinator.submitPresence(TestPresence("Playing", null, null))

        // Should attempt to connect
        assertEquals(1, ctx.ensureConnectedCalls)
    }

    @Test
    fun `coalescing rapid updates collapse to single send`() = runBlocking {
        val ctx = TestContext()
        val coordinator = PresenceGatewayCoordinator<TestPresence>(
            scope = CoroutineScope(Dispatchers.IO),
            serialize = { serializePresence(it) },
            coalesceDelayMs = 1000,
            sendPresence = { ctx.sendPresence(it) },
            ensureConnected = { ctx.ensureConnectedCalls++ },
        )

        coordinator.onReady("session_1")

        coordinator.submitPresence(TestPresence("Playing", null, null))
        coordinator.submitPresence(TestPresence("Playing", "Track A", null))
        coordinator.submitPresence(TestPresence("Playing", "Track B", null))

        // All three submitted within coalesce window - only the last should be sent
        Thread.sleep(1500)

        assertEquals(1, ctx.sentPayloads.size)
        assertEquals(
            """{"name":"Playing","state":"Track B","assets":null}""",
            ctx.sentPayloads[0],
        )
    }

    @Test
    fun `deduplication: identical consecutive payloads are not sent twice`() = runBlocking {
        val ctx = TestContext()
        val coordinator = PresenceGatewayCoordinator<TestPresence>(
            scope = CoroutineScope(Dispatchers.IO),
            serialize = { serializePresence(it) },
            coalesceDelayMs = 50,
            sendPresence = { ctx.sendPresence(it) },
            ensureConnected = { ctx.ensureConnectedCalls++ },
        )

        coordinator.onReady("session_1")

        coordinator.submitPresence(TestPresence("Playing", "Track A", null))
        Thread.sleep(100)
        assertEquals(1, ctx.sentPayloads.size)

        // Same payload again - should be deduplicated
        coordinator.submitPresence(TestPresence("Playing", "Track A", null))
        Thread.sleep(100)
        assertEquals(1, ctx.sentPayloads.size)

        // Different payload - should send
        coordinator.submitPresence(TestPresence("Playing", "Track B", null))
        Thread.sleep(100)
        assertEquals(2, ctx.sentPayloads.size)
    }

    @Test
    fun `state transitions to CONNECTING and IDENTIFYING`() = runBlocking {
        val ctx = TestContext()
        val coordinator = PresenceGatewayCoordinator<TestPresence>(
            scope = CoroutineScope(Dispatchers.IO),
            serialize = { serializePresence(it) },
            coalesceDelayMs = 50,
            sendPresence = { ctx.sendPresence(it) },
            ensureConnected = { ctx.ensureConnectedCalls++ },
        )

        assertEquals(GatewayConnectionState.DISCONNECTED, coordinator.connectionState.value)

        coordinator.onConnecting()
        assertEquals(GatewayConnectionState.CONNECTING, coordinator.connectionState.value)

        coordinator.onIdentifying()
        assertEquals(GatewayConnectionState.IDENTIFYING, coordinator.connectionState.value)

        coordinator.onReady("session_123")
        assertEquals(GatewayConnectionState.READY, coordinator.connectionState.value)
    }

    @Test
    fun `onDisconnected resets state to DISCONNECTED`() = runBlocking {
        val ctx = TestContext()
        val coordinator = PresenceGatewayCoordinator<TestPresence>(
            scope = CoroutineScope(Dispatchers.IO),
            serialize = { serializePresence(it) },
            coalesceDelayMs = 50,
            sendPresence = { ctx.sendPresence(it) },
            ensureConnected = { ctx.ensureConnectedCalls++ },
        )

        coordinator.onReady("session_1")
        assertEquals(GatewayConnectionState.READY, coordinator.connectionState.value)

        coordinator.onDisconnected()
        assertEquals(GatewayConnectionState.DISCONNECTED, coordinator.connectionState.value)

        // After disconnect, sending should attempt to reconnect
        coordinator.submitPresence(TestPresence("Playing", null, null))
        assertEquals(1, ctx.ensureConnectedCalls)
    }

    @Test
    fun `shutdown cancels pending flush`() = runBlocking {
        val ctx = TestContext()
        val coordinator = PresenceGatewayCoordinator<TestPresence>(
            scope = CoroutineScope(Dispatchers.IO),
            serialize = { serializePresence(it) },
            coalesceDelayMs = 5000,
            sendPresence = { ctx.sendPresence(it) },
            ensureConnected = { ctx.ensureConnectedCalls++ },
        )

        coordinator.onReady("session_1")
        coordinator.submitPresence(TestPresence("Playing", null, null))

        coordinator.shutdown()

        // After shutdown, no flush should occur
        Thread.sleep(6000)
        assertEquals(0, ctx.sentPayloads.size)
        assertEquals(GatewayConnectionState.DISCONNECTED, coordinator.connectionState.value)
    }
}
