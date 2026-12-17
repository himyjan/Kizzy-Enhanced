package com.himyjan.kizzy.feature_settings.rpc_settings

import com.himyjan.kizzy.feature_settings.rpc_settings.DiscordOAuth2Auth.CallbackUri
import com.himyjan.kizzy.feature_settings.rpc_settings.DiscordOAuth2Auth.DiscordOAuth2Exception
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

/**
 * Offline JVM tests for OAuth2 building blocks: PKCE S256, exact redirect matching
 * (OAuth 2.1), state validation, denial semantics and the mandatory-verifier guard.
 * No Android framework classes are used.
 */
class DiscordOAuth2AuthTest {

    private fun auth(): DiscordOAuth2Auth = DiscordOAuth2Auth(context = null)

    @Test
    fun generatePkcePairProducesVerifierChallengePairSatisfyingS256() {
        val pair = auth().generatePkcePair()

        assertTrue(pair.verifier.length in 43..128)
        assertEquals(64, Base64.getUrlDecoder().decode(pair.verifier).size)

        val expectedChallenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(pair.verifier.toByteArray())
        )
        assertEquals(expectedChallenge, pair.challenge)
        assertNotEquals(pair.verifier, auth().generatePkcePair().verifier)
    }

    @Test
    fun isExpectedCallbackAcceptsExactSchemeHostPathAndPort() {
        assertTrue(
            auth().isExpectedCallback(
                CallbackUri("kizzy", "oauth2", "/callback", -1),
                "kizzy://oauth2/callback",
            )
        )
    }

    @Test
    fun isExpectedCallbackRejectsDifferentHost() {
        assertFalse(auth().isExpectedCallback(CallbackUri("kizzy", "evil", "/callback", -1), "kizzy://oauth2/callback"))
    }

    @Test
    fun isExpectedCallbackRejectsDifferentPath() {
        assertFalse(auth().isExpectedCallback(CallbackUri("kizzy", "oauth2", "/other", -1), "kizzy://oauth2/callback"))
    }

    @Test
    fun isExpectedCallbackRejectsNull() {
        assertFalse(auth().isExpectedCallback(null, "kizzy://oauth2/callback"))
    }

    @Test
    fun stateValidationRejectsMismatchAndMissingValues() {
        assertTrue(auth().isStateValid("expected", "expected"))
        assertFalse(auth().isStateValid("expected", "wrong"))
        assertFalse(auth().isStateValid("expected", null))
    }

    @Test
    fun accessDeniedMapsToUserCancelled() {
        val mapped = auth().mapOAuthError("access_denied", "The+user+cancelled")
        assertTrue(mapped is DiscordOAuth2Exception.UserCancelled)
    }

    @Test
    fun otherOAuthErrorsKeepDescription() {
        val mapped = auth().mapOAuthError("invalid_scope", "Bad+scope")
        assertTrue(mapped is DiscordOAuth2Exception.OAuthError)
        assertEquals("invalid_scope: Bad scope", mapped.message)
    }

    @Test
    fun exchangeCodeForTokenRejectsBlankVerifier() = runTest {
        try {
            auth().exchangeCodeForToken(code = "abc", verifier = "")
            throw AssertionError("Expected blank verifier to be rejected")
        } catch (e: DiscordOAuth2Exception.InvalidGrant) {
            assertTrue(e.message!!.contains("PKCE"))
        }
    }
}
