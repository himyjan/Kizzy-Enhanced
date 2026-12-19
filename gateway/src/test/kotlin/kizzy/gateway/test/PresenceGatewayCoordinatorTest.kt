package kizzy.gateway.test

import kizzy.gateway.GatewayConnectionState
import kizzy.gateway.PresenceGatewayCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Best-practice JVM tests: virtual time via [runTest]/[StandardTestDispatcher], real JSON
 * payloads (no stringified Maps), and expectations aligned with the coordinator contract.
 */
private class TestPresence(
    val name: String,
    val state: String?,
    val assets: Map<String, String>?,
)

private fun serializePresence(p: TestPresence): String = buildJsonObject {
    put("name", p.name)
    if (p.state == null) put("state", JsonNull) else put("state", p.state)
    if (p.assets == null) {
        put("assets", JsonNull)
    } else {
        putJsonObject("assets") { p.assets.forEach { (key, value) -> put(key, value) } }
    }
}.toString()

private class TestContext {
    val sentPayloads = mutableListOf<String>()
    var ensureConnectedCalls = 0

    fun sendPresence(presence: TestPresence): Boolean {
        sentPayloads.add(serializePresence(presence))
        return true
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PresenceGatewayCoordinatorTest {

    @Suppress("DEPRECATION")
    private fun TestScope.coordinator(
        ctx: TestContext,
        coalesceDelayMs: Long = 50,
    ) = PresenceGatewayCoordinator<TestPresence>(
        scope = CoroutineScope(StandardTestDispatcher(testScheduler)),
        serialize = { serializePresence(it) },
        coalesceDelayMs = coalesceDelayMs,
        sendPresence = { ctx.sendPresence(it) },
        ensureConnected = { ctx.ensureConnectedCalls++ },
    )

    @Test
    fun submitPresenceSendsPayloadWhenGatewayIsReady() = runTest {
        val ctx = TestContext()
        val coordinator = coordinator(ctx)

        coordinator.onReady("session_1")
        coordinator.submitPresence(
            TestPresence("Playing", "Listening to music", mapOf("large_image" to "cover_art"))
        )
        advanceUntilIdle()

        assertEquals(1, ctx.sentPayloads.size)
        assertEquals(
            """{"name":"Playing","state":"Listening to music","assets":{"large_image":"cover_art"}}""",
            ctx.sentPayloads[0],
        )
    }

    @Test
    fun submitPresenceDoesNotSendOrConnectWhileConnecting() = runTest {
        val ctx = TestContext()
        val coordinator = coordinator(ctx)

        // CONNECTING/IDENTIFYING is not READY: buffer, but don't start a second connect.
        coordinator.onConnecting()
        coordinator.submitPresence(TestPresence("Playing", null, null))
        advanceUntilIdle()

        assertTrue(ctx.sentPayloads.isEmpty())
        assertEquals(0, ctx.ensureConnectedCalls)
    }

    @Test
    fun submitPresenceTriggersConnectionWhenDisconnected() = runTest {
        val ctx = TestContext()
        val coordinator = coordinator(ctx)

        coordinator.submitPresence(TestPresence("Playing", null, null))
        advanceUntilIdle()

        assertEquals(1, ctx.ensureConnectedCalls)
    }

    @Test
    fun coalescingRapidUpdatesCollapseToSingleSend() = runTest {
        val ctx = TestContext()
        val coordinator = coordinator(ctx, coalesceDelayMs = 1_000)

        coordinator.onReady("session_1")
        coordinator.submitPresence(TestPresence("Playing", null, null))
        coordinator.submitPresence(TestPresence("Playing", "Track A", null))
        coordinator.submitPresence(TestPresence("Playing", "Track B", null))
        advanceTimeBy(1_001)
        advanceUntilIdle()

        assertEquals(1, ctx.sentPayloads.size)
        assertEquals(
            """{"name":"Playing","state":"Track B","assets":null}""",
            ctx.sentPayloads[0],
        )
    }

    @Test
    fun deduplicationIdenticalConsecutivePayloadsAreNotSentTwice() = runTest {
        val ctx = TestContext()
        val coordinator = coordinator(ctx)

        coordinator.onReady("session_1")
        coordinator.submitPresence(TestPresence("Playing", "Track A", null))
        advanceUntilIdle()
        assertEquals(1, ctx.sentPayloads.size)

        coordinator.submitPresence(TestPresence("Playing", "Track A", null))
        advanceUntilIdle()
        assertEquals(1, ctx.sentPayloads.size)

        coordinator.submitPresence(TestPresence("Playing", "Track B", null))
        advanceUntilIdle()
        assertEquals(2, ctx.sentPayloads.size)
    }

    @Test
    fun dedupeStateIsClearedOnEveryReady() = runTest {
        val ctx = TestContext()
        val coordinator = coordinator(ctx)

        coordinator.onReady("session_1")
        coordinator.submitPresence(TestPresence("Playing", "Track A", null))
        advanceUntilIdle()
        assertEquals(1, ctx.sentPayloads.size)

        // Same payload after a new READY (RESUMED with same ID) must be transmitted again.
        coordinator.onReady("session_1")
        coordinator.submitPresence(TestPresence("Playing", "Track A", null))
        advanceUntilIdle()
        assertEquals(2, ctx.sentPayloads.size)
    }

    @Test
    fun stateTransitionsToConnectingAndIdentifying() = runTest {
        val ctx = TestContext()
        val coordinator = coordinator(ctx)

        assertEquals(GatewayConnectionState.DISCONNECTED, coordinator.connectionState.value)
        coordinator.onConnecting()
        assertEquals(GatewayConnectionState.CONNECTING, coordinator.connectionState.value)
        coordinator.onIdentifying()
        assertEquals(GatewayConnectionState.IDENTIFYING, coordinator.connectionState.value)
        coordinator.onReady("session_123")
        assertEquals(GatewayConnectionState.READY, coordinator.connectionState.value)
    }

    @Test
    fun onDisconnectedResetsStateToDisconnected() = runTest {
        val ctx = TestContext()
        val coordinator = coordinator(ctx)

        coordinator.onReady("session_1")
        assertEquals(GatewayConnectionState.READY, coordinator.connectionState.value)

        coordinator.onDisconnected()
        assertEquals(GatewayConnectionState.DISCONNECTED, coordinator.connectionState.value)

        coordinator.submitPresence(TestPresence("Playing", null, null))
        advanceUntilIdle()
        assertEquals(1, ctx.ensureConnectedCalls)
    }

    @Test
    fun shutdownCancelsPendingFlush() = runTest {
        val ctx = TestContext()
        val coordinator = coordinator(ctx, coalesceDelayMs = 5_000)

        coordinator.onReady("session_1")
        coordinator.submitPresence(TestPresence("Playing", null, null))
        coordinator.shutdown()
        advanceUntilIdle()

        assertTrue(ctx.sentPayloads.isEmpty())
        assertEquals(GatewayConnectionState.DISCONNECTED, coordinator.connectionState.value)
    }
}
