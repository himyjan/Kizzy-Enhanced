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
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Verifies that public image URLs are forwarded into activity assets verbatim,
 * while only local sources are handed to the repository for a Cloudflare upload.
 */
class RpcImageTest {

    private val repository = mockk<KizzyRepository>(relaxed = true)

    @Test
    fun externalImageResolvesHttpsUrlThroughRepository() = runTest {
        val url = "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"
        val assetKey = "mp:external/dQw4w9WgXcQ"

        coEvery { repository.getImage(url) } returns assetKey

        val resolved = RpcImage.ExternalImage(url).resolveImage(repository)

        assertEquals(assetKey, resolved)
        coVerify(exactly = 1) { repository.getImage(url) }
    }

    @Test
    fun externalImageReturnsNullWhenHttpsUrlResolutionFails() = runTest {
        val url = "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"
        coEvery { repository.getImage(url) } returns null

        val resolved = RpcImage.ExternalImage(url).resolveImage(repository)

        // Raw https URLs render as Discords '?' placeholder — omit the image instead.
        assertNull(resolved)
        coVerify(exactly = 1) { repository.getImage(url) }
    }

    @Test
    fun externalImageRejectsRawUrlReturnedByResolver() = runTest {
        val url = "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg"
        coEvery { repository.getImage(url) } returns url

        // Even if the resolver echoes a raw URL, it must not reach the presence payload.
        assertNull(RpcImage.ExternalImage(url).resolveImage(repository))
    }

    @Test
    fun discordImageRejectsRawHttpsUrlWithoutUpload() = runTest {
        val url = "https://example.com/cover.png"

        val resolved = RpcImage.DiscordImage(url).resolveImage(repository)

        assertNull(resolved)
        coVerify(exactly = 0) { repository.getImage(any()) }
    }

    @Test
    fun channelAvatarHttpsUrlIsResolvedThroughRepository() = runTest {
        val avatarUrl =
            "https://yt3.ggpht.com/2Es86dnGlFr2pl31NeIXUXIf4aW3xECMfQVZTrVdjuLY9QiZYHtAH14akERmiKPQfjJUDBnjvhM" +
                "=s48-c-k-c0x00ffffff-no-rj"
        val assetKey = "mp:external/avatar_2Es86dn"

        coEvery { repository.getImage(avatarUrl) } returns assetKey

        val resolved = RpcImage.ExternalImage(avatarUrl).resolveImage(repository)

        assertEquals(assetKey, resolved)
        coVerify(exactly = 1) { repository.getImage(avatarUrl) }
    }

    @Test
    fun discordImageKeepsSignedAttachmentKey() = runTest {
        // The signed mp:attachments key is the form Discord can actually resolve;
        // converting it to a raw CDN URL (or stripping ex/is/hm) yields a '?' image.
        val key =
            "mp:attachments/1481319423485935646/1579522247641661551/image.jpg?ex=6b182439&is=6b16d2b9&hm=abc123"

        val resolved = RpcImage.DiscordImage(key).resolveImage(repository)

        assertEquals(key, resolved)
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
