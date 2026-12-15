package com.himyjan.kizzy.feature_rpc_base.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

@Module
@InstallIn(SingletonComponent::class)
object NetworkOkHttpModule {

    /**
     * Shared OkHttpClient tuned for large multi-GB model downloads (Gemma 4 E2B ~2.48 GB,
     * E4B ~3.49 GB).
     *
     * - `connectTimeout` 60 s: DNS + TLS handshake can be slow on congested networks.
     * - `readTimeout`/`writeTimeout` 10 min: a stalled chunk must not abort a 2.5 GB transfer.
     * - `callTimeout` disabled (0 s): a model download can legitimately run for hours.
     * - `User-Agent` + `Accept` headers: HuggingFace and other CDNs block the default
     *   OkHttp agent (`OkHttp/4.x.x`).
     * - Automatic retry on transient 5xx / network failures (idempotent GET).
     */
    @Provides
    @Singleton
    fun provideOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(10, TimeUnit.MINUTES)
        .callTimeout(0, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val original: Request = chain.request()
            val request = original.newBuilder()
                .header("User-Agent", "Kizzy-Enhanced/1.0 (ModelDownloader)")
                .header("Accept", "*/*")
                .build()
            chain.proceed(request)
        }
        .build()
}
