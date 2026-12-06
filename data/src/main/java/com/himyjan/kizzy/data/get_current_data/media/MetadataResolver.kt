package com.himyjan.kizzy.data.get_current_data.media

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.media.MediaMetadata
import com.himyjan.kizzy.data.rpc.MediaServiceResolver
import com.himyjan.kizzy.data.rpc.YouTubeChannelAvatarResolver
import com.himyjan.kizzy.data.rpc.YouTubeResolver
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.resources.Trimable
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import jakarta.inject.Inject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Resolves metadata fields, cover art, collaborating artists, and direct/canonical
 * track, album, playlist, artist, and watch URLs from Android [MediaMetadata].
 *
 * - Enforces direct/canonical link resolution across all [MEDIA_HOSTS].
 * - Rejects search URLs, static/legal pages (such as `/pages` or `/pages/privacy`),
 *   and non-profile hub segments across all supported platforms.
 * - Uses StreetVoice channel IDs (`/<channelId>/songs/<trackId>`, `/<channelId>/`, etc.)
 *   from direct URLs and never derives channel IDs from display names or search queries.
 * - Supports SoundCloud sets, `?in=` set references, `on.soundcloud.com` short links,
 *   and Option A lookup when no direct URL exists in metadata.
 */
class MetadataResolver @Inject constructor(
    private val logger: Logger,
    private val client: HttpClient,
) : Trimable {

    // Register with the global trim-memory registry so App.onTrimMemory can evict
    // cached string entries when the process enters background under Android 18
    // cgroup v2 memory limits.
    init {
        MetadataResolver.register(this)
    }

    /**
     * Trim all string caches when system memory is low.
     *
     * Android 18 (API 38) calls [onTrimMemory] when the app enters background or the system
     * is under memory pressure. On background/critical levels, clear all cached string entries
     * (avatar URLs, short URL redirects, track lookups, SoundCloud search results) so they
     * are not retained while the process runs as a background foreground service under a
     * cgroup v2 memory limit.
     */
    override fun onTrimMemory(level: Int) {
        if (level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            streetVoiceAvatarCache.clear()
            soundCloudAvatarCache.clear()
            youtubeChannelAvatarCache.clear()
            shortUrlRedirectCache.clear()
            soundCloudSearchTrackCache.clear()
        } else if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            // Running low: evict expired entries only, keep hot entries for quick resume.
            val now = System.currentTimeMillis()
            streetVoiceAvatarCache.entries.filter { now - it.value.timestamp > AVATAR_CACHE_TTL_MS }.forEach { streetVoiceAvatarCache.remove(it.key) }
            soundCloudAvatarCache.entries.filter { now - it.value.timestamp > AVATAR_CACHE_TTL_MS }.forEach { soundCloudAvatarCache.remove(it.key) }
            youtubeChannelAvatarCache.entries.filter { now - it.value.timestamp > AVATAR_CACHE_TTL_MS }.forEach { youtubeChannelAvatarCache.remove(it.key) }
            shortUrlRedirectCache.entries.filter { now - it.value.timestamp > SHORT_LINK_CACHE_TTL_MS }.forEach { shortUrlRedirectCache.remove(it.key) }
            soundCloudSearchTrackCache.entries.filter { now - it.value.timestamp > TRACK_LOOKUP_CACHE_TTL_MS }.forEach { soundCloudSearchTrackCache.remove(it.key) }
        }
    }

    companion object {
        private const val METADATA_KEY_SOURCE_URL = "android.media.metadata.SOURCE_URL"
        private const val METADATA_KEY_MEDIA_URI = "android.media.metadata.MEDIA_URI"
        private const val METADATA_KEY_MEDIA_ID = "android.media.metadata.MEDIA_ID"

        private const val AVATAR_CACHE_TTL_MS = 10L * 60L * 1_000L
        private const val SHORT_LINK_CACHE_TTL_MS = 30L * 60L * 1_000L
        private const val TRACK_LOOKUP_CACHE_TTL_MS = 30L * 60L * 1_000L
        private const val CHANNEL_NAME_CACHE_TTL_MS = 30L * 60L * 1_000L
        private const val SOUNDCLOUD_SEARCH_TIMEOUT_MS = 15_000L
        private const val MAX_CACHE_ENTRIES = 128
        private const val CHANNEL_ID_PREFIX = "UC"
        private const val MIN_CHANNEL_ID_LENGTH = 22
        private const val MIN_PLAYLIST_ID_LENGTH = 10

        /** Registry of all live [MetadataResolver] instances for trim-all. */
        private val instances = ConcurrentHashMap<MetadataResolver, AtomicReference<Boolean>>()

        /** Register an instance so [trimAll] can reach it. */
        fun register(instance: MetadataResolver) {
            instances[instance] = AtomicReference(true)
        }

        /** Unregister when the instance is no longer needed. */
        fun unregister(instance: MetadataResolver) {
            instances.remove(instance)
        }

        /** Trim every registered cache instance according to [level]. */
        fun trimAll(level: Int) {
            instances.keys.forEach { it.onTrimMemory(level) }
        }

        // Non-string MediaMetadata keys that must never be passed to getString().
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

        // Top-level non-profile / static / site section slugs across media hosts.
        private val NON_PROFILE_SECTION_SLUGS = setOf(
            "tracks", "sets", "search", "discover", "sessions",
            "music", "discovery", "activity", "songs", "playlists", "albums",
            "you", "stream", "upload", "settings", "messages", "notifications", "pro",
            "pages", "terms", "terms-of-use", "privacy", "cookies", "imprint",
            "legal", "help", "support", "about", "jobs", "press", "creators",
            "artists", "labels", "developers", "community", "charts", "popular",
            "genres", "account", "login", "signup", "download", "apps", "feed",
        )

        // Secondary/static/legal slugs that should never be treated as a track, album, or playlist.
        private val NON_MEDIA_SUBPAGE_SLUGS = setOf(
            "privacy", "terms", "terms-of-use", "cookies", "imprint",
            "legal", "help", "support", "about", "jobs", "press", "contact",
            "policy", "policies", "faq", "status", "download", "apps",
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
    private val youtubeChannelAvatarCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val shortUrlRedirectCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val channelNameLookupCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val soundCloudSearchTrackCache = ConcurrentHashMap<String, CachedStringEntry>()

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
        if (!decoded.isUsableDirectUrl()) return null
        val canonicalized = canonicalizeDirectMediaHostUrl(decoded) ?: return null
        if (!canonicalized.isUsableDirectUrl()) return null

        YouTubeResolver.toRpcUrl(canonicalized)?.let { ytUrl ->
            if (ytUrl.isUsableDirectUrl()) return ytUrl
        }

        return canonicalized.takeIf { it.isUsableDirectUrl() }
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
        if (sourceUrl != null && sourceUrl.isUsableDirectUrl()) {
            normalizeMediaUrl(sourceUrl, packageName)?.let { return it }
        }
        val customKeys = listOf(
            "youtube_url", "video_url", "source_url", "media_url", "content_url",
            "spotify_url", "apple_music_url", "deezer_url", "soundcloud_url", "streetvoice_url",
        )
        for (key in customKeys) {
            val value = safeGetString(metadata, key)?.trim()
            if (value != null && value.isUsableDirectUrl()) {
                normalizeMediaUrl(value, packageName)?.let { return it }
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            if (url.isUsableDirectUrl()) {
                normalizeMediaUrl(url, packageName)?.let { return it }
            }
        }
        extraValues.firstOrNull { it.isUsableDirectUrl() }?.let { url ->
            normalizeMediaUrl(url, packageName)?.let { return it }
        }
        if (MediaServiceResolver.isYouTube(packageName)) {
            extractDirectYouTubeUrl(metadata)?.let { url ->
                normalizeMediaUrl(url, packageName)?.let { return it }
            }
            return null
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
            if (value.isEmpty() || !value.isUsableDirectUrl()) continue
            if (value.isValidMediaUrl() || value.startsWith("spotify:track:", ignoreCase = true)) {
                resolveTrackUrl(value, packageName)?.let { return it }
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            if (url.isUsableDirectUrl()) {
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
            if (value.isEmpty() || !value.isUsableDirectUrl()) continue
            val isRawAlbumId = value.startsWith("MPREb", ignoreCase = true) ||
                    value.startsWith("OLAK5uy", ignoreCase = true) ||
                    value.startsWith("spotify:album:", ignoreCase = true)
            if (value.isValidMediaUrl() || isRawAlbumId) {
                resolveAlbumUrl(value, packageName)?.let { return it }
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            if (url.isUsableDirectUrl()) {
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
            if (value.isEmpty() || !value.isUsableDirectUrl()) continue
            val isRawPlaylistId = value.startsWith("spotify:playlist:", ignoreCase = true) ||
                    value.startsWith("VLPL", ignoreCase = true) ||
                    value.startsWith("VLRDCLAK", ignoreCase = true)
            if (value.isValidMediaUrl() || isRawPlaylistId) {
                resolvePlaylistUrl(value, packageName)?.let { return it }
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            if (url.isUsableDirectUrl()) {
                resolvePlaylistUrl(url, packageName)?.let { return it }
            }
        }
        return null
    }

    // --- Per-host canonicalization across MEDIA_HOSTS ---

    /**
     * Normalizes URLs across [MEDIA_HOSTS] into direct/canonical links and rejects
     * bare root pages, search URLs, static/legal pages (like `/pages` or `/pages/privacy`),
     * and non-profile hub segments.
     */
    private fun canonicalizeDirectMediaHostUrl(rawUrl: String): String? {
        val trimmed = decodeUrlIfNeeded(rawUrl.trim())
        if (!trimmed.isUsableDirectUrl()) return null

        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }

        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        val segments = pathSegments(uri)
        if (segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS }) return null

        return when {
            host == "youtube.com" || host == "m.youtube.com" || host == "music.youtube.com" ||
                    host == "youtu.be" || host == "ymusicapp.com" ->
                canonicalYouTubeFamilyUrl(trimmed, uri, segments)

            host == "open.spotify.com" || host == "play.spotify.com" ->
                canonicalSpotifyPathUrl(segments)

            host == "music.apple.com" || host == "itunes.apple.com" ->
                canonicalAppleMusicUrl(uri, segments)

            // SoundCloud short links: preserve direct short code path; expanded in suspending helpers.
            host == "on.soundcloud.com" ->
                segments.firstOrNull()
                    ?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
                    ?.let { "https://on.soundcloud.com/$it" }

            // SoundCloud: preserve /<creator>, /<creator>/<track>, /<creator>/sets/<set>, or /<creator>/albums/<album>.
            host == "soundcloud.com" || host == "m.soundcloud.com" ->
                canonicalSoundCloudUrl(segments)

            // StreetVoice: use actual channel ID (`/<channelId>/songs/<trackId>`, `/<channelId>/`, etc.); never display name.
            host == "streetvoice.com" || host == "m.streetvoice.com" ->
                canonicalStreetVoiceUrl(segments)

            host == "bandcamp.com" || host.endsWith(".bandcamp.com") ->
                canonicalBandcampUrl(trimmed, host, segments)

            host == "deezer.com" || host.endsWith(".deezer.com") ->
                canonicalTypeIdUrl(segments, setOf("track", "album", "playlist", "artist"), "https://www.deezer.com")

            host == "tidal.com" || host == "listen.tidal.com" ->
                canonicalTypeIdUrl(segments, setOf("track", "album", "playlist", "artist"), "https://tidal.com")

            host == "bilibili.com" || host == "m.bilibili.com" -> {
                val videoIdx = segments.indexOf("video")
                if (videoIdx != -1 && segments.size > videoIdx + 1) {
                    "https://www.bilibili.com/video/${segments[videoIdx + 1]}"
                } else null
            }
            host == "b23.tv" ->
                segments.firstOrNull()
                    ?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
                    ?.let { "https://b23.tv/$it" }

            host == "nicovideo.jp" || host == "sp.nicovideo.jp" -> {
                val watchIdx = segments.indexOf("watch")
                if (watchIdx != -1 && segments.size > watchIdx + 1) {
                    "https://www.nicovideo.jp/watch/${segments[watchIdx + 1]}"
                } else null
            }
            host == "nico.ms" ->
                segments.firstOrNull()
                    ?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
                    ?.let { "https://www.nicovideo.jp/watch/$it" }

            MEDIA_HOSTS.any { allowed ->
                val cleanAllowed = allowed.removePrefix("www.")
                host == cleanAllowed || host.endsWith(".$cleanAllowed") || trimmed.contains(allowed, ignoreCase = true)
            } -> {
                if (segments.isEmpty()) return null
                if (segments.first().lowercase() in NON_PROFILE_SECTION_SLUGS) return null
                "https://$host/${segments.joinToString("/")}"
            }

            else -> null
        }
    }

    /**
     * Normalizes StreetVoice URLs using the channel ID (`slug`) from the path—for example
     * `/<channelId>/songs/<trackId>`, `/<channelId>/`, `/<channelId>/songs/album/<albumId>`,
     * or `/<channelId>/playlists/<playlistId>`. Rejects search URLs and non-profile/static sections.
     */
    private fun canonicalStreetVoiceUrl(segments: List<String>): String? {
        if (segments.isEmpty() || isSingleNonProfileSection(segments)) return null
        if (segments.any { it.equals("search", ignoreCase = true) || it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS }) {
            return null
        }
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

    /** Normalizes SoundCloud creator, track, set, and album paths while rejecting `/pages`, static pages, and search hubs. */
    private fun canonicalSoundCloudUrl(segments: List<String>): String? {
        if (segments.isEmpty() || isSingleNonProfileSection(segments)) return null
        if (segments.any { it.equals("search", ignoreCase = true) || it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS }) {
            return null
        }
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

    /** Extracts a SoundCloud `/<creator>/sets/<set>` URL from `?in=...` when present on a track URL. */
    private fun extractSoundCloudSetUrlFromQuery(rawUrl: String): String? {
        val decoded = decodeUrlIfNeeded(rawUrl.trim())
        if (!decoded.isUsableDirectUrl()) return null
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
        if (parts.size >= 3 &&
            parts[0].lowercase() !in NON_PROFILE_SECTION_SLUGS &&
            parts[1].equals("sets", ignoreCase = true)
        ) {
            return "https://soundcloud.com/${parts.joinToString("/")}"
        }
        return null
    }

    private fun canonicalYouTubeFamilyUrl(trimmed: String, uri: URI, segments: List<String>): String? {
        val browseIdx = segments.indexOf("browse")
        if (browseIdx != -1 && segments.size > browseIdx + 1) {
            val browseId = segments[browseIdx + 1].trim()
            if (browseId.isNotEmpty()) {
                return "https://music.youtube.com/browse/$browseId"
            }
        }

        YouTubeResolver.toRpcUrl(trimmed)?.takeIf { it.isUsableDirectUrl() }?.let { return it }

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
        val firstSlug = segments.firstOrNull()?.lowercase() ?: return null
        if (firstSlug in NON_PROFILE_SECTION_SLUGS) return null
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
        if (!trimmed.isUsableDirectUrl()) return null
        val lower = trimmed.lowercase()

        if (lower.startsWith("spotify:track:")) {
            val id = trimmed.substringAfter("spotify:track:").substringBefore('?').trim()
            if (id.isNotBlank()) return "https://open.spotify.com/track/$id"
        }

        if (YouTubeResolver.isYoutubeFamilyUrl(trimmed)) {
            return YouTubeResolver.toRpcUrl(trimmed)?.takeIf { it.isUsableDirectUrl() }
        }

        return canonicalizeDirectMediaHostUrl(trimmed)?.takeIf { it.isUsableDirectUrl() }
    }

    private fun resolveAlbumUrl(url: String, packageName: String?): String? {
        val trimmed = decodeUrlIfNeeded(url.trim())
        if (!trimmed.isUsableDirectUrl()) return null
        val lower = trimmed.lowercase()

        if (trimmed.startsWith("MPREb", ignoreCase = true)) {
            val id = trimmed.substringBefore('?').substringBefore('&').substringBefore('/')
            if (id.isNotBlank()) return "https://music.youtube.com/browse/$id"
        }

        if (trimmed.startsWith("OLAK5uy", ignoreCase = true)) {
            val id = trimmed.substringBefore('?').substringBefore('&').substringBefore('/')
            if (id.isNotBlank()) return "https://music.youtube.com/playlist?list=$id"
        }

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

        val canonical = canonicalizeDirectMediaHostUrl(trimmed)?.takeIf { it.isUsableDirectUrl() } ?: return null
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
        if (!trimmed.isUsableDirectUrl()) return null
        val lower = trimmed.lowercase()

        if (trimmed.startsWith("VLPL", ignoreCase = true) || trimmed.startsWith("VLRDCLAK", ignoreCase = true)) {
            val listId = trimmed.removePrefix("VL").removePrefix("vl")
                .substringBefore('?').substringBefore('&').substringBefore('/')
            if (listId.isNotBlank()) return "https://music.youtube.com/playlist?list=$listId"
        }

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

        if (lower.contains("soundcloud.com")) {
            extractSoundCloudSetUrlFromQuery(trimmed)?.takeIf { it.isUsableDirectUrl() }?.let { return it }
        }

        val canonical = canonicalizeDirectMediaHostUrl(trimmed)?.takeIf { it.isUsableDirectUrl() } ?: return null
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

    // --- Short-link expansion, Option A SoundCloud search lookup & YouTube media resolution ---

    /** Expands short redirect links such as `on.soundcloud.com/...` when possible, caching results. */
    private suspend fun expandShortUrlIfNeeded(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() && it.isUsableDirectUrl() } ?: return null
        val decoded = decodeUrlIfNeeded(trimmed)
        if (!decoded.isUsableDirectUrl()) return null
        if (!decoded.contains("on.soundcloud.com", ignoreCase = true)) {
            return canonicalizeDirectMediaHostUrl(decoded)?.takeIf { it.isUsableDirectUrl() }
        }

        cacheGet(shortUrlRedirectCache, decoded, SHORT_LINK_CACHE_TTL_MS)?.let { cached ->
            return cached.takeIf { it.isUsableDirectUrl() }
        }

        return try {
            val response = client.get(decoded) {
                headers.append("User-Agent", DESKTOP_USER_AGENT)
            }
            val finalUrl = response.request.url.toString()
            if (!finalUrl.isUsableDirectUrl()) return null
            val normalized = canonicalizeDirectMediaHostUrl(finalUrl)?.takeIf { it.isUsableDirectUrl() }
            cachePut(shortUrlRedirectCache, decoded, normalized, SHORT_LINK_CACHE_TTL_MS)
            normalized
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.v("MetadataResolver", "Short link expansion failed for $decoded: ${e.message}")
            canonicalizeDirectMediaHostUrl(decoded)?.takeIf { it.isUsableDirectUrl() }
        }
    }

    /**
     * Option A lookup for SoundCloud: when no direct URL exists in [MediaMetadata], searches
     * SoundCloud and extracts a real `/<creator>/<track>` link. Returns `null` on miss or error—
     * never guessing slugs, returning a `/search/` URL, or picking up `/pages/...` links.
     */
    private suspend fun lookupSoundCloudTrackUrlByMetadata(metadata: MediaMetadata): String? {
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist = getPrimaryArtist(metadata)?.trim().orEmpty()
        if (title.isEmpty() && artist.isEmpty()) return null

        val query = listOf(artist, title).filter { it.isNotEmpty() }.joinToString(" ").trim()
        val cacheKey = query.lowercase()
        cacheGet(soundCloudSearchTrackCache, cacheKey, TRACK_LOOKUP_CACHE_TTL_MS)?.let { cached ->
            return cached.takeIf { it.isUsableDirectUrl() }
        }

        return try {
            val html = withTimeoutOrNull(SOUNDCLOUD_SEARCH_TIMEOUT_MS) {
                client.get("https://soundcloud.com/search/sounds") {
                    parameter("q", query)
                    headers.append("User-Agent", DESKTOP_USER_AGENT)
                    headers.append("Accept-Language", "en-US,en;q=0.9")
                }.bodyAsText()
            }
            if (html == null) {
                logger.v("MetadataResolver", "SoundCloud search timed out (>${SOUNDCLOUD_SEARCH_TIMEOUT_MS}ms) for '$query'")
                cachePut(soundCloudSearchTrackCache, cacheKey, null, TRACK_LOOKUP_CACHE_TTL_MS)
                return null
            }

            val resolvedTrack = extractFirstSoundCloudTrackUrlFromHtml(html)
            logger.d("SoundCloud", "Option A lookup for '$query' -> ${resolvedTrack ?: "null"}")
            cachePut(soundCloudSearchTrackCache, cacheKey, resolvedTrack, TRACK_LOOKUP_CACHE_TTL_MS)
            resolvedTrack
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.v("MetadataResolver", "SoundCloud track lookup failed for '$query': ${e.message}")
            null
        }
    }

    private fun extractFirstSoundCloudTrackUrlFromHtml(html: String): String? {
        val cleaned = html.replace("\\/", "/").replace("&amp;", "&")
        val matches = Regex("""https?://(?:m\.|www\.)?soundcloud\.com/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+""")
            .findAll(cleaned)
            .map { decodeUrlIfNeeded(it.value).replace("://www.", "://").replace("://m.", "://") }
            .map { if (it.startsWith("http://")) "https://${it.removePrefix("http://")}" else it }

        for (candidate in matches) {
            if (!candidate.isUsableDirectUrl()) continue
            val uri = try {
                URI(candidate)
            } catch (_: Exception) {
                continue
            }
            val segments = pathSegments(uri)
            if (segments.size < 2) continue
            val creator = segments[0].lowercase()
            val trackSlug = segments[1].lowercase()
            if (creator in NON_PROFILE_SECTION_SLUGS) continue
            if (trackSlug in NON_MEDIA_SUBPAGE_SLUGS ||
                trackSlug in setOf("sets", "albums", "tracks", "likes", "reposts", "followers", "following")
            ) {
                continue
            }
            return "https://soundcloud.com/${segments[0]}/${segments[1]}"
        }
        return null
    }

    /**
     * Option A lookup for StreetVoice: when no direct URL exists in [MediaMetadata], searches
     * StreetVoice and extracts a real `/<channelId>/songs/<trackId>` link. Returns `null` on miss
     * or error—never guessing slugs, returning a `/search/` URL, or picking up `/pages/...` links.
     */
    private suspend fun lookupStreetVoiceTrackUrlByMetadata(metadata: MediaMetadata): String? {
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist = getPrimaryArtist(metadata)?.trim().orEmpty()
        if (title.isEmpty() && artist.isEmpty()) return null

        val query = listOf(artist, title).filter { it.isNotEmpty() }.joinToString(" ").trim()
        val cacheKey = query.lowercase()
        cacheGet(soundCloudSearchTrackCache, cacheKey, TRACK_LOOKUP_CACHE_TTL_MS)?.let { cached ->
            return cached.takeIf { it.isUsableDirectUrl() }
        }

        return try {
            val html = withTimeoutOrNull(SOUNDCLOUD_SEARCH_TIMEOUT_MS) {
                client.get("https://streetvoice.com/search/?q=$query") {
                    headers.append("User-Agent", DESKTOP_USER_AGENT)
                    headers.append("Accept-Language", "en-US,en;q=0.9")
                }.bodyAsText()
            }
            if (html == null) {
                logger.v("MetadataResolver", "StreetVoice search timed out (>${SOUNDCLOUD_SEARCH_TIMEOUT_MS}ms) for '$query'")
                cachePut(soundCloudSearchTrackCache, cacheKey, null, TRACK_LOOKUP_CACHE_TTL_MS)
                return null
            }

            val resolvedTrack = extractFirstStreetVoiceTrackUrlFromHtml(html)
            logger.d("StreetVoice", "Option A lookup for '$query' -> ${resolvedTrack ?: "null"}")
            cachePut(soundCloudSearchTrackCache, cacheKey, resolvedTrack, TRACK_LOOKUP_CACHE_TTL_MS)
            resolvedTrack
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.v("MetadataResolver", "StreetVoice track lookup failed for '$query': ${e.message}")
            null
        }
    }

    private fun extractFirstStreetVoiceTrackUrlFromHtml(html: String): String? {
        val cleaned = html.replace("\\/", "/").replace("&amp;", "&")
        val matches = Regex("""https?://(?:m\.|www\.)?streetvoice\.com/[A-Za-z0-9._-]+/songs/[A-Za-z0-9._-]+""")
            .findAll(cleaned)
            .map { decodeUrlIfNeeded(it.value).replace("://www.", "://").replace("://m.", "://") }
            .map { if (it.startsWith("http://")) "https://${it.removePrefix("http://")}" else it }

        for (candidate in matches) {
            if (!candidate.isUsableDirectUrl()) continue
            val uri = try {
                URI(candidate)
            } catch (_: Exception) {
                continue
            }
            val segments = pathSegments(uri)
            if (segments.size < 2) continue
            val channelId = segments[0].lowercase()
            val songSlug = segments[1].lowercase()
            if (channelId in NON_PROFILE_SECTION_SLUGS) continue
            if (songSlug in NON_MEDIA_SUBPAGE_SLUGS) continue
            return "https://streetvoice.com/$channelId/songs/$songSlug"
        }
        return null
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
            if (value.isEmpty() || !value.isUsableDirectUrl()) continue
            val id = YouTubeResolver.extractVideoId(value) ?: continue
            if (YouTubeResolver.isValidVideoId(id)) return id
        }
        return null
    }

    /** Resolves a direct watch/media URL for YouTube, short links, or direct/looked-up track URLs. */
    suspend fun getDirectMediaUrl(metadata: MediaMetadata, packageName: String?): String? {
        if (MediaServiceResolver.isYouTube(packageName)) {
            findVideoIdInMetadata(metadata)?.let { return "https://youtu.be/$it" }
            firstMetadataUrl(metadata)?.let { url ->
                if (YouTubeResolver.isYoutubeFamilyUrl(url) && url.isUsableDirectUrl()) {
                    toDirectRpcMediaUrl(url)?.let { return it }
                }
            }
            val mediaId = safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.trim()
            if (!mediaId.isNullOrEmpty() && mediaId.isUsableDirectUrl()) {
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

        val trackUrl = getTrackUrl(metadata, packageName)?.takeIf { it.isUsableDirectUrl() }
        if (trackUrl != null) {
            if (trackUrl.contains("on.soundcloud.com", ignoreCase = true)) {
                return expandShortUrlIfNeeded(trackUrl)?.let(::toDirectRpcMediaUrl)
            }
            return trackUrl
        }

        val isSoundCloudSession = MediaServiceResolver.isSoundCloud(packageName) ||
                safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.contains("soundcloud.com", ignoreCase = true) == true ||
                safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.contains("soundcloud.com", ignoreCase = true) == true
        if (isSoundCloudSession) {
            return lookupSoundCloudTrackUrlByMetadata(metadata)?.let(::toDirectRpcMediaUrl)
                ?: buildDirectSongUrl(metadata)
        }

        val isStreetVoiceSession = MediaServiceResolver.isStreetVoice(packageName) ||
                safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.contains("streetvoice.com", ignoreCase = true) == true ||
                safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.contains("streetvoice.com", ignoreCase = true) == true
        if (isStreetVoiceSession) {
            return lookupStreetVoiceTrackUrlByMetadata(metadata)?.let(::toDirectRpcMediaUrl)
                ?: buildStreetVoiceSongUrl(metadata)
        }

        logger.d("MetadataResolver", "No direct media URL resolved for pkg=$packageName")
        return null
    }

    /** Looks up a [YouTubeResolver.Video] from an explicit video ID, YouTube URL, or title/artist metadata. */
    suspend fun resolveYouTubeVideo(
        metadata: MediaMetadata,
        extraValues: List<String> = emptyList(),
    ): YouTubeResolver.Video? {
        // Check explicit video IDs first so an exact video ID isn't missed by search or URL parsing.
        val directVideoId = findVideoIdInMetadata(metadata)
            ?: extraValues.firstNotNullOfOrNull { raw ->
                YouTubeResolver.extractVideoId(raw)?.takeIf(YouTubeResolver::isValidVideoId)
            }
        if (directVideoId != null) {
            YouTubeResolver.lookup("https://youtu.be/$directVideoId")?.let { return it }
        }

        val sourceUrl = firstMetadataUrl(metadata, extraValues)
        if (!sourceUrl.isNullOrEmpty() && YouTubeResolver.isYoutubeFamilyUrl(sourceUrl) && sourceUrl.isUsableDirectUrl()) {
            YouTubeResolver.lookup(YouTubeResolver.unwrapYmusicUrl(sourceUrl))?.let { return it }
        }

        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim()
        if (title.isNullOrEmpty()) return null
        val artist = getArtistOrAuthor(metadata)
        return YouTubeResolver.lookupByTitle(title, artist)
    }

    /** Resolves and caches the channel avatar URL for YouTube sessions. */
    suspend fun getChannelAvatarUrl(
        metadata: MediaMetadata,
        packageName: String?,
        extraValues: List<String> = emptyList(),
        avatarResolver: YouTubeChannelAvatarResolver = YouTubeChannelAvatarResolver(logger, client).also {
            YouTubeChannelAvatarResolver.register(it)
        },
    ): String? {
        if (!MediaServiceResolver.isYouTube(packageName)) return null

        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim() ?: "unknown"
        val artist = getArtistOrAuthor(metadata)?.trim() ?: "unknown"

        val video = resolveYouTubeVideo(metadata, extraValues) ?: run {
            logger.v("MediaImage", "Channel avatar: resolveYouTubeVideo returned null for '$title' by $artist")
            return null
        }
        val videoId = YouTubeResolver.extractVideoId(video.watchUrl) ?: run {
            logger.v("MediaImage", "Channel avatar: extractVideoId returned null for watchUrl=${video.watchUrl}")
            return null
        }

        cacheGet(youtubeChannelAvatarCache, videoId)?.let { cached ->
            logger.v("MediaImage", "Channel avatar cache hit for $videoId -> ${cached ?: "null"}")
            return cached
        }

        val avatar = try {
            avatarResolver.resolveAvatarUrl(
                videoId = videoId,
                fallbackChannelUrl = video.channelUrl,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.v("MediaImage", "Channel avatar resolution failed for $videoId: ${e.message}")
            null
        }

        logger.v("MediaImage", "Channel avatar for $videoId: ${avatar ?: "null"}")
        if (avatar != null) {
            cachePut(youtubeChannelAvatarCache, videoId, avatar)
        }
        return avatar
    }

    // --- StreetVoice & SoundCloud avatars ---

    /** Resolves the channel/user avatar URL for StreetVoice sessions using the channel ID from the URL. */
    suspend fun getStreetVoiceChannelAvatarUrl(metadata: MediaMetadata, packageName: String?): String? {
        val isStreetVoiceSession = MediaServiceResolver.isStreetVoice(packageName) ||
                safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.contains("streetvoice.com", ignoreCase = true) == true ||
                safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.contains("streetvoice.com", ignoreCase = true) == true ||
                safeGetString(metadata, METADATA_KEY_MEDIA_ID)?.contains("streetvoice.com", ignoreCase = true) == true
        if (!isStreetVoiceSession) return null

        val artist = safeGetString(metadata, MediaMetadata.METADATA_KEY_ARTIST)?.trim() ?: "unknown"
        val sourceUrl = safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
                ?.takeIf { it.contains("streetvoice.com", ignoreCase = true) }
            ?: scanAllMetadataForUrl(metadata)?.takeIf { it.contains("streetvoice.com", ignoreCase = true) && it.isUsableDirectUrl() }
        logger.d("StreetVoice", "getStreetVoiceChannelAvatarUrl: artist=$artist sourceUrl=$sourceUrl")
        val channelId = extractStreetVoiceChannelId(sourceUrl) ?: return null
        logger.d("StreetVoice", "getStreetVoiceChannelAvatarUrl: channelId=$channelId")
        return lookupStreetVoiceAvatar(channelId)
    }

    private fun extractStreetVoiceChannelId(url: String?): String? {
        if (url.isNullOrBlank() || !url.isUsableDirectUrl()) return null
        val decoded = decodeUrlIfNeeded(url.trim())
        if (!decoded.isUsableDirectUrl()) return null
        return try {
            val uri = URI(decoded)
            val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
            if (host != "streetvoice.com" && host != "m.streetvoice.com") return null
            val segments = pathSegments(uri)
            if (segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS || it.equals("search", ignoreCase = true) }) {
                return null
            }
            segments.firstOrNull()?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun lookupStreetVoiceAvatar(channelId: String): String? {
        if (channelId.isBlank() || channelId.lowercase() in NON_PROFILE_SECTION_SLUGS) return null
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

    /** Resolves the profile avatar URL for SoundCloud sessions, including `on.soundcloud.com` and Option A lookup. */
    suspend fun getSoundCloudChannelAvatarUrl(metadata: MediaMetadata, packageName: String?): String? {
        val isSoundCloudSession = MediaServiceResolver.isSoundCloud(packageName) ||
                safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.contains("soundcloud.com", ignoreCase = true) == true ||
                safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.contains("soundcloud.com", ignoreCase = true) == true
        if (!isSoundCloudSession) return null

        val rawSourceUrl = safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
                ?.takeIf { it.contains("soundcloud.com", ignoreCase = true) }
            ?: scanAllMetadataForUrl(metadata)?.takeIf { it.contains("soundcloud.com", ignoreCase = true) && it.isUsableDirectUrl() }

        val expandedUrl = expandShortUrlIfNeeded(rawSourceUrl)
        val resolvedUrl = expandedUrl
            ?: rawSourceUrl
            ?: lookupSoundCloudTrackUrlByMetadata(metadata)

        val username = extractSoundCloudUsername(resolvedUrl) ?: return null
        return lookupSoundCloudAvatar(username)
    }

    private fun extractSoundCloudUsername(url: String?): String? {
        if (url.isNullOrBlank() || !url.isUsableDirectUrl()) return null
        val decoded = decodeUrlIfNeeded(url.trim())
        if (!decoded.isUsableDirectUrl()) return null
        return try {
            val uri = URI(decoded)
            val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
            if (host != "soundcloud.com" && host != "m.soundcloud.com") return null
            val segments = pathSegments(uri)
            if (segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS || it.equals("search", ignoreCase = true) }) {
                return null
            }
            segments.firstOrNull()?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun lookupSoundCloudAvatar(username: String): String? {
        if (username.isBlank() || username.lowercase() in NON_PROFILE_SECTION_SLUGS) return null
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
            if (!cleaned.isUsableDirectUrl()) continue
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
        extraValues.firstOrNull { it.isUsableDirectUrl() }?.let { return it }
        listOf(
            METADATA_KEY_MEDIA_URI,
            METADATA_KEY_SOURCE_URL,
            MediaMetadata.METADATA_KEY_MEDIA_ID,
        ).forEach { key ->
            safeGetString(metadata, key)?.takeIf { it.isUsableDirectUrl() }?.let { return it }
        }
        return scanAllMetadataForUrl(metadata)?.takeIf { it.isUsableDirectUrl() }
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
            if (!value.isNullOrEmpty() && value.isUsableDirectUrl()) return value
        }
        return null
    }

    private fun normalizeMediaUrl(url: String, packageName: String?): String? {
        val trimmed = decodeUrlIfNeeded(url.trim())
        if (!trimmed.isUsableDirectUrl()) return null
        if (trimmed.contains("/browse/")) return toDirectRpcMediaUrl(trimmed)
        if (YouTubeResolver.isYoutubeFamilyUrl(trimmed) || MediaServiceResolver.isYouTube(packageName)) {
            return YouTubeResolver.toRpcUrl(trimmed)?.takeIf { it.isUsableDirectUrl() }
        }
        return canonicalizeDirectMediaHostUrl(trimmed)?.takeIf { it.isUsableDirectUrl() }
    }

    private fun extractDirectYouTubeUrl(metadata: MediaMetadata): String? {
        findVideoIdInMetadata(metadata)?.let { return "https://youtu.be/$it" }

        fun fromRaw(raw: String?): String? {
            if (raw.isNullOrBlank() || !raw.isUsableDirectUrl()) return null
            val decoded = decodeUrlIfNeeded(raw.trim())
            if (YouTubeResolver.isYoutubeFamilyUrl(decoded)) {
                return YouTubeResolver.toRpcUrl(decoded)?.takeIf { it.isUsableDirectUrl() }
            }
            YouTubeResolver.extractVideoId(decoded)?.let { return "https://youtu.be/$it" }
            return null
        }

        val mediaId = safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.trim()
        fromRaw(mediaId)?.let { return it }
        fromRaw(firstMetadataUrl(metadata))?.let { return it }

        if (!mediaId.isNullOrEmpty() && mediaId.isUsableDirectUrl()) {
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

    /** Resolves a direct/canonical artist or channel URL using channel IDs/slugs; never search or static URLs. */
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

        val rawSourceUrl = safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
        val sourceUrl = if (rawSourceUrl?.contains("on.soundcloud.com", ignoreCase = true) == true) {
            expandShortUrlIfNeeded(rawSourceUrl) ?: rawSourceUrl
        } else {
            rawSourceUrl
        }

        val parsedArtistUrl = when {
            "soundcloud" in pkg || rawSourceUrl?.contains("soundcloud.com", ignoreCase = true) == true -> {
                val directCreatorUrl = extractPathSegmentUrl(
                    sourceUrl = sourceUrl,
                    hostMarker = "soundcloud.com",
                    segmentIndex = 0,
                    prefix = "https://soundcloud.com/",
                )
                directCreatorUrl ?: lookupSoundCloudTrackUrlByMetadata(metadata)?.let { foundTrackUrl ->
                    extractPathSegmentUrl(
                        sourceUrl = foundTrackUrl,
                        hostMarker = "soundcloud.com",
                        segmentIndex = 0,
                        prefix = "https://soundcloud.com/",
                    )
                }
            }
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
            // StreetVoice uses the channel ID from the URL path; never guess from display names or search.
            "streetvoice" in pkg || rawSourceUrl?.contains("streetvoice.com", ignoreCase = true) == true ->
                streetVoiceArtistUrl(sourceUrl)
            "tidal" in pkg -> extractSlugAfterKey(sourceUrl, "tidal.com", "artist", "https://tidal.com/artist/")
            else -> null
        }
        if (parsedArtistUrl != null && parsedArtistUrl.isUsableDirectUrl()) return parsedArtistUrl

        if (MediaServiceResolver.isYouTube(packageName) && !isMultiArtist) {
            val video = resolveYouTubeVideo(metadata)
            if (video != null && video.channelUrl.isNotBlank() && video.channelUrl.isUsableDirectUrl()) {
                return video.channelUrl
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
        if (!YouTubeResolver.isYoutubeFamilyUrl(url) || !url.isUsableDirectUrl()) return null
        return YouTubeResolver.extractChannelUrl(url)?.takeIf { it.isUsableDirectUrl() }
    }

    private fun spotifyArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null
        if (!url.contains("spotify.com") || !url.isUsableDirectUrl()) return null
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
        if (!url.contains("bandcamp.com") || !url.isUsableDirectUrl()) return null
        return try {
            val host = URI(url).host?.lowercase() ?: return null
            if (host.endsWith(".bandcamp.com") && host != "bandcamp.com") "https://$host" else null
        } catch (_: Exception) {
            null
        }
    }

    private fun appleMusicArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null
        if (!url.contains("music.apple.com") || !url.isUsableDirectUrl()) return null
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
        if (!url.contains(hostMarker, ignoreCase = true) || !url.isUsableDirectUrl()) return null
        return try {
            val segments = pathSegments(URI(url))
            if (segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS || it.equals("search", ignoreCase = true) }) {
                return null
            }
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
        if (!url.contains(hostMarker, ignoreCase = true) || !url.isUsableDirectUrl()) return null
        return try {
            val segments = pathSegments(URI(url))
            if (segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS || it.equals("search", ignoreCase = true) }) {
                return null
            }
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

    private fun String.isUsableDirectUrl(): Boolean =
        isValidMediaUrl() && !isSearchUrl() && !isNonMediaStaticPageUrl()

    private fun String.isNonMediaStaticPageUrl(): Boolean {
        val uri = try {
            URI(decodeUrlIfNeeded(trim()))
        } catch (_: Exception) {
            return false
        }
        val segments = pathSegments(uri).map { it.lowercase() }
        if (segments.isEmpty()) return false
        return segments.any { it in NON_MEDIA_SUBPAGE_SLUGS } ||
                (segments.size == 1 && segments.first() in NON_PROFILE_SECTION_SLUGS)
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

    /**
     * Builds a force-resolved SoundCloud direct track URL from artist + title metadata:
     * `https://soundcloud.com/{slugified-artist}/{slugified-title}`.
     * Used as a last-resort fallback when no direct URL exists in MediaSession metadata.
     * Channel slugs can't be derived exactly from artist display names (e.g. "NCS" is
     * channel "nocopyrightsounds"), but a slugified best-effort URL is still clickable
     * and far better than returning null.
     */
    private fun buildDirectSongUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim() ?: return null
        if (artist.isBlank() || title.isBlank()) return null
        val encodedArtist = URLEncoder.encode(slugifyUrlSegment(artist), StandardCharsets.UTF_8.name())
        val encodedTitle = URLEncoder.encode(slugifyUrlSegment(title), StandardCharsets.UTF_8.name())
        return "https://soundcloud.com/$encodedArtist/$encodedTitle"
    }

    /** Lowercases a URL segment and replaces spaces/underscores with dashes, matching
     *  how SoundCloud constructs artist/song URLs (e.g. "Becky Kinder" -> "becky-kinder").
     *  Non-ASCII characters (e.g. CJK) are stripped so ASCII slugs are produced. */
    private fun slugifyUrlSegment(value: String): String {
        return value.lowercase()
            .replace(Regex("[\\s_]+"), "-")
            .replace(Regex("[^a-z0-9\\-]"), "")
    }

    /**
     * Builds a force-resolved StreetVoice direct track URL from artist + title metadata:
     * `https://streetvoice.com/{slugified-artist}/songs/{slugified-title}`.
     * Used as a last-resort fallback when no direct URL exists in MediaSession metadata.
     * StreetVoice channel slugs can't be derived exactly from artist display names, but
     * a slugified best-effort URL is still clickable and far better than returning null.
     */
    private fun buildStreetVoiceSongUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim() ?: return null
        if (artist.isBlank() || title.isBlank()) return null
        val encodedArtist = URLEncoder.encode(slugifyUrlSegment(artist), StandardCharsets.UTF_8.name())
        val encodedTitle = URLEncoder.encode(slugifyUrlSegment(title), StandardCharsets.UTF_8.name())
        return "https://streetvoice.com/$encodedArtist/songs/$encodedTitle"
    }

}