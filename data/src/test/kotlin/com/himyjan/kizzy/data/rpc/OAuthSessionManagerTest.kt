package com.himyjan.kizzy.data.rpc

import com.himyjan.kizzy.preference.OAuthTokenProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline JVM tests for OAuth2 single-flight refresh and the 60 s safety buffer.
 * Prefs and Android are avoided by injecting a fake [OAuthTokenProvider] and clock.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class OAuthSessionManagerTest {

    private class FakeProvider(
        var expiryMs: Long,
        private var callsCounter: () -> Unit = {},
    ) : OAuthTokenProvider {
        var calls = 0
            private set

        override suspend fun getValidAccessToken(slot: String): String? {
            calls += 1
            callsCounter()
            delay(10) // simulate token endpoint latency so concurrent callers overlap
            return "token-$slot-$calls"
        }

        override fun expiresAtEpochMs(slot: String): Long = expiryMs

        override fun isOAuth2(): Boolean = true
    }

    @Test
    fun concurrentEnsureValidTokenSharesSingleFlight() = runTest {
        val provider = FakeProvider(expiryMs = 1_000_000L + 120_000L)
        val manager = OAuthSessionManager(
            appIndex = 1,
            tokenProvider = provider,
            scope = this,
            nowMillis = { 1_000_000L },
        )

        val results = List(8) { async { manager.ensureValidToken() } }.awaitAll()
        advanceUntilIdle()

        assertEquals(1, provider.calls)
        assertTrue(results.all { it == results.first() })
    }

    @Test
    fun refreshHappensInsideSixtySecondSafetyBuffer() = runTest {
        var now = 1_000_000L
        val provider = FakeProvider(expiryMs = now + 120_000L)
        val manager = OAuthSessionManager(
            appIndex = 1,
            tokenProvider = provider,
            scope = this,
            nowMillis = { now },
        )
        val seeded = manager.ensureValidToken()
        advanceUntilIdle()
        assertEquals(1, provider.calls)
        assertEquals("Bearer token-1-1", seeded)

        // Token is still valid 61 s before expiry: no refresh.
        now += 59_000L
        assertEquals("Bearer token-1-1", manager.ensureValidToken())
        assertEquals(1, provider.calls)

        // Inside the 60 s buffer: refresh is triggered.
        now += 2_000L
        val refreshed = manager.ensureValidToken()
        advanceUntilIdle()
        assertEquals(2, provider.calls)
        assertTrue(refreshed!!.startsWith("Bearer token-1-"))
    }

    @Test
    fun rawAccountTokenPathDoesNotUseOAuthProvider() = runTest {
        val provider = object : OAuthTokenProvider {
            override suspend fun getValidAccessToken(slot: String): String? = error("must not be called")
            override fun expiresAtEpochMs(slot: String): Long = 0L
            override fun isOAuth2(): Boolean = false
        }
        val manager = OAuthSessionManager(
            appIndex = 0,
            tokenProvider = provider,
            scope = this,
            nowMillis = { 1_000_000L },
            rawTokenProvider = { "" },
        )
        // No token configured resolves to LoggedOut, without an Android Prefs access.
        manager.ensureValidToken()
        advanceUntilIdle()
        assertEquals(OAuthSessionState.LoggedOut, manager.state.value)
    }
}
