package com.himyjan.kizzy.data.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The single canonical normalizer must produce only asset references Discord can
 * render. Raw http(s) URLs render as the '?' placeholder and are never valid here.
 */
class DiscordAssetKeyNormalizationTest {

    @Test
    fun signedAttachmentKeyIsKeptIntact() {
        val key =
            "mp:attachments/1321150711807082496/1580927242106834984/Temp.jpg" +
                "?ex=6b1d40ba&is=6b1bef3a&hm=745023a5"

        assertEquals(key, toDiscordAssetKey(key))
    }

    @Test
    fun bareAttachmentPrefixIsUpgraded() {
        assertEquals(
            "mp:attachments/123/456/cover.jpg?ex=a&is=b&hm=c",
            toDiscordAssetKey("attachments/123/456/cover.jpg?ex=a&is=b&hm=c"),
        )
    }

    @Test
    fun canonicalExternalKeyKeepsItsUrlSuffix() {
        val key =
            "mp:external/41rDo37zGO0pwJxoYv0sEUg7n_yp0rGOTxlMQevvJ24/" +
                "https/akstatic.streetvoice.com/music_albums/art.jpeg"

        assertEquals(key, toDiscordAssetKey(key))
    }

    @Test
    fun bareAssetIdBecomesExternalKey() {
        assertEquals("mp:external/from_cloudflare", toDiscordAssetKey("from_cloudflare"))
    }

    @Test
    fun rawUrlsAndMalformedValuesAreRejected() {
        assertNull(toDiscordAssetKey("https://cdn.discordapp.com/attachments/1/2/Temp.jpg?ex=a"))
        assertNull(toDiscordAssetKey("mp:external/https/example.com/image.png"))
        assertNull(toDiscordAssetKey("mp:attachments/not-a-valid-key"))
        assertNull(toDiscordAssetKey("   "))
    }

    @Test
    fun builtInAndAccidentalPrefixesAreHandled() {
        assertEquals(
            "app-assets/1571063796418744412/1300361266212241430.png",
            toDiscordAssetKey("app-assets/1571063796418744412/1300361266212241430.png"),
        )
        assertEquals("mp:external/from_cloudflare", toDiscordAssetKey("mp:/external/from_cloudflare"))
    }

    @Test
    fun localUploadWorkerIdBecomesMpKey() {
        // Cloudflare /upload returns {"id":"mp:attachments/<guild>/<attachment>/<file>?sig"}.
        // Apps not on Google Play upload their local icon here, so this must stay an
        // mp: key — a raw https URL would render as '?' in Discord presence.
        val attachmentKey =
            "mp:attachments/1321150711807082496/1580927242106834984/Temp.jpg" +
                "?ex=6b1d40ba&is=6b1bef3a&hm=745023a5"
        assertEquals(attachmentKey, toDiscordAssetKey(attachmentKey))

        // Bare asset id from the worker also becomes an mp: key.
        assertEquals("mp:external/upload_asset_123", toDiscordAssetKey("upload_asset_123"))
    }

    @Test
    fun gifAttachmentKeyIsKeptIntact() {
        // GIFs picked in Settings default large/small, Manual RPC, or Custom RPC are
        // uploaded as raw bytes with a .gif filename. The resulting mp:attachments key
        // must survive normalization intact (including signature) so Discord renders
        // the animated cover art.
        val gifKey =
            "mp:attachments/1321150711807082496/1580927242106834984/animation.gif" +
                "?ex=6b1d40ba&is=6b1bef3a&hm=745023a5"
        assertEquals(gifKey, toDiscordAssetKey(gifKey))

        // A bare gif attachment key is also valid.
        assertEquals(
            "mp:attachments/123/456/cover.gif",
            toDiscordAssetKey("attachments/123/456/cover.gif"),
        )
    }
}
