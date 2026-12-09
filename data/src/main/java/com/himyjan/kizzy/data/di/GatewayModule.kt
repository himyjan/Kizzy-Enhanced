package com.himyjan.kizzy.data.di

import com.himyjan.kizzy.data.BuildConfig
import com.himyjan.kizzy.data.rpc.KizzyRPC
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.data.rpc.PlatformIcons
import com.himyjan.kizzy.data.rpc.socketLogTag
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.domain.repository.KizzyRepository
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.Prefs.DEFAULT_OAUTH_APP_ID_1
import dagger.Module
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import jakarta.inject.Singleton
import kizzy.gateway.ClientIdentityProfile
import kizzy.gateway.DiscordWebSocket
import kizzy.gateway.DiscordWebSocketImpl
import com.himyjan.kizzy.discord_ipc.LocalDiscordWebSocket

private const val DEFAULT_CLIENT_VERSION = "16.3.8"
private const val DEFAULT_CLIENT_BUILD_NUMBER = 16388

/**
 * Hilt DI module for Discord Gateway / RPC wiring.
 *
 * Best practices:
 *   1. Singleton-scoped WebSocket and RPC instances so presence state survives
 *      across configuration changes and service restarts.
 *   2. ClientIdentityProfile is created once and shared across User-Agent,
 *      X-Super-Properties, and IDENTIFY payloads — single source of truth.
 *   3. Platform spoofing is gated behind RPC_CONNECTION_METHOD_GATEWAY only;
 *      OAuth2 and Local connections use Discord socket defaults (no spoofing).
 *   4. Token is read from Preferences once at DI time; token updates flow
 *      through [DiscordWebSocketImpl.updateTokenAndReconnect] / refreshIdentifyProperties
 *      rather than recreating the DI instance.
 */
@Module
@InstallIn(SingletonComponent::class)
object GatewayModule {

    @Provides
    @Singleton
    fun providesDiscordWebsocket(
        logger: Logger,
        @ApplicationContext context: android.content.Context,
    ): DiscordWebSocket {
        // Play flavor disables Gateway RPC (ENABLE_GATEWAY_RPC=false). Force local
        // binder IPC so Play builds never connect to Discord's Gateway WebSocket
        // (selfbot behavior not allowed on Play Store).
        if (!BuildConfig.ENABLE_GATEWAY_RPC) {
            return LocalDiscordWebSocket(
                context,
                resolveLocalApplicationId(),
                logTag = socketLogTag("primary", Prefs.RPC_CONNECTION_METHOD_LOCAL),
            )
        }

        val rawToken = Prefs[Prefs.TOKEN, ""].ifBlank { Prefs[Prefs.GATEWAY_USER_TOKEN, ""] }
        val token = if (rawToken.isNotBlank()) Prefs.formatIdentifyToken(rawToken) else ""
        val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]

        // Gateway spoof platforms only affect a raw Gateway IDENTIFY (Opcode 2).
        // OAuth2 and Local connections do not send a spoofed IDENTIFY, so they
        // fall back to the socket defaults (Discord Client / Windows / ktor).
        val profile = if (connectionMethod == Prefs.RPC_CONNECTION_METHOD_GATEWAY) {
            val platform = Prefs[Prefs.MANUAL_RPC_PLATFORM, "android"]
                .trim()
                .takeIf { it.isNotEmpty() }
                ?: "android"
            val (browser, os, device) = PlatformIcons.spoofIdentifyProperties(platform)
            ClientIdentityProfile(
                os = os,
                operatingSystem = if (os.equals("Android", ignoreCase = true)) "android" else "windows",
                systemVersion = if (os.equals("Android", ignoreCase = true)) "14" else "10.0.19041",
                browser = browser,
                device = device,
                clientVersion = DEFAULT_CLIENT_VERSION,
                clientBuildNumber = DEFAULT_CLIENT_BUILD_NUMBER,
            )
        } else {
            ClientIdentityProfile.desktopDefault(
                clientVersion = DEFAULT_CLIENT_VERSION,
                clientBuildNumber = DEFAULT_CLIENT_BUILD_NUMBER,
            )
        }

        // Validate profile consistency before handing it to the WebSocket.
        val consistencyIssue = profile.consistencyCheck()
        if (consistencyIssue != null) {
            logger.w("GatewayModule", "ClientIdentityProfile inconsistency: $consistencyIssue")
        }

        return DiscordWebSocketImpl(
            token = token,
            logger = logger,
            identifyProfile = profile,
            trackAsPrimaryInstance = true,
            logTag = socketLogTag("primary", connectionMethod),
        ).apply {
            refreshIdentifyProperties(token, profile)
        }
    }

    /**
     * Resolves the local Discord application ID for local IPC (no gateway).
     * Prefers the custom application ID from Prefs, falls back to the OAuth2 client ID,
     * then the default app ID constant.
     */
    private fun resolveLocalApplicationId(): String {
        return Prefs[Prefs.CUSTOM_ACTIVITY_APPLICATION_ID, ""]
            .takeIf { it.isNotBlank() }
            ?: Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID, ""]
                .takeIf { it.isNotBlank() }
                ?: DEFAULT_OAUTH_APP_ID_1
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
        @ApplicationContext context: android.content.Context,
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
