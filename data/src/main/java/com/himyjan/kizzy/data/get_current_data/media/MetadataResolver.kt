package com.himyjan.kizzy.data.get_current_data.media

import android.graphics.Bitmap
import android.media.MediaMetadata
import com.himyjan.kizzy.data.rpc.MediaServiceResolver
import com.himyjan.kizzy.data.rpc.YouTubeResolver
import com.himyjan.kizzy.domain.interfaces.Logger
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import jakarta.inject.Inject
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException

/**
 * Resolves media metadata fields, cover art, collaborating artists, and canonical
 * track/album/playlist/artist/watch URLs from Android [MediaMetadata] across
 * streaming apps, YouTube clients, and web browsers.
 */
class MetadataResolver @Inject constructor(
    private val logger: Logger,
) {

    companion object {
        private const val METADATA_KEY_SOURCE_URL = "android.media.metadata.SOURCE_URL"
        private const val METADATA_KEY_MEDIA_URI = "android.media.metadata.MEDIA_URI"

        private const val AVATAR_CACHE_TTL_MS = 10L * 60L * 1_000L
        private const val MAX_AVATAR_CACHE_ENTRIES = 128

        // Known non-string MediaMetadata keys that must never be cast via getString().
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

        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Safari/537.36"
    }

    private val client by lazy {
        HttpClient(OkHttp) {
            expectSuccess = false
            followRedirects = true
        }
    }

    private val streetVoiceAvatarCache = ConcurrentHashMap<String, AvatarCacheEntry>()
    private val soundCloudAvatarCache = ConcurrentHashMap<String, AvatarCacheEntry>()

    private data class AvatarCacheEntry(val value: String?, val timestamp: Long)

    private fun cacheGet(map: ConcurrentHashMap<String, AvatarCacheEntry>, key: String): String? {
        val entry = map[key] ?: return null
        if (System.currentTimeMillis() - entry.timestamp > AVATAR_CACHE_TTL_MS) {
            map.remove(key)
            return null
        }
        return entry.value
    }

    private fun cachePut(map: ConcurrentHashMap<String, AvatarCacheEntry>, key: String, value: String?) {
        val now = System.currentTimeMillis()
        if (map.size >= MAX_AVATAR_CACHE_ENTRIES) {
            val expiredKeys = map.entries
                .filter { now - it.value.timestamp > AVATAR_CACHE_TTL_MS }
                .map { it.key }
            expiredKeys.forEach { map.remove(it) }
            if (map.size >= MAX_AVATAR_CACHE_ENTRIES) {
                map.keys.firstOrNull()?.let { map.remove(it) }
            }
        }
        map[key] = AvatarCacheEntry(value, now)
    }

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
        val albumArt = runCatching { metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) }.getOrNull()
        val art = runCatching { metadata.getBitmap(MediaMetadata.METADATA_KEY_ART) }.getOrNull()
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
        val separators = listOf(" ft. ", " feat. ", " featuring ", " x ", " & ", ", ", "; ")
        var result = listOf(artist)
        for (sep in separators) {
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
        return runCatching {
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
        }.getOrNull()
    }

    /** Reads ALBUM_ARTIST or falls back to [getArtistOrAuthor]. */
    fun getAlbumArtists(metadata: MediaMetadata): String? =
        safeGetString(metadata, MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.takeIf { it.isNotBlank() }
            ?: getArtistOrAuthor(metadata)

    /** Detects channel layout or spatial audio format from metadata or album text. */
    fun getAudioChannels(metadata: MediaMetadata): String? {
        val channelKeys = listOf("audio_channels", "audio_channel_count", "channel_count", "surround", "audio_format")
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

    /** Resolves and normalizes the primary media URL for Discord Rich Presence. */
    fun getMediaUrl(
        metadata: MediaMetadata,
        packageName: String?,
        extraValues: List<String> = emptyList(),
    ): String? = toRpcMediaUrl(resolveRawMediaUrl(metadata, packageName, extraValues))

    private fun toRpcMediaUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null

        YouTubeResolver.toRpcUrl(url)?.let { canonicalUrl ->
            if (!canonicalUrl.contains("/results?search_query=")) {
                return canonicalUrl
            }
        }

        return url.takeIf {
            (it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)) &&
                !it.contains("/results?search_query=")
        }
    }

    private fun resolveRawMediaUrl(
        metadata: MediaMetadata,
        packageName: String?,
        extraValues: List<String>,
    ): String? {
        if (MediaServiceResolver.isBrowser(packageName) || MediaServiceResolver.service(packageName) == null) {
            browserPageUrl(metadata, extraValues)?.let { return it }
        }
        if (MediaServiceResolver.isYouTube(packageName)) {
            extractYouTubeUrl(metadata)?.let { url ->
                normalizeMediaUrl(url, packageName)?.let { return it }
            }
        }
        val sourceUrl = firstMetadataUrl(metadata, extraValues)
        if (sourceUrl != null && sourceUrl.isValidMediaUrl()) {
            normalizeMediaUrl(sourceUrl, packageName)?.let { return it }
        }
        val customKeys = listOf(
            "youtube_url", "video_url", "source_url", "media_url", "content_url",
            "spotify_url", "apple_music_url", "deezer_url", "soundcloud_url",
        )
        for (key in customKeys) {
            val value = safeGetString(metadata, key)
            if (value != null && value.isValidMediaUrl()) {
                normalizeMediaUrl(value, packageName)?.let { return it }
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            normalizeMediaUrl(url, packageName)?.let { return it }
        }
        extraValues.firstOrNull { it.isValidMediaUrl() }?.let { url ->
            normalizeMediaUrl(url, packageName)?.let { return it }
        }
        if (MediaServiceResolver.isYouTube(packageName)) {
            extractYouTubeUrl(metadata)?.let { url ->
                normalizeMediaUrl(url, packageName)?.let { return it }
            }
            if (MediaServiceResolver.isYouTubeWrapper(packageName)) {
                return null
            }
            val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)
            return MediaServiceResolver.mediaSearchUrl(packageName, title)
        }
        if (MediaServiceResolver.isBrowser(packageName)) {
            val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)
            return MediaServiceResolver.browserSearchUrl(title)
        }
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)
        return MediaServiceResolver.mediaSearchUrl(packageName, title)
    }

    /** Resolves a canonical track URL from sourceUrl, media URI/ID, or custom metadata keys. */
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
            if (value.isEmpty()) continue
            if (value.isValidMediaUrl() || value.startsWith("spotify:track:", ignoreCase = true)) {
                resolveTrackUrl(value, packageName)?.let { return it }
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            resolveTrackUrl(url, packageName)?.let { return it }
        }
        return null
    }

    /** Resolves a canonical album URL from source/media URI/ID or custom metadata keys. */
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
            if (value.isEmpty()) continue
            val isRawAlbumId = value.startsWith("MPREb", ignoreCase = true) ||
                value.startsWith("OLAK5uy", ignoreCase = true) ||
                value.startsWith("spotify:album:", ignoreCase = true)
            if (value.isValidMediaUrl() || isRawAlbumId) {
                resolveAlbumUrl(value, packageName)?.let { return it }
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            resolveAlbumUrl(url, packageName)?.let { return it }
        }
        return null
    }

    /** Resolves a canonical playlist URL from source/media URI/ID or custom metadata keys. */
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
            if (value.isEmpty()) continue
            val isRawPlaylistId = value.startsWith("spotify:playlist:", ignoreCase = true) ||
                value.startsWith("VLPL", ignoreCase = true) ||
                value.startsWith("VLRDCLAK", ignoreCase = true)
            if (value.isValidMediaUrl() || isRawPlaylistId) {
                resolvePlaylistUrl(value, packageName)?.let { return it }
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            resolvePlaylistUrl(url, packageName)?.let { return it }
        }
        return null
    }

    private fun resolveTrackUrl(url: String, packageName: String?): String? {
        val trimmed = url.trim()
        val lower = trimmed.lowercase()

        if (lower.startsWith("spotify:track:")) {
            val id = trimmed.substringAfter("spotify:track:").substringBefore('?').trim()
            if (id.isNotBlank()) return "https://open.spotify.com/track/$id"
        }

        if (YouTubeResolver.isYoutubeFamilyUrl(trimmed)) {
            return YouTubeResolver.toRpcUrl(trimmed)
        }

        if (lower.contains("bilibili.com") || lower.contains("b23.tv")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                val videoIndex = segments.indexOf("video")
                if (videoIndex != -1 && segments.size > videoIndex + 1) {
                    return "https://www.bilibili.com/video/${segments[videoIndex + 1]}"
                }
                if (lower.contains("b23.tv") && segments.isNotEmpty()) {
                    return "https://b23.tv/${segments[0]}"
                }
            }
        }

        if (lower.contains("nicovideo.jp") || lower.contains("nico.ms")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                val watchIndex = segments.indexOf("watch")
                if (watchIndex != -1 && segments.size > watchIndex + 1) {
                    return "https://www.nicovideo.jp/watch/${segments[watchIndex + 1]}"
                }
                if (lower.contains("nico.ms") && segments.isNotEmpty()) {
                    return "https://www.nicovideo.jp/watch/${segments[0]}"
                }
            }
        }

        if (lower.contains("streetvoice.com") || lower.contains("streetvoice.tw")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                if (segments.isEmpty()) return@runCatching null
                val username = segments[0]
                if (username in listOf("music", "discovery", "activity", "search", "songs", "tw")) {
                    return@runCatching null
                }
                // Preserve the full URL for songs, albums, playlists, and other profile sub-pages.
                if (segments.size >= 2) {
                    return normalizedStreetVoiceUrl(trimmed)
                }
                // Channel URL: https://streetvoice.com/{username}/
                return "https://streetvoice.com/$username/"
            }.getOrNull()
        }

        if (lower.contains("spotify.com")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                val trackIndex = segments.indexOf("track")
                if (trackIndex != -1 && segments.size > trackIndex + 1) {
                    return "https://open.spotify.com/track/${segments[trackIndex + 1]}"
                }
            }
        }

        if (lower.contains("music.apple.com")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                val query = uri.query ?: ""
                val trackIdParam = query.split("&").find { it.startsWith("i=") }?.substringAfter("i=")
                val albumIndex = segments.indexOf("album")
                if (!trackIdParam.isNullOrBlank() && albumIndex != -1 && segments.size > albumIndex + 2) {
                    val storefront = if (albumIndex >= 1) segments[0] else "us"
                    return "https://music.apple.com/$storefront/album/${segments[albumIndex + 1]}/${segments[albumIndex + 2]}?i=$trackIdParam"
                }
            }
        }

        if (lower.contains("deezer.com")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                val trackIndex = segments.indexOf("track")
                if (trackIndex != -1 && segments.size > trackIndex + 1) {
                    return "https://www.deezer.com/track/${segments[trackIndex + 1]}"
                }
            }
        }

        if (lower.contains("tidal.com")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                val trackIndex = segments.indexOf("track")
                if (trackIndex != -1 && segments.size > trackIndex + 1) {
                    return "https://tidal.com/track/${segments[trackIndex + 1]}"
                }
            }
        }

        if (lower.contains("soundcloud.com")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                if (segments.size >= 2) {
                    return "https://soundcloud.com/${segments[0]}/${segments[1]}"
                }
            }
        }

        if (lower.contains("bandcamp.com")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                val trackIndex = segments.indexOf("track")
                if (trackIndex != -1 && segments.size > trackIndex + 1) {
                    return trimmed
                }
            }
        }

        return null
    }

    private fun resolveAlbumUrl(url: String, packageName: String?): String? {
        val trimmed = url.trim()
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

        if (lower.contains("spotify.com")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                val albumIndex = segments.indexOf("album")
                if (albumIndex != -1 && segments.size > albumIndex + 1) {
                    return "https://open.spotify.com/album/${segments[albumIndex + 1]}"
                }
            }
        }

        if (lower.contains("music.apple.com")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                val albumIndex = segments.indexOf("album")
                if (albumIndex != -1 && segments.size > albumIndex + 2) {
                    val storefront = if (albumIndex >= 1) segments[0] else "us"
                    return "https://music.apple.com/$storefront/album/${segments[albumIndex + 1]}/${segments[albumIndex + 2]}"
                }
            }
        }

        if (lower.contains("deezer.com")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                val albumIndex = segments.indexOf("album")
                if (albumIndex != -1 && segments.size > albumIndex + 1) {
                    return "https://www.deezer.com/album/${segments[albumIndex + 1]}"
                }
            }
        }

        if (lower.contains("tidal.com")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                val albumIndex = segments.indexOf("album")
                if (albumIndex != -1 && segments.size > albumIndex + 1) {
                    return "https://tidal.com/album/${segments[albumIndex + 1]}"
                }
            }
        }

        if (lower.contains("bandcamp.com")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                val albumIndex = segments.indexOf("album")
                if (albumIndex != -1 && segments.size > albumIndex + 1) {
                    return trimmed
                }
            }
        }

        if (lower.contains("youtube.com") || lower.contains("youtu.be")) {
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

        return null
    }

    private fun resolvePlaylistUrl(url: String, packageName: String?): String? {
        val trimmed = url.trim()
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

        if (lower.contains("spotify.com")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                val playlistIndex = segments.indexOf("playlist")
                if (playlistIndex != -1 && segments.size > playlistIndex + 1) {
                    return "https://open.spotify.com/playlist/${segments[playlistIndex + 1]}"
                }
            }
        }

        if (lower.contains("music.apple.com")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                val playlistIndex = segments.indexOf("playlist")
                if (playlistIndex != -1 && segments.size > playlistIndex + 2) {
                    val storefront = if (playlistIndex >= 1) segments[0] else "us"
                    return "https://music.apple.com/$storefront/playlist/${segments[playlistIndex + 1]}/${segments[playlistIndex + 2]}"
                }
            }
        }

        if (lower.contains("deezer.com")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                val playlistIndex = segments.indexOf("playlist")
                if (playlistIndex != -1 && segments.size > playlistIndex + 1) {
                    return "https://www.deezer.com/playlist/${segments[playlistIndex + 1]}"
                }
            }
        }

        if (lower.contains("tidal.com")) {
            runCatching {
                val uri = URI(trimmed)
                val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                val playlistIndex = segments.indexOf("playlist")
                if (playlistIndex != -1 && segments.size > playlistIndex + 1) {
                    return "https://tidal.com/playlist/${segments[playlistIndex + 1]}"
                }
            }
        }

        if (YouTubeResolver.isYoutubeFamilyUrl(trimmed)) {
            val playlistId = YouTubeResolver.extractPlaylistId(trimmed)
            if (playlistId != null) {
                val host = if (lower.contains("music.youtube.com")) "music.youtube.com" else "www.youtube.com"
                return "https://$host/playlist?list=$playlistId"
            }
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
            if (value.isEmpty()) continue
            val id = YouTubeResolver.extractVideoId(value) ?: continue
            if (YouTubeResolver.isValidVideoId(id)) return id
        }
        return null
    }

    /** Resolves a direct media/watch URL for YouTube sessions or falls back to track URL resolution. */
    suspend fun getDirectMediaUrl(metadata: MediaMetadata, packageName: String?): String? {
        if (MediaServiceResolver.isYouTube(packageName)) {
            findVideoIdInMetadata(metadata)?.let { return "https://youtu.be/$it" }
            firstMetadataUrl(metadata)?.let { url ->
                if (YouTubeResolver.isYoutubeFamilyUrl(url)) {
                    toRpcMediaUrl(url)?.let { return it }
                }
            }
            val mediaId = safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)
            if (!mediaId.isNullOrEmpty()) {
                if (YouTubeResolver.isYoutubeFamilyUrl(mediaId)) {
                    toRpcMediaUrl(mediaId)?.let { return it }
                }
                YouTubeResolver.extractVideoId(mediaId)?.let { return "https://youtu.be/$it" }
                YouTubeResolver.extractChannelUrl(mediaId)?.let { return it }
                val playlistId = YouTubeResolver.extractPlaylistId(mediaId)
                if (playlistId != null) return "https://www.youtube.com/playlist?list=$playlistId"
                val id = mediaId.substringAfterLast(":").substringAfterLast("/")
                    .substringBefore('?').substringBefore('&')
                    .takeIf { it.isNotBlank() && it.length >= 11 }?.take(11)
                if (id != null && YouTubeResolver.isValidVideoId(id)) return "https://youtu.be/$id"
                val rawId = mediaId.trim()
                if (YouTubeResolver.isValidVideoId(rawId)) return "https://youtu.be/$rawId"
            }
            val video = resolveYouTubeVideo(metadata) ?: return null
            return toRpcMediaUrl(video.watchUrl)
        }
        return getTrackUrl(metadata, packageName)
    }

    /** Looks up a [YouTubeResolver.Video] from an explicit YouTube URL or title/artist metadata. */
    suspend fun resolveYouTubeVideo(metadata: MediaMetadata): YouTubeResolver.Video? {
        val sourceUrl = firstMetadataUrl(metadata)
        if (!sourceUrl.isNullOrEmpty() && YouTubeResolver.isYoutubeFamilyUrl(sourceUrl)) {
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

    /** Resolves the user avatar URL for StreetVoice sessions. */
    suspend fun getStreetVoiceChannelAvatarUrl(metadata: MediaMetadata, packageName: String?): String? {
        if (!MediaServiceResolver.isStreetVoice(packageName)) return null
        val artist = safeGetString(metadata, MediaMetadata.METADATA_KEY_ARTIST)?.trim() ?: "unknown"
        val sourceUrl = safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.takeIf { it.isNotBlank() }
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.takeIf { it.isNotBlank() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() }
                ?.takeIf { it.contains("streetvoice.com") || it.contains("streetvoice.tw") }
        val username = extractStreetVoiceUsername(sourceUrl)
            ?: extractStreetVoiceUsername(artist)
            ?: extractStreetVoiceUsername(streetVoiceArtistUrl(sourceUrl))
            ?: return searchStreetVoiceAvatarByArtist(artist)
        return lookupStreetVoiceAvatar(username)
    }

    /**
     * When the StreetVoice media session provides no profile URL (only an artist name),
     * search StreetVoice for the artist and extract the avatar from the search results page.
     */
    private suspend fun searchStreetVoiceAvatarByArtist(artist: String): String? {
        if (artist.isBlank() || artist == "unknown") return null
        val encoded = URLEncoder.encode(artist, StandardCharsets.UTF_8.toString())
        val searchUrl = "https://streetvoice.com/search/?q=$encoded"
        return try {
            val body = client.get(searchUrl) {
                headers.append("User-Agent", DESKTOP_USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9")
            }.bodyAsText()
            extractStreetVoiceAvatarFromSearchResults(body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.v("MediaImage", "StreetVoice search avatar failed for $artist: ${e.message}")
            null
        }
    }

    private fun extractStreetVoiceAvatarFromSearchResults(html: String): String? {
        val patterns = listOf(
            Regex("""https://akstatic\.streetvoice\.com/profile_images/[^\s"'<>]+"""),
            Regex("""https://akstatic\.streetvoice\.tw/profile_images/[^\s"'<>]+"""),
            Regex("""https://streetvoice\.com/profile_images/[^\s"'<>]+"""),
            Regex("""https://streetvoice\.tw/profile_images/[^\s"'<>]+"""),
            Regex("""["'](/profile_images/[^"']+)["']"""),
        )
        for (pattern in patterns) {
            val rawUrl = pattern.find(html)?.value ?: continue
            val normalized = if (rawUrl.startsWith("/")) "https://streetvoice.com$rawUrl" else rawUrl
            return normalized.substringBefore('?')
        }
        return null
    }

    private fun extractStreetVoiceUsername(url: String?): String? {
        if (url.isNullOrBlank()) return null
        if (!url.contains("streetvoice.com") && !url.contains("streetvoice.tw")) return null
        // Normalize streetvoice.tw → streetvoice.com and strip /tw/ path prefix so the
        // first path segment is always the username, not a locale prefix.
        val normalized = normalizedStreetVoiceUrl(url)
        return runCatching {
            val uri = URI(normalized)
            val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
            segments.firstOrNull()?.takeIf { it !in setOf("music", "discovery", "activity", "search", "songs", "tw") }
        }.getOrNull()
    }

    private suspend fun lookupStreetVoiceAvatar(username: String): String? {
        cacheGet(streetVoiceAvatarCache, username)?.let { return it }
        val profileUrls = listOf("https://streetvoice.com/$username", "https://streetvoice.tw/$username")
        for (profileUrl in profileUrls) {
            val matched = try {
                val body = client.get(profileUrl) {
                    headers.append("User-Agent", DESKTOP_USER_AGENT)
                    headers.append("Accept-Language", "en-US,en;q=0.9")
                }.bodyAsText()
                extractStreetVoiceAvatarFromHtml(body)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.v("MediaImage", "StreetVoice avatar fetch failed for $username at $profileUrl: ${e.message}")
                null
            }
            if (matched != null) {
                cachePut(streetVoiceAvatarCache, username, matched)
                return matched
            }
        }
        return null
    }

    private fun extractStreetVoiceAvatarFromHtml(html: String): String? {
        val patterns = listOf(
            Regex("""https://akstatic\.streetvoice\.com/profile_images/[^\s"'<>]+"""),
            Regex("""https://akstatic\.streetvoice\.tw/profile_images/[^\s"'<>]+"""),
            Regex("""https://streetvoice\.com/profile_images/[^\s"'<>]+"""),
            Regex("""https://streetvoice\.tw/profile_images/[^\s"'<>]+"""),
            Regex("""["'](/profile_images/[^"']+)["']"""),
        )
        for (pattern in patterns) {
            val rawUrl = pattern.find(html)?.value ?: continue
            val normalized = if (rawUrl.startsWith("/")) "https://streetvoice.com$rawUrl" else rawUrl
            return normalized.substringBefore('?')
        }
        return null
    }

    /** Resolves the profile avatar URL for SoundCloud sessions. */
    suspend fun getSoundCloudChannelAvatarUrl(metadata: MediaMetadata, packageName: String?): String? {
        if (!MediaServiceResolver.isSoundCloud(packageName)) return null
        val artist = safeGetString(metadata, MediaMetadata.METADATA_KEY_ARTIST)?.trim() ?: "unknown"
        val sourceUrl = safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.takeIf { it.isNotBlank() }
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.takeIf { it.isNotBlank() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() }
                ?.takeIf { it.contains("soundcloud.com") }
        val username = extractSoundCloudUsername(sourceUrl)
            ?: extractSoundCloudUsername(artist)
            ?: extractSoundCloudUsername(extractPathSegmentUrl(sourceUrl, "soundcloud.com", 0, "https://soundcloud.com/"))
            ?: return null
        return lookupSoundCloudAvatar(username)
    }

    private fun extractSoundCloudUsername(url: String?): String? {
        if (url.isNullOrBlank() || !url.contains("soundcloud.com")) return null
        return runCatching {
            val uri = URI(url)
            val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
            segments.firstOrNull()?.takeIf { it !in setOf("tracks", "sets", "search", "discover", "sessions") }
        }.getOrNull()
    }

    private suspend fun lookupSoundCloudAvatar(username: String): String? {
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
        val patterns = listOf(
            Regex("""https://i[12]\.sndcdn\.com/avatars-[^\s"'<>]+"""),
            Regex("""https://a[12]\.sndcdn\.com/avatars-[^\s"'<>]+"""),
            Regex("""https://[a-z]\.sndcdn\.com/avatars-[^\s"'<>]+"""),
            Regex("""["'](https://[^"']*sndcdn\.com/avatars-[^"']+)["']"""),
        )
        for (pattern in patterns) {
            val rawUrl = pattern.find(html)?.value ?: continue
            return rawUrl.substringBefore('?')
        }
        return null
    }

    private fun browserPageUrl(metadata: MediaMetadata, extraValues: List<String> = emptyList()): String? {
        val mediaHosts = listOf(
            "music.apple.com", "itunes.apple.com", "open.spotify.com", "play.spotify.com",
            "youtube.com", "youtu.be", "ymusicapp.com",
            "music.youtube.com", "deezer.com", "soundcloud.com",
            "music.amazon.com", "music.amazon.co.jp", "amazon.com/music",
            "tidal.com", "bandcamp.com", "qobuz.com", "play.qobuz.com",
            "nicovideo.jp", "sp.nicovideo.jp", "bilibili.com", "m.bilibili.com",
            "twitch.tv", "netflix.com", "disneyplus.com",
            "music.163.com", "y.qq.com", "streetvoice.com",
            "kkbox.com", "music.line.me", "music-tw.line.me",
            "bugs.co.kr", "melon.com", "genie.co.kr", "flo-music.co.kr",
            "vibe.naver.com", "archive.org",
        )
        val skipHosts = listOf(
            "blob:", "data:", "googlevideo.com", "mzstatic.com", "googleusercontent.com",
            "ytimg.com", "ggpht.com", "akamaized.net", "hdslb.com",
        )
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
            if (skipHosts.any { host -> cleaned.contains(host, ignoreCase = true) }) continue
            if (mediaHosts.any { host -> cleaned.contains(host, ignoreCase = true) }) {
                return toRpcMediaUrl(cleaned)
            }
        }
        return null
    }

    private fun firstMetadataUrl(
        metadata: MediaMetadata,
        extraValues: List<String> = emptyList(),
    ): String? {
        extraValues.firstOrNull { it.isValidMediaUrl() }?.let { return it }
        listOf(
            METADATA_KEY_MEDIA_URI,
            METADATA_KEY_SOURCE_URL,
            MediaMetadata.METADATA_KEY_MEDIA_ID,
        ).forEach { key ->
            safeGetString(metadata, key)?.takeIf { it.isValidMediaUrl() }?.let { return it }
        }
        return scanAllMetadataForUrl(metadata)
    }

    private fun scanAllMetadataForUrl(metadata: MediaMetadata): String? {
        val keys = listOf(
            MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_ARTIST,
            MediaMetadata.METADATA_KEY_ALBUM, MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
            MediaMetadata.METADATA_KEY_AUTHOR, MediaMetadata.METADATA_KEY_GENRE,
            MediaMetadata.METADATA_KEY_MEDIA_ID,
        )
        for (key in keys) {
            val value = safeGetString(metadata, key)
            if (!value.isNullOrEmpty() && value.isValidMediaUrl()) return value
        }
        return null
    }

    private fun normalizeMediaUrl(url: String, packageName: String?): String? {
        val trimmed = url.trim()
        if (trimmed.contains("/browse/")) return toRpcMediaUrl(trimmed)
        if (YouTubeResolver.isYoutubeFamilyUrl(trimmed) || MediaServiceResolver.isYouTube(packageName)) {
            return YouTubeResolver.toRpcUrl(trimmed)
        }
        return trimmed
    }

    private fun extractYouTubeUrl(metadata: MediaMetadata): String? {
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)
        findVideoIdInMetadata(metadata)?.let { return "https://youtu.be/$it" }

        fun fromRaw(raw: String?): String? {
            if (raw.isNullOrBlank() || raw.contains("/results?search_query")) return null
            if (YouTubeResolver.isYoutubeFamilyUrl(raw)) return YouTubeResolver.toRpcUrl(raw)
            YouTubeResolver.extractVideoId(raw)?.let { return "https://youtu.be/$it" }
            return null
        }

        val mediaId = safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)
        fromRaw(mediaId)?.let { return it }
        fromRaw(firstMetadataUrl(metadata))?.let { return it }

        if (!mediaId.isNullOrEmpty()) {
            YouTubeResolver.extractChannelId(mediaId)?.let { return "https://www.youtube.com/channel/$it" }
            YouTubeResolver.extractPlaylistId(mediaId)?.let { return "https://www.youtube.com/playlist?list=$it" }
            val id = mediaId.substringAfterLast(":").substringAfterLast("/")
                .substringBefore('?').substringBefore('&')
            if (YouTubeResolver.isValidVideoId(id)) return "https://youtu.be/$id"
            val rawId = mediaId.trim()
            if (YouTubeResolver.isValidVideoId(rawId)) return "https://youtu.be/$rawId"
        }

        val youtubeKeys = listOf(
            "youtube_url", "video_url", "source_url", "media_url", "content_url",
            "yt_url", "youtube_video_url", "youtube_watch_url",
        )
        for (key in youtubeKeys) {
            fromRaw(safeGetString(metadata, key))?.let { return it }
        }

        if (!title.isNullOrEmpty()) {
            val encoded = URLEncoder.encode(title, StandardCharsets.UTF_8.toString())
            return "https://www.youtube.com/results?search_query=$encoded"
        }
        return null
    }

    /** Resolves a platform-specific artist or channel URL, falling back to search. */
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

        if (MediaServiceResolver.isYouTube(packageName) && isMultiArtist) {
            val combinedQuery = collaborators.joinToString(" ").ifBlank { artist }
            return MediaServiceResolver.artistUrl(packageName, combinedQuery)
        }

        val sourceUrl = safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.takeIf { it.isNotBlank() }
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.takeIf { it.isNotBlank() }

        val parsedArtistUrl = when {
            "soundcloud" in pkg -> extractPathSegmentUrl(sourceUrl, "soundcloud.com", segmentIndex = 0, prefix = "https://soundcloud.com/")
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
            "streetvoice" in pkg -> streetVoiceArtistUrl(sourceUrl)
            "tidal" in pkg -> extractSlugAfterKey(sourceUrl, "tidal.com", "artist", "https://tidal.com/artist/")
            else -> null
        }
        if (parsedArtistUrl != null) return parsedArtistUrl

        if (MediaServiceResolver.isYouTube(packageName) && !isMultiArtist) {
            val video = resolveYouTubeVideo(metadata)
            if (video != null && video.channelUrl.isNotBlank()) return video.channelUrl
        }

        if (isMultiArtist && collaborators.isNotEmpty()) {
            val combinedQuery = collaborators.joinToString(" ")
            if (combinedQuery.isNotBlank()) {
                return MediaServiceResolver.artistUrl(packageName, combinedQuery)
            }
        }
        return MediaServiceResolver.artistUrl(packageName, artist)
    }

    private fun parseCollaboratingArtists(rawArtistString: String?): List<String> {
        if (rawArtistString.isNullOrBlank()) return emptyList()
        return splitArtists(rawArtistString)
    }

    private fun youtubeArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl?.let { YouTubeResolver.unwrapYmusicUrl(it) } ?: return null
        if (!YouTubeResolver.isYoutubeFamilyUrl(url)) return null
        return YouTubeResolver.extractChannelUrl(url)
    }

    private fun spotifyArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl ?: return null
        if (!url.contains("spotify.com")) return null
        return runCatching {
            val uri = URI(url)
            val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
            val typeIndex = segments.indexOfFirst { it in listOf("artist", "album", "playlist") }
            if (typeIndex != -1 && segments.size > typeIndex + 1) {
                "https://open.spotify.com/${segments[typeIndex]}/${segments[typeIndex + 1]}"
            } else {
                null
            }
        }.getOrNull()
    }

    private fun bandcampArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl ?: return null
        if (!url.contains("bandcamp.com")) return null
        return runCatching {
            val host = URI(url).host ?: return@runCatching null
            if (host.endsWith("bandcamp.com") && host != "bandcamp.com") "https://$host" else null
        }.getOrNull()
    }

    private fun appleMusicArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl ?: return null
        if (!url.contains("music.apple.com")) return null
        return runCatching {
            val uri = URI(url)
            val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
            val artistIndex = segments.indexOf("artist")
            if (artistIndex != -1 && segments.size > artistIndex + 1) {
                val storefront = if (artistIndex >= 1) segments[0] else "us"
                "https://music.apple.com/$storefront/artist/${segments.last()}"
            } else {
                null
            }
        }.getOrNull()
    }

    private fun streetVoiceArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl ?: return null
        if (!url.contains("streetvoice.com") && !url.contains("streetvoice.tw")) return null
        // Normalize streetvoice.tw → streetvoice.com and strip /tw/ path prefix so the
        // first path segment is always the username, not a locale prefix.
        val normalized = normalizedStreetVoiceUrl(url)
        return runCatching {
            val segments = (URI(normalized).path ?: "").split("/").filter { it.isNotEmpty() }
            val username = segments.firstOrNull()?.takeIf { it !in setOf("music", "discovery", "activity", "search", "songs", "tw") }
            username?.let { "https://streetvoice.com/$it" }
        }.getOrNull()
    }

    /**
     * Normalizes a StreetVoice URL to the `streetvoice.com` domain.
     * Handles:
     * - `streetvoice.tw` → `streetvoice.com`
     * - `/tw/` path prefix removal (e.g. `streetvoice.com/tw/username/` → `streetvoice.com/username/`)
     */
    private fun normalizedStreetVoiceUrl(url: String): String {
        var normalized = url
        if (normalized.contains("streetvoice.tw")) {
            normalized = normalized.replace("streetvoice.tw", "streetvoice.com")
        }
        // Remove stray /tw/ path segment: https://streetvoice.com/tw/username/ → https://streetvoice.com/username/
        val twPattern = Regex("""https://streetvoice\.com/tw/""")
        if (twPattern.containsMatchIn(normalized)) {
            normalized = normalized.replace(twPattern, "https://streetvoice.com/")
        }
        return normalized
    }

    private fun extractPathSegmentUrl(
        sourceUrl: String?,
        hostMarker: String,
        segmentIndex: Int,
        prefix: String,
    ): String? {
        val url = sourceUrl ?: return null
        if (!url.contains(hostMarker, ignoreCase = true)) return null
        return runCatching {
            val segments = (URI(url).path ?: "").split("/").filter { it.isNotEmpty() }
            segments.getOrNull(segmentIndex)?.takeIf { it.isNotBlank() }?.let { "$prefix$it" }
        }.getOrNull()
    }

    private fun extractSlugAfterKey(
        sourceUrl: String?,
        hostMarker: String,
        keySegment: String,
        prefix: String,
    ): String? {
        val url = sourceUrl ?: return null
        if (!url.contains(hostMarker, ignoreCase = true)) return null
        return runCatching {
            val segments = (URI(url).path ?: "").split("/").filter { it.isNotEmpty() }
            val idx = segments.indexOf(keySegment)
            if (idx != -1 && segments.size > idx + 1) "$prefix${segments[idx + 1]}" else null
        }.getOrNull()
    }

    private fun String?.isValidMediaUrl(): Boolean {
        if (this.isNullOrBlank()) return false
        val lower = lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://")
    }
}