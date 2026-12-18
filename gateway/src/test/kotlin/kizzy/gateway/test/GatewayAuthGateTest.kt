package kizzy.gateway.test

import kizzy.gateway.GatewayAuthGate
import kizzy.gateway.GatewaySessionState
import kizzy.gateway.GatewayTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayAuthGateTest {

    private class FakeTransport : GatewayTransport {
        var cancelCount = 0
        var closeCount = 0
        val scheduled = mutableListOf<Pair<Long, Boolean>>()
        override fun cancelReconnectJobs() { cancelCount++ }
        override fun closeSocket(code: Int, reason: String) { closeCount++ }
        override fun scheduleReconnect(delayMs: Long, allowResume: Boolean) {
            scheduled += delayMs to allowResume
        }
    }

    @Test
    fun `4004 latches needs-reauth and blocks reconnects until a different token is saved`() {
        val transport = FakeTransport()
        var clears = 0
        val states = mutableListOf<GatewaySessionState>()
        val gate = GatewayAuthGate(transport, { clears++ }, { states += it })

        val oldToken = "token-old-value"
        val newToken = "token-new-value"

        assertTrue(gate.onTokenUpdated(oldToken))
        assertTrue(gate.canOpenSocket(oldToken))
        assertEquals(GatewaySessionState.Idle, gate.currentState())

        gate.onConnecting()
        gate.onIdentifying()
        gate.onClose(code = 4004, reason = "Authentication failed")

        assertTrue(gate.currentState() is GatewaySessionState.NeedsReauth)
        assertFalse(gate.canOpenSocket(oldToken))
        assertEquals(0, transport.scheduled.size)
        assertTrue(transport.cancelCount > 0)
        assertTrue(transport.closeCount > 0)
        assertTrue(clears > 0)

        // A follow-up transient close while latched must not schedule reconnects.
        gate.onClose(code = 1006, reason = "Abnormal closure")
        assertEquals(0, transport.scheduled.size)

        // Same rejected token with padding must NOT unlock.
        assertFalse(gate.onTokenUpdated("  \"$oldToken\"\n"))
        assertTrue(gate.currentState() is GatewaySessionState.NeedsReauth)
        assertFalse(gate.canOpenSocket(oldToken))

        // Genuine different token unlocks.
        val clearsBefore = clears
        assertTrue(gate.onTokenUpdated(" $newToken "))
        assertEquals(GatewaySessionState.Idle, gate.currentState())
        assertTrue(gate.canOpenSocket(newToken))
        assertEquals(clearsBefore + 1, clears)
    }

    @Test
    fun `4014 latches config error and blocks only the rejected token`() {
        val transport = FakeTransport()
        var clears = 0
        val gate = GatewayAuthGate(transport, { clears++ }, {})
        gate.canOpenSocket("token")
        gate.onClose(code = 4014, reason = "Disallowed intents")
        assertTrue(gate.currentState() is GatewaySessionState.ConfigError)
        // Same token stays blocked; a different credential clears the latch so a method switch
        // (e.g. Gateway -> OAuth2) can proceed seamlessly.
        assertFalse(gate.canOpenSocket("token"))
        assertTrue(gate.currentState() is GatewaySessionState.ConfigError)
        assertTrue(gate.canOpenSocket("different-token"))
        assertEquals(GatewaySessionState.Idle, gate.currentState())
        assertTrue(clears > 0)
        assertEquals(0, transport.scheduled.size)
    }

    @Test
    fun `transient close schedules reconnect when not latched`() {
        val transport = FakeTransport()
        val gate = GatewayAuthGate(transport, {}, {})
        gate.canOpenSocket("token")
        gate.onClose(code = 4000, reason = "Reconnect")
        assertEquals(1, transport.scheduled.size)
        assertTrue(transport.scheduled[0].second) // allowResume
    }

    @Test
    fun `sanitizeToken strips whitespace and quotes`() {
        assertEquals("abc", GatewayAuthGate.sanitizeToken("  \"abc\"\n"))
        assertEquals(null, GatewayAuthGate.sanitizeToken("   "))
        assertEquals(null, GatewayAuthGate.sanitizeToken(null))
    }
}
