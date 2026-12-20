package com.himyjan.kizzy.data

import com.himyjan.kizzy.data.rpc.YouTubeResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class YouTubeResolverTest {

    @Test
    fun `YMusic video URLs become YouTube short links`() {
        assertEquals(
            "https://youtu.be/5CIlX6dcmZA",
            YouTubeResolver.toRpcUrl("https://ymusicapp.com/watch?v=5CIlX6dcmZA")
        )
        assertEquals(
            "https://youtu.be/1E1gmFdGCw",
            YouTubeResolver.toRpcUrl("https://www.ymusicapp.com/watch?v=1E1gmFdGCw")
        )
    }

    @Test
    fun `lookalike host is not treated as a YouTube URL`() {
        assertFalse(YouTubeResolver.isYoutubeFamilyUrl("https://notymusicapp.com/watch?v=5CIlX6dcmZA"))
        assertEquals(
            null,
            YouTubeResolver.toRpcUrl("https://notymusicapp.com/watch?v=5CIlX6dcmZA")
        )
    }

    @Test
    fun `artist channel lookup yields a canonical direct channel link`() {
        // Music9453 is the uploader of ciqJRi2qTKU, but the credited artist is 陳嫺靜.
        val html = """{"officialCardViewModel":{"header":{"pageHeaderViewModel":{"title":{"dynamicTextViewModel":{"text":{"content":"陳嫺靜"}}}}}},"browseEndpoint":{"browseId":"UCGs1i0pUKljEuh6tPwILpgw"},"image":{"contentPreviewImageViewModel":{"image":{"sources":[{"url":"https://yt3.ggpht.com/ytc/AIdro_nEckrooowAVE0IPtHv0FOvs1xy19HS_1PeN-2CVs82Ww=s176-c-k-c0x00ffffff-no-rj-mo"}]}}}}}"""
        val result = YouTubeResolver.parseArtistChannel(html, "陳嫺靜")
        assertEquals("https://www.youtube.com/channel/UCGs1i0pUKljEuh6tPwILpgw", result?.channelUrl)
        assertEquals(
            "https://yt3.ggpht.com/ytc/AIdro_nEckrooowAVE0IPtHv0FOvs1xy19HS_1PeN-2CVs82Ww=s176-c-k-c0x00ffffff-no-rj-mo",
            result?.avatarUrl,
        )
        assertEquals("陳嫺靜", result?.name)
    }

    @Test
    fun `artist channel lookup rejects unrelated channels`() {
        val html = """{"officialCardViewModel":{"header":{"pageHeaderViewModel":{"title":{"dynamicTextViewModel":{"text":{"content":"Music9453 鬆音樂"}}}}}},"browseEndpoint":{"browseId":"UCmusic94530123456789012"},"image":{"contentPreviewImageViewModel":{"image":{"sources":[{"url":"https://yt3.ggpht.com/uploader-avatar=s176"}]}}}}}"""
        assertNull(YouTubeResolver.parseArtistChannel(html, "陳嫺靜"))
    }
}
