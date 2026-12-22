package kizzy.gateway.test

import com.himyjan.kizzy.domain.interfaces.NoOpLogger
import kizzy.gateway.DiscordWebSocketImpl
import kizzy.gateway.ConnectionState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Teardown and token-rotation tests for [DiscordWebSocketImpl].
 *
 * Verifies that resetSessionState() / refreshIdentifyProperties() do not resurrect
 * stale connection state, and that close() is idempotent under concurrent reconnect
 * scenarios. Token zeroing itself is covered by [SecretBytesTest] at the consumption
 * boundary; here we assert the socket lifecycle guards that gate reconnects.
 */
class DiscordWebSocketTeardownTest {

    private fun gateway(): DiscordWebSocketImpl = DiscordWebSocketImpl("token", NoOpLogger)

    @Test
    fun `close transitions to Disconnected and is idempotent`() {
        val gw = gateway()
        gw.close()
        assertEquals(ConnectionState.Disconnected, gw.connectionState.value)

        // Second close must not throw or resurrect the connection.
        gw.close()
        assertEquals(ConnectionState.Disconnected, gw.connectionState.value)
    }

    @Test
    fun `refreshIdentifyProperties replaces token without crashing`() {
        val gw = gateway()
        val newProfile = kizzy.gateway.ClientIdentityProfile.desktopDefault(
            clientVersion = "16.3.8",
            clientBuildNumber = 16388,
        )
        gw.refreshIdentifyProperties("rotated-token", newProfile)
        // No exception thrown; connection state remains Disconnected until connect() is called.
        assertEquals(ConnectionState.Disconnected, gw.connectionState.value)
    }

    @Test
    fun `multiple refreshIdentifyProperties calls are safe`() {
        val gw = gateway()
        val profile = kizzy.gateway.ClientIdentityProfile.desktopDefault(
            clientVersion = "16.3.8",
            clientBuildNumber = 16388,
        )
        gw.refreshIdentifyProperties("token-1", profile)
        gw.refreshIdentifyProperties("token-2", profile)
        gw.refreshIdentifyProperties("token-3", profile)
        assertEquals(ConnectionState.Disconnected, gw.connectionState.value)
    }

    /** OP 9 Invalid Session must not wipe the token needed by the subsequent re-IDENTIFY. */
    @Test
    fun `resetSessionState preserves credential for re-identify after invalid session`() {
        val gw = gateway()
        gw.resetSessionState()
        assertEquals("token", gw.currentTokenForTest)
    }

    /** A malformed stored token must fail locally instead of sending "" and getting 4004. */
    @Test
    fun `sendIdentify without a token emits login rejected instead of sending an empty token`() = runBlocking {
        val gw = DiscordWebSocketImpl("  \"\"  ", NoOpLogger)
        var rejected = false
        gw.onLoginRejected = { rejected = true }
        gw.sendIdentify()
        assertTrue("Blank IDENTIFY token must emit LOGIN_REJECTED", rejected)
    }

    /** Self-bot account tokens need Discord's 5s IDENTIFY window; OAuth2 cadence is unchanged. */
    @Test
    fun `account token identify respects the five second concurrency window`() {
        assertTrue(DiscordWebSocketImpl.ACCOUNT_IDENTIFY_MIN_GAP_MS >= 5_000L)
        assertEquals(1_800L, DiscordWebSocketImpl.OAUTH2_IDENTIFY_MIN_GAP_MS)
    }
}
