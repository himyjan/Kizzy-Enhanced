package com.himyjan.kizzy.preference

/**
 * Single entry point for resolving a usable OAuth2 access token.
 *
 * Best practice (kept in the shared preference module so `data` and the feature layer can
 * both see it without a circular Gradle dependency):
 *  - the data-layer [com.himyjan.kizzy.data.rpc.OAuthSessionManager] asks this provider for a
 *    token instead of caching `expiresAtEpochMs = 0L` and never refreshing;
 *  - the feature-layer implementation delegates to DiscordOAuth2Auth, which owns PKCE,
 *    state validation, refresh-token rotation and expiry tracking;
 *  - the raw account-token / self-bot gateway path is deliberately NOT routed through here,
 *    so that workflow keeps working unchanged.
 */
interface OAuthTokenProvider {
    /** Returns a non-expired token for [slot], refreshing via refresh_token if needed. */
    suspend fun getValidAccessToken(slot: String = "1"): String?

    /** Epoch millis at which the slot's token expires, or 0 when unknown. */
    fun expiresAtEpochMs(slot: String): Long

    /**
     * Whether the active connection method is OAuth2. Kept on this interface so the
     * data layer never reads Prefs directly and unit tests can supply a fake.
     */
    fun isOAuth2(): Boolean
}
