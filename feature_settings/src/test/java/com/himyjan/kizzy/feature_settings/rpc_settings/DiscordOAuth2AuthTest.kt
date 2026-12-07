package com.himyjan.kizzy.feature_settings.rpc_settings

import com.himyjan.kizzy.feature_settings.rpc_settings.DiscordOAuth2Auth.DiscordOAuth2Exception
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

/**
 * Unit tests for [DiscordOAuth2Auth].
 *
 * Coverage:
 *   1. PKCE challenge generation: verifier → SHA-256 → code_challenge relationship.
 *   2. State mismatch rejection → [DiscordOAuth2Exception.StateMismatch].
 *   3. Discord `access_denied` error → [DiscordOAuth2Exception.UserCancelled].
 *   4. Blank PKCE verifier rejection in [exchangeCodeForToken].
 *   5. Exact redirect-URI validation (scheme, host, path, port).
 *
 * Note: Token exchange/refresh tests require DataStore (Prefs) initialization,
 * which is Android-context dependent and tested separately in instrumentation tests.
 */
class DiscordOAuth2AuthTest {

    // ── PKCE challenge generation ──────────────────────────────────────────

    @Test
    fun `generatePkcePair produces verifier/challenge pair satisfying S256`() {
        val pair = DiscordOAuth2Auth(context = mockk()).generatePkcePair()

        // Verifier: 64 random bytes → base64url no padding (86 chars)
        assertTrue(pair.verifier.length in 43..128)
        assertEquals(64, Base64.getUrlDecoder().decode(pair.verifier).size)

        // Challenge: BASE64URL(SHA256(verifier))
        val expectedChallenge = Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(
                MessageDigest.getInstance("SHA-256").digest(pair.verifier.toByteArray())
            )
        assertEquals(expectedChallenge, pair.challenge)

        // Two calls produce different verifiers (cryptographic randomness)
        val pair2 = DiscordOAuth2Auth(context = mockk()).generatePkcePair()
        assertNotEquals(pair.verifier, pair2.verifier)
    }

    // ── Redirect URI validation ────────────────────────────────────────────

    @Test
    fun `isExpectedCallback accepts exact scheme/host/path/port match`() {
        val validUri = android.net.Uri.parse("kizzy://oauth2/callback?code=abc123&state=xyz")
        assertTrue(
            DiscordOAuth2Auth(context = mockk()).isExpectedCallback(
                validUri, "kizzy://oauth2/callback"
            )
        )
    }

    @Test
    fun `isExpectedCallback rejects different host`() {
        val uri = android.net.Uri.parse("kizzy://other.host/callback?code=abc123&state=xyz")
        assertFalse(
            DiscordOAuth2Auth(context = mockk()).isExpectedCallback(
                uri, "kizzy://oauth2/callback"
            )
        )
    }

    @Test
    fun `isExpectedCallback rejects different path`() {
        val uri = android.net.Uri.parse("kizzy://oauth2/other?code=abc123&state=xyz")
        assertFalse(
            DiscordOAuth2Auth(context = mockk()).isExpectedCallback(
                uri, "kizzy://oauth2/callback"
            )
        )
    }

    @Test
    fun `isExpectedCallback rejects null uri`() {
        assertFalse(
            DiscordOAuth2Auth(context = mockk()).isExpectedCallback(
                null, "kizzy://oauth2/callback"
            )
        )
    }

    // ── State mismatch ─────────────────────────────────────────────────────

    @Test
    fun `onActivityResult rejects state mismatch`() = runTest {
        val cont = mockk<CancellableContinuation<DiscordOAuth2Auth.DiscordOAuth2Result>>(relaxed = true)
        var captured: Throwable? = null
        coEvery { cont.resumeWithException(any()) } answers {
            captured = firstArg<Throwable>()
            Unit
        }

        val auth = DiscordOAuth2Auth(context = mockk())
        auth.continuation = cont
        auth.pendingAuth =
            DiscordOAuth2Auth.PendingAuth(
                slot = "1",
                clientId = "test_client_id",
                redirectUri = DiscordOAuth2Auth.REDIRECT_URI,
                pkce = DiscordOAuth2Auth.PkcePair("verifier", "challenge"),
                state = "expected_state",
            )

        val callbackUri = android.net.Uri.parse(
            "kizzy://oauth2/callback?code=auth_code&state=wrong_state"
        )
        val intent = android.content.Intent().setData(callbackUri)

        auth.onActivityResult(android.app.Activity.RESULT_OK, intent)

        coVerify(exactly = 1) { cont.resumeWithException(any()) }
        assertNotNull(captured)
        assertTrue(captured is DiscordOAuth2Exception.StateMismatch)
    }

    // ── access_denied → UserCancelled ──────────────────────────────────────

    @Test
    fun `onActivityResult maps access_denied to UserCancelled`() = runTest {
        val cont = mockk<CancellableContinuation<DiscordOAuth2Auth.DiscordOAuth2Result>>(relaxed = true)
        var captured: Throwable? = null
        coEvery { cont.resumeWithException(any()) } answers {
            captured = firstArg<Throwable>()
            Unit
        }

        val auth = DiscordOAuth2Auth(context = mockk())
        auth.continuation = cont
        auth.pendingAuth =
            DiscordOAuth2Auth.PendingAuth(
                slot = "1",
                clientId = "test_client_id",
                redirectUri = DiscordOAuth2Auth.REDIRECT_URI,
                pkce = DiscordOAuth2Auth.PkcePair("verifier", "challenge"),
                state = "expected_state",
            )

        val callbackUri = android.net.Uri.parse(
            "kizzy://oauth2/callback?error=access_denied&state=expected_state"
        )
        val intent = android.content.Intent().setData(callbackUri)

        auth.onActivityResult(android.app.Activity.RESULT_OK, intent)

        coVerify(exactly = 1) { cont.resumeWithException(any()) }
        assertNotNull(captured)
        assertTrue(captured is DiscordOAuth2Exception.UserCancelled)
    }

    // ── Blank PKCE verifier rejection ──────────────────────────────────────

    @Test
    fun `exchangeCodeForToken rejects blank verifier`() = runTest {
        val exception = assertFailsWith<DiscordOAuth2Exception.InvalidGrant> {
            DiscordOAuth2Auth(context = mockk()).exchangeCodeForToken(
                code = "auth_code",
                verifier = "",
            )
        }
        assertEquals("PKCE verifier is required", exception.message)
    }
}
