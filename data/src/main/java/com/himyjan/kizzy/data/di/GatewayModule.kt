package com.himyjan.kizzy.data.di

import com.himyjan.kizzy.data.rpc.PlatformIcons
import com.himyjan.kizzy.data.rpc.KizzyRPC
import android.content.Context
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.domain.repository.KizzyRepository
import com.himyjan.kizzy.preference.Prefs
import dagger.Module
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import jakarta.inject.Singleton
import kizzy.gateway.DiscordWebSocket
import kizzy.gateway.DiscordWebSocketImpl

private const val DEFAULT_PLATFORM = "android"

@Module
@InstallIn(SingletonComponent::class)
object GatewayModule {

    @Provides
    @Singleton
    fun providesDiscordWebsocket(
        logger: Logger,
    ): DiscordWebSocket {
        val rawToken = Prefs[Prefs.TOKEN, ""]
        val token = if (rawToken.isNotBlank()) Prefs.formatIdentifyToken(rawToken) else ""
        val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]

        // Gateway spoof platforms (SPOOF_PLATFORMS / spoofIdentifyProperties) only affect a raw
        // Gateway IDENTIFY (Opcode 2). OAuth2 and Local connections do not send a spoofed IDENTIFY,
        // so they fall back to the socket defaults (Discord Client / Windows / ktor).
        val (browser, os, device) = if (connectionMethod == Prefs.RPC_CONNECTION_METHOD_GATEWAY) {
            val platform = Prefs[Prefs.MANUAL_RPC_PLATFORM, DEFAULT_PLATFORM]
                .trim()
                .takeIf { it.isNotEmpty() }
                ?: DEFAULT_PLATFORM
            PlatformIcons.spoofIdentifyProperties(platform)
        } else {
            Triple("Discord Client", "Windows", "ktor")
        }

        return DiscordWebSocketImpl(
            token = token,
            logger = logger,
            identifyBrowser = browser,
            identifyOs = os,
            identifyDevice = device,
            trackAsPrimaryInstance = true,
            logTag = "OAuth2RPC[primary]",
        ).apply {
            refreshIdentifyProperties(
                token = token,
                browser = browser,
                os = os,
                device = device,
            )
        }
    }

    @Provides
    @Singleton
    fun provideKizzyRpc(
        kizzyRepository: KizzyRepository,
        discordWebSocket: DiscordWebSocket,
        logger: Logger,
    ): KizzyRPC {
        val rawToken = Prefs[Prefs.TOKEN, ""]
        val token = if (rawToken.isNotBlank()) Prefs.formatIdentifyToken(rawToken) else ""
        return KizzyRPC(
            token = token,
            kizzyRepository = kizzyRepository,
            discordWebSocket = discordWebSocket,
            logger = logger,
        )
    }

    @Provides
    @Singleton
    fun provideMultiRpcManager(
        @ApplicationContext context: Context,
        kizzyRepository: KizzyRepository,
        logger: Logger,
    ): MultiRpcManager = MultiRpcManager(
        context = context,
        kizzyRepository = kizzyRepository,
        logger = logger,
    ).apply {
        loadSessionsFromPrefs()
    }
}