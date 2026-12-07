/*
 * ******************************************************************
 *  * RpcImageTest.kt is part of Kizzy
 *  *  and can not be copied and/or distributed without the express
 *  * permission of yzziK(Vaibhav)
 * ******************************************************************
 */
package com.himyjan.kizzy.data.rpc

import com.himyjan.kizzy.domain.repository.KizzyRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Verifies that public image URLs are forwarded into activity assets verbatim,
 * while only local sources are handed to the repository for a Cloudflare upload.
 */
class RpcImageTest {

    private val repository = mockk<KizzyRepository>(relaxed = true)

    @Test
    fun externalImageForwardsHttpsUrlWithoutUpload() = runTest {
        val url = "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"

        val resolved = RpcImage.ExternalImage(url).resolveImage(repository)

        assertEquals(url, resolved)
        coVerify(exactly = 0) { repository.getImage(any()) }
    }

    @Test
    fun discordImageForwardsHttpsUrlWithoutUpload() = runTest {
        val url = "https://example.com/cover.png"

        val resolved = RpcImage.DiscordImage(url).resolveImage(repository)

        assertEquals(url, resolved)
        coVerify(exactly = 0) { repository.getImage(any()) }
    }

    @Test
    fun channelAvatarHttpsUrlIsForwardedDirectly() = runTest {
        // The channel icon is a public https URL (yt3.ggpht.com). It must reach
        // Discord's small_image unchanged, with no Cloudflare re-upload.
        val avatarUrl =
            "https://yt3.ggpht.com/2Es86dnGlFr2pl31NeIXUXIf4aW3xECMfQVZTrVdjuLY9QiZYHtAH14akERmiKPQfjJUDBnjvhM" +
                "=s48-c-k-c0x00ffffff-no-rj"

        val resolved = RpcImage.ExternalImage(avatarUrl).resolveImage(repository)

        assertEquals(avatarUrl, resolved)
        coVerify(exactly = 0) { repository.getImage(any()) }
    }

    @Test
    fun discordImageConvertsLegacyAttachmentKeyToPublicCdnUrl() = runTest {
        // Manual/gallery uploads used to be stored as mp:attachments keys, which
        // Discord does not render in presence assets. They must be forwarded as
        // the equivalent public https CDN URL instead.
        val legacyKey =
            "mp:attachments/1481319423485935646/1579522247641661551/image.jpg?ex=6b182439&is=6b16d2b9&hm=abc123"
        val expected =
            "https://cdn.discordapp.com/attachments/1481319423485935646/1579522247641661551/image.jpg" +
                "?ex=6b182439&is=6b16d2b9&hm=abc123"

        val resolved = RpcImage.DiscordImage(legacyKey).resolveImage(repository)

        assertEquals(expected, resolved)
        coVerify(exactly = 0) { repository.getImage(any()) }
    }

    @Test
    fun externalImageUploadsLocalUriViaRepository() = runTest {
        val localUri = "content://media/external/images/media/42"
        val assetKey = "mp:attachments/100/200/cover.jpg"
        coEvery { repository.getImage(localUri) } returns assetKey

        val resolved = RpcImage.ExternalImage(localUri).resolveImage(repository)

        assertEquals(assetKey, resolved)
        coVerify(exactly = 1) { repository.getImage(localUri) }
    }
}
