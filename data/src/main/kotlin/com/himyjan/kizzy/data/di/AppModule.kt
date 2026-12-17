package com.himyjan.kizzy.data.di

import com.himyjan.kizzy.data.BuildConfig
import com.himyjan.kizzy.data.get_current_data.media.SoundCloudArtworkResolver
import com.himyjan.kizzy.data.rpc.KizzyAssistantFunctions
import com.himyjan.kizzy.data.rpc.KizzyRpcController
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.data.remote.Base
import com.himyjan.kizzy.data.remote.Discord
import com.himyjan.kizzy.data.remote.GamesApi
import com.himyjan.kizzy.data.remote.GitHub
import com.himyjan.kizzy.data.remote.Imgur
import com.himyjan.kizzy.data.rpc.ExternalAssetResolver
import com.himyjan.kizzy.data.rpc.PlayStoreHttpClient
import com.himyjan.kizzy.data.di.ApplicationScope
import com.himyjan.kizzy.data.repository.KizzyRepositoryImpl
import com.himyjan.kizzy.data.repository.RpcConfigRepositoryImpl
import com.himyjan.kizzy.data.update.GitHubReleaseUpdateRepository
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.domain.repository.KizzyRepository
import com.himyjan.kizzy.domain.repository.ReleaseUpdateRepository
import com.himyjan.kizzy.domain.repository.RpcConfigRepository
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logging
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import jakarta.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json

private const val DEFAULT_TIMEOUT_MS = 30_000L

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    @Base
    fun provideBaseUrl(): String = BuildConfig.BASE_URL

    @Provides
    @Singleton
    @GamesApi
    fun provideGamesApiUrl(): String = BuildConfig.GAMES_API_URL

    @Provides
    @Singleton
    @Discord
    fun provideDiscordBaseUrl(): String = BuildConfig.DISCORD_API_BASE_URL

    @Provides
    @Singleton
    @GitHub
    fun provideGitHubBaseUrl(): String = BuildConfig.GITHUB_API_BASE_URL

    @Provides
    @Singleton
    @Imgur
    fun provideImgurBaseUrl(): String = BuildConfig.IMGUR_API_BASE_URL

    @Provides
    @Singleton
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Provides
    @Singleton
    @ApplicationScope
    fun provideAppScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Provides [ExternalAssetResolver] backed by the shared Ktor [HttpClient] and kotlinx
     * serialization [Json]. The Cloudflare Worker endpoint is read from preferences and
     * defaults to blank, in which case the resolver skips Cloudflare gracefully.
     */
    @Provides
    @Singleton
    fun provideExternalAssetResolver(
        httpClient: HttpClient,
        json: Json,
        kLogger: Logger,
    ): ExternalAssetResolver = ExternalAssetResolver(
        httpClient = httpClient,
        json = json,
        cloudflareImageEndpoint = resolveCloudflareImageEndpoint(),
        logger = kLogger,
    )

    private fun resolveCloudflareImageEndpoint(): String =
        runCatching { Prefs[Prefs.CUSTOM_IMAGE_WORKER_URL, "https://kizzy-api.cjjdxhdjd.workers.dev/image"] }.getOrDefault("https://kizzy-api.cjjdxhdjd.workers.dev/image").trim()

    @Provides
    @Singleton
    fun provideHttpClient(
        json: Json,
        kLogger: Logger,
    ): HttpClient = HttpClient(OkHttp) {
        install(ContentNegotiation) {
            json(json)
        }
        install(HttpTimeout) {
            connectTimeoutMillis = DEFAULT_TIMEOUT_MS
            requestTimeoutMillis = DEFAULT_TIMEOUT_MS
            socketTimeoutMillis = DEFAULT_TIMEOUT_MS
        }
        install(Logging) {
            level = if (BuildConfig.DEBUG) LogLevel.INFO else LogLevel.NONE
            sanitizeHeader { header ->
                header == HttpHeaders.Authorization ||
                    header.equals("content-security-policy", ignoreCase = true) ||
                    header.equals("content-security-policy-report-only", ignoreCase = true)
            }
            logger = object : io.ktor.client.plugins.logging.Logger {
                override fun log(message: String) {
                    kLogger.d("Ktor", message)
                }
            }
        }
        engine {
            config {
                followRedirects(true)
                retryOnConnectionFailure(true)
            }
        }
    }.also { PlayStoreHttpClient.attachClient(it) }

    @Provides
    @Singleton
    fun provideSoundCloudArtworkResolver(
        httpClient: HttpClient,
        logger: Logger,
    ): SoundCloudArtworkResolver = SoundCloudArtworkResolver(httpClient, logger)

    @Provides
    @Singleton
    fun provideKizzyRpcController(
        multiRpc: MultiRpcManager,
    ): KizzyRpcController = KizzyRpcController(multiRpc)

    @Provides
    @Singleton
    fun provideKizzyAssistantFunctions(
        rpcController: KizzyRpcController,
    ): KizzyAssistantFunctions = KizzyAssistantFunctions(rpcController)
}

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {

    @Binds
    @Singleton
    abstract fun bindKizzyRepository(impl: KizzyRepositoryImpl): KizzyRepository

    @Binds
    @Singleton
    abstract fun bindRpcConfigRepository(impl: RpcConfigRepositoryImpl): RpcConfigRepository

    @Binds
    @Singleton
    abstract fun bindReleaseUpdateRepository(impl: GitHubReleaseUpdateRepository): ReleaseUpdateRepository
}