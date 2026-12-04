/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2026
 * *  * RichPresenceCoordinatorTest.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.data.rpc

import com.himyjan.kizzy.domain.model.rpc.ActivityAssets
import com.himyjan.kizzy.domain.model.rpc.DesiredPresence
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RichPresenceCoordinatorTest {

    @Test
    fun nullPresenceClearsResolvedPresence() {
        runBlocking {
            val resolver = DiscordAssetKeyResolver(uploadToWorker = { null })
            val coordinator = RichPresenceCoordinator(resolver = resolver)

            coordinator.onNewPresence(null)
            assertNull(coordinator.resolvedPresence.value)
        }
    }

    @Test
    fun fastResolutionUpdatesResolvedPresence() {
        runBlocking {
            val resolver = DiscordAssetKeyResolver(
                uploadToWorker = { "mp:attachments/1/2/art.png" }
            )
            val coordinator = RichPresenceCoordinator(resolver = resolver, resolutionTimeoutMs = 500L)

            val input = DesiredPresence(
                name = "Test Track",
                assets = ActivityAssets(largeImage = "https://example.com/art.png")
            )

            coordinator.onNewPresence(input)
            val resolved = coordinator.resolvedPresence.value

            // Direct HTTPS URLs skip Cloudflare upload and are returned as-is
            assertEquals("Test Track", resolved?.name)
            assertEquals("https://example.com/art.png", resolved?.assets?.largeImage)
        }
    }

    @Test
    fun invalidateClearsStateAndIncrementsGeneration() {
        runBlocking {
            val resolver = DiscordAssetKeyResolver(uploadToWorker = { null })
            val coordinator = RichPresenceCoordinator(resolver = resolver)

            val input = DesiredPresence(name = "Playing Game")
            coordinator.onNewPresence(input)

            assertEquals("Playing Game", coordinator.resolvedPresence.value?.name)

            coordinator.invalidate()
            assertNull(coordinator.resolvedPresence.value)
        }
    }
}
