package com.himyjan.kizzy.feature_settings.rpc_settings

import android.content.Context
import com.himyjan.kizzy.preference.OAuthTokenProvider
import com.himyjan.kizzy.preference.Prefs
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import jakarta.inject.Singleton

/**
 * Hilt binding that exposes the feature-layer OAuth2 implementation to the data layer.
 *
 * Best practice: token resolution/refresh has exactly one owner (DiscordOAuth2Auth).
 * This adapter exists only to avoid a circular module dependency; it adds no token logic.
 */
@Singleton
class DiscordOAuthTokenProvider @Inject constructor(
    @ApplicationContext private val context: Context,
) : OAuthTokenProvider {

    private val auth: DiscordOAuth2Auth by lazy { DiscordOAuth2Auth(context) }

    override suspend fun getValidAccessToken(slot: String): String? = auth.getValidAccessToken(slot)

    override fun expiresAtEpochMs(slot: String): Long = auth.expiresAtEpochMs(slot)

    override fun isOAuth2(): Boolean =
        Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2] ==
            Prefs.RPC_CONNECTION_METHOD_OAUTH2
}
