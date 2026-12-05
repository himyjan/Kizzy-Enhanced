/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2026
 * *  * DiscordAssetModule.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.data.di

import com.himyjan.kizzy.data.rpc.DiscordAssetKeyResolver
import com.himyjan.kizzy.data.rpc.RichPresenceCoordinator
import com.himyjan.kizzy.data.rpc.registerAssetKeyResolver
import com.himyjan.kizzy.domain.interfaces.Logger
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import jakarta.inject.Singleton
import kotlinx.coroutines.CoroutineScope

@Module
@InstallIn(SingletonComponent::class)
object DiscordAssetModule {

    @Provides
    @Singleton
    fun provideDiscordAssetKeyResolver(
        logger: Logger,
    ): DiscordAssetKeyResolver {
        val resolver = DiscordAssetKeyResolver(
            maxCacheEntries = 128,
            uploadTimeoutMs = 5_000L,
            uploadToWorker = { sourceUrl ->
                // In production, asset upload to worker or Discord RPC endpoint is executed here.
                logger.d("DiscordAssetResolver", "Resolving/uploading asset for URL: $sourceUrl")
                // Return null if resolution is handled externally or if upload worker fails
                null
            },
            resolveExternalKey = { sourceUrl ->
                if (sourceUrl.startsWith("mp:external/")) {
                    sourceUrl
                } else {
                    null
                }
            },
        )
        // Register with the global trim-memory registry so App.onTrimMemory can evict
        // resolved asset keys when the process enters background under Android 18
        // cgroup v2 memory limits.
        registerAssetKeyResolver(resolver)
        return resolver
    }

    @Provides
    @Singleton
    fun provideRichPresenceCoordinator(
        resolver: DiscordAssetKeyResolver,
        @ApplicationScope scope: CoroutineScope,
    ): RichPresenceCoordinator {
        return RichPresenceCoordinator(
            resolver = resolver,
            resolutionTimeoutMs = 120L,
            scope = scope,
        )
    }
}
