package com.my.kizzy.data.di

import com.my.kizzy.data.BuildConfig
import com.my.kizzy.data.remote.Base
import com.my.kizzy.data.remote.Discord
import com.my.kizzy.data.remote.GamesApi
import com.my.kizzy.data.remote.GitHub
import com.my.kizzy.data.remote.Imgur
import com.my.kizzy.data.di.ApplicationScope
import com.my.kizzy.data.repository.KizzyRepositoryImpl
import com.my.kizzy.data.repository.RpcConfigRepositoryImpl
import com.my.kizzy.data.update.GitHubReleaseUpdateRepository
import com.my.kizzy.domain.interfaces.Logger
import com.my.kizzy.domain.repository.KizzyRepository
import com.my.kizzy.domain.repository.ReleaseUpdateRepository
import com.my.kizzy.domain.repository.RpcConfigRepository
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
            level = if (BuildConfig.DEBUG) LogLevel.HEADERS else LogLevel.NONE
            sanitizeHeader { header -> header == HttpHeaders.Authorization }
            logger = object : io.ktor.client.plugins.logging.Logger {
                override fun log(message: String) {
                    kLogger.d("Ktor", message)
                }
            }
        }
    }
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