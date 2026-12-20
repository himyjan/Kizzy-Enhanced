package com.himyjan.kizzy.data.rpc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
class YouTubeResolverSelectionTest {
    @Test fun rejectsUnrelatedUploadWhenTitleAndArtistMismatch() {
        val html = "{\"videoRenderer\":{\"videoId\":\"eMpYHqEfaQ0\",\"title\":{\"runs\":[{\"text\":\"Music in the Air\"}]},\"ownerText\":{\"runs\":[{\"text\":\"Random Channel\"}]}}}"
        assertNull(YouTubeResolver.selectBestVideoId(html, "不剩", "安眠巫師"))
    }
    @Test fun picksMatchingCandidateWhenTitleAndArtistMatch() {
        val html = "{\"videoRenderer\":{\"videoId\":\"eMpYHqEfaQ0\",\"title\":{\"runs\":[{\"text\":\"Other\"}]},\"ownerText\":{\"runs\":[{\"text\":\"Other\"}]}}}{\"videoRenderer\":{\"videoId\":\"BQtuwJoXqXg\",\"title\":{\"runs\":[{\"text\":\"不剩\"}]},\"ownerText\":{\"runs\":[{\"text\":\"安眠巫師\"}]}}}"
        assertEquals("BQtuwJoXqXg", YouTubeResolver.selectBestVideoId(html, "不剩", "安眠巫師"))
    }
}
