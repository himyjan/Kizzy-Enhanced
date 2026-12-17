package com.himyjan.kizzy.feature_settings.rpc_settings

import com.himyjan.kizzy.preference.OAuthTokenProvider
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Hilt module binding [DiscordOAuthTokenProvider] to [OAuthTokenProvider]. */
@Module
@InstallIn(SingletonComponent::class)
abstract class OAuthTokenProviderModule {
    @Binds
    abstract fun bindOAuthTokenProvider(implementation: DiscordOAuthTokenProvider): OAuthTokenProvider
}