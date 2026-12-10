package com.himyjan.kizzy.data.rpc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Presence-level asset normalization. This is the final gate before an asset key is
 * placed in a Discord `PRESENCE_UPDATE`, so it must not strip Discord's canonical
 * `mp:external/<id>/<source-url>` form (which contains "/https/...").
 */
class KizzyRpcAssetTest {

    @Test
    fun `canonical external asset key with embedded source url is kept`() {
        val key = "mp:external/41rDo37zGO0pwJxoYv0sEUg7n_yp0rGOTxlMQevvJ24/" +
            "https/akstatic.streetvoice.com/music_albums/art.jpeg"

        assertEquals(key, key.safeDiscordAsset())
    }

    @Test
    fun `canonical key with url-encoded query is kept`() {
        val key = "mp:external/41rDo37zGO0pwJxoYv0sEUg7n_yp0rGOTxlMQevvJ24/" +
            "%3Fx-oss-process%3Dimage%2Fresize/https/akstatic.streetvoice.com/art.jpeg"

        assertEquals(key, key.safeDiscordAsset())
    }

    @Test
    fun `short external key and attachment key are kept`() {
        assertEquals("mp:external/from_cloudflare", "mp:external/from_cloudflare".safeDiscordAsset())
        assertEquals(
            "mp:attachments/123/456/cover.png?ex=abc&is=def&hm=ghi",
            "mp:attachments/123/456/cover.png?ex=abc&is=def&hm=ghi".safeDiscordAsset(),
        )
    }

    @Test
    fun `raw urls pass through and malformed keys are rejected`() {
        assertEquals(
            "https://i.ytimg.com/vi/dhEXZGQqsaI/maxresdefault.jpg",
            "https://i.ytimg.com/vi/dhEXZGQqsaI/maxresdefault.jpg".safeDiscordAsset(),
        )
        // An `https` asset id means the worker returned a malformed key, not an asset.
        assertNull("mp:external/https/example.com/image.png".safeDiscordAsset())
        assertNull("mp:external/".safeDiscordAsset())
        assertNull("".safeDiscordAsset())
    }
}
