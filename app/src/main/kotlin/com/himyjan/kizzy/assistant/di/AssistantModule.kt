/*
 *
 * ******************************************************************
 * *  *  * AssistantModule.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.di

import android.content.Context
import androidx.work.WorkManager
import com.himyjan.kizzy.assistant.HybridAssistantRouterImpl
import com.himyjan.kizzy.assistant.KizzyAssistantBridge
import com.himyjan.kizzy.domain.rpc.HybridAssistantRouter
import dagger.Binds
import com.himyjan.kizzy.assistant.action.AssistantActionDispatcher
import com.himyjan.kizzy.assistant.action.AssistantActionSink
import com.himyjan.kizzy.assistant.action.PrefsAssistantActionSink
import com.himyjan.kizzy.assistant.bridge.KizzyVoiceAssistantBridge
import com.himyjan.kizzy.assistant.bridge.VoiceAssistantBridge
import com.himyjan.kizzy.assistant.download.OkHttpResumableDownloader
import com.himyjan.kizzy.assistant.rpc.RpcCommandDispatcher
import com.himyjan.kizzy.assistant.service.LiteRtEngineManager
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.data.rpc.KizzyRpcController
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.rpc.image.ArtworkBitmapResolver
import com.himyjan.kizzy.rpc.image.WebhookBitmapResolver
import com.himyjan.kizzy.rpc.image.YouTubeThumbnailResolver
import io.ktor.client.HttpClient
import okhttp3.OkHttpClient
import com.himyjan.kizzy.assistant.download.WebFetchTool
import com.himyjan.kizzy.domain.interfaces.NoOpLogger
import java.util.concurrent.TimeUnit
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * Hilt module providing dependencies for the local AI assistant feature:
 * [`WorkManager`], [`OkHttpClient`] (for [`OkHttpResumableDownloader`]),
 * [`LiteRtEngineManager`] (as [`KizzyAssistantBridge`]).
 *
 * [`LiteRtEngineManager`] is provided via `@Provides` (not `@Inject constructor`) because
 * [`KizzyRpcController`] lives in the `:data` module and KSP cross-module constructor
 * resolution is unreliable. `@Provides` lets us manually wire [LiteRtEngineManager]
 * (already bound by [`AppModule`](com.himyjan.kizzy.data.di.AppModule)) into
 * [`KizzyAssistantBridge`].
 */
@Module
@InstallIn(SingletonComponent::class)
object AssistantModule {

    @Provides
    @Singleton
    fun provideLiteRtEngineManager(
        @ApplicationContext context: Context,
    ): LiteRtEngineManager = LiteRtEngineManager(context = context)

    @Provides
    @Singleton
    fun provideWorkManager(
        @ApplicationContext context: Context,
    ): WorkManager = WorkManager.getInstance(context)

    @Provides
    @Singleton
    fun provideResumableDownloader(
        okHttpClient: OkHttpClient,
    ): OkHttpResumableDownloader = OkHttpResumableDownloader(okHttpClient, maxParallelChunks = 1)

    @Provides
    @Singleton
    fun provideWebFetchTool(): WebFetchTool = WebFetchTool(WebFetchTool.createDefaultHttpClient())

    /**
     * Provides the shared [KizzyAssistantBridge] backed by [LiteRtEngineManager].
     * Delegates model operations to [KizzyAssistantBridge] and RPC mutations to
     * [KizzyRpcController], keeping voice commands on the shared action layer.
     */
    @Provides
    @Singleton
    fun provideKizzyAssistantBridge(
        @ApplicationContext context: Context,
    ): KizzyAssistantBridge = LiteRtEngineManager(
        context = context,
    )

    /** Provides [ArtworkBitmapResolver] for resolving media/YouTube thumbnails into Discord mp: assets. */
    @Provides
    @Singleton
    fun provideArtworkBitmapResolver(
        httpClient: HttpClient = com.himyjan.kizzy.assistant.download.WebFetchTool.createDefaultHttpClient(),
    ): ArtworkBitmapResolver {
        val webhookUrl = runCatching { Prefs[Prefs.CUSTOM_IMAGE_WORKER_URL, ""] }.getOrDefault("").trim()
        val appId = runCatching { Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID, Prefs.DEFAULT_OAUTH_APP_ID_1] }.getOrDefault(Prefs.DEFAULT_OAUTH_APP_ID_1).trim().ifBlank { Prefs.DEFAULT_OAUTH_APP_ID_1 }
        val rawToken = runCatching { Prefs[Prefs.TOKEN, ""].ifBlank { Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""] } }.getOrDefault("").trim()
        val authHeader = when {
            rawToken.isBlank() -> ""
            rawToken.startsWith("Bearer ", ignoreCase = true) || rawToken.startsWith("Bot ", ignoreCase = true) -> rawToken
            rawToken.count { it == '.' } >= 2 -> rawToken
            else -> "Bearer $rawToken"
        }
        val webhookResolver = WebhookBitmapResolver(
            httpClient = httpClient,
            webhookUrl = webhookUrl,
            appId = appId,
            authHeader = authHeader,
        )
        val workerUrl = runCatching { Prefs[Prefs.CUSTOM_IMAGE_WORKER_URL, "https://kizzy-api.cjjdxhdjd.workers.dev/image"] }.getOrDefault("https://kizzy-api.cjjdxhdjd.workers.dev/image").trim()
        return ArtworkBitmapResolver(
            httpClient = httpClient,
            youtubeResolver = YouTubeThumbnailResolver(httpClient = httpClient),
            webhookResolver = webhookResolver,
            cloudflareWorkerUrl = workerUrl,
        )
    }

    /** Provides the narrow presence-mutation boundary used by [RpcCommandDispatcher]. */
    @Provides
    @Singleton
    fun provideVoiceAssistantBridge(
        engineBridge: KizzyAssistantBridge,
        multiRpc: MultiRpcManager,
        artworkBitmapResolver: ArtworkBitmapResolver,
    ): VoiceAssistantBridge = KizzyVoiceAssistantBridge(
        engineBridge = engineBridge,
        rpcController = KizzyRpcController(multiRpc),
        artworkBitmapResolver = artworkBitmapResolver,
    )

    /** Provides the validated RPC command dispatcher backed by the voice bridge. */
    @Provides
    @Singleton
    fun provideRpcCommandDispatcher(
        bridge: VoiceAssistantBridge,
    ): RpcCommandDispatcher = RpcCommandDispatcher(assistantBridge = bridge)

    /** Provides the snapshot-guarded app/settings mutation dispatcher. */
    @Provides
    @Singleton
    fun provideAssistantActionSink(sink: PrefsAssistantActionSink): AssistantActionSink = sink

    /** Provides the validated AssistantAction state machine. */
    @Provides
    @Singleton
    fun provideAssistantActionDispatcher(
        sink: AssistantActionSink,
    ): AssistantActionDispatcher = AssistantActionDispatcher(sink)
}
@Module
@InstallIn(SingletonComponent::class)
abstract class AssistantBindingModule {

    @Binds
    @Singleton
    abstract fun bindHybridAssistantRouter(
        impl: HybridAssistantRouterImpl,
    ): HybridAssistantRouter
}
