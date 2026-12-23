package com.himyjan.kizzy.data.get_current_data.media

import com.himyjan.kizzy.data.rpc.YouTubeResolver

/**
 * Resolves the clickable RPC link slots for a media session:
 * details text, state text, large image, small image, and album/large text.
 *
 * Every slot must be a direct HTTP(S) link — search-result URLs are never allowed. The
 * resolution order is: concrete track/artist/album/playlist URL, then the host's own direct
 * channel URL ([serviceUrl], e.g. https://streetvoice.com/) as the final fallback.
 *
 * DESIGN DECISION — service-root fallback is intentional best practice here:
 *  - When a session carries no SOURCE_URL / MEDIA_URI and no dedicated resolver exists,
 *    there is no canonical track/artist link to point at. A clean, reachable service root
 *    is the correct fallback; it is a valid HTTPS link that always resolves.
 *  - We deliberately do NOT synthesize search-result URLs (e.g. /results?search_query=...).
 *    They are not canonical track links, look noisy to users, and frequently break on
 *    auth walls / region locks — which degrades the presence faster than a homepage link.
 *  - We deliberately do NOT build per-host HTML search scrapers for the ~26 hosts with no
 *    dedicated resolver. Those sites (Spotify, Apple Music, Netflix, Melon, QQ, ...) change
 *    markup aggressively, block non-browser clients, and need JS/auth tokens; maintaining
 *    26+ fragile parsers for an artwork-only edge case has negative ROI. If this is ever
 *    expanded, prefer official/stable metadata APIs (e.g. iTunes Search API, Odesli-style
 *    lookup where ToS permits) for one or two high-traffic hosts instead of scraping HTML.
 *
 * The existing dedicated resolvers (YouTube, SoundCloud, StreetVoice) already return real
 * track/artist links from their own search/metadata paths, so those take priority above.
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

        /**
         * True when [url] is a direct HTTP(S) link and not a search-results URL.
         * Rejecting search URLs is the enforcement point for the "no search links" contract;
         * [SEARCH_MARKERS] covers the common search-page shapes without allow-list hosts.
         */
        fun isDirectLink(url: String?): Boolean {
            val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            if (!trimmed.startsWith("https://", ignoreCase = true) &&
                !trimmed.startsWith("http://", ignoreCase = true)
            ) return false
            val lower = trimmed.lowercase()
            if (lower.endsWith("/search")) return false
            // YouTube family links must canonicalize to a concrete video/channel/playlist.
            // Reject bare homepages and fabricated youtu.be/<artist-name> links.
            if (YouTubeResolver.isYoutubeFamilyUrl(trimmed) &&
                YouTubeResolver.toRpcUrl(trimmed) == null &&
                !lower.contains("/browse/")
            ) return false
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
            // It is the final fallback for sessions that expose no track/artist URL at all:
            // a reachable homepage beats a fabricated search URL or an empty click target.
            // Concrete URLs always win, so hosts with a dedicated resolver keep real links.
            val fallback = firstDirect(mediaUrl, albumUrl, playlistUrl, artistUrl, serviceUrl)
            // The song-title line must open the track itself. Never fall back to artist,
            // album, playlist, or service homepages here — those belong to state/icon slots.
            val details = firstDirect(mediaUrl)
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
