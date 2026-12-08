package com.himyjan.kizzy.data.get_current_data.media

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.media.MediaMetadata
import com.himyjan.kizzy.data.get_current_data.media.MediaMetadataReader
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Resolves track metadata, cover art, artist credits, channel/profile icon URLs, and
 * canonical direct track/media/artist/album/playlist URLs from Android [MediaMetadata].
 *
 * Resolution strategy across [MEDIA_HOSTS]:
 * 1. Direct `MediaMetadata` / URI / URL parsing first (handles Spotify `open.spotify.com` and
 *    `spotify:` URIs, YouTube/YTMusic, Apple Music, SoundCloud, StreetVoice, Bilibili, NicoNico,
 *    and other `MEDIA_HOSTS` without scraping).
 * 2. Dedicated channel/creator avatar resolution for YouTube, StreetVoice, and SoundCloud,
 *    plus best-effort profile HTML (`og:image` / `twitter:image` / avatar `<img>`) parsing for
 *    other supported hosts when a canonical profile URL exists.
 * 3. Rejects search URLs, legal/static pages (`/pages`, `/privacy`), and bare root/section pages.
 */
class MetadataResolver @Inject constructor(
    private val logger: Logger,
    private val client: HttpClient,
) : Trimable {

    private var defaultYouTubeAvatarResolver: YouTubeChannelAvatarResolver? = null

    constructor(
        logger: Logger,
        client: HttpClient,
        defaultYouTubeAvatarResolver: YouTubeChannelAvatarResolver?,
    ) : this(logger, client) {
        this.defaultYouTubeAvatarResolver = defaultYouTubeAvatarResolver
    }

    init {
        register(this)
    }

    /**
     * Releases cached lookup strings under Android 18 cgroup v2 background/memory pressure,
     * or evicts expired entries on lighter memory signals.
     */
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        val clearAll = level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
            level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND

        if (clearAll) {
            streetVoiceAvatarCache.clear()
            soundCloudAvatarCache.clear()
            youtubeChannelAvatarCache.clear()
            channelIconCache.clear()
            shortUrlRedirectCache.clear()
            soundCloudSearchTrackCache.clear()
            streetVoiceSearchTrackCache.clear()
        } else {
            val now = System.currentTimeMillis()
            evictExpired(streetVoiceAvatarCache, now, AVATAR_CACHE_TTL_MS)
            evictExpired(soundCloudAvatarCache, now, AVATAR_CACHE_TTL_MS)
            evictExpired(youtubeChannelAvatarCache, now, AVATAR_CACHE_TTL_MS)
            evictExpired(channelIconCache, now, AVATAR_CACHE_TTL_MS)
            evictExpired(shortUrlRedirectCache, now, SHORT_LINK_CACHE_TTL_MS)
            evictExpired(soundCloudSearchTrackCache, now, TRACK_LOOKUP_CACHE_TTL_MS)
            evictExpired(streetVoiceSearchTrackCache, now, TRACK_LOOKUP_CACHE_TTL_MS)
        }
    }

    private fun evictExpired(
        cache: ConcurrentHashMap<String, CachedStringEntry>,
        nowMs: Long,
        ttlMs: Long,
    ) {
        val iterator = cache.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs - entry.value.timestamp > ttlMs) {
                iterator.remove()
            }
        }
    }

    companion object {
        private const val METADATA_KEY_SOURCE_URL = "android.media.metadata.SOURCE_URL"
        private const val METADATA_KEY_MEDIA_URI = "android.media.metadata.MEDIA_URI"
        private const val METADATA_KEY_MEDIA_ID = "android.media.metadata.MEDIA_ID"

        private const val AVATAR_CACHE_TTL_MS = 10L * 60L * 1_000L
        private const val SHORT_LINK_CACHE_TTL_MS = 30L * 60L * 1_000L
        private const val TRACK_LOOKUP_CACHE_TTL_MS = 30L * 60L * 1_000L
        /** Misses are cached briefly so a track with no listing is not re-searched every tick. */
        private const val TRACK_LOOKUP_NEGATIVE_TTL_MS = 10L * 60L * 1_000L
        private const val HTML_LOOKUP_TIMEOUT_MS = 15_000L
        private const val MAX_CACHE_ENTRIES = 128
        private const val CHANNEL_ID_PREFIX = "UC"
        private const val MIN_CHANNEL_ID_LENGTH = 22
        private const val MIN_PLAYLIST_ID_LENGTH = 10

        private val instances = ConcurrentHashMap<MetadataResolver, AtomicReference<Boolean>>()

        fun register(instance: MetadataResolver) {
            instances[instance] = AtomicReference(true)
        }

        fun unregister(instance: MetadataResolver) {
            instances.remove(instance)
        }

        fun trimAll(level: Int) {
            instances.keys.forEach { it.onTrimMemory(level) }
        }

        // Metadata keys whose values are non-String types (Long, Bitmap, Rating, etc.).
        // IS_EXPLICIT is often written as Long (0L / 1L) by YouTube Music / Morphe /
        // other players; reading it via getString() triggers ClassCastException inside
        // BaseBundle and a noisy W-level logcat warning.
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
            MediaMetadataReader.KEY_IS_EXPLICIT,
            "com.google.android.youtube.MEDIA_METADATA_VIDEO_HEIGHT_PX",
            "com.google.android.youtube.MEDIA_METADATA_VIDEO_WIDTH_PX",
        )

        // Top-level section slugs that are not user/artist profile pages.
        private val NON_PROFILE_SECTION_SLUGS = setOf(
            "tracks", "sets", "search", "discover", "sessions",
            "music", "discovery", "activity", "songs", "playlists", "albums",
            "you", "stream", "upload", "settings", "messages", "notifications", "pro",
            "pages", "terms", "terms-of-use", "privacy", "cookies", "imprint",
            "legal", "help", "support", "about", "jobs", "press", "creators",
            "artists", "labels", "developers", "community", "charts", "popular",
            "genres", "account", "login", "signup", "download", "apps", "feed",
            "video", "watch", "ranking", "tag",
        )

        // Sub-path slugs representing static/legal/support pages rather than media items.
        private val NON_MEDIA_SUBPAGE_SLUGS = setOf(
            "privacy", "terms", "terms-of-use", "cookies", "imprint",
            "legal", "help", "support", "about", "jobs", "press", "contact",
            "policy", "policies", "faq", "status", "download", "apps",
        )

        // Delimiters for multi-artist credits across Western and CJK strings.
        private val ARTIST_SEPARATORS = listOf(
            " ft. ", " feat. ", " featuring ", " x ", " × ", " vs. ", " / ", "／", " & ", "、", ", ", "; ",
        )

        // Supported streaming, video, short-link, and music hosts.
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

        // Stream/CDN/data schemes or hosts that should not be treated as canonical page URLs.
        private val SKIP_HOSTS = listOf(
            "blob:", "data:", "googlevideo.com", "mzstatic.com", "googleusercontent.com",
            "ytimg.com", "ggpht.com", "akamaized.net", "hdslb.com",
        )

        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/124.0.0.0 Safari/537.36"
    }

    // Isolated per-platform and per-lookup caches prevent key collisions.
    private val streetVoiceAvatarCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val soundCloudAvatarCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val youtubeChannelAvatarCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val channelIconCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val shortUrlRedirectCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val soundCloudSearchTrackCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val streetVoiceSearchTrackCache = ConcurrentHashMap<String, CachedStringEntry>()

    /** Concurrent callers for the same search query share one HTTP request. */
    private val soundCloudSearchInFlight = ConcurrentHashMap<String, Deferred<String?>>()
    private val streetVoiceSearchInFlight = ConcurrentHashMap<String, Deferred<String?>>()

    /** Artwork URLs harvested from provider page HTML (og:image). */
    private val providerArtworkCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val providerArtworkInFlight = ConcurrentHashMap<String, Deferred<String?>>()

    private data class CachedStringEntry(val value: String?, val timestamp: Long)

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
            evictExpired(map, now, ttlMs)
            if (map.size >= MAX_CACHE_ENTRIES) {
                // Evict the entry with the oldest timestamp (not just the first map key,
                // since ConcurrentHashMap does not guarantee insertion order).
                val oldestKey = map.entries.minByOrNull { it.value.timestamp }?.key
                oldestKey?.let { map.remove(it) }
            }
        }
        map[key] = CachedStringEntry(value, now)
    }

    /**
     * Runs a provider search with positive/negative caching and per-query
     * single-flight deduplication.
     *
     * A track with no search result used to be re-queried on every presence tick
     * (and several times within one payload build), adding latency and failed
     * network calls. Misses are now cached briefly and concurrent lookups for the
     * same query share one request.
     */
    private suspend fun lookupTrackUrlWithCache(
        cache: ConcurrentHashMap<String, CachedStringEntry>,
        inFlight: ConcurrentHashMap<String, Deferred<String?>>,
        query: String,
        loader: suspend () -> String?,
    ): String? {
        val key = query.lowercase()
        val now = System.currentTimeMillis()
        val cached = cache[key]
        if (cached != null) {
            val ttl = if (cached.value.isNullOrBlank()) {
                TRACK_LOOKUP_NEGATIVE_TTL_MS
            } else {
                TRACK_LOOKUP_CACHE_TTL_MS
            }
            if (now - cached.timestamp <= ttl) return cached.value?.takeIf { it.isUsableDirectUrl() }
            cache.remove(key, cached)
        }

        inFlight[key]?.let { return it.await() }
        val deferred = CompletableDeferred<String?>()
        val raced = inFlight.putIfAbsent(key, deferred)
        if (raced != null) return raced.await()

        try {
            val result = loader()?.takeIf { it.isUsableDirectUrl() }
            cache[key] = CachedStringEntry(result, System.currentTimeMillis())
            deferred.complete(result)
            return result
        } catch (e: CancellationException) {
            deferred.cancel(e)
            throw e
        } catch (_: Exception) {
            // Treat transient failures as a short-lived miss so retries are bounded.
            cache[key] = CachedStringEntry(null, System.currentTimeMillis())
            deferred.complete(null)
            return null
        } finally {
            inFlight.remove(key, deferred)
        }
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

    /** Returns embedded cover bitmap (ALBUM_ART or ART), intentionally avoiding DISPLAY_ICON. */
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

    /** Returns the first non-blank artwork URI across standard MediaMetadata URI fields. */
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

    /**
     * Returns a public `https://` cover/thumbnail URL already published by the
     * media session, or `null` when only a local Bitmap/URI is available.
     *
     * Streaming clients such as YouTube Music expose a remote thumbnail rather
     * than a device-local image. Forwarding that URL directly into the presence
     * asset lets Discord fetch it, avoiding a decode + Cloudflare re-upload on
     * every media tick. Only the track-scoped YouTube thumbnail is synthesized
     * from a video id (never an album/playlist-wide artwork URI, which would
     * leak the same cover across every track of a playlist).
     */
    fun getCoverArtUrl(metadata: MediaMetadata, packageName: String?): String? {
        val artworkUri = getArtworkUri(metadata)
        if (artworkUri?.startsWith("https://", ignoreCase = true) == true ||
            artworkUri?.startsWith("http://", ignoreCase = true) == true
        ) {
            return artworkUri
        }

        // Some notification providers (notably SoundCloud) expose a public cover URL
        // in another metadata field while also providing an embedded Bitmap. Detect
        // known public artwork hosts here so Discord can fetch the URL directly and
        // no local bitmap upload is needed.
        findPublicArtworkUrlInMetadata(metadata)?.let { return it }

        if (MediaServiceResolver.isYouTube(packageName)) {
            val videoId = findVideoIdInMetadata(metadata)
            if (videoId != null) {
                return "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
            }
        }
        return null
    }

    /**
     * Finds a public artwork URL stored in any MediaMetadata field.
     *
     * Scans every string-valued metadata field for any https URL that looks
     * like an image (image file extension or image-related path segment).
     * This catches cover art URLs from any provider (Streetvoice, SoundCloud,
     * Bandcamp, etc.) without needing to know their specific CDN domain in
     * advance.
     */
    private fun findPublicArtworkUrlInMetadata(metadata: MediaMetadata): String? {
        val values = metadata.keySet().mapNotNull { key ->
            runCatching { safeGetString(metadata, key) }.getOrNull()
                ?.replace("\\/", "/")
                ?.replace("&amp;", "&")
                ?.trim()
                ?.takeIf { it.length <= 2048 }
        }

        return values.asSequence()
            .filter { url ->
                url.startsWith("http://", ignoreCase = true) ||
                    url.startsWith("https://", ignoreCase = true)
            }
            .filter { url ->
                val lower = url.lowercase()
                // Image file extensions
                lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") ||
                    lower.endsWith(".webp") || lower.endsWith(".gif") || lower.endsWith(".bmp") ||
                    // Image-related path segments
                    lower.contains("/image/") || lower.contains("/img/") || lower.contains("/photo/") ||
                    lower.contains("/cover/") || lower.contains("/art/") || lower.contains("/avatar/") ||
                    lower.contains("/uploads/") || lower.contains("/media/") ||
                    lower.contains("/thumbs/") || lower.contains("/static/")
            }
            .firstOrNull()
    }

    /**
     * Last-resort artwork harvest from a provider page for any host in [MEDIA_HOSTS].
     *
     * Only call this when the notification/session provided no artwork bitmap or
     * URL — otherwise the page fetch would be wasted work. Uses the track/media
     * URL already present in metadata (never the search endpoint), caches the
     * result (including misses) and deduplicates concurrent lookups.
     *
     * @return a public https:// og:image/twitter:image URL, or null when nothing
     *   usable was found.
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun harvestProviderArtworkUrl(
        metadata: MediaMetadata,
        packageName: String?,
    ): String? {
        val sourceUrl = firstMetadataUrl(metadata)
            ?.takeIf {
                it.isUsableDirectUrl() &&
                    !it.contains("/search", ignoreCase = true) &&
                    it.matchesAnyMediaHost()
            }
            ?: return null

        // If the first path segment looks like a hostname (contains a dot), it's likely a
        // CDN hostname mistakenly placed in the URL path (e.g.
        // https://soundcloud.com/a-v2.sndcn.com/...). Treat as protocol-relative:
        // https://a-v2.sndcn.com/...
        val resolvedUrl = parseSafeUri(sourceUrl)?.let { uri ->
            val firstSegment = uri.path?.removePrefix("/")?.takeWhile { it != '/' } ?: ""
            if (firstSegment.contains('.')) {
                "https://$firstSegment/"
            } else {
                sourceUrl
            }
        } ?: sourceUrl

        return lookupTrackUrlWithCache(providerArtworkCache, providerArtworkInFlight, resolvedUrl) {
            val html = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
                client.get(sourceUrl) {
                    headers.append("User-Agent", DESKTOP_USER_AGENT)
                    headers.append("Accept-Language", "en-US,en;q=0.9")
                }.bodyAsText()
            } ?: return@lookupTrackUrlWithCache null

            extractChannelIconUrlFromHtml(html, sourceUrl)
                ?.takeIf { it.startsWith("https://", ignoreCase = true) }
        }
    }

    fun getArtistOrAuthor(metadata: MediaMetadata): String? =
        safeGetString(metadata, MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_AUTHOR)?.takeIf { it.isNotBlank() }

    fun getAllArtists(metadata: MediaMetadata): List<String> {
        val artist = getArtistOrAuthor(metadata) ?: return emptyList()
        return splitArtists(artist)
    }

    fun getPrimaryArtist(metadata: MediaMetadata): String? =
        getAllArtists(metadata).firstOrNull()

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
        }
        return result.distinct()
    }

    fun getAlbum(metadata: MediaMetadata): String? =
        safeGetString(metadata, MediaMetadata.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() }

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

    fun getAlbumArtists(metadata: MediaMetadata): String? =
        safeGetString(metadata, MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.takeIf { it.isNotBlank() }
            ?: getArtistOrAuthor(metadata)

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

    // --- Direct & canonical URL resolution across MEDIA_HOSTS ---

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
        // Handle Spotify track URIs (spotify:track:...) which are not http URLs.
        val spotifyTrackUri = listOf(
            METADATA_KEY_SOURCE_URL,
            METADATA_KEY_MEDIA_URI,
            MediaMetadata.METADATA_KEY_MEDIA_ID,
        ).mapNotNull { safeGetString(metadata, it)?.trim() }
            .firstOrNull { it.lowercase().startsWith("spotify:track:") }
        if (spotifyTrackUri != null) {
            val id = spotifyTrackUri.substringAfter("spotify:track:").substringBefore('?').trim()
            if (id.isNotBlank()) return "https://open.spotify.com/track/$id"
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
        }
        return null
    }

    /**
     * Resolves a direct track/watch URL across [MEDIA_HOSTS] (including Spotify `open.spotify.com`
     * and `spotify:track:` URIs) from metadata fields and URLs without scraping.
     */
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
            resolveDirectTrackCandidate(value, packageName)?.let { return it }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            resolveDirectTrackCandidate(url, packageName)?.let { return it }
        }
        return getMediaUrl(metadata, packageName)
    }

    private fun resolveDirectTrackCandidate(rawValue: String, packageName: String?): String? {
        val decoded = decodeUrlIfNeeded(rawValue.trim())
        val lower = decoded.lowercase()

        if (lower.startsWith("spotify:track:")) {
            val id = decoded.substringAfter("spotify:track:")
                .substringBefore('?')
                .substringBefore('&')
                .trim()
            if (id.isNotBlank()) return "https://open.spotify.com/track/$id"
        }

        if (!decoded.isUsableDirectUrl()) return null

        if (YouTubeResolver.isYoutubeFamilyUrl(decoded)) {
            return YouTubeResolver.toRpcUrl(decoded)?.takeIf { it.isUsableDirectUrl() }
        }

        canonicalizeDirectMediaHostUrl(decoded)?.takeIf { it.isUsableDirectUrl() }?.let { return it }
        return normalizeMediaUrl(decoded, packageName)?.takeIf { it.isUsableDirectUrl() }
    }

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
            if (isRawAlbumId || value.isUsableDirectUrl()) {
                resolveAlbumUrl(value)?.let { return it }
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            if (url.isUsableDirectUrl()) {
                resolveAlbumUrl(url)?.let { return it }
            }
        }
        return null
    }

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
            if (isRawPlaylistId || value.isUsableDirectUrl()) {
                resolvePlaylistUrl(value)?.let { return it }
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            if (url.isUsableDirectUrl()) {
                resolvePlaylistUrl(url)?.let { return it }
            }
        }
        return null
    }

    // --- Per-host canonicalization across MEDIA_HOSTS ---

    private fun parseSafeUri(raw: String): URI? = try {
        URI(raw)
    } catch (_: Exception) {
        try {
            URI(raw.replace(" ", "%20"))
        } catch (_: Exception) {
            null
        }
    }

    private fun canonicalizeDirectMediaHostUrl(rawUrl: String): String? {
        val trimmed = decodeUrlIfNeeded(rawUrl.trim())
        if (!trimmed.isUsableDirectUrl()) return null

        val uri = parseSafeUri(trimmed) ?: return null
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

            host == "on.soundcloud.com" ->
                segments.firstOrNull()
                    ?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
                    ?.let { "https://on.soundcloud.com/$it" }

            host == "soundcloud.com" || host == "m.soundcloud.com" ->
                canonicalSoundCloudUrl(segments)

            host == "streetvoice.com" || host == "m.streetvoice.com" ->
                canonicalStreetVoiceUrl(segments)

            host == "bandcamp.com" || host.endsWith(".bandcamp.com") ->
                canonicalBandcampUrl(trimmed, host, segments)

            host == "deezer.com" || host.endsWith(".deezer.com") ->
                canonicalTypeIdUrl(segments, setOf("track", "album", "playlist", "artist"), "https://www.deezer.com")

            host == "tidal.com" || host == "listen.tidal.com" ->
                canonicalTypeIdUrl(segments, setOf("track", "album", "playlist", "artist"), "https://tidal.com")

            host == "music.amazon.com" || host == "music.amazon.co.jp" || host == "amazon.com/music" -> {
                val trackIdx = segments.indexOfFirst { it.equals("track", ignoreCase = true) || it.equals("tracks", ignoreCase = true) }
                if (trackIdx != -1 && segments.size > trackIdx + 1) {
                    "https://music.amazon.com/track/${segments[trackIdx + 1]}"
                } else {
                    null
                }
            }

            host == "bilibili.com" || host == "m.bilibili.com" -> {
                val videoIdx = segments.indexOf("video")
                if (videoIdx != -1 && segments.size > videoIdx + 1) {
                    "https://www.bilibili.com/video/${segments[videoIdx + 1]}"
                } else {
                    null
                }
            }

            host == "b23.tv" ->
                segments.firstOrNull()
                    ?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
                    ?.let { "https://b23.tv/$it" }

            host == "nicovideo.jp" || host == "sp.nicovideo.jp" -> {
                val watchIdx = segments.indexOf("watch")
                if (watchIdx != -1 && segments.size > watchIdx + 1) {
                    "https://www.nicovideo.jp/watch/${segments[watchIdx + 1]}"
                } else {
                    null
                }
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

    private fun extractSoundCloudSetUrlFromQuery(rawUrl: String): String? {
        val decoded = decodeUrlIfNeeded(rawUrl.trim())
        if (!decoded.isUsableDirectUrl()) return null
        val uri = parseSafeUri(decoded) ?: return null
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
            return if (uri.host?.contains("music.youtube.com", ignoreCase = true) == true) {
                "https://music.youtube.com/playlist?list=$listParam"
            } else {
                "https://www.youtube.com/playlist?list=$listParam"
            }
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

    private fun resolveTrackUrl(url: String): String? {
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

    private fun resolveAlbumUrl(url: String): String? {
        val trimmed = decodeUrlIfNeeded(url.trim())
        val lower = trimmed.lowercase()
        // Raw IDs (MPREb, OLAK5uy, spotify:album:) are not http URLs but are valid album identifiers.
        val isRawAlbumId = trimmed.startsWith("MPREb", ignoreCase = true) ||
            trimmed.startsWith("OLAK5uy", ignoreCase = true) ||
            lower.startsWith("spotify:album:")
        if (!isRawAlbumId && !trimmed.isUsableDirectUrl()) return null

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

    private fun resolvePlaylistUrl(url: String): String? {
        val trimmed = decodeUrlIfNeeded(url.trim())
        val lower = trimmed.lowercase()
        // Raw IDs (VLPL, VLRDCLAK, spotify:playlist:) are not http URLs but are valid playlist identifiers.
        val isRawPlaylistId = trimmed.startsWith("VLPL", ignoreCase = true) ||
            trimmed.startsWith("VLRDCLAK", ignoreCase = true) ||
            lower.startsWith("spotify:playlist:")
        if (!isRawPlaylistId && !trimmed.isUsableDirectUrl()) return null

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

    // --- Short-link expansion, metadata search lookups & YouTube resolution ---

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
            if (normalized != null) {
                cachePut(shortUrlRedirectCache, decoded, normalized, SHORT_LINK_CACHE_TTL_MS)
            }
            normalized
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.v("MetadataResolver", "Short link expansion failed for $decoded: ${e.message}")
            canonicalizeDirectMediaHostUrl(decoded)?.takeIf { it.isUsableDirectUrl() }
        }
    }

    private suspend fun lookupSoundCloudTrackUrlByMetadata(metadata: MediaMetadata): String? {
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist = getPrimaryArtist(metadata)?.trim().orEmpty()
        if (title.isEmpty() && artist.isEmpty()) return null

        val query = listOf(artist, title).filter { it.isNotEmpty() }.joinToString(" ").trim()
        return lookupTrackUrlWithCache(soundCloudSearchTrackCache, soundCloudSearchInFlight, query) {
            val html = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
                client.get("https://soundcloud.com/search/sounds") {
                    parameter("q", query)
                    headers.append("User-Agent", DESKTOP_USER_AGENT)
                    headers.append("Accept-Language", "en-US,en;q=0.9")
                }.bodyAsText()
            } ?: return@lookupTrackUrlWithCache null

            val resolvedTrack = extractFirstSoundCloudTrackUrlFromHtml(html)
            logger.d("SoundCloud", "Metadata lookup for '$query' -> ${resolvedTrack ?: "null"}")
            resolvedTrack
        }
    }

    private fun extractFirstSoundCloudTrackUrlFromHtml(html: String): String? {
        val cleaned = html.replace("\\/", "/").replace("&amp;", "&")
        val matches = (
            Regex("""https?://(?:m\.|www\.)?soundcloud\.com/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+""")
                .findAll(cleaned)
                .map { it.value } +
            // SoundCloud search markup also emits relative <a href="/artist/track"> links.
            Regex("""/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+""")
                .findAll(cleaned)
                .map { "https://soundcloud.com${it.value}" }
        )
            .map { decodeUrlIfNeeded(it).replace("://www.", "://").replace("://m.", "://") }
            .map { if (it.startsWith("http://")) "https://${it.removePrefix("http://")}" else it }

        for (candidate in matches) {
            if (!candidate.isUsableDirectUrl()) continue
            val uri = parseSafeUri(candidate) ?: continue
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

    private suspend fun lookupStreetVoiceTrackUrlByMetadata(metadata: MediaMetadata): String? {
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist = getPrimaryArtist(metadata)?.trim().orEmpty()
        if (title.isEmpty() && artist.isEmpty()) return null

        val query = listOf(artist, title).filter { it.isNotEmpty() }.joinToString(" ").trim()
        return lookupTrackUrlWithCache(streetVoiceSearchTrackCache, streetVoiceSearchInFlight, query) {
            val html = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
                client.get("https://streetvoice.com/search/") {
                    parameter("q", query)
                    headers.append("User-Agent", DESKTOP_USER_AGENT)
                    headers.append("Accept-Language", "zh-TW,zh;q=0.9,en-US;q=0.8,en;q=0.7")
                }.bodyAsText()
            } ?: return@lookupTrackUrlWithCache null

            val resolvedTrack = extractFirstStreetVoiceTrackUrlFromHtml(html)
            logger.d("StreetVoice", "Metadata lookup for '$query' -> ${resolvedTrack ?: "null"}")
            resolvedTrack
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
            val uri = parseSafeUri(candidate) ?: continue
            val segments = pathSegments(uri)
            if (segments.size < 2) continue
            val channelId = segments[0].lowercase()
            val songSlug = segments[1].lowercase()
            if (channelId in NON_PROFILE_SECTION_SLUGS || songSlug in NON_MEDIA_SUBPAGE_SLUGS) continue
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
            if (value.isEmpty()) continue
            // Accept bare YouTube video IDs (e.g. MEDIA_ID = "dQw4w9WgXcQ") that are not URLs.
            if (YouTubeResolver.isValidVideoId(value)) return value
            if (!value.isUsableDirectUrl()) continue
            val id = YouTubeResolver.extractVideoId(value) ?: continue
            if (YouTubeResolver.isValidVideoId(id)) return id
        }
        return null
    }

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

    suspend fun resolveYouTubeVideo(
        metadata: MediaMetadata,
        extraValues: List<String> = emptyList(),
    ): YouTubeResolver.Video? {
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

        // Check secondary display/album text fields before falling back to title/artist search.
        val secondaryYouTubeUrl = listOf(
            MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE,
            MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION,
            MediaMetadata.METADATA_KEY_ALBUM,
        ).mapNotNull { safeGetString(metadata, it) }
            .flatMap { Regex("https?://[^\\s\"<>]+").findAll(it).map(MatchResult::value) }
            .firstOrNull { YouTubeResolver.isYoutubeFamilyUrl(it) && it.isUsableDirectUrl() }
        if (secondaryYouTubeUrl != null) {
            YouTubeResolver.lookup(YouTubeResolver.unwrapYmusicUrl(secondaryYouTubeUrl))?.let { return it }
        }

        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim()
        if (title.isNullOrEmpty()) return null
        val artist = getArtistOrAuthor(metadata)
        return YouTubeResolver.lookupByTitle(title, artist)
    }

    // --- Channel / Creator Icon & Profile HTML Parsing ---

    /**
     * Resolves a channel/profile icon image URL across [MEDIA_HOSTS] using platform-specific
     * avatar resolvers first and best-effort profile HTML parsing (`og:image`, `twitter:image`,
     * or avatar `<img>` tags) for other supported hosts when a profile URL exists.
     */
    suspend fun getChannelIconUrl(
        metadata: MediaMetadata,
        packageName: String?,
        extraValues: List<String> = emptyList(),
    ): String? {
        when {
            MediaServiceResolver.isYouTube(packageName) ->
                getChannelAvatarUrl(metadata, packageName, extraValues)?.let { return it }
            MediaServiceResolver.isStreetVoice(packageName) ->
                getStreetVoiceChannelAvatarUrl(metadata, packageName)?.let { return it }
            MediaServiceResolver.isSoundCloud(packageName) ->
                getSoundCloudChannelAvatarUrl(metadata, packageName)?.let { return it }
        }

        // Reuse the artist URL the caller already resolved instead of calling
        // getArtistUrl() again — for SoundCloud that would re-run the track search.
        val profileUrl = extraValues.firstOrNull { it.isUsableDirectUrl() }
            ?: getArtistUrl(metadata, packageName)
            ?: extractCanonicalProfileUrlFromMetadata(metadata, extraValues)
            ?: return null
        if (!profileUrl.isUsableDirectUrl()) return null

        val cacheKey = profileUrl.lowercase()
        cacheGet(channelIconCache, cacheKey, AVATAR_CACHE_TTL_MS)?.let { cached ->
            return cached.takeIf { it.isUsableDirectUrl() }
        }

        return try {
            val html = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
                client.get(profileUrl) {
                    headers.append("User-Agent", DESKTOP_USER_AGENT)
                    headers.append("Accept-Language", "en-US,en;q=0.9,zh-TW;q=0.8")
                }.bodyAsText()
            } ?: return null

            val iconUrl = extractChannelIconUrlFromHtml(html, profileUrl)
            if (iconUrl != null) {
                cachePut(channelIconCache, cacheKey, iconUrl, AVATAR_CACHE_TTL_MS)
            }
            iconUrl
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.v("MetadataResolver", "Channel icon HTML parse failed for $profileUrl: ${e.message}")
            null
        }
    }

    private fun extractCanonicalProfileUrlFromMetadata(
        metadata: MediaMetadata,
        extraValues: List<String>,
    ): String? {
        val rawUrl = firstMetadataUrl(metadata, extraValues) ?: return null
        val decoded = decodeUrlIfNeeded(rawUrl.trim())
        if (!decoded.isUsableDirectUrl()) return null

        val uri = parseSafeUri(decoded) ?: return null
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        val matchesHost = MEDIA_HOSTS.any { allowed ->
            val clean = allowed.removePrefix("www.")
            host == clean || host.endsWith(".$clean")
        }
        if (!matchesHost) return null

        val segments = pathSegments(uri)
        if (segments.isEmpty() || segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS }) return null

        // Bandcamp root domain is itself a profile/artist page regardless of path.
        if (host == "bandcamp.com") return "https://bandcamp.com"

        if (segments.first().lowercase() in NON_PROFILE_SECTION_SLUGS) return null

        return when {
            host == "soundcloud.com" || host == "m.soundcloud.com" ->
                "https://soundcloud.com/${segments.first()}"
            host == "streetvoice.com" || host == "m.streetvoice.com" ->
                "https://streetvoice.com/${segments.first()}"
            host == "bandcamp.com" ->
                "https://bandcamp.com"
            host.endsWith(".bandcamp.com") && host != "bandcamp.com" ->
                "https://$host"
            else -> canonicalizeDirectMediaHostUrl(decoded)
        }
    }

    private fun extractChannelIconUrlFromHtml(html: String, baseUrl: String): String? {
        val cleanedHtml = html.replace("\\/", "/").replace("&amp;", "&")
        extractStreetVoiceAvatarFromHtml(cleanedHtml)?.let { return it }
        extractSoundCloudAvatarFromHtml(cleanedHtml)?.let { return it }

        val candidates = buildList {
            Regex(
                """<meta[^>]+(?:property|name)=["'](?:og:image|twitter:image)["'][^>]+content=["']([^"']+)["']""",
                RegexOption.IGNORE_CASE,
            )
                .findAll(cleanedHtml)
                .mapNotNull { it.groupValues.getOrNull(1) }
                .forEach(::add)

            Regex(
                """<img[^>]+(?:class|id|alt)=["'][^"']*(?:avatar|profile|channel|artist)[^"']*["'][^>]+src=["']([^"']+)["']""",
                RegexOption.IGNORE_CASE,
            )
                .findAll(cleanedHtml)
                .mapNotNull { it.groupValues.getOrNull(1) }
                .forEach(::add)
        }

        for (raw in candidates) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("data:", ignoreCase = true)) continue
            val resolved = when {
                trimmed.startsWith("https://", ignoreCase = true) ||
                    trimmed.startsWith("http://", ignoreCase = true) -> trimmed
                trimmed.startsWith("//") -> "https:$trimmed"
                trimmed.startsWith("/") -> {
                    // If the path looks like a hostname (contains a dot), it's likely a
                    // protocol-relative URL missing the leading "//" (e.g. "/a-v2.sndcdn.com/...").
                    // Treat it as https://hostname/... instead of resolving against the
                    // base URL's host, which would produce an invalid URL like
                    // https://soundcloud.com/a-v2.sndcdn.com/... (404).
                    if (trimmed.contains('.')) {
                        "https:${trimmed.replaceFirst("/", "//")}"
                    } else {
                        val root = parseSafeUri(baseUrl)?.let { u ->
                            val port = if (u.port > 0) ":${u.port}" else ""
                            "${u.scheme ?: "https"}://${u.host}$port"
                        }
                        if (root != null) "$root$trimmed" else null
                    }
                }
                else -> null
            } ?: continue

            if (resolved.isUsableDirectUrl()) {
                return resolved
            }
        }
        return null
    }

    suspend fun getChannelAvatarUrl(
        metadata: MediaMetadata,
        packageName: String?,
        extraValues: List<String> = emptyList(),
        avatarResolver: YouTubeChannelAvatarResolver = defaultYouTubeAvatarResolver
            ?: YouTubeChannelAvatarResolver(logger, client),
    ): String? {
        if (!MediaServiceResolver.isYouTube(packageName)) return null

        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim() ?: "unknown"
        val artist = getArtistOrAuthor(metadata)?.trim() ?: "unknown"

        val video = resolveYouTubeVideo(metadata, extraValues)
        val videoId = video?.let { YouTubeResolver.extractVideoId(it.watchUrl) }

        // Fast path: resolve from videoId when available.
        if (videoId != null) {
            cacheGet(youtubeChannelAvatarCache, videoId)?.let { cached ->
                logger.v("MediaImage", "Channel avatar cache hit for $videoId -> $cached")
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

            if (avatar != null) {
                cachePut(youtubeChannelAvatarCache, videoId, avatar)
            }
            return avatar
        }

        // Fallback: resolve from channel URL when video resolution fails
        // (e.g. modded YouTube clients like app.morphe.android.youtube).
        val channelUrl = extraValues.firstOrNull { it.isNotBlank() && it.contains("youtube.com", ignoreCase = true) }
            ?: safeGetString(metadata, METADATA_KEY_SOURCE_URL)
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI)
        if (channelUrl?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() } != null) {
            val channelAvatar = YouTubeResolver.lookupChannelAvatarByChannelUrl(channelUrl)
            if (channelAvatar != null) {
                logger.v("MediaImage", "Channel avatar from channel URL $channelUrl -> $channelAvatar")
                return channelAvatar
            }
        }

        logger.v("MediaImage", "Channel avatar: resolveYouTubeVideo returned null for '$title' by $artist")
        return null
    }

    suspend fun getStreetVoiceChannelAvatarUrl(metadata: MediaMetadata, packageName: String?): String? {
        val isStreetVoiceSession = MediaServiceResolver.isStreetVoice(packageName) ||
            safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.contains("streetvoice.com", ignoreCase = true) == true ||
            safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.contains("streetvoice.com", ignoreCase = true) == true ||
            safeGetString(metadata, METADATA_KEY_MEDIA_ID)?.contains("streetvoice.com", ignoreCase = true) == true
        if (!isStreetVoiceSession) return null

        val sourceUrl = safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
                ?.takeIf { it.contains("streetvoice.com", ignoreCase = true) }
            ?: scanAllMetadataForUrl(metadata)?.takeIf { it.contains("streetvoice.com", ignoreCase = true) && it.isUsableDirectUrl() }
            ?: lookupStreetVoiceTrackUrlByMetadata(metadata)

        val channelId = extractStreetVoiceChannelId(sourceUrl) ?: return null
        return lookupStreetVoiceAvatar(channelId)
    }

    private fun extractStreetVoiceChannelId(url: String?): String? {
        if (url.isNullOrBlank() || !url.isUsableDirectUrl()) return null
        val decoded = decodeUrlIfNeeded(url.trim())
        if (!decoded.isUsableDirectUrl()) return null
        val uri = parseSafeUri(decoded) ?: return null
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        if (host != "streetvoice.com" && host != "m.streetvoice.com") return null
        val segments = pathSegments(uri)
        if (segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS || it.equals("search", ignoreCase = true) }) {
            return null
        }
        return segments.firstOrNull()?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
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
            if (matched != null) {
                cachePut(streetVoiceAvatarCache, channelId, matched)
            }
            matched
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.v("MediaImage", "StreetVoice avatar fetch failed for $channelId: ${e.message}")
            null
        }
    }

    private fun extractStreetVoiceAvatarFromHtml(html: String): String? {
        val cleanedHtml = html.replace("\\/", "/").replace("&amp;", "&")
        val absolutePatterns = listOf(
            Regex("""https://akstatic\.streetvoice\.com/profile_images/[^\s"'<>\\]+"""),
            Regex("""https://streetvoice\.com/profile_images/[^\s"'<>\\]+"""),
        )
        for (pattern in absolutePatterns) {
            val rawUrl = pattern.find(cleanedHtml)?.value ?: continue
            val cleaned = rawUrl.trimEnd(',', ';', ')', '"', '\'')
            if (cleaned.isUsableDirectUrl()) return cleaned
        }
        // The relative-path regex must use group 1: match.value includes the quotes,
        // which made the URL unusable and silently dropped relative avatars.
        val relativePath = Regex("""["'](/profile_images/[^"']+)["']""")
            .find(cleanedHtml)?.groupValues?.getOrNull(1) ?: return null
        val normalized = "https://streetvoice.com$relativePath"
        return normalized.takeIf { it.isUsableDirectUrl() }
    }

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
        val uri = parseSafeUri(decoded) ?: return null
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        if (host != "soundcloud.com" && host != "m.soundcloud.com") return null
        val segments = pathSegments(uri)
        if (segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS || it.equals("search", ignoreCase = true) }) {
            return null
        }
        return segments.firstOrNull()?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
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
            if (matched != null) {
                cachePut(soundCloudAvatarCache, username, matched)
            }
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
            val cleaned = rawUrl.substringBefore('?').trimEnd(',', ';', ')', '"', '\'')
            if (cleaned.isUsableDirectUrl()) return cleaned
        }
        return null
    }

    // --- Browser, metadata scan & artist URL helpers ---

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
            MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION,
            MediaMetadata.METADATA_KEY_MEDIA_ID,
        )
        for (key in keys) {
            val value = safeGetString(metadata, key)?.trim()
            if (!value.isNullOrEmpty()) {
                if (value.isUsableDirectUrl()) return value
                Regex("https?://[^\\s\"<>]+").find(value)?.value
                    ?.trimEnd(')', ',', ']', '"', '\'')
                    ?.takeIf { it.isUsableDirectUrl() }
                    ?.let { return it }
            }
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
            ?: scanAllMetadataForUrl(metadata)
        val sourceUrl = if (rawSourceUrl?.contains("on.soundcloud.com", ignoreCase = true) == true) {
            expandShortUrlIfNeeded(rawSourceUrl) ?: rawSourceUrl
        } else {
            rawSourceUrl
        }

        // Resolve by host or package so browser/wrapper sessions on any MEDIA_HOST still work.
        val parsedArtistUrl = when {
            "soundcloud" in pkg || sourceUrl?.contains("soundcloud.com", ignoreCase = true) == true -> {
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

            "spotify" in pkg || sourceUrl?.contains("spotify.com", ignoreCase = true) == true ->
                spotifyArtistUrl(sourceUrl)

            "bandcamp" in pkg || sourceUrl?.contains("bandcamp.com", ignoreCase = true) == true ->
                bandcampArtistUrl(sourceUrl)

            MediaServiceResolver.isYouTube(packageName) ||
                "youtube" in pkg || "ymusic" in pkg || "simpmusic" in pkg ||
                "vimusic" in pkg || "innertune" in pkg ||
                (sourceUrl != null && YouTubeResolver.isYoutubeFamilyUrl(sourceUrl)) ->
                youtubeArtistUrl(sourceUrl)

            "spotube" in pkg -> if (sourceUrl?.contains("spotify.com", ignoreCase = true) == true) {
                spotifyArtistUrl(sourceUrl)
            } else {
                youtubeArtistUrl(sourceUrl)
            }

            "deezer" in pkg || sourceUrl?.contains("deezer.com", ignoreCase = true) == true ->
                extractSlugAfterKey(sourceUrl, "deezer.com", "artist", "https://www.deezer.com/artist/")

            "apple" in pkg || sourceUrl?.contains("music.apple.com", ignoreCase = true) == true ->
                appleMusicArtistUrl(sourceUrl)

            "streetvoice" in pkg || sourceUrl?.contains("streetvoice.com", ignoreCase = true) == true ->
                streetVoiceArtistUrl(sourceUrl)

            "tidal" in pkg || sourceUrl?.contains("tidal.com", ignoreCase = true) == true ->
                extractSlugAfterKey(sourceUrl, "tidal.com", "artist", "https://tidal.com/artist/")

            else -> extractGenericHostProfileUrl(sourceUrl)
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

    private fun extractGenericHostProfileUrl(sourceUrl: String?): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null
        if (!url.isUsableDirectUrl()) return null
        val uri = parseSafeUri(url) ?: return null
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        val matchesHost = MEDIA_HOSTS.any { allowed ->
            val clean = allowed.removePrefix("www.")
            host == clean || host.endsWith(".$clean")
        }
        if (!matchesHost) return null
        val segments = pathSegments(uri)
        if (segments.isEmpty() || segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS }) return null
        val first = segments.first()
        if (first.lowercase() in NON_PROFILE_SECTION_SLUGS) return null
        return "https://$host/$first"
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
        val segments = pathSegments(parseSafeUri(url) ?: return null)
        val typeIndex = segments.indexOfFirst { it in listOf("artist", "album", "playlist") }
        return if (typeIndex != -1 && segments.size > typeIndex + 1) {
            "https://open.spotify.com/${segments[typeIndex]}/${segments[typeIndex + 1]}"
        } else {
            null
        }
    }

    private fun bandcampArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null
        if (!url.contains("bandcamp.com") || !url.isUsableDirectUrl()) return null
        val host = parseSafeUri(url)?.host?.lowercase() ?: return null
        return if (host.endsWith(".bandcamp.com") && host != "bandcamp.com") "https://$host" else null
    }

    private fun appleMusicArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null
        if (!url.contains("music.apple.com") || !url.isUsableDirectUrl()) return null
        val segments = pathSegments(parseSafeUri(url) ?: return null)
        val artistIndex = segments.indexOf("artist")
        if (artistIndex != -1 && segments.size > artistIndex + 1) {
            val storefront = if (artistIndex >= 1) segments[0] else "us"
            val primary = segments[artistIndex + 1]
            val maybeId = segments.getOrNull(artistIndex + 2)?.takeIf { it.all(Char::isDigit) }
            val artistPath = if (maybeId != null) "$primary/$maybeId" else primary
            return "https://music.apple.com/$storefront/artist/$artistPath"
        }
        return null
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
        val segments = pathSegments(parseSafeUri(url) ?: return null)
        if (segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS || it.equals("search", ignoreCase = true) }) {
            return null
        }
        return segments.getOrNull(segmentIndex)
            ?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
            ?.let { "$prefix$it" }
    }

    private fun extractSlugAfterKey(
        sourceUrl: String?,
        hostMarker: String,
        keySegment: String,
        prefix: String,
    ): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null
        if (!url.contains(hostMarker, ignoreCase = true) || !url.isUsableDirectUrl()) return null
        val segments = pathSegments(parseSafeUri(url) ?: return null)
        if (segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS || it.equals("search", ignoreCase = true) }) {
            return null
        }
        val idx = segments.indexOf(keySegment)
        return if (idx != -1 && segments.size > idx + 1) "$prefix${segments[idx + 1]}" else null
    }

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

    /**
     * True when [this] points at any supported media host in [MEDIA_HOSTS].
     * Handles hosts that include a path (e.g. `amazon.com/music`) by comparing
     * the full `host + path` target as well as the bare host.
     */
    private fun String.matchesAnyMediaHost(): Boolean {
        val uri = parseSafeUri(decodeUrlIfNeeded(trim())) ?: return false
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return false
        val fullTarget = "$host${uri.path.orEmpty()}"
        return MEDIA_HOSTS.any { allowed ->
            val clean = allowed.removePrefix("www.")
            host == clean || host.endsWith(".$clean") || fullTarget.startsWith(clean)
        }
    }

    private fun String.isNonMediaStaticPageUrl(): Boolean {
        val uri = parseSafeUri(decodeUrlIfNeeded(trim())) ?: return false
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

    @Suppress("unused")
    private fun buildDirectSongUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim() ?: return null
        if (artist.isBlank() || title.isBlank()) return null

        val artistSlug = slugifyUrlSegment(artist).takeIf { it.isNotEmpty() } ?: return null
        val titleSlug = slugifyUrlSegment(title).takeIf { it.isNotEmpty() } ?: return null

        val encodedArtist = URLEncoder.encode(artistSlug, StandardCharsets.UTF_8.name())
        val encodedTitle = URLEncoder.encode(titleSlug, StandardCharsets.UTF_8.name())
        return "https://soundcloud.com/$encodedArtist/$encodedTitle"
    }

    private fun slugifyUrlSegment(value: String): String {
        return value.lowercase()
            .replace(Regex("[\\s_]+"), "-")
            .replace(Regex("[^a-z0-9\\-]"), "")
            .replace(Regex("-{2,}"), "-")
            .replace(Regex("^-|-$"), "")
    }

    private fun buildStreetVoiceSongUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim() ?: return null
        if (artist.isBlank() || title.isBlank()) return null

        val artistSlug = slugifyUrlSegment(artist).takeIf { it.isNotEmpty() } ?: return null
        val titleSlug = slugifyUrlSegment(title).takeIf { it.isNotEmpty() } ?: return null

        val encodedArtist = URLEncoder.encode(artistSlug, StandardCharsets.UTF_8.name())
        val encodedTitle = URLEncoder.encode(titleSlug, StandardCharsets.UTF_8.name())
        return "https://streetvoice.com/$encodedArtist/songs/$encodedTitle"
    }
    @Suppress("unused")
    private fun encodeSegment(segment: String): String =
        URLEncoder.encode(segment, StandardCharsets.UTF_8.name())
}