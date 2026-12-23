package com.himyjan.kizzy.data

import com.himyjan.kizzy.data.rpc.YouTubeResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun `clearCaches leaves resolution working and is safe to call repeatedly`() {
        // Guards against a stale negative/wrong-video cache lingering across track switches:
        // clearing must be a no-op-safe reset that does not corrupt subsequent lookups.
        YouTubeResolver.clearCaches()
        YouTubeResolver.clearCaches()
        assertFalse(YouTubeResolver.isValidVideoId("bad-id"))
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", YouTubeResolver.watchUrl("dQw4w9WgXcQ"))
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

    @Test
    fun `video search picks the result matching title and artist not the first video id`() {
        val html = """
            {"videoRenderer":{"videoId":"05mR62Gy3C0","title":{"runs":[{"text":"【 用AI做遊戲 】不會寫程式也能做遊戲？靠 AI 開發首款作品【奈我 NaiWo】"}]},"ownerText":{"runs":[{"text":"奈窩 NaiWo"}]}}}
            {"videoRenderer":{"videoId":"PdLGhqQLeDs","title":{"runs":[{"text":"不寫程式，靠AI做出一家公司"}]},"ownerText":{"runs":[{"text":"藝哥商業故事"}]}}}
            {"videoRenderer":{"videoId":"rYXEKghA-bY","title":{"runs":[{"text":"45 歲健身教練不會寫程式，靠 AI 三個月做出遊戲上架 Steam！"}]},"ownerText":{"runs":[{"text":"Gardy-ai"}]}}}
        """.trimIndent()
        assertEquals(
            "rYXEKghA-bY",
            YouTubeResolver.selectBestVideoId(
                html,
                "45 歲健身教練不會寫程式，靠 AI 三個月做出遊戲上架 Steam！",
                "Gardy-ai",
            ),
        )
    }

    @Test
    fun `video search falls back to first video id when no card matches`() {
        val html = """{"videoId":"dQw4w9WgXcQ","title":{"simpleText":"Some Video"}}"""
        assertEquals(
            "dQw4w9WgXcQ",
            YouTubeResolver.selectBestVideoId(html, "Some Video"),
        )
    }

    @Test
    fun `artist and track names are never mistaken for video ids`() {
        assertFalse(YouTubeResolver.isValidBareVideoId("Harusaruhi"))
        assertFalse(YouTubeResolver.isValidBareVideoId("GARASUMIYA"))
        assertNull(YouTubeResolver.primaryMediaUrl("https://youtu.be/Harusaruhi", null, null))
        assertNull(YouTubeResolver.primaryMediaUrl("https://youtu.be/GARASUMIYA", null, null))
        assertTrue(YouTubeResolver.isValidBareVideoId("dQw4w9WgXcQ"))
        assertTrue(YouTubeResolver.isValidBareVideoId("1E1gmFdGCw"))
    }

    @Test
    fun `youtube music top result card wins over same-title list entries`() {
        // YT Music "top result" card links the exact track; list rows below are other songs.
        val html = """
            {"musicCardShelfRenderer":{"title":{"runs":[{"text":"Liar","navigationEndpoint":{"watchEndpoint":{"videoId":"QHIrxp9BkOA","musicVideoType":"MUSIC_VIDEO_TYPE_ATV"}}}]},"subtitle":{"runs":[{"text":"Song"},{"text":" • "},{"text":"Sezko"}]}}}
            {"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"YBi1e1751iE"},"musicVideoType":"MUSIC_VIDEO_TYPE_ATV","title":{"runs":[{"text":"Liar"}]},"owner":{"runs":[{"text":"Second Horizon"}]}}}
        """.trimIndent()
        assertEquals("QHIrxp9BkOA", YouTubeResolver.selectCardShelfVideoId(html, "Liar", "Sezko"))
    }

    @Test
    fun `innertube album track wins when an earlier block is a different artist`() {
        // Shape of music.youtube.com/youtubei/v1/search results: an unrelated "Liar" first,
        // the playing album track (ATV) further down.
        val json = """
            {"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"YBi1e1751iE"},"musicVideoType":"MUSIC_VIDEO_TYPE_ATV","title":{"runs":[{"text":"Liar"}]},"owner":{"runs":[{"text":"Second Horizon"}]}}}
            {"musicResponsiveListItemRenderer":{"playlistItemData":{"videoId":"b6dD0w7sZZM"},"musicVideoType":"MUSIC_VIDEO_TYPE_ATV","title":{"runs":[{"text":"Liar"}]},"owner":{"runs":[{"text":"Sezko"}]}}}
        """.trimIndent()
        assertEquals("b6dD0w7sZZM", YouTubeResolver.selectBestMusicVideoId(json, "Liar", "Sezko"))
    }

    @Test
    fun `youtube music search prefers the official album track upload`() {
        // YT Music search markup (quotes decoded from \x22) lists an MV before the album
        // track; MUSIC_VIDEO_TYPE_ATV identifies the track YT Music actually plays.
        val html = """
            {"musicResponsiveListItemRenderer":{"watchEndpoint":{"videoId":"VQtonf1fv_s","musicVideoType":"MUSIC_VIDEO_TYPE_OMV"},"title":{"runs":[{"text":"Signal"}]},"owner":{"runs":[{"text":"Reol"}]}}}
            {"musicResponsiveListItemRenderer":{"watchEndpoint":{"videoId":"F58QUS4pMSg","musicVideoType":"MUSIC_VIDEO_TYPE_ATV"},"title":{"runs":[{"text":"Signal"}]},"owner":{"runs":[{"text":"Reol"}]}}}
        """.trimIndent()
        assertEquals("F58QUS4pMSg", YouTubeResolver.selectBestMusicVideoId(html, "Signal", "Reol"))
    }

    @Test
    fun `bare YouTube homepages are rejected as direct RPC links`() {
        assertNull(YouTubeResolver.primaryMediaUrl("https://music.youtube.com/", null, null))
        assertNull(YouTubeResolver.toRpcUrl("https://music.youtube.com/"))
        assertNull(YouTubeResolver.toRpcUrl("https://www.youtube.com/"))
        assertEquals(
            "https://youtu.be/dQw4w9WgXcQ",
            YouTubeResolver.primaryMediaUrl("https://music.youtube.com/watch?v=dQw4w9WgXcQ&list=PL123", null, null),
        )
        assertEquals(
            "https://www.youtube.com/@channel",
            YouTubeResolver.toRpcUrl("https://www.youtube.com/@channel"),
        )
        assertEquals(
            "https://www.youtube.com/channel/UCGs1i0pUKljEuh6tPwILpgw",
            YouTubeResolver.toRpcUrl("https://www.youtube.com/channel/UCGs1i0pUKljEuh6tPwILpgw"),
        )
    }
}
