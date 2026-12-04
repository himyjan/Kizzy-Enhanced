package com.himyjan.kizzy.data.get_current_data.media

import android.graphics.Bitmap
import android.media.MediaMetadata
import com.himyjan.kizzy.data.rpc.MediaServiceResolver
import com.himyjan.kizzy.data.rpc.YouTubeResolver
import com.himyjan.kizzy.domain.interfaces.Logger
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import jakarta.inject.Inject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException

/**
 * Resolves metadata fields, cover art, collaborating artists, and direct/canonical
 * track, album, playlist, artist, and watch URLs from Android [MediaMetadata].
 *
 * Enforces direct/canonical link resolution across all [MEDIA_HOSTS] and
 * YouTube-family identifiers without emitting or accepting search URLs.
 */
class MetadataResolver @Inject constructor(
    private val logger: Logger,
    private val client: HttpClient,
) {

    companion object {
        private const val METADATA_KEY_SOURCE_URL = "android.media.metadata.SOURCE_URL"
        private const val METADATA_KEY_MEDIA_URI = "android.media.metadata.MEDIA_URI"

        private const val AVATAR_CACHE_TTL_MS = 10L * 60L * 1_000L
        private const val SHORT_LINK_CACHE_TTL_MS = 30L * 60L * 1_000L
        private const val MAX_CACHE_ENTRIES = 128
        private const val CHANNEL_ID_PREFIX = "UC"
        private const val MIN_CHANNEL_ID_LENGTH = 22
        private const val MIN_PLAYLIST_ID_LENGTH = 10

        // Non-string MediaMetadata keys that must never be read via getString().
        private val NON_STRING_METADATA_KEYS = setOf(
            MediaMetadata.METADATA_KEY_DURATION,
            MediaMetadata.METADATA_KEY_NUM_TRACKS,
            MediaMetadata.METADATA_KEY_TRACK_NUMBER,
            MediaMetadata.METADATA_KEY_DISC_NUMBER,
            MediaMetadata.METADATA_KEY_YEAR,
            MediaMetadata.METADATA_KEY_BT_FOLDER_TYPE,
            MediaMetadata.METADATA_KEY_USER_RATING,
            MediaMetadata.METADATA_KEY_RATING,
            MediaMetadata.METADATA_KEY_ALBUM_ART,
            MediaMetadata.METADATA_KEY_ART,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON,
            "com.google.android.youtube.MEDIA_METADATA_VIDEO_HEIGHT_PX",
            "com.google.android.youtube.MEDIA_METADATA_VIDEO_WIDTH_PX",
        )

        // Top-level non-profile section slugs that must never be treated as a channel ID / username.
        private val NON_PROFILE_SECTION_SLUGS = setOf(
            "tracks", "sets", "search", "discover", "sessions",
            "music", "discovery", "activity", "songs", "playlists", "albums",
        )

        // Includes ASCII and CJK/Unicode collaboration markers so multi-artist credits are split cleanly.
        private val ARTIST_SEPARATORS = listOf(
            " ft. ", " feat. ", " featuring ", " x ", " × ", " vs. ", " / ", "／", " & ", "、", ", ", "; ",
        )

        // All supported media hosts across streaming apps, video/audio platforms, short links, and browsers.
        private val MEDIA_HOSTS = listOf(
            "music.apple.com", "itunes.apple.com", "open.spotify.com", "play.spotify.com",
            "youtube.com", "youtu.be", "ymusicapp.com",
            "music.youtube.com", "deezer.com", "soundcloud.com", "on.soundcloud.com",
            "music.amazon.com", "music.amazon.co.jp", "amazon.com/music",
            "tidal.com", "bandcamp.com", "qobuz.com", "play.qobuz.com",
            "nicovideo.jp", "sp.nicovideo.jp", "bilibili.com", "m.bilibili.com",
            "twitch.tv", "netflix.com", "disneyplus.com",
            "music.163.com", "y.qq.com", "streetvoice.com",
            "kkbox.com", "music.line.me", "music-tw.line.me",
            "bugs.co.kr", "melon.com", "genie.co.kr", "flo-music.co.kr",
            "vibe.naver.com", "archive.org",
        )

        // CDN/stream/data schemes and hosts that should be skipped when scanning for page/media URLs.
        private val SKIP_HOSTS = listOf(
            "blob:", "data:", "googlevideo.com", "mzstatic.com", "googleusercontent.com",
            "ytimg.com", "ggpht.com", "akamaized.net", "hdslb.com",
        )

        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                    "Chrome/124.0.0.0 Safari/537.36"
    }

    private val streetVoiceAvatarCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val soundCloudAvatarCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val shortUrlRedirectCache = ConcurrentHashMap<String, CachedStringEntry>()

    private data class CachedStringEntry(val value: String?, val timestamp: Long)

    // --- TTL-bounded cache helpers ---

    private fun cacheGet(
        map: ConcurrentHashMap<String, CachedStringEntry>,
        key: String,
        ttlMs: Long = AVATAR_CACHE_TTL_MS,
    ): String? {
        val entry = map[key] ?: return null
        if (System.currentTimeMillis() - entry.timestamp > ttlMs) {
            map.remove(key)
            return null
        }
        return entry.value
    }

    private fun cachePut(
        map: ConcurrentHashMap<String, CachedStringEntry>,
        key: String,
        value: String?,
        ttlMs: Long = AVATAR_CACHE_TTL_MS,
    ) {
        val now = System.currentTimeMillis()
        if (map.size >= MAX_CACHE_ENTRIES) {
            // Remove expired entries first, then evict the oldest entry if still at capacity.
            val expiredKeys = map.entries
                .filter { now - it.value.timestamp > ttlMs }
                .map { it.key }
            expiredKeys.forEach { map.remove(it) }
            if (map.size >= MAX_CACHE_ENTRIES) {
                map.keys.firstOrNull()?.let { map.remove(it) }
            }
        }
        map[key] = CachedStringEntry(value, now)
    }

    // --- Safe metadata & artwork readers ---

    private fun safeGetString(metadata: MediaMetadata, key: String): String? {
        if (key in NON_STRING_METADATA_KEYS) return null
        return try {
            metadata.getString(key)
        } catch (_: ClassCastException) {
            null
        }
    }

    /** Returns album or track cover bitmap, intentionally avoiding DISPLAY_ICON. */
    fun getCoverArt(metadata: MediaMetadata): Bitmap? {
        val albumArt = try {
            metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
        } catch (_: Exception) {
            null
        }
        val art = try {
            metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)
        } catch (_: Exception) {
            null
        }
        return albumArt ?: art
    }

    /** Checks standard artwork URI fields in priority order. */
    fun getArtworkUri(metadata: MediaMetadata): String? {
        val keys = listOf(
            MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
            MediaMetadata.METADATA_KEY_ART_URI,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI,
        )
        for (key in keys) {
            val value = safeGetString(metadata, key)?.trim()
            if (!value.isNullOrEmpty()) return value
        }
        return null
    }

    /** Reads ARTIST first and falls back to AUTHOR if ARTIST is blank or absent. */
    fun getArtistOrAuthor(metadata: MediaMetadata): String? =
        safeGetString(metadata, MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_AUTHOR)?.takeIf { it.isNotBlank() }

    /** Splits combined artist strings into distinct artist names. */
    fun getAllArtists(metadata: MediaMetadata): List<String> {
        val artist = getArtistOrAuthor(metadata) ?: return emptyList()
        return splitArtists(artist)
    }

    /** Returns the first parsed artist name, or `null` if none is available. */
    fun getPrimaryArtist(metadata: MediaMetadata): String? =
        getAllArtists(metadata).firstOrNull()

    /** Joins distinct artist names into a comma-separated string capped at [maxLength]. */
    fun formatArtists(metadata: MediaMetadata, maxLength: Int = 128): String {
        val artists = getAllArtists(metadata)
        return when {
            artists.isEmpty() -> ""
            artists.size == 1 -> artists[0].take(maxLength)
            else -> artists.joinToString(", ").take(maxLength)
        }
    }

    private fun splitArtists(artist: String): List<String> {
        var result = listOf(artist)
        for (sep in ARTIST_SEPARATORS) {
            result = result.flatMap { it.split(sep, ignoreCase = true) }
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (result.size > 1) break
        }
        return result.distinct()
    }

    /** Returns the non-blank ALBUM string if present. */
    fun getAlbum(metadata: MediaMetadata): String? =
        safeGetString(metadata, MediaMetadata.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() }

    /** Best-effort playlist name from custom non-URL metadata keys. */
    fun getPlaylistName(metadata: MediaMetadata): String? {
        val customKeys = listOf(
            "playlist_name", "playlist_title", "playlistName", "playlist",
            "android.media.metadata.PLAYLIST_TITLE", "android.media.metadata.PLAYLIST_NAME",
        )
        for (key in customKeys) {
            safeGetString(metadata, key)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return try {
            metadata.keySet().firstNotNullOfOrNull { key ->
                if (key in NON_STRING_METADATA_KEYS) return@firstNotNullOfOrNull null
                val lowerKey = key.lowercase()
                val looksLikeName = lowerKey == "playlist" ||
                        (lowerKey.contains("playlist") &&
                                (lowerKey.contains("name") || lowerKey.contains("title")))
                if (!looksLikeName) return@firstNotNullOfOrNull null
                val value = safeGetString(metadata, key)?.trim() ?: return@firstNotNullOfOrNull null
                value.takeIf {
                    it.isNotEmpty() &&
                            !it.startsWith("http://", ignoreCase = true) &&
                            !it.startsWith("https://", ignoreCase = true)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Reads ALBUM_ARTIST or falls back to [getArtistOrAuthor]. */
    fun getAlbumArtists(metadata: MediaMetadata): String? =
        safeGetString(metadata, MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.takeIf { it.isNotBlank() }
            ?: getArtistOrAuthor(metadata)

    /** Detects channel layout or spatial audio format from metadata or album text. */
    fun getAudioChannels(metadata: MediaMetadata): String? {
        val channelKeys = listOf(
            "audio_channels", "audio_channel_count", "channel_count", "surround", "audio_format",
        )
        for (key in channelKeys) {
            val value = safeGetString(metadata, key)?.trim()
            if (value.isNullOrEmpty()) continue
            return when (value.lowercase()) {
                "5.1", "5.1ch", "51" -> "5.1 Surround"
                "7.1", "7.1ch", "71" -> "7.1 Surround"
                "2.0", "stereo" -> "Stereo"
                "atmos", "dolby atmos", "dolbyatmos" -> "Dolby Atmos"
                else -> value
            }
        }
        val album = safeGetString(metadata, MediaMetadata.METADATA_KEY_ALBUM) ?: ""
        val channelMatch = Regex("""(5\.1|7\.1|2\.0|stereo|surround|atmos)""", RegexOption.IGNORE_CASE).find(album)
        return channelMatch?.value?.replaceFirstChar { it.uppercase() }
    }

    // --- Direct & canonical URL resolution ---

    /** Resolves and normalizes a direct media URL for Discord Rich Presence, or `null` if unavailable. */
    fun getMediaUrl(
        metadata: MediaMetadata,
        packageName: String?,
        extraValues: List<String> = emptyList(),
    ): String? = toDirectRpcMediaUrl(resolveRawDirectMediaUrl(metadata, packageName, extraValues))

    private fun toDirectRpcMediaUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val decoded = decodeUrlIfNeeded(url.trim())
        if (decoded.isSearchUrl()) return null
        val canonicalized = canonicalizeDirectMediaHostUrl(decoded) ?: return null
        if (canonicalized.isSearchUrl()) return null

        YouTubeResolver.toRpcUrl(canonicalized)?.let { ytUrl ->
            if (!ytUrl.isSearchUrl()) return ytUrl
        }

        return canonicalized.takeIf { it.isValidMediaUrl() && !it.isSearchUrl() }
    }

    private fun resolveRawDirectMediaUrl(
        metadata: MediaMetadata,
        packageName: String?,
        extraValues: List<String>,
    ): String? {
        if (MediaServiceResolver.isBrowser(packageName) || MediaServiceResolver.service(packageName) == null) {
            browserPageUrl(metadata, extraValues)?.let { return it }
        }
        if (MediaServiceResolver.isYouTube(packageName)) {
            extractDirectYouTubeUrl(metadata)?.let { url ->
                normalizeMediaUrl(url, packageName)?.let { return it }
            }
        }
        val sourceUrl = firstMetadataUrl(metadata, extraValues)
        if (sourceUrl != null && sourceUrl.isValidMediaUrl() && !sourceUrl.isSearchUrl()) {
            normalizeMediaUrl(sourceUrl, packageName)?.let { return it }
        }
        val customKeys = listOf(
            "youtube_url", "video_url", "source_url", "media_url", "content_url",
            "spotify_url", "apple_music_url", "deezer_url", "soundcloud_url", "streetvoice_url",
        )
        for (key in customKeys) {
            val value = safeGetString(metadata, key)?.trim()
            if (value != null && value.isValidMediaUrl() && !value.isSearchUrl()) {
                normalizeMediaUrl(value, packageName)?.let { return it }
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            if (!url.isSearchUrl()) {
                normalizeMediaUrl(url, packageName)?.let { return it }
            }
        }
        extraValues.firstOrNull { it.isValidMediaUrl() && !it.isSearchUrl() }?.let { url ->
            normalizeMediaUrl(url, packageName)?.let { return it }
        }
        if (MediaServiceResolver.isYouTube(packageName)) {
            extractDirectYouTubeUrl(metadata)?.let { url ->
                normalizeMediaUrl(url, packageName)?.let { return it }
            }
            return null
        }
        // No direct URL in metadata: construct a direct pattern URL from artist + title
        // instead of falling back to search URLs.
        if (MediaServiceResolver.isSoundCloud(packageName) || MediaServiceResolver.isStreetVoice(packageName)) {
            val host = if (MediaServiceResolver.isSoundCloud(packageName)) "soundcloud.com" else "streetvoice.com"
            buildDirectSongUrl(metadata, host)?.let { return it }
        }
        return null
    }

    /** Resolves a canonical direct track URL from metadata URLs, URIs, or known track IDs. */
    fun getTrackUrl(metadata: MediaMetadata, packageName: String?): String? {
        val candidateKeys = listOf(
            METADATA_KEY_SOURCE_URL,
            METADATA_KEY_MEDIA_URI,
            MediaMetadata.METADATA_KEY_MEDIA_ID,
            "youtube_url", "video_url", "source_url", "media_url", "content_url",
            "spotify_url", "spotify_track_url", "apple_music_url", "apple_track_url",
            "deezer_url", "deezer_track_url", "soundcloud_url", "amazon_url",
            "amazon_track_url", "tidal_url", "tidal_track_url", "kkbox_url",
            "kkbox_track_url", "linemusic_url", "linemusic_track_url", "joox_url",
            "joox_track_url", "bilibili_url", "nicovideo_url", "streetvoice_url",
        )
        for (key in candidateKeys) {
            val value = safeGetString(metadata, key)?.trim() ?: continue
            if (value.isEmpty() || value.isSearchUrl()) continue
            if (value.isValidMediaUrl() || value.startsWith("spotify:track:", ignoreCase = true)) {
                resolveTrackUrl(value, packageName)?.let { return it }
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            if (!url.isSearchUrl()) {
                resolveTrackUrl(url, packageName)?.let { return it }
            }
        }
        return null
    }

    /** Resolves a canonical direct album URL from source/media URI/ID or custom metadata keys. */
    fun getAlbumUrl(metadata: MediaMetadata, packageName: String?): String? {
        val candidateKeys = listOf(
            METADATA_KEY_SOURCE_URL,
            METADATA_KEY_MEDIA_URI,
            MediaMetadata.METADATA_KEY_MEDIA_ID,
            "spotify_album_url", "apple_music_album_url", "deezer_album_url",
            "amazon_album_url", "tidal_album_url", "kkbox_album_url",
            "linemusic_album_url", "joox_album_url", "soundcloud_album_url",
            "bandcamp_album_url", "streetvoice_album_url",
        )
        for (key in candidateKeys) {
            val value = safeGetString(metadata, key)?.trim() ?: continue
            if (value.isEmpty() || value.isSearchUrl()) continue
            val isRawAlbumId = value.startsWith("MPREb", ignoreCase = true) ||
                    value.startsWith("OLAK5uy", ignoreCase = true) ||
                    value.startsWith("spotify:album:", ignoreCase = true)
            if (value.isValidMediaUrl() || isRawAlbumId) {
                resolveAlbumUrl(value, packageName)?.let { return it }
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            if (!url.isSearchUrl()) {
                resolveAlbumUrl(url, packageName)?.let { return it }
            }
        }
        return null
    }

    /** Resolves a canonical direct playlist URL from source/media URI/ID, `?in=` set refs, or custom keys. */
    fun getPlaylistUrl(metadata: MediaMetadata, packageName: String?): String? {
        val candidateKeys = listOf(
            METADATA_KEY_SOURCE_URL,
            METADATA_KEY_MEDIA_URI,
            MediaMetadata.METADATA_KEY_MEDIA_ID,
            "spotify_playlist_url", "apple_music_playlist_url", "deezer_playlist_url",
            "amazon_playlist_url", "tidal_playlist_url", "kkbox_playlist_url",
            "linemusic_playlist_url", "joox_playlist_url", "soundcloud_playlist_url",
            "streetvoice_playlist_url",
        )
        for (key in candidateKeys) {
            val value = safeGetString(metadata, key)?.trim() ?: continue
            if (value.isEmpty() || value.isSearchUrl()) continue
            val isRawPlaylistId = value.startsWith("spotify:playlist:", ignoreCase = true) ||
                    value.startsWith("VLPL", ignoreCase = true) ||
                    value.startsWith("VLRDCLAK", ignoreCase = true)
            if (value.isValidMediaUrl() || isRawPlaylistId) {
                resolvePlaylistUrl(value, packageName)?.let { return it }
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            if (!url.isSearchUrl()) {
                resolvePlaylistUrl(url, packageName)?.let { return it }
            }
        }
        return null
    }

    // --- Per-host canonicalization across MEDIA_HOSTS ---

    /**
     * Normalizes URLs across [MEDIA_HOSTS] into direct/canonical links and rejects
     * bare root pages, search URLs, and unmapped non-media hosts.
     */
    private fun canonicalizeDirectMediaHostUrl(rawUrl: String): String? {
        val trimmed = decodeUrlIfNeeded(rawUrl.trim())
        if (!trimmed.isValidMediaUrl() || trimmed.isSearchUrl()) return null

        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }

        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        val segments = pathSegments(uri)

        return when {
            // YouTube family: unwrap YMusic/mobile/short/watch/channel/playlist/browse links.
            host == "youtube.com" || host == "m.youtube.com" || host == "music.youtube.com" ||
                    host == "youtu.be" || host == "ymusicapp.com" ->
                canonicalYouTubeFamilyUrl(trimmed, uri, segments)

            // Spotify: keep canonical /track, /album, /playlist, /artist, /episode, or /show URLs.
            host == "open.spotify.com" || host == "play.spotify.com" ->
                canonicalSpotifyPathUrl(segments)

            // Apple Music / iTunes: preserve storefront + album (with optional ?i= track), playlist, or artist path.
            host == "music.apple.com" || host == "itunes.apple.com" ->
                canonicalAppleMusicUrl(uri, segments)

            // SoundCloud short links: preserve direct short code path; expanded in suspending helpers.
            host == "on.soundcloud.com" ->
                segments.firstOrNull()?.takeIf { it.isNotBlank() && !it.equals("search", ignoreCase = true) }
                    ?.let { "https://on.soundcloud.com/$it" }

            // SoundCloud: preserve /<user>, /<user>/<track>, /<user>/sets/<set>, or /<user>/albums/<album>.
            host == "soundcloud.com" || host == "m.soundcloud.com" ->
                canonicalSoundCloudUrl(segments)

            // StreetVoice: resolve via channel ID/slug in URL path; reject search URLs and never guess from name.
            host == "streetvoice.com" || host == "m.streetvoice.com" ->
                canonicalStreetVoiceUrl(segments)

            // Bandcamp: support /album/<slug>, /track/<slug>, or <artist>.bandcamp.com.
            host == "bandcamp.com" || host.endsWith(".bandcamp.com") ->
                canonicalBandcampUrl(trimmed, host, segments)

            // Deezer: keep /track/<id>, /album/<id>, /playlist/<id>, or /artist/<id>.
            host == "deezer.com" || host.endsWith(".deezer.com") ->
                canonicalTypeIdUrl(segments, setOf("track", "album", "playlist", "artist"), "https://www.deezer.com")

            // Tidal: keep /track/<id>, /album/<id>, /playlist/<id>, or /artist/<id>.
            host == "tidal.com" || host == "listen.tidal.com" ->
                canonicalTypeIdUrl(segments, setOf("track", "album", "playlist", "artist"), "https://tidal.com")

            // Bilibili & b23.tv: normalize to canonical video or short link.
            host == "bilibili.com" || host == "m.bilibili.com" -> {
                val videoIdx = segments.indexOf("video")
                if (videoIdx != -1 && segments.size > videoIdx + 1) {
                    "https://www.bilibili.com/video/${segments[videoIdx + 1]}"
                } else null
            }
            host == "b23.tv" ->
                segments.firstOrNull()?.takeIf { it.isNotBlank() }?.let { "https://b23.tv/$it" }

            // Niconico & nico.ms: normalize to canonical watch URL.
            host == "nicovideo.jp" || host == "sp.nicovideo.jp" -> {
                val watchIdx = segments.indexOf("watch")
                if (watchIdx != -1 && segments.size > watchIdx + 1) {
                    "https://www.nicovideo.jp/watch/${segments[watchIdx + 1]}"
                } else null
            }
            host == "nico.ms" ->
                segments.firstOrNull()?.takeIf { it.isNotBlank() }?.let { "https://www.nicovideo.jp/watch/$it" }

            // Remaining MEDIA_HOSTS entries: require a non-empty path.
            MEDIA_HOSTS.any { allowed ->
                val cleanAllowed = allowed.removePrefix("www.")
                host == cleanAllowed || host.endsWith(".$cleanAllowed") || trimmed.contains(allowed, ignoreCase = true)
            } -> {
                if (segments.isEmpty()) return null
                "https://$host/${segments.joinToString("/")}"
            }

            else -> null
        }
    }

    /**
     * Normalizes StreetVoice URLs using the actual channel ID / path slug rather than display names,
     * preserving sub-paths such as `songs/<id>`, `songs/album/<id>`, `albums/<id>`, or `playlists/<id>`.
     * Rejects any URL containing `search` segments or non-profile top-level sections.
     */
    private fun canonicalStreetVoiceUrl(segments: List<String>): String? {
        if (segments.isEmpty() || isSingleNonProfileSection(segments)) return null
        if (segments.any { it.equals("search", ignoreCase = true) }) return null
        val channelId = segments.firstOrNull()?.takeIf {
            it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS
        } ?: return null
        val restSegments = segments.drop(1)
        return if (restSegments.isEmpty()) {
            "https://streetvoice.com/$channelId"
        } else {
            "https://streetvoice.com/$channelId/${restSegments.joinToString("/")}"
        }
    }

    /** Normalizes SoundCloud profile, track, set, and album paths while rejecting non-profile or search hubs. */
    private fun canonicalSoundCloudUrl(segments: List<String>): String? {
        if (segments.isEmpty() || isSingleNonProfileSection(segments)) return null
        if (segments.any { it.equals("search", ignoreCase = true) }) return null
        val creator = segments.firstOrNull()?.takeIf {
            it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS
        } ?: return null
        val restSegments = segments.drop(1)
        return if (restSegments.isEmpty()) {
            "https://soundcloud.com/$creator"
        } else {
            "https://soundcloud.com/$creator/${restSegments.joinToString("/")}"
        }
    }

    /** Extracts a SoundCloud `/<user>/sets/<set>` URL from `?in=...` when present on a track URL. */
    private fun extractSoundCloudSetUrlFromQuery(rawUrl: String): String? {
        val decoded = decodeUrlIfNeeded(rawUrl.trim())
        val uri = try {
            URI(decoded)
        } catch (_: Exception) {
            return null
        }
        val query = uri.rawQuery ?: uri.query ?: return null
        val inParam = query.split("&")
            .firstOrNull { it.startsWith("in=", ignoreCase = true) }
            ?.substringAfter("=")
            ?.let(::decodeUrlIfNeeded)
            ?.trim()
            ?.trim('/')
            ?: return null
        val parts = inParam.split("/").filter { it.isNotEmpty() }
        if (parts.size >= 3 && parts[1].equals("sets", ignoreCase = true)) {
            return "https://soundcloud.com/${parts.joinToString("/")}"
        }
        return null
    }

    private fun canonicalYouTubeFamilyUrl(trimmed: String, uri: URI, segments: List<String>): String? {
        // Handle YouTube Music /browse/<id> album links first.
        val browseIdx = segments.indexOf("browse")
        if (browseIdx != -1 && segments.size > browseIdx + 1) {
            val browseId = segments[browseIdx + 1].trim()
            if (browseId.isNotEmpty()) {
                return "https://music.youtube.com/browse/$browseId"
            }
        }

        // Delegate watch/short/channel/playlist handling to YouTubeResolver and reject search URLs.
        YouTubeResolver.toRpcUrl(trimmed)?.takeIf { !it.isSearchUrl() }?.let { return it }

        // Handle playlist-only URLs without a video ID (`list=...` in query).
        val listParam = (uri.query ?: "")
            .split("&")
            .firstOrNull { it.startsWith("list=", ignoreCase = true) }
            ?.substringAfter("=")
            ?.trim()
            ?.takeIf { it.length >= MIN_PLAYLIST_ID_LENGTH }
        if (listParam != null) {
            val base = if (uri.host?.contains("music.youtube.com", ignoreCase = true) == true) {
                "https://music.youtube.com/playlist?list=$listParam"
            } else {
                "https://www.youtube.com/playlist?list=$listParam"
            }
            return base
        }

        // Handle channel URLs with UC... IDs.
        val channelId = YouTubeResolver.extractChannelId(trimmed)
        if (channelId != null && channelId.startsWith(CHANNEL_ID_PREFIX) && channelId.length >= MIN_CHANNEL_ID_LENGTH) {
            return "https://www.youtube.com/channel/$channelId"
        }

        return null
    }

    private fun canonicalSpotifyPathUrl(segments: List<String>): String? {
        val types = setOf("track", "album", "playlist", "artist", "episode", "show")
        val idx = segments.indexOfFirst { it.lowercase() in types }
        if (idx == -1 || segments.size <= idx + 1) return null
        return "https://open.spotify.com/${segments[idx].lowercase()}/${segments[idx + 1]}"
    }

    private fun canonicalAppleMusicUrl(uri: URI, segments: List<String>): String? {
        val albumIdx = segments.indexOf("album")
        if (albumIdx != -1 && segments.size > albumIdx + 2) {
            val storefront = if (albumIdx >= 1) segments[0] else "us"
            val trackParam = (uri.query ?: "")
                .split("&")
                .firstOrNull { it.startsWith("i=") }
                ?.substringAfter("i=")
                ?.takeIf { it.isNotBlank() }
            val base = "https://music.apple.com/$storefront/album/${segments[albumIdx + 1]}/${segments[albumIdx + 2]}"
            return if (trackParam != null) "$base?i=$trackParam" else base
        }

        val playlistIdx = segments.indexOf("playlist")
        if (playlistIdx != -1 && segments.size > playlistIdx + 2) {
            val storefront = if (playlistIdx >= 1) segments[0] else "us"
            return "https://music.apple.com/$storefront/playlist/${segments[playlistIdx + 1]}/${segments[playlistIdx + 2]}"
        }

        val artistIdx = segments.indexOf("artist")
        if (artistIdx != -1 && segments.size > artistIdx + 1) {
            val storefront = if (artistIdx >= 1) segments[0] else "us"
            val primary = segments[artistIdx + 1]
            val maybeId = segments.getOrNull(artistIdx + 2)?.takeIf { it.all(Char::isDigit) }
            val artistPath = if (maybeId != null) "$primary/$maybeId" else primary
            return "https://music.apple.com/$storefront/artist/$artistPath"
        }

        return null
    }

    private fun canonicalBandcampUrl(trimmed: String, host: String, segments: List<String>): String? {
        val hasItemPath = segments.any { it in setOf("track", "album") }
        if (host.endsWith(".bandcamp.com") && host != "bandcamp.com") {
            return if (hasItemPath) {
                trimmed.substringBefore('?').substringBefore('#')
            } else {
                "https://$host"
            }
        }
        return if (hasItemPath && segments.size >= 2) {
            trimmed.substringBefore('?').substringBefore('#')
        } else {
            null
        }
    }

    private fun canonicalTypeIdUrl(segments: List<String>, types: Set<String>, baseUrl: String): String? {
        val idx = segments.indexOfFirst { it.lowercase() in types }
        if (idx == -1 || segments.size <= idx + 1) return null
        return "$baseUrl/${segments[idx].lowercase()}/${segments[idx + 1]}"
    }

    // --- Direct track, album & playlist resolvers ---

    private fun resolveTrackUrl(url: String, packageName: String?): String? {
        val trimmed = decodeUrlIfNeeded(url.trim())
        if (trimmed.isSearchUrl()) return null
        val lower = trimmed.lowercase()

        if (lower.startsWith("spotify:track:")) {
            val id = trimmed.substringAfter("spotify:track:").substringBefore('?').trim()
            if (id.isNotBlank()) return "https://open.spotify.com/track/$id"
        }

        if (YouTubeResolver.isYoutubeFamilyUrl(trimmed)) {
            return YouTubeResolver.toRpcUrl(trimmed)?.takeIf { !it.isSearchUrl() }
        }

        return canonicalizeDirectMediaHostUrl(trimmed)?.takeIf { !it.isSearchUrl() }
    }

    private fun resolveAlbumUrl(url: String, packageName: String?): String? {
        val trimmed = decodeUrlIfNeeded(url.trim())
        if (trimmed.isSearchUrl()) return null
        val lower = trimmed.lowercase()

        // YouTube Music album browse IDs (e.g. MPREb_...).
        if (trimmed.startsWith("MPREb", ignoreCase = true)) {
            val id = trimmed.substringBefore('?').substringBefore('&').substringBefore('/')
            if (id.isNotBlank()) return "https://music.youtube.com/browse/$id"
        }

        // YouTube Music album-playlist IDs (e.g. OLAK5uy_...).
        if (trimmed.startsWith("OLAK5uy", ignoreCase = true)) {
            val id = trimmed.substringBefore('?').substringBefore('&').substringBefore('/')
            if (id.isNotBlank()) return "https://music.youtube.com/playlist?list=$id"
        }

        // Spotify album URI.
        if (lower.startsWith("spotify:album:")) {
            val id = trimmed.substringAfter("spotify:album:").substringBefore('?').trim()
            if (id.isNotBlank()) return "https://open.spotify.com/album/$id"
        }

        if (lower.contains("youtube.com") || lower.contains("youtu.be") || lower.contains("ymusicapp.com")) {
            val browseIndex = lower.indexOf("/browse/")
            if (browseIndex != -1) {
                val id = trimmed.substring(browseIndex + "/browse/".length)
                    .substringBefore('?').substringBefore('&').substringBefore('#').substringBefore('/').trim()
                if (id.isNotBlank()) return "https://music.youtube.com/browse/$id"
            }
            val listId = YouTubeResolver.extractPlaylistId(trimmed)
            if (listId != null && listId.startsWith("OLAK5uy")) {
                return "https://music.youtube.com/playlist?list=$listId"
            }
        }

        val canonical = canonicalizeDirectMediaHostUrl(trimmed)?.takeIf { !it.isSearchUrl() } ?: return null
        return when {
            canonical.contains("music.youtube.com/browse/", ignoreCase = true) -> canonical
            canonical.contains("open.spotify.com/album/", ignoreCase = true) -> canonical
            canonical.contains("music.apple.com/") && canonical.contains("/album/", ignoreCase = true) -> canonical
            canonical.contains("deezer.com/album/", ignoreCase = true) -> canonical
            canonical.contains("tidal.com/album/", ignoreCase = true) -> canonical
            canonical.contains("bandcamp.com") &&
                    (canonical.contains("/album/", ignoreCase = true) ||
                            canonical.matches(Regex("""^https://[^/]+\.bandcamp\.com$""", RegexOption.IGNORE_CASE))) -> canonical
            canonical.contains("soundcloud.com/") && canonical.contains("/albums/", ignoreCase = true) -> canonical
            canonical.contains("streetvoice.com/") &&
                    (canonical.contains("/songs/album/", ignoreCase = true) ||
                            canonical.contains("/albums/", ignoreCase = true)) -> canonical
            else -> null
        }
    }

    private fun resolvePlaylistUrl(url: String, packageName: String?): String? {
        val trimmed = decodeUrlIfNeeded(url.trim())
        if (trimmed.isSearchUrl()) return null
        val lower = trimmed.lowercase()

        // YouTube Music / YouTube VL-prefixed playlist IDs (VLPL..., VLRDCLAK...).
        if (trimmed.startsWith("VLPL", ignoreCase = true) || trimmed.startsWith("VLRDCLAK", ignoreCase = true)) {
            val listId = trimmed.removePrefix("VL").removePrefix("vl")
                .substringBefore('?').substringBefore('&').substringBefore('/')
            if (listId.isNotBlank()) return "https://music.youtube.com/playlist?list=$listId"
        }

        // Spotify playlist URI.
        if (lower.startsWith("spotify:playlist:")) {
            val id = trimmed.substringAfter("spotify:playlist:").substringBefore('?').trim()
            if (id.isNotBlank()) return "https://open.spotify.com/playlist/$id"
        }

        if (YouTubeResolver.isYoutubeFamilyUrl(trimmed)) {
            val playlistId = YouTubeResolver.extractPlaylistId(trimmed)
            if (playlistId != null) {
                val host = if (lower.contains("music.youtube.com")) "music.youtube.com" else "www.youtube.com"
                return "https://$host/playlist?list=$playlistId"
            }
        }

        // Support SoundCloud track-in-set URLs (`?in=<user>/sets/<set>`) when resolving a playlist URL.
        if (lower.contains("soundcloud.com")) {
            extractSoundCloudSetUrlFromQuery(trimmed)?.takeIf { !it.isSearchUrl() }?.let { return it }
        }

        val canonical = canonicalizeDirectMediaHostUrl(trimmed)?.takeIf { !it.isSearchUrl() } ?: return null
        return when {
            canonical.contains("/playlist?list=", ignoreCase = true) -> canonical
            canonical.contains("open.spotify.com/playlist/", ignoreCase = true) -> canonical
            canonical.contains("music.apple.com/") && canonical.contains("/playlist/", ignoreCase = true) -> canonical
            canonical.contains("deezer.com/playlist/", ignoreCase = true) -> canonical
            canonical.contains("tidal.com/playlist/", ignoreCase = true) -> canonical
            canonical.contains("soundcloud.com/") && canonical.contains("/sets/", ignoreCase = true) -> canonical
            canonical.contains("streetvoice.com/") && canonical.contains("/playlists/", ignoreCase = true) -> canonical
            else -> null
        }
    }

    // --- Short-link expansion & YouTube/direct media resolution ---

    /** Expands short redirect links such as `on.soundcloud.com/...` when possible, caching results. */
    private suspend fun expandShortUrlIfNeeded(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() && !it.isSearchUrl() } ?: return null
        val decoded = decodeUrlIfNeeded(trimmed)
        if (decoded.isSearchUrl()) return null
        if (!decoded.contains("on.soundcloud.com", ignoreCase = true)) {
            return canonicalizeDirectMediaHostUrl(decoded)?.takeIf { !it.isSearchUrl() }
        }

        cacheGet(shortUrlRedirectCache, decoded, SHORT_LINK_CACHE_TTL_MS)?.let { cached ->
            return cached.takeIf { !it.isSearchUrl() }
        }

        return try {
            val response = client.get(decoded) {
                headers.append("User-Agent", DESKTOP_USER_AGENT)
            }
            val finalUrl = response.request.url.toString()
            if (finalUrl.isSearchUrl()) return null
            val normalized = canonicalizeDirectMediaHostUrl(finalUrl)?.takeIf { !it.isSearchUrl() }
            cachePut(shortUrlRedirectCache, decoded, normalized, SHORT_LINK_CACHE_TTL_MS)
            normalized
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.v("MetadataResolver", "Short link expansion failed for $decoded: ${e.message}")
            canonicalizeDirectMediaHostUrl(decoded)?.takeIf { !it.isSearchUrl() }
        }
    }

    private fun findVideoIdInMetadata(metadata: MediaMetadata): String? {
        val orderedKeys = metadata.keySet().sortedByDescending { key ->
            val k = key.lowercase()
            when {
                ("video" in k && "id" in k) -> 3
                ("media" in k && "id" in k) -> 2
                k == MediaMetadata.METADATA_KEY_MEDIA_ID.lowercase() -> 2
                ("url" in k || "uri" in k || "link" in k) -> 1
                else -> 0
            }
        }
        for (key in orderedKeys) {
            if (key in NON_STRING_METADATA_KEYS) continue
            val value = safeGetString(metadata, key)?.trim() ?: continue
            if (value.isEmpty() || value.isSearchUrl()) continue
            val id = YouTubeResolver.extractVideoId(value) ?: continue
            if (YouTubeResolver.isValidVideoId(id)) return id
        }
        return null
    }

    /** Resolves a direct watch/media URL for YouTube sessions or falls back to direct track/short resolution. */
    suspend fun getDirectMediaUrl(metadata: MediaMetadata, packageName: String?): String? {
        if (MediaServiceResolver.isYouTube(packageName)) {
            findVideoIdInMetadata(metadata)?.let { return "https://youtu.be/$it" }
            firstMetadataUrl(metadata)?.let { url ->
                if (YouTubeResolver.isYoutubeFamilyUrl(url) && !url.isSearchUrl()) {
                    toDirectRpcMediaUrl(url)?.let { return it }
                }
            }
            val mediaId = safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.trim()
            if (!mediaId.isNullOrEmpty() && !mediaId.isSearchUrl()) {
                if (YouTubeResolver.isYoutubeFamilyUrl(mediaId)) {
                    toDirectRpcMediaUrl(mediaId)?.let { return it }
                }
                YouTubeResolver.extractVideoId(mediaId)?.let { return "https://youtu.be/$it" }
                YouTubeResolver.extractChannelUrl(mediaId)?.let { return it }
                val playlistId = YouTubeResolver.extractPlaylistId(mediaId)
                if (playlistId != null) return "https://www.youtube.com/playlist?list=$playlistId"
                val id = mediaId.substringAfterLast(":").substringAfterLast("/")
                    .substringBefore('?').substringBefore('&')
                    .takeIf { it.isNotBlank() && it.length >= 11 }?.take(11)
                if (id != null && YouTubeResolver.isValidVideoId(id)) return "https://youtu.be/$id"
                if (YouTubeResolver.isValidVideoId(mediaId)) return "https://youtu.be/$mediaId"
            }
            val video = resolveYouTubeVideo(metadata) ?: return null
            return toDirectRpcMediaUrl(video.watchUrl)
        }

        val trackUrl = getTrackUrl(metadata, packageName)?.takeIf { !it.isSearchUrl() }
        if (trackUrl != null) {
            if (trackUrl.contains("on.soundcloud.com", ignoreCase = true)) {
                return expandShortUrlIfNeeded(trackUrl)?.let(::toDirectRpcMediaUrl)
            }
            return trackUrl
        }
        // No direct track URL in metadata: construct a direct pattern URL from
        // artist + title instead of falling back to a search page.
        if (MediaServiceResolver.isSoundCloud(packageName)) {
            val directUrl = buildDirectSongUrl(metadata, "soundcloud.com")
            if (directUrl != null) return directUrl
        }
        if (MediaServiceResolver.isStreetVoice(packageName)) {
            val directUrl = buildDirectSongUrl(metadata, "streetvoice.com")
            if (directUrl != null) return directUrl
        }
        return null
    }

    /**
     * Builds a direct pattern URL for a track when no direct URL is present in MediaSession
     * metadata: `https://{host}/{artist-slug}/{title-slug}` with both artist and title
     * URL-encoded and lowercased for CJK/non-ASCII safety.
     * Used as a better fallback than search URLs for SoundCloud and StreetVoice.
     */
    private fun buildDirectSongUrl(metadata: MediaMetadata, host: String): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim() ?: return null
        if (artist.isBlank() || title.isBlank()) return null
        val encodedArtist = URLEncoder.encode(slugifyUrlSegment(artist), StandardCharsets.UTF_8.name())
        val encodedTitle = URLEncoder.encode(slugifyUrlSegment(title), StandardCharsets.UTF_8.name())
        return "https://$host/$encodedArtist/$encodedTitle"
    }

    /** Lowercases a URL segment and replaces spaces/underscores with dashes, matching
     *  how SoundCloud and StreetVoice construct artist/song URLs (e.g. becky-kinder). */
    private fun slugifyUrlSegment(value: String): String {
        return value.lowercase()
            .replace(Regex("[\\s_]+"), "-")
            .replace(Regex("[^a-z0-9\\-\\p{L}]"), "")
    }

    /** Looks up a [YouTubeResolver.Video] from an explicit YouTube URL or title/artist metadata. */
    suspend fun resolveYouTubeVideo(metadata: MediaMetadata): YouTubeResolver.Video? {
        val sourceUrl = firstMetadataUrl(metadata)
        if (!sourceUrl.isNullOrEmpty() && YouTubeResolver.isYoutubeFamilyUrl(sourceUrl) && !sourceUrl.isSearchUrl()) {
            YouTubeResolver.lookup(YouTubeResolver.unwrapYmusicUrl(sourceUrl))?.let { return it }
        }
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim()
        if (title.isNullOrEmpty()) return null
        val artist = getArtistOrAuthor(metadata)
        return YouTubeResolver.lookupByTitle(title, artist)
    }

    /** Resolves the channel avatar URL for YouTube sessions. */
    suspend fun getChannelAvatarUrl(metadata: MediaMetadata, packageName: String?): String? {
        if (!MediaServiceResolver.isYouTube(packageName)) return null
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim() ?: "unknown"
        val artist = safeGetString(metadata, MediaMetadata.METADATA_KEY_ARTIST)?.trim() ?: "unknown"

        val video = resolveYouTubeVideo(metadata) ?: run {
            logger.v("MediaImage", "Channel avatar: resolveYouTubeVideo returned null for '$title' by $artist")
            return null
        }
        val videoId = YouTubeResolver.extractVideoId(video.watchUrl) ?: run {
            logger.v("MediaImage", "Channel avatar: extractVideoId returned null for watchUrl=${video.watchUrl}")
            return null
        }
        val avatar = YouTubeResolver.lookupChannelAvatar(videoId)
        logger.v("MediaImage", "Channel avatar for $videoId: ${avatar ?: "null"}")
        return avatar
    }

    // --- StreetVoice & SoundCloud avatars ---

    /** Resolves the channel/user avatar URL for StreetVoice sessions using the channel ID from the URL. */
    suspend fun getStreetVoiceChannelAvatarUrl(metadata: MediaMetadata, packageName: String?): String? {
        if (!MediaServiceResolver.isStreetVoice(packageName)) return null
        val artist = safeGetString(metadata, MediaMetadata.METADATA_KEY_ARTIST)?.trim() ?: "unknown"
        val sourceUrl = safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.takeIf { it.isNotBlank() && !it.isSearchUrl() }
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.takeIf { it.isNotBlank() && !it.isSearchUrl() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() && !it.isSearchUrl() }
                ?.takeIf { it.contains("streetvoice.com", ignoreCase = true) }
            ?: scanAllMetadataForUrl(metadata)?.takeIf { it.contains("streetvoice.com", ignoreCase = true) && !it.isSearchUrl() }
        logger.d("StreetVoice", "getStreetVoiceChannelAvatarUrl: artist=$artist sourceUrl=$sourceUrl")
        val channelId = extractStreetVoiceChannelId(sourceUrl) ?: return null
        logger.d("StreetVoice", "getStreetVoiceChannelAvatarUrl: channelId=$channelId")
        return lookupStreetVoiceAvatar(channelId)
    }

    private fun extractStreetVoiceChannelId(url: String?): String? {
        if (url.isNullOrBlank() || url.isSearchUrl()) return null
        val decoded = decodeUrlIfNeeded(url.trim())
        if (decoded.isSearchUrl()) return null
        return try {
            val uri = URI(decoded)
            val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
            if (host != "streetvoice.com" && host != "m.streetvoice.com") return null
            val segments = pathSegments(uri)
            if (segments.any { it.equals("search", ignoreCase = true) }) return null
            segments.firstOrNull()?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun lookupStreetVoiceAvatar(channelId: String): String? {
        if (channelId.isBlank() || channelId.equals("search", ignoreCase = true)) return null
        cacheGet(streetVoiceAvatarCache, channelId)?.let { return it }
        val profileUrl = "https://streetvoice.com/$channelId/"
        return try {
            val body = client.get(profileUrl) {
                headers.append("User-Agent", DESKTOP_USER_AGENT)
                headers.append("Accept-Language", "zh-TW,zh;q=0.9,en-US;q=0.8,en;q=0.7")
            }.bodyAsText()
            val matched = extractStreetVoiceAvatarFromHtml(body)
            cachePut(streetVoiceAvatarCache, channelId, matched)
            matched
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.v("MediaImage", "StreetVoice avatar fetch failed for $channelId at $profileUrl: ${e.message}")
            null
        }
    }

    private fun extractStreetVoiceAvatarFromHtml(html: String): String? {
        val cleanedHtml = html.replace("\\/", "/").replace("&amp;", "&")
        val patterns = listOf(
            Regex("""https://akstatic\.streetvoice\.com/profile_images/[^\s"'<>\\]+"""),
            Regex("""https://streetvoice\.com/profile_images/[^\s"'<>\\]+"""),
            Regex("""["'](/profile_images/[^"']+)["']"""),
        )
        for (pattern in patterns) {
            val rawUrl = pattern.find(cleanedHtml)?.value ?: continue
            val normalized = if (rawUrl.startsWith("/")) "https://streetvoice.com$rawUrl" else rawUrl
            return normalized.trimEnd(',', ';', ')')
        }
        return null
    }

    /** Resolves the profile avatar URL for SoundCloud sessions, including `on.soundcloud.com` short links. */
    suspend fun getSoundCloudChannelAvatarUrl(metadata: MediaMetadata, packageName: String?): String? {
        if (!MediaServiceResolver.isSoundCloud(packageName)) return null
        val rawSourceUrl = safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.takeIf { it.isNotBlank() && !it.isSearchUrl() }
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.takeIf { it.isNotBlank() && !it.isSearchUrl() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() && !it.isSearchUrl() }
                ?.takeIf { it.contains("soundcloud.com", ignoreCase = true) }
            ?: scanAllMetadataForUrl(metadata)?.takeIf { it.contains("soundcloud.com", ignoreCase = true) && !it.isSearchUrl() }

        val expandedUrl = expandShortUrlIfNeeded(rawSourceUrl)
        val username = extractSoundCloudUsername(expandedUrl)
            ?: extractSoundCloudUsername(rawSourceUrl)
            ?: return null
        return lookupSoundCloudAvatar(username)
    }

    private fun extractSoundCloudUsername(url: String?): String? {
        if (url.isNullOrBlank() || url.isSearchUrl()) return null
        val decoded = decodeUrlIfNeeded(url.trim())
        if (decoded.isSearchUrl()) return null
        return try {
            val uri = URI(decoded)
            val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
            if (host != "soundcloud.com" && host != "m.soundcloud.com") return null
            val segments = pathSegments(uri)
            if (segments.any { it.equals("search", ignoreCase = true) }) return null
            segments.firstOrNull()?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun lookupSoundCloudAvatar(username: String): String? {
        if (username.isBlank() || username.equals("search", ignoreCase = true)) return null
        cacheGet(soundCloudAvatarCache, username)?.let { return it }
        val profileUrl = "https://soundcloud.com/$username"
        return try {
            val body = client.get(profileUrl) {
                headers.append("User-Agent", DESKTOP_USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9")
            }.bodyAsText()
            val matched = extractSoundCloudAvatarFromHtml(body)
            cachePut(soundCloudAvatarCache, username, matched)
            matched
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun extractSoundCloudAvatarFromHtml(html: String): String? {
        val cleanedHtml = html.replace("\\/", "/").replace("&amp;", "&")
        val patterns = listOf(
            Regex("""https://i[12]\.sndcdn\.com/avatars-[^\s"'<>\\]+"""),
            Regex("""https://a[12]\.sndcdn\.com/avatars-[^\s"'<>\\]+"""),
            Regex("""https://[a-z]\.sndcdn\.com/avatars-[^\s"'<>\\]+"""),
            Regex("""["'](https://[^"']*sndcdn\.com/avatars-[^"']+)["']"""),
        )
        for (pattern in patterns) {
            val rawUrl = pattern.find(cleanedHtml)?.value ?: continue
            return rawUrl.substringBefore('?')
        }
        return null
    }

    // --- Browser, metadata scan & direct artist URL helpers ---

    private fun browserPageUrl(metadata: MediaMetadata, extraValues: List<String> = emptyList()): String? {
        val candidates = buildList {
            addAll(extraValues)
            listOf(
                METADATA_KEY_MEDIA_URI,
                METADATA_KEY_SOURCE_URL,
                MediaMetadata.METADATA_KEY_MEDIA_ID,
                MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE,
                MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION,
                MediaMetadata.METADATA_KEY_ARTIST,
                MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
                MediaMetadata.METADATA_KEY_AUTHOR,
                MediaMetadata.METADATA_KEY_TITLE,
                MediaMetadata.METADATA_KEY_ALBUM,
                MediaMetadata.METADATA_KEY_GENRE,
                MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI,
                MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
                MediaMetadata.METADATA_KEY_ART_URI,
            ).forEach { key ->
                safeGetString(metadata, key)?.takeIf { it.isNotBlank() }?.let(::add)
            }
            metadata.keySet().forEach { key ->
                safeGetString(metadata, key)?.takeIf { it.isNotBlank() }?.let(::add)
            }
        }

        for (candidate in candidates) {
            val url = Regex("https?://[^\\s\"<>]+").find(candidate)?.value
                ?: candidate.takeIf { it.startsWith("http", ignoreCase = true) }
                ?: continue
            val cleaned = url.trim().trimEnd(')', ',', ']', '"', '\'')
            if (cleaned.isSearchUrl()) continue
            if (SKIP_HOSTS.any { host -> cleaned.contains(host, ignoreCase = true) }) continue
            if (MEDIA_HOSTS.any { host -> cleaned.contains(host, ignoreCase = true) }) {
                return toDirectRpcMediaUrl(cleaned)
            }
        }
        return null
    }

    private fun firstMetadataUrl(
        metadata: MediaMetadata,
        extraValues: List<String> = emptyList(),
    ): String? {
        extraValues.firstOrNull { it.isValidMediaUrl() && !it.isSearchUrl() }?.let { return it }
        listOf(
            METADATA_KEY_MEDIA_URI,
            METADATA_KEY_SOURCE_URL,
            MediaMetadata.METADATA_KEY_MEDIA_ID,
        ).forEach { key ->
            safeGetString(metadata, key)?.takeIf { it.isValidMediaUrl() && !it.isSearchUrl() }?.let { return it }
        }
        return scanAllMetadataForUrl(metadata)?.takeIf { !it.isSearchUrl() }
    }

    private fun scanAllMetadataForUrl(metadata: MediaMetadata): String? {
        val keys = listOf(
            MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_ARTIST,
            MediaMetadata.METADATA_KEY_ALBUM, MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
            MediaMetadata.METADATA_KEY_AUTHOR, MediaMetadata.METADATA_KEY_GENRE,
            MediaMetadata.METADATA_KEY_MEDIA_ID,
        )
        for (key in keys) {
            val value = safeGetString(metadata, key)?.trim()
            if (!value.isNullOrEmpty() && value.isValidMediaUrl() && !value.isSearchUrl()) return value
        }
        return null
    }

    private fun normalizeMediaUrl(url: String, packageName: String?): String? {
        val trimmed = decodeUrlIfNeeded(url.trim())
        if (trimmed.isSearchUrl()) return null
        if (trimmed.contains("/browse/")) return toDirectRpcMediaUrl(trimmed)
        if (YouTubeResolver.isYoutubeFamilyUrl(trimmed) || MediaServiceResolver.isYouTube(packageName)) {
            return YouTubeResolver.toRpcUrl(trimmed)?.takeIf { !it.isSearchUrl() }
        }
        return canonicalizeDirectMediaHostUrl(trimmed)?.takeIf { !it.isSearchUrl() }
    }

    private fun extractDirectYouTubeUrl(metadata: MediaMetadata): String? {
        findVideoIdInMetadata(metadata)?.let { return "https://youtu.be/$it" }

        fun fromRaw(raw: String?): String? {
            if (raw.isNullOrBlank() || raw.isSearchUrl()) return null
            val decoded = decodeUrlIfNeeded(raw.trim())
            if (YouTubeResolver.isYoutubeFamilyUrl(decoded)) {
                return YouTubeResolver.toRpcUrl(decoded)?.takeIf { !it.isSearchUrl() }
            }
            YouTubeResolver.extractVideoId(decoded)?.let { return "https://youtu.be/$it" }
            return null
        }

        val mediaId = safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.trim()
        fromRaw(mediaId)?.let { return it }
        fromRaw(firstMetadataUrl(metadata))?.let { return it }

        if (!mediaId.isNullOrEmpty() && !mediaId.isSearchUrl()) {
            YouTubeResolver.extractChannelId(mediaId)?.let { return "https://www.youtube.com/channel/$it" }
            YouTubeResolver.extractPlaylistId(mediaId)?.let { return "https://www.youtube.com/playlist?list=$it" }
            val id = mediaId.substringAfterLast(":").substringAfterLast("/")
                .substringBefore('?').substringBefore('&')
            if (YouTubeResolver.isValidVideoId(id)) return "https://youtu.be/$id"
            if (YouTubeResolver.isValidVideoId(mediaId)) return "https://youtu.be/$mediaId"
        }

        val youtubeKeys = listOf(
            "youtube_url", "video_url", "source_url", "media_url", "content_url",
            "yt_url", "youtube_video_url", "youtube_watch_url",
        )
        for (key in youtubeKeys) {
            fromRaw(safeGetString(metadata, key))?.let { return it }
        }
        return null
    }

    /** Resolves a direct/canonical artist or channel URL without falling back to search URLs. */
    suspend fun getArtistUrl(metadata: MediaMetadata, packageName: String?): String? {
        val artist = getArtistOrAuthor(metadata)
        if (artist.isNullOrEmpty()) return null

        val artists = getAllArtists(metadata)
        val rawArtistString = safeGetString(metadata, MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_AUTHOR)?.takeIf { it.isNotBlank() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
        val collaborators = parseCollaboratingArtists(rawArtistString)
        val isMultiArtist = artists.size > 1 || collaborators.size > 1
        val pkg = packageName?.lowercase().orEmpty()

        val rawSourceUrl = safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.takeIf { it.isNotBlank() && !it.isSearchUrl() }
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.takeIf { it.isNotBlank() && !it.isSearchUrl() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() && !it.isSearchUrl() }
        val sourceUrl = if (rawSourceUrl?.contains("on.soundcloud.com", ignoreCase = true) == true) {
            expandShortUrlIfNeeded(rawSourceUrl) ?: rawSourceUrl
        } else {
            rawSourceUrl
        }

        val parsedArtistUrl = when {
            "soundcloud" in pkg -> extractPathSegmentUrl(
                sourceUrl = sourceUrl,
                hostMarker = "soundcloud.com",
                segmentIndex = 0,
                prefix = "https://soundcloud.com/",
            )
            "spotify" in pkg -> spotifyArtistUrl(sourceUrl)
            "bandcamp" in pkg -> bandcampArtistUrl(sourceUrl)
            "youtube" in pkg || "ymusic" in pkg || "simpmusic" in pkg ||
                    "vimusic" in pkg || "innertune" in pkg -> youtubeArtistUrl(sourceUrl)
            "spotube" in pkg -> if (sourceUrl?.contains("spotify.com") == true) {
                spotifyArtistUrl(sourceUrl)
            } else {
                youtubeArtistUrl(sourceUrl)
            }
            "deezer" in pkg -> extractSlugAfterKey(sourceUrl, "deezer.com", "artist", "https://www.deezer.com/artist/")
            "apple" in pkg -> appleMusicArtistUrl(sourceUrl)
            // StreetVoice uses channel IDs/slugs in URLs; never guess profile links or search URLs.
            "streetvoice" in pkg -> streetVoiceArtistUrl(sourceUrl)
            "tidal" in pkg -> extractSlugAfterKey(sourceUrl, "tidal.com", "artist", "https://tidal.com/artist/")
            else -> null
        }
        if (parsedArtistUrl != null && !parsedArtistUrl.isSearchUrl()) return parsedArtistUrl

        if (MediaServiceResolver.isYouTube(packageName) && !isMultiArtist) {
            val video = resolveYouTubeVideo(metadata)
            if (video != null && video.channelUrl.isNotBlank() && !video.channelUrl.isSearchUrl()) {
                return video.channelUrl
            }
        }

        // SoundCloud / StreetVoice: construct direct channel URL from artist name
        // instead of falling through to search URLs. Slugify + encode for CJK/non-ASCII safety.
        if (artist.isNotBlank()) {
            val username = artist.trim()
            if (username.isNotBlank()) {
                val encoded = URLEncoder.encode(slugifyUrlSegment(username), StandardCharsets.UTF_8.name())
                when {
                    "soundcloud" in pkg -> return "https://soundcloud.com/$encoded"
                    "streetvoice" in pkg -> return "https://streetvoice.com/$encoded"
                }
            }
        }

        return null
    }

    private fun parseCollaboratingArtists(rawArtistString: String?): List<String> {
        if (rawArtistString.isNullOrBlank()) return emptyList()
        return splitArtists(rawArtistString)
    }

    private fun youtubeArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl?.let { YouTubeResolver.unwrapYmusicUrl(decodeUrlIfNeeded(it)) } ?: return null
        if (!YouTubeResolver.isYoutubeFamilyUrl(url) || url.isSearchUrl()) return null
        return YouTubeResolver.extractChannelUrl(url)?.takeIf { !it.isSearchUrl() }
    }

    private fun spotifyArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null
        if (!url.contains("spotify.com") || url.isSearchUrl()) return null
        return try {
            val segments = pathSegments(URI(url))
            val typeIndex = segments.indexOfFirst { it in listOf("artist", "album", "playlist") }
            if (typeIndex != -1 && segments.size > typeIndex + 1) {
                "https://open.spotify.com/${segments[typeIndex]}/${segments[typeIndex + 1]}"
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun bandcampArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null
        if (!url.contains("bandcamp.com") || url.isSearchUrl()) return null
        return try {
            val host = URI(url).host?.lowercase() ?: return null
            if (host.endsWith(".bandcamp.com") && host != "bandcamp.com") "https://$host" else null
        } catch (_: Exception) {
            null
        }
    }

    private fun appleMusicArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null
        if (!url.contains("music.apple.com") || url.isSearchUrl()) return null
        return try {
            val segments = pathSegments(URI(url))
            val artistIndex = segments.indexOf("artist")
            if (artistIndex != -1 && segments.size > artistIndex + 1) {
                val storefront = if (artistIndex >= 1) segments[0] else "us"
                val primary = segments[artistIndex + 1]
                val maybeId = segments.getOrNull(artistIndex + 2)?.takeIf { it.all(Char::isDigit) }
                val artistPath = if (maybeId != null) "$primary/$maybeId" else primary
                "https://music.apple.com/$storefront/artist/$artistPath"
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun streetVoiceArtistUrl(sourceUrl: String?): String? {
        val channelId = extractStreetVoiceChannelId(sourceUrl) ?: return null
        return "https://streetvoice.com/$channelId"
    }

    private fun extractPathSegmentUrl(
        sourceUrl: String?,
        hostMarker: String,
        segmentIndex: Int,
        prefix: String,
    ): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null
        if (!url.contains(hostMarker, ignoreCase = true) || url.isSearchUrl()) return null
        return try {
            val segments = pathSegments(URI(url))
            if (segments.any { it.equals("search", ignoreCase = true) }) return null
            segments.getOrNull(segmentIndex)
                ?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
                ?.let { "$prefix$it" }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractSlugAfterKey(
        sourceUrl: String?,
        hostMarker: String,
        keySegment: String,
        prefix: String,
    ): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null
        if (!url.contains(hostMarker, ignoreCase = true) || url.isSearchUrl()) return null
        return try {
            val segments = pathSegments(URI(url))
            if (segments.any { it.equals("search", ignoreCase = true) }) return null
            val idx = segments.indexOf(keySegment)
            if (idx != -1 && segments.size > idx + 1) "$prefix${segments[idx + 1]}" else null
        } catch (_: Exception) {
            null
        }
    }

    // API 1+ string charset overload keeps minSdk 26 free of API 33 Charset lint warnings.
    private fun decodeUrlIfNeeded(value: String): String {
        if (!value.contains('%')) return value
        return try {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            value
        }
    }

    private fun pathSegments(uri: URI): List<String> =
        (uri.path ?: "").split("/").filter { it.isNotEmpty() }

    private fun isSingleNonProfileSection(segments: List<String>): Boolean =
        segments.size == 1 && segments.first().lowercase() in NON_PROFILE_SECTION_SLUGS

    private fun String?.isValidMediaUrl(): Boolean {
        if (this.isNullOrBlank()) return false
        val lower = lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://")
    }

    private fun String.isSearchUrl(): Boolean {
        val lower = lowercase()
        return lower.contains("/results?search_query=") ||
                lower.contains("/search?") ||
                lower.contains("/search/") ||
                lower.endsWith("/search") ||
                lower.contains("search_query=") ||
                lower.contains("?q=") ||
                lower.contains("&q=") ||
                lower.contains("?keyword=") ||
                lower.contains("&keyword=") ||
                lower.contains("?search=") ||
                lower.contains("&search=")
    }
}