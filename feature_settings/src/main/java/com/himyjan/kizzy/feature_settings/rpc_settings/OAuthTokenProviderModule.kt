package com.himyjan.kizzy.feature_settings.rpc_settings

import com.himyjan.kizzy.preference.OAuthTokenProvider
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Binds the single OAuth2 token provider into the app graph.
 *
 * Best practice: consumers depend on the [OAuthTokenProvider] interface, so the data layer
 * never imports a feature module and tests can substitute a fake provider.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class OAuthTokenProviderModule {
    @Binds
    abstract fun bindOAuthTokenProvider(implementation: DiscordOAuthTokenProvider): OAuthTokenProvider
}
