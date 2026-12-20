package com.himyjan.kizzy.data.get_current_data.media

/**
 * Resolves the clickable RPC link slots for a media session:
 * details text, state text, large image, small image, and album/large text.
 *
 * Every slot must be a direct HTTP(S) link — search-result URLs are never allowed. The
 * track/media URL is the final fallback so all 40 supported media hosts produce populated
 * links even when a host exposes no dedicated artist/album/playlist URL.
 */
internal data class MediaClickLinks(
    val detailsUrl: String?,
    val stateUrl: String?,
    val largeUrl: String?,
    val smallUrl: String?,
    val albumUrl: String?,
) {
    companion object {
        private val SEARCH_MARKERS = listOf(
            "/results?",
            "/search?",
            "/search/",
            "search_query=",
            "?q=",
            "&q=",
            "?keyword=",
            "&keyword=",
            "?search=",
            "&search=",
        )

        /** True when [url] is a direct HTTP(S) link and not a search-results URL. */
        fun isDirectLink(url: String?): Boolean {
            val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            if (!trimmed.startsWith("https://", ignoreCase = true) &&
                !trimmed.startsWith("http://", ignoreCase = true)
            ) return false
            val lower = trimmed.lowercase()
            if (lower.endsWith("/search")) return false
            return SEARCH_MARKERS.none { lower.contains(it) }
        }

        private fun firstDirect(vararg candidates: String?): String? =
            candidates.firstOrNull { isDirectLink(it) }?.trim()

        /**
         * Resolves all link slots. [showAppIcon]/[showPlaybackIcon] describe which small
         * image was selected so the small-image click target matches the rendered image.
         */
        fun resolve(
            mediaUrl: String?,
            artistUrl: String?,
            albumUrl: String?,
            playlistUrl: String?,
            channelAvatarUrl: String? = null,
            appStoreUrl: String? = null,
            serviceUrl: String? = null,
            showAppIcon: Boolean = false,
            showPlaybackIcon: Boolean = false,
        ): MediaClickLinks {
            // serviceUrl is the host's own direct channel URL (e.g. https://streetvoice.com/).
            // It is the final fallback for sessions that expose no track/artist URL at all.
            val fallback = firstDirect(mediaUrl, albumUrl, playlistUrl, artistUrl, serviceUrl)
            val details = firstDirect(mediaUrl) ?: fallback
            val state = firstDirect(artistUrl) ?: fallback
            val album = firstDirect(albumUrl, playlistUrl) ?: fallback
            val large = firstDirect(albumUrl, playlistUrl, mediaUrl, artistUrl, serviceUrl)
            val small = when {
                // The avatar image URL is an image, not a click target — use the channel/service
                // direct link even when the icon came from a channel avatar.
                channelAvatarUrl != null ->
                    firstDirect(artistUrl, mediaUrl, albumUrl, playlistUrl, serviceUrl)
                showAppIcon -> firstDirect(appStoreUrl) ?: fallback
                showPlaybackIcon -> fallback
                else -> null
            }
            return MediaClickLinks(
                detailsUrl = details,
                stateUrl = state,
                largeUrl = large,
                smallUrl = small,
                albumUrl = album,
            )
        }
    }
}
