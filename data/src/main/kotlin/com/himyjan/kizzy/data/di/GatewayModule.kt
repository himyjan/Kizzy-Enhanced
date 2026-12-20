package com.himyjan.kizzy.data.di

import android.content.Context
import com.himyjan.kizzy.data.BuildConfig
import com.himyjan.kizzy.data.rpc.KizzyRPC
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.data.rpc.PlatformIcons
import com.himyjan.kizzy.data.rpc.socketLogTag
import com.himyjan.kizzy.discord_ipc.LocalDiscordWebSocket
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.domain.repository.KizzyRepository
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.Prefs.DEFAULT_OAUTH_APP_ID_1
import com.himyjan.kizzy.data.network.NetworkMonitor
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kizzy.gateway.ClientIdentityProfile
import kizzy.gateway.DiscordWebSocket
import kizzy.gateway.DiscordWebSocketImpl

private const val DEFAULT_CLIENT_VERSION = "16.3.8"
private const val DEFAULT_CLIENT_BUILD_NUMBER = 16388
private const val TAG = "GatewayModule"

/**
 * Hilt dependency-injection module wiring Discord Gateway, Local IPC WebSocket,
 * primary RPC client, and multi-session RPC manager singletons.
 *
 * Design rules:
 * 1. Singleton lifetimes keep socket and RPC state intact across configuration changes
 *    and service restarts.
 * 2. A single [ClientIdentityProfile] drives User-Agent, `X-Super-Properties`, and
 *    `IDENTIFY` payloads so identity metadata never diverges.
 * 3. Platform spoofing applies exclusively when `RPC_CONNECTION_METHOD_GATEWAY` is active
 *    and `ENABLE_GATEWAY_RPC` is enabled.
 * 4. Token and profile updates flow through mutators on the existing socket instance
 *    rather than rebuilding the singleton graph.
 */
@Module
@InstallIn(SingletonComponent::class)
object GatewayModule {

    @Provides
    @Singleton
    fun providesDiscordWebsocket(
        logger: Logger,
        networkMonitor: NetworkMonitor,
        @ApplicationContext context: Context,
    ): DiscordWebSocket {

        // Play builds disable Gateway WebSocket connections (ENABLE_GATEWAY_RPC=false) and
        // always use local binder IPC; non-Play builds also honor explicit Local IPC selection.
        // The connection-method guard MUST stay here: without it the local socket is returned
        // unconditionally, so OAuth2/Gateway (the transports that publish presence to the real
        // Discord account) become unreachable and presence appears only in the local client with
        // a placeholder user — i.e. logs look healthy but nothing shows on the Discord profile.
        val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]
        if (!BuildConfig.ENABLE_GATEWAY_RPC || connectionMethod == Prefs.RPC_CONNECTION_METHOD_LOCAL) {
            return LocalDiscordWebSocket(
                context = context,
                applicationId = resolveLocalApplicationId(),
                logTag = socketLogTag("primary", Prefs.RPC_CONNECTION_METHOD_LOCAL),
            )
        }

        val token = resolveFormattedToken()
        val profile = buildIdentityProfile(connectionMethod)

        val consistencyIssue = profile.consistencyCheck()
        if (consistencyIssue != null) {
            logger.w(TAG, "ClientIdentityProfile inconsistency: $consistencyIssue")
        }

        return DiscordWebSocketImpl(
            token = token,
            logger = logger,
            identifyProfile = profile,
            trackAsPrimaryInstance = true,
            isOnlineState = networkMonitor.isOnline,
            logTag = socketLogTag("primary", connectionMethod),
        ).apply {
            refreshIdentifyProperties(token, profile)
        }
    }

    /**
     * Builds the [ClientIdentityProfile] for Gateway connections. Spoofed platform properties
     * are only applied when using `RPC_CONNECTION_METHOD_GATEWAY`.
     */
    private fun buildIdentityProfile(connectionMethod: String): ClientIdentityProfile {
        if (connectionMethod != Prefs.RPC_CONNECTION_METHOD_GATEWAY) {
            return ClientIdentityProfile.desktopDefault(
                clientVersion = DEFAULT_CLIENT_VERSION,
                clientBuildNumber = DEFAULT_CLIENT_BUILD_NUMBER,
            )
        }

        val platform = Prefs[Prefs.MANUAL_RPC_PLATFORM, "android"]
            .trim()
            .ifEmpty { "android" }
        val (browser, os, device) = PlatformIcons.spoofIdentifyProperties(platform)
        val isAndroid = os.equals("Android", ignoreCase = true)

        return ClientIdentityProfile(
            os = os,
            operatingSystem = if (isAndroid) "android" else "windows",
            systemVersion = if (isAndroid) "14" else "10.0.19041",
            browser = browser,
            device = device,
            clientVersion = DEFAULT_CLIENT_VERSION,
            clientBuildNumber = DEFAULT_CLIENT_BUILD_NUMBER,
        )
    }

    /**
     * Resolves the Discord application ID for local binder IPC in preference order:
     * custom activity app ID -> OAuth2 client ID -> default fallback constant.
     */
    private fun resolveLocalApplicationId(): String {
        return Prefs[Prefs.CUSTOM_ACTIVITY_APPLICATION_ID, ""]
            .trim()
            .ifEmpty {
                Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID, ""]
                    .trim()
                    .ifEmpty { DEFAULT_OAUTH_APP_ID_1 }
            }
    }

    /**
     * Resolves and normalizes the stored user/gateway token consistently across providers.
     */
    private fun resolveFormattedToken(): String {
        val isGateway = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2] ==
            Prefs.RPC_CONNECTION_METHOD_GATEWAY
        // In gateway mode the user token lives in its own key. Prefer it so a stale OAuth2
        // bot token left in Prefs.TOKEN is never sent to IDENTIFY (Discord rejects it with
        // 4004). Non-gateway modes keep the legacy precedence.
        val rawToken = if (isGateway) {
            Prefs[Prefs.GATEWAY_USER_TOKEN, ""].trim()
        } else {
            Prefs[Prefs.TOKEN, ""].trim().ifEmpty { Prefs[Prefs.GATEWAY_USER_TOKEN, ""].trim() }
        }
        return if (rawToken.isNotEmpty()) {
            Prefs.formatIdentifyToken(rawToken)
        } else {
            ""
        }
    }

    @Provides
    @Singleton
    fun provideKizzyRpc(
        kizzyRepository: KizzyRepository,
        discordWebSocket: DiscordWebSocket,
        logger: Logger,
    ): KizzyRPC = KizzyRPC(
        token = resolveFormattedToken(),
        kizzyRepository = kizzyRepository,
        discordWebSocket = discordWebSocket,
        logger = logger,
    )

    @Provides
    @Singleton
    fun provideMultiRpcManager(
        @ApplicationContext context: Context,
        kizzyRepository: KizzyRepository,
        logger: Logger,
        networkMonitor: NetworkMonitor,
    ): MultiRpcManager = MultiRpcManager(
        context = context,
        kizzyRepository = kizzyRepository,
        logger = logger,
        networkMonitor = networkMonitor,
    ).apply {
        try {
            loadSessionsFromPrefs()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Avoid crashing DI graph creation if persisted session prefs are malformed.
            logger.w(TAG, "Failed to restore MultiRpcManager sessions from prefs: ${e.message}")
        }
    }
}