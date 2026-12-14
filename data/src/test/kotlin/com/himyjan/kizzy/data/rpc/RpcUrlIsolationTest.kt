package com.himyjan.kizzy.data.rpc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RpcUrlIsolationTest {

    private fun invokeSanitizeFieldUrl(raw: String?): String? {
        val companionClass = Class.forName("com.himyjan.kizzy.data.rpc.KizzyRPC\$Companion") // Resolve companion class by binary name
        val companionInstance = companionClass.getDeclaredConstructor().apply {
            isAccessible = true // Allow private zero-arg constructor for unit test helper
        }.newInstance()
        val method = companionClass.getDeclaredMethod("sanitizeFieldUrl", String::class.java).apply {
            isAccessible = true // Allow calling private instance method on companion
        }
        @Suppress("UNCHECKED_CAST")
        return method.invoke(companionInstance, raw) as String? // Pass non-null companion receiver to avoid NPE
    }

    @Test
    fun commonRpcPreservesIndependentFieldUrlsAcrossMusicAndMediaHosts() {
        val rpc = CommonRpc(
            detailsUrl = "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
            stateUrl = "https://music.apple.com/us/artist/example/123456",
            largeUrl = "https://tidal.com/browse/track/987654",
            smallUrl = "https://www.deezer.com/track/112233",
            albumUrl = "https://artist.bandcamp.com/album/sample-album",
            playlistUrl = "https://www.qobuz.com/us-en/album/sample-qobuz",
            channelUrl = "https://www.nicovideo.jp/user/12345",
        )

        assertEquals("https://music.youtube.com/watch?v=dQw4w9WgXcQ", rpc.detailsUrl)
        assertEquals("https://music.apple.com/us/artist/example/123456", rpc.stateUrl)
        assertEquals("https://tidal.com/browse/track/987654", rpc.largeUrl)
        assertEquals("https://www.deezer.com/track/112233", rpc.smallUrl)
        assertEquals("https://artist.bandcamp.com/album/sample-album", rpc.albumUrl)
        assertEquals("https://www.qobuz.com/us-en/album/sample-qobuz", rpc.playlistUrl)
        assertEquals("https://www.nicovideo.jp/user/12345", rpc.channelUrl)
    }

    @Test
    fun kizzyRpcSanitizeFieldUrlAcceptsDirectHostUrlsAndRejectsNonHttpOrEmptyValues() {
        val directUrls = listOf(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT",
            "https://open.spotify.com/album/0AYFvqXpjinrvjH61Tqk9l",
            "https://open.spotify.com/track/5SyU3CgSY01YHdQho9aj90?si=55d9403d19994d96",
            "https://music.apple.com/tw/song/%E9%81%BA%E5%A4%B1%E7%9A%84%E9%9D%88%E9%AD%82/6835774379",
            "https://music.apple.com/tw/album/%E8%81%B2%E9%9F%B3%E7%9A%84%E9%9A%B1%E5%96%BB/6835774178",
            "https://soundcloud.com/artist-name/track-slug",
            "https://streetvoice.com/artist_name/songs/123456",
            "https://music.apple.com/us/album/example/123456",
            "https://music.amazon.com/tracks/B0EXAMPLE",
            "https://tidal.com/browse/album/987654",
            "https://www.deezer.com/album/112233",
            "https://www.qobuz.com/us-en/interpreter/artist/123",
            "https://artist.bandcamp.com/track/sample-track",
            "https://www.nicovideo.jp/watch/sm9",
            "https://www.bilibili.com/video/BV1xx411c7mD",
            "https://archive.org/details/example-item",
        )

        val expectedUrls = mapOf(
            "https://music.apple.com/tw/song/%E9%81%BA%E5%A4%B1%E7%9A%84%E9%9D%88%E9%AD%82/6835774379" to "https://music.apple.com/tw/song/遺失的靈魂/6835774379",
            "https://music.apple.com/tw/album/%E8%81%B2%E9%9F%B3%E7%9A%84%E9%9A%B1%E5%96%BB/6835774178" to "https://music.apple.com/tw/album/聲音的隱喻/6835774178",
        ) // Match UTF-8 percent-decoding performed by sanitizeFieldUrl
        directUrls.forEach { url ->
            assertEquals(expectedUrls[url] ?: url, invokeSanitizeFieldUrl(url)) // Verify preserved or decoded direct URLs
        }

        assertNull(invokeSanitizeFieldUrl(null)) // Reject null URLs
        assertNull(invokeSanitizeFieldUrl("")) // Reject empty URLs
        assertNull(invokeSanitizeFieldUrl("   ")) // Reject blank URLs
        assertNull(invokeSanitizeFieldUrl("mp:external/from_cloudflare")) // Reject raw asset keys
        assertNull(invokeSanitizeFieldUrl("javascript:alert(1)")) // Reject non-HTTP(S) schemes
        assertEquals(
            "https://example.com/track[1]",
            invokeSanitizeFieldUrl("https://example.com/track%E3%80%901%E3%80%91"), // Decode percent-encoded CJK brackets
        )
    }

    @Test
    fun nonMusicHostsPreserveChannelIconAndAssetUrlsWithoutLeakingToDetailsOrState() {
        val rpc = CommonRpc(
            detailsUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            stateUrl = null,
            largeUrl = "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg",
            smallUrl = "https://yt3.ggpht.com/channel-avatar=s176",
            channelUrl = "https://www.youtube.com/@channel",
        )

        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", rpc.detailsUrl)
        assertNull(rpc.stateUrl)
        assertEquals("https://yt3.ggpht.com/channel-avatar=s176", rpc.smallUrl)
        assertEquals("https://www.youtube.com/@channel", rpc.channelUrl)
    }
}
