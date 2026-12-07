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
    fun externalImageUploadsLocalUriViaRepository() = runTest {
        val localUri = "content://media/external/images/media/42"
        val assetKey = "mp:attachments/100/200/cover.jpg"
        coEvery { repository.getImage(localUri) } returns assetKey

        val resolved = RpcImage.ExternalImage(localUri).resolveImage(repository)

        assertEquals(assetKey, resolved)
        coVerify(exactly = 1) { repository.getImage(localUri) }
    }
}
