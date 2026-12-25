package com.himyjan.kizzy.data.get_current_data.media

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.media.MediaMetadata
import com.himyjan.kizzy.data.rpc.MediaServiceResolver
import com.himyjan.kizzy.data.rpc.YouTubeChannelAvatarLookup
import com.himyjan.kizzy.data.rpc.YouTubeChannelAvatarResolver
import com.himyjan.kizzy.data.rpc.YouTubeResolver
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.resources.Trimable
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.request
import com.himyjan.kizzy.data.network.NetworkMonitor
import jakarta.inject.Inject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Matches the exact playing video id in YouTube thumbnail URLs exposed in MediaMetadata. */
private val YOUTUBE_THUMBNAIL_VIDEO_ID_REGEX =
    Regex("""(?:i\.ytimg\.com|img\.youtube\.com)/vi/([A-Za-z0-9_-]{11})/""")

/**
 * Resolves media metadata, direct cover/avatar URLs, artist credits, and canonical
 * direct media/artist/album/playlist URLs without uploading image bytes.
 */
class MetadataResolver @Inject constructor(
    private val logger: Logger, // Logger used for diagnostic and error reporting
    private val client: HttpClient, // Shared Ktor HTTP client for metadata and avatar lookups
) : Trimable {

    /** Injected by Hilt in production; absent in unit tests, where the gate is a no-op. */
    @Inject
    lateinit var networkMonitor: NetworkMonitor

    private val isOnline: Boolean
        get() = !::networkMonitor.isInitialized || networkMonitor.isOnline.value

    private var defaultYouTubeAvatarResolver: YouTubeChannelAvatarResolver? = null // Optional injected YouTube avatar resolver

    constructor(
        logger: Logger,
        client: HttpClient,
        defaultYouTubeAvatarResolver: YouTubeChannelAvatarResolver?,
    ) : this(logger, client) {
        this.defaultYouTubeAvatarResolver = defaultYouTubeAvatarResolver // Store optional default avatar resolver
    }

    init {
        register(this) // Register instance so companion trimAll can propagate memory trim events
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        val clearAll = level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN || // Clear all caches when UI is hidden
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL || // Clear all caches under critical memory pressure
                level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE || // Clear all caches when process is near completion
                level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND // Clear all caches when app moves to background

        if (clearAll) {
            streetVoiceAvatarCache.clear() // Wipe StreetVoice profile avatar cache
            soundCloudAvatarCache.clear() // Wipe SoundCloud avatar cache
            youtubeChannelAvatarCache.clear() // Wipe YouTube channel avatar cache
            channelIconCache.clear() // Wipe generic channel icon cache
            shortUrlRedirectCache.clear() // Wipe short URL redirect cache
            soundCloudSearchTrackCache.clear() // Wipe SoundCloud search track cache
            soundCloudArtworkCache.clear() // Wipe SoundCloud artwork cache
            streetVoiceSearchTrackCache.clear() // Wipe StreetVoice search track cache
            streetVoiceSearchAvatarCache.clear() // Wipe StreetVoice search avatar cache
            searchAvatarCache.clear() // Wipe generic search avatar cache
            providerArtworkCache.clear() // Wipe harvested provider artwork cache
        } else {
            val now = System.currentTimeMillis() // Capture current epoch millis once for TTL checks
            evictExpired(streetVoiceAvatarCache, now, AVATAR_CACHE_TTL_MS) // Evict stale StreetVoice avatars
            evictExpired(soundCloudAvatarCache, now, AVATAR_CACHE_TTL_MS) // Evict stale SoundCloud avatars
            evictExpired(youtubeChannelAvatarCache, now, AVATAR_CACHE_TTL_MS) // Evict stale YouTube avatars
            evictExpired(channelIconCache, now, AVATAR_CACHE_TTL_MS) // Evict stale channel icons
            evictExpired(shortUrlRedirectCache, now, SHORT_LINK_CACHE_TTL_MS) // Evict stale short-link redirects
            evictExpired(soundCloudSearchTrackCache, now, TRACK_LOOKUP_CACHE_TTL_MS) // Evict stale SoundCloud track lookups
            evictExpired(soundCloudArtworkCache, now, TRACK_LOOKUP_CACHE_TTL_MS) // Evict stale SoundCloud artwork lookups
            evictExpired(streetVoiceSearchTrackCache, now, TRACK_LOOKUP_CACHE_TTL_MS) // Evict stale StreetVoice track lookups
            evictExpired(streetVoiceSearchAvatarCache, now, AVATAR_CACHE_TTL_MS) // Evict stale StreetVoice search avatars
            evictExpired(searchAvatarCache, now, AVATAR_CACHE_TTL_MS) // Evict stale generic search avatars
            evictExpired(providerArtworkCache, now, TRACK_LOOKUP_CACHE_TTL_MS) // Evict stale provider artwork entries
        }
    }

    private fun evictExpired(
        cache: ConcurrentHashMap<String, CachedStringEntry>,
        nowMs: Long,
        ttlMs: Long,
    ) {
        val iterator = cache.entries.iterator() // Iterate entries safely for in-place removal
        while (iterator.hasNext()) {
            val entry = iterator.next() // Read next cache entry
            if (nowMs - entry.value.timestamp > ttlMs) { // Remove entry once its TTL window expires
                iterator.remove() // Delete expired entry from map
            }
        }
    }

    companion object {
        private const val METADATA_KEY_SOURCE_URL = "android.media.metadata.SOURCE_URL" // Metadata key for source URL
        private const val METADATA_KEY_MEDIA_URI = "android.media.metadata.MEDIA_URI" // Metadata key for media URI
        private const val METADATA_KEY_MEDIA_ID = "android.media.metadata.MEDIA_ID" // Metadata key for media ID

        private const val AVATAR_CACHE_TTL_MS = 10L * 60L * 1_000L // 10-minute TTL for avatar/icon URLs
        private const val SHORT_LINK_CACHE_TTL_MS = 30L * 60L * 1_000L // 30-minute TTL for expanded short URLs
        private const val TRACK_LOOKUP_CACHE_TTL_MS = 30L * 60L * 1_000L // 30-minute TTL for positive track/artwork lookups
        private const val TRACK_LOOKUP_NEGATIVE_TTL_MS = 10L * 60L * 1_000L // 10-minute TTL for negative/empty lookups
        private const val HTML_LOOKUP_TIMEOUT_MS = 4_000L // Fail fast on slow HTML/search scraping
        private const val MAX_CACHE_ENTRIES = 128 // Bound per-cache size to prevent unbounded growth
        private const val CHANNEL_ID_PREFIX = "UC" // Standard YouTube channel ID prefix
        private const val MIN_CHANNEL_ID_LENGTH = 22 // Minimum length for valid YouTube channel IDs
        private const val MIN_PLAYLIST_ID_LENGTH = 10 // Minimum length for valid YouTube playlist IDs

        private val instances = ConcurrentHashMap<MetadataResolver, AtomicReference<Boolean>>() // Active resolver instances for trimAll

        fun register(instance: MetadataResolver) {
            instances[instance] = AtomicReference(true) // Track resolver instance for global memory trimming
        }

        fun unregister(instance: MetadataResolver) {
            instances.remove(instance) // Remove resolver instance to prevent leaks in tests or teardown
        }

        fun trimAll(level: Int) {
            instances.keys.forEach { it.onTrimMemory(level) } // Forward trim level to all registered resolvers
        }

        private val NON_PROFILE_SECTION_SLUGS = setOf(
            "images", "assets",
            "tracks", "sets", "search", "discover", "sessions",
            "music", "discovery", "activity", "songs", "playlists", "albums",
            "you", "stream", "upload", "settings", "messages", "notifications", "pro",
            "pages", "articles", "article", "terms", "terms-of-use", "privacy", "cookies", "imprint",
            "legal", "help", "support", "about", "jobs", "press", "creators",
            "artists", "labels", "developers", "community", "charts", "popular",
            "genres", "account", "login", "signup", "download", "apps", "feed",
            "video", "watch", "ranking", "tag",
        ) // Path slugs that represent site sections rather than creator profiles

        private val NON_MEDIA_SUBPAGE_SLUGS = setOf(
            "privacy", "terms", "terms-of-use", "cookies", "imprint",
            "legal", "help", "support", "about", "jobs", "press", "contact",
            "policy", "policies", "faq", "status", "download", "apps",
        ) // Static informational/legal slugs that should not be treated as media

        private val ARTIST_SEPARATORS = listOf(
            " ft. ", " feat. ", " featuring ", " x ", " × ", " vs. ", " / ", "／", " & ", "、", ", ", "; ",
        ) // Common delimiters separating collaborating artists

        private val MEDIA_HOSTS = listOf(
            "music.apple.com", "itunes.apple.com", "open.spotify.com", "play.spotify.com",
            "youtube.com", "youtu.be", "ymusicapp.com",
            "music.youtube.com", "deezer.com", "soundcloud.com", "on.soundcloud.com",
            // Keep host-only entries in MEDIA_HOSTS; handle /music paths in URL canonicalizers.
            "music.amazon.com", "music.amazon.co.jp", "amazon.com",
            "tidal.com", "bandcamp.com", "qobuz.com", "play.qobuz.com",
            "nicovideo.jp", "sp.nicovideo.jp", "bilibili.com", "m.bilibili.com",
            "twitch.tv", "netflix.com", "disneyplus.com",
            "music.163.com", "y.qq.com", "streetvoice.com",
            "kkbox.com", "music.line.me", "music-tw.line.me", "joox.com",
            "bugs.co.kr", "melon.com", "genie.co.kr", "flo-music.co.kr",
            "vibe.naver.com", "archive.org", "chzzk.naver.com", "sooplive.co.kr",
        ) // Supported media domains (40 entries)

        private val SKIP_HOSTS = listOf(
            "blob:", "data:", "googlevideo.com", "mzstatic.com", "googleusercontent.com",
            "ytimg.com", "ggpht.com", "akamaized.net", "hdslb.com",
        ) // CDN/stream/data hosts skipped when scanning generic browser URLs

        private val AVATAR_URL_MARKERS = listOf(
            "yt3.ggpht.com", "yt3.googleusercontent.com", "ggpht.com/",
            "sndcdn.com/avatars", "profile_images", "avatar", "/profiles/",
            "akstatic.streetvoice.com/profile_images", "i.scdn.co/image", "cdn-icons", "user.jpg",
            // Per-host image CDNs so channel/artist avatars can be harvested for all 40 hosts.
            "i.scdn.co/", "mzstatic.com", "dzcdn.net", "media-amazon.com", "images-amazon.com",
            "resources.tidal.com", "bcbits.com", "static.qobuz.com", "nimg.jp", "hdslb.com",
            "jtvnw.net", "nflxso.net", "dssott.com", "126.net", "gtimg.cn", "kfs.io",
            "line-scdn.net", "joox.com", "bugsm.co.kr", "melon.co.kr", "genie.co.kr",
            "flo-music.co.kr", "pstatic.net", "sooplive.co.kr", "afreecatv.com",
            "streetvoice.com/profile_images", "archive.org/services/img",
        ) // Substrings indicating avatar/profile image URLs

        private val PROFILE_PATH_MARKERS = listOf(
            "artist", "artists", "creator", "creators", "channel", "channels",
            "user", "users", "profile", "profiles", "member", "members", "dj",
            "c", "u",
        ) // Path segments that identify an artist/creator/channel profile page

        /**
         * Generic product artwork that hosts expose as their homepage `og:image` or artwork URI.
         * These are NOT artist/channel avatars. Treating them as one is what made Morphe/YouTube
         * presence show `youtube_music_preview.png` as the small image (and stamp the service root
         * as small_url) after a real channel lookup missed. Best practice: reject known placeholders
         * at the extraction boundary so a miss degrades to "no small image" or a cached artist
         * avatar instead of a misleading generic icon. Substrings are matched case-insensitively.
         */
        private val GENERIC_CHANNEL_ICON_MARKERS = listOf(
            "youtube_music_preview", "music.youtube.com/img/",
            // YouTube's generic desktop/service artwork (yt_1200.png) is not a channel
            // avatar. It was showing up as the small icon when a real avatar lookup missed.
            "youtube.com/img/desktop/", "yt_1200",
            "yt3.ggpht.com/desktop_default", "default_avatar", "default-avatar",
            "generic_avatar", "placeholder_avatar",
        )

        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                    "Chrome/124.0.0.0 Safari/537.36" // Desktop User-Agent used for HTML metadata/avatar lookups
    }

    private val streetVoiceAvatarCache = ConcurrentHashMap<String, CachedStringEntry>() // Cache of StreetVoice channel avatars
    private val soundCloudAvatarCache = ConcurrentHashMap<String, CachedStringEntry>() // Cache of SoundCloud avatars
    private val youtubeChannelAvatarCache = ConcurrentHashMap<String, CachedStringEntry>() // Cache of YouTube channel avatars
    private val channelIconCache = ConcurrentHashMap<String, CachedStringEntry>() // Cache of harvested channel/profile icons
    private val shortUrlRedirectCache = ConcurrentHashMap<String, CachedStringEntry>() // Cache of expanded short URLs
    private val soundCloudSearchTrackCache = ConcurrentHashMap<String, CachedStringEntry>() // Cache of SoundCloud search track results
    private val soundCloudArtworkCache = ConcurrentHashMap<String, CachedStringEntry>() // Cache of SoundCloud track/profile artwork
    private val streetVoiceSearchTrackCache = ConcurrentHashMap<String, CachedStringEntry>() // Cache of StreetVoice search track results
    private val streetVoiceSearchAvatarCache = ConcurrentHashMap<String, CachedStringEntry>() // Cache of StreetVoice search avatar results
    private val searchAvatarCache = ConcurrentHashMap<String, CachedStringEntry>() // Cache of fallback search avatar results

    private val soundCloudSearchInFlight = ConcurrentHashMap<String, Deferred<String?>>()
    private val soundCloudAvatarInFlight = ConcurrentHashMap<String, kotlinx.coroutines.Deferred<String?>>() // Single-flight map for SoundCloud track searches
    private val soundCloudArtworkInFlight = ConcurrentHashMap<String, Deferred<String?>>() // Single-flight map for SoundCloud artwork lookups
    private val streetVoiceSearchInFlight = ConcurrentHashMap<String, Deferred<String?>>() // Single-flight map for StreetVoice track searches
    private val streetVoiceSearchAvatarInFlight = ConcurrentHashMap<String, Deferred<String?>>() // Single-flight map for StreetVoice avatar searches
    private val searchAvatarInFlight = ConcurrentHashMap<String, Deferred<String?>>() // Single-flight map for generic avatar searches

    private val providerArtworkCache = ConcurrentHashMap<String, CachedStringEntry>() // Cache of harvested provider artwork URLs
    private val providerArtworkInFlight = ConcurrentHashMap<String, Deferred<String?>>() // Single-flight map for provider artwork harvesting
    private val lookupJob = SupervisorJob() // Supervisor job isolating background lookup coroutines
    private val lookupScope = CoroutineScope(lookupJob + Dispatchers.IO) // IO coroutine scope for network lookup tasks

    private data class CachedStringEntry(
        val value: String?,
        val timestamp: Long,
        val negative: Boolean = false,
    )

    private fun isNegativeCached(
        map: ConcurrentHashMap<String, CachedStringEntry>,
        key: String,
        ttlMs: Long = TRACK_LOOKUP_NEGATIVE_TTL_MS,
    ): Boolean {
        val entry = map[key] ?: return false
        if (!entry.negative) return false
        if (System.currentTimeMillis() - entry.timestamp > ttlMs) {
            map.remove(key, entry)
            return false
        }
        return true
    }

    private fun cachePutNegative(
        map: ConcurrentHashMap<String, CachedStringEntry>,
        key: String,
    ) {
        if (map.size >= MAX_CACHE_ENTRIES) {
            map.entries.firstOrNull()?.key?.let { map.remove(it) }
        }
        map[key] = CachedStringEntry(value = null, timestamp = System.currentTimeMillis(), negative = true)
    }

    private fun cacheGet(
        map: ConcurrentHashMap<String, CachedStringEntry>,
        key: String,
        ttlMs: Long = AVATAR_CACHE_TTL_MS,
    ): String? {
        val entry = map[key] ?: return null // Return null on cache miss
        if (System.currentTimeMillis() - entry.timestamp > ttlMs) { // Evict and miss if entry expired
            map.remove(key, entry) // Atomically remove only if still matching entry
            return null // Treat expired entry as miss
        }
        return entry.value // Return cached value within TTL
    }

    private fun cachePut(
        map: ConcurrentHashMap<String, CachedStringEntry>,
        key: String,
        value: String?,
        ttlMs: Long = AVATAR_CACHE_TTL_MS,
    ) {
        val now = System.currentTimeMillis() // Timestamp used for eviction and insertion
        if (map.size >= MAX_CACHE_ENTRIES) { // Enforce capacity cap before adding new entry
            evictExpired(map, now, ttlMs) // Free expired slots first
            while (map.size >= MAX_CACHE_ENTRIES) { // Evict oldest entries if still at capacity
                val oldestKey = map.entries.minByOrNull { it.value.timestamp }?.key ?: break // Pick oldest entry
                map.remove(oldestKey) // Remove oldest entry
            }
        }
        map[key] = CachedStringEntry(value, now) // Store new entry with timestamp
    }

    private suspend fun lookupTrackUrlWithCache(
        cache: ConcurrentHashMap<String, CachedStringEntry>,
        inFlight: ConcurrentHashMap<String, Deferred<String?>>,
        query: String,
        loader: suspend () -> String?,
    ): String? {
        val key = query.lowercase() // Normalize lookup key case-insensitively
        val now = System.currentTimeMillis() // Capture current time for TTL comparison
        val cached = cache[key] // Check existing cache entry
        if (cached != null) {
            val ttl = if (cached.value.isNullOrBlank()) { // Use shorter TTL for negative/empty cache entries
                TRACK_LOOKUP_NEGATIVE_TTL_MS
            } else {
                TRACK_LOOKUP_CACHE_TTL_MS
            }
            if (now - cached.timestamp <= ttl) return cached.value?.takeIf { it.isUsableDirectUrl() } // Return valid cached URL
            cache.remove(key, cached) // Remove stale entry
        }

        inFlight[key]?.let { return it.await() } // Join existing in-flight lookup if present
        // Start the worker lazily so only the caller that wins putIfAbsent runs the loader.
        // An eagerly started worker can hit the network before a losing caller cancels it,
        // which lets duplicate requests through under concurrent load (single-flight race).
        val worker = lookupScope.async(start = CoroutineStart.LAZY) {
            try {
                val result = loader()?.takeIf { it.isUsableDirectUrl() } // Execute loader and validate resulting URL
                cache[key] = CachedStringEntry(result, System.currentTimeMillis()) // Cache positive or negative result
                result // Return validated result
            } catch (e: CancellationException) {
                throw e // Always rethrow structured coroutine cancellation
            } catch (_: Exception) {
                cache[key] = CachedStringEntry(null, System.currentTimeMillis()) // Cache negative result on failure
                null // Return null on non-cancellation failure
            } finally {
                inFlight.remove(key) // Clean up in-flight entry once completed
            }
        }
        val raced = inFlight.putIfAbsent(key, worker) // Atomically register worker for concurrent callers
        if (raced != null) {
            worker.cancel() // Cancel the unused lazy worker; it never started, so no loader ran
            return raced.await() // Await winning worker's result
        }
        worker.start() // Kick off the single winning lookup
        return worker.await() // Await this worker's result
    }

    /** Delegates safely to [MediaMetadataReader.safeText] so non-string keys never throw. */
    private fun safeGetString(metadata: MediaMetadata, key: String): String? =
        MediaMetadataReader.safeText(metadata, key) // Safe metadata string accessor

    private fun safeTextKeys(metadata: MediaMetadata): List<String> = try {
        metadata.keySet().filterNot(MediaMetadataReader::isLikelyNumericKey) // Filter out likely numeric keys
    } catch (_: Exception) {
        emptyList() // Return empty list if metadata keySet inspection fails
    }

    fun getCoverArt(metadata: MediaMetadata): Bitmap? {
        val albumArt = try {
            metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) // Read primary album art bitmap
        } catch (_: Exception) {
            null // Ignore bitmap read errors
        }
        val art = try {
            metadata.getBitmap(MediaMetadata.METADATA_KEY_ART) // Read fallback art bitmap
        } catch (_: Exception) {
            null // Ignore bitmap read errors
        }
        return albumArt ?: art // Prefer album art over generic art
    }

    fun getArtworkUri(metadata: MediaMetadata): String? {
        val keys = listOf(
            MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
            MediaMetadata.METADATA_KEY_ART_URI,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI,
        ) // Ordered artwork URI keys
        for (key in keys) {
            val value = safeGetString(metadata, key)?.trim() // Trim candidate URI string
            if (!value.isNullOrEmpty()) return value // Return first non-empty artwork URI
        }
        return null // No artwork URI found
    }

    /**
     * Returns a direct `http(s)://` cover URL from metadata or a known YouTube video ID.
     */
    fun getCoverArtUrl(
        metadata: MediaMetadata,
        packageName: String?,
        resolvedVideoId: String? = null,
    ): String? {
        val artworkUri = getArtworkUri(metadata) // Check explicit metadata artwork URI first
        if (artworkUri?.isUsableDirectUrl() == true) {
            return artworkUri // Return direct cover URL immediately
        }

        findPublicArtworkUrlInMetadata(metadata)?.let { return it } // Fallback to any direct URL in metadata fields

        // Allow browser sessions with a known YouTube video ID to use the maxres thumbnail fallback.
        if (MediaServiceResolver.isYouTube(packageName) || MediaServiceResolver.isBrowser(packageName)) {
            val videoId = resolvedVideoId?.takeIf(YouTubeResolver::isValidVideoId)
                ?: findVideoIdInMetadata(metadata) // Resolve valid YouTube video ID if available
        if (videoId != null) {
                return "https://i.ytimg.com/vi/$videoId/maxresdefault.jpg" // Build YouTube maxres thumbnail URL
            }
        }
        return null // No direct cover art URL available
    }

    private fun findPublicArtworkUrlInMetadata(metadata: MediaMetadata): String? {
        // Prefer keys that semantically hold artwork so hosts exposing a direct image URL
        // (instead of a content:// bitmap) resolve to a remote mp:external image rather than
        // falling back to a local bitmap upload.
        val prioritizedKeys = safeTextKeys(metadata).sortedByDescending { key ->
            val k = key.lowercase()
            when {
                "art" in k || "cover" in k || "thumb" in k || "image" in k || "picture" in k -> 2
                "icon" in k -> 1
                else -> 0
            }
        }
        val values = prioritizedKeys.mapNotNull { key ->
            safeGetString(metadata, key)
                ?.replace("\\/", "/")
                ?.replace("&amp;", "&")
                ?.trim()
                ?.takeIf { it.length <= 2048 } // Guard against overly long strings
        }

        return values.asSequence()
            .filter { url ->
                (url.startsWith("http://", ignoreCase = true) ||
                        url.startsWith("https://", ignoreCase = true)) &&
                        url.isUsableDirectUrl() && // Keep only usable HTTP(S) media URLs
                        url.isLikelyImageUrl() // Never send a track/channel page URL as cover art ('?' placeholder)
            }
            .firstOrNull() // Return first matching artwork URL
    }

    @Suppress("UNUSED_PARAMETER")
    suspend fun harvestProviderArtworkUrl(
        metadata: MediaMetadata,
        packageName: String?,
    ): String? {
        val sourceUrl = firstMetadataUrl(metadata)
            ?.takeIf {
                it.isUsableDirectUrl() &&
                        !it.contains("/search", ignoreCase = true) &&
                        it.matchesAnyMediaHost() // Require a direct non-search URL on a known media host
            }
            ?: return null

        val resolvedUrl = parseSafeUri(sourceUrl)?.let { uri ->
            val firstSegment = uri.path?.removePrefix("/")?.takeWhile { it != '/' } ?: "" // Inspect first path segment
            if (firstSegment.contains('.')) {
                "https://$firstSegment/" // Normalize embedded domain segment to root HTTPS URL
            } else {
                sourceUrl // Keep original source URL
            }
        } ?: sourceUrl

        return lookupTrackUrlWithCache(providerArtworkCache, providerArtworkInFlight, resolvedUrl) {
            val html = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
                client.get(sourceUrl) {
                    headers.append("User-Agent", DESKTOP_USER_AGENT) // Send desktop UA
                    headers.append("Accept-Language", "en-US,en;q=0.9") // Request English responses
                }.bodyAsText()
            } ?: return@lookupTrackUrlWithCache null // Return null if request timed out

            extractChannelIconUrlFromHtml(html, sourceUrl)
                ?.takeIf { it.startsWith("https://", ignoreCase = true) } // Require HTTPS icon URL
        }
    }

    fun getArtistOrAuthor(metadata: MediaMetadata): String? =
        safeGetString(metadata, MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() } // Prefer ARTIST credit
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_AUTHOR)?.takeIf { it.isNotBlank() } // Fallback to AUTHOR credit

    fun getAllArtists(metadata: MediaMetadata): List<String> {
        val artist = getArtistOrAuthor(metadata) ?: return emptyList() // Return empty list when artist is missing
        return splitArtists(artist) // Split and deduplicate artist credits
    }

    fun getPrimaryArtist(metadata: MediaMetadata): String? =
        getAllArtists(metadata).firstOrNull() // Return first artist if present

    fun formatArtists(metadata: MediaMetadata, maxLength: Int = 128): String {
        val safeMax = maxLength.coerceAtLeast(0) // Clamp negative maxLength to 0
        val artists = getAllArtists(metadata) // Resolve artist list
        return when {
            artists.isEmpty() -> "" // Empty string when no artists exist
            artists.size == 1 -> artists[0].take(safeMax) // Single artist truncated to max length
            else -> artists.joinToString(", ").take(safeMax) // Comma-joined artists truncated to max length
        }
    }

    private fun splitArtists(artist: String): List<String> {
        var result = listOf(artist) // Start with raw artist string
        for (sep in ARTIST_SEPARATORS) {
            result = result.flatMap { it.split(sep, ignoreCase = true) } // Split on each delimiter case-insensitively
                .map { it.trim() } // Trim whitespace around each token
                .filter { it.isNotEmpty() } // Drop empty segments
        }
        return result.distinct() // Deduplicate while preserving order
    }

    fun getAlbum(metadata: MediaMetadata): String? =
        safeGetString(metadata, MediaMetadata.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() } // Return non-blank album name

    fun getPlaylistName(metadata: MediaMetadata): String? {
        val customKeys = listOf(
            "playlist_name", "playlist_title", "playlistName", "playlist",
            "android.media.metadata.PLAYLIST_TITLE", "android.media.metadata.PLAYLIST_NAME",
        ) // Known custom/platform playlist name keys
        for (key in customKeys) {
            val value = safeGetString(metadata, key)?.trim() ?: continue // Read trimmed custom playlist value
            if (value.isNotEmpty() && !value.startsWith("http://", ignoreCase = true) && !value.startsWith("https://", ignoreCase = true)) {
                return value // Return valid non-URL custom playlist name
            }
        }
        return safeTextKeys(metadata).firstNotNullOfOrNull { key ->
            val lowerKey = key.lowercase() // Normalize key name for heuristic matching
            val looksLikeName = lowerKey == "playlist" ||
                    (lowerKey.contains("playlist") &&
                            (lowerKey.contains("name") || lowerKey.contains("title"))) // Detect playlist name/title keys
            if (!looksLikeName) return@firstNotNullOfOrNull null // Skip unrelated keys
            val value = safeGetString(metadata, key)?.trim() ?: return@firstNotNullOfOrNull null // Read trimmed string value
            value.takeIf {
                it.isNotEmpty() &&
                        !it.startsWith("http://", ignoreCase = true) &&
                        !it.startsWith("https://", ignoreCase = true) // Exclude raw URLs from playlist names
            }
        }
    }

    fun getAlbumArtists(metadata: MediaMetadata): String? =
        safeGetString(metadata, MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.takeIf { it.isNotBlank() } // Prefer ALBUM_ARTIST
            ?: getArtistOrAuthor(metadata) // Fallback to track artist/author

    fun getAudioChannels(metadata: MediaMetadata): String? {
        val channelKeys = listOf(
            "audio_channels", "audio_channel_count", "channel_count", "surround", "audio_format",
        ) // Metadata keys carrying audio channel or spatial format hints
        for (key in channelKeys) {
            val value = safeGetString(metadata, key)?.trim() // Trim channel value
            if (value.isNullOrEmpty()) continue // Skip blank entries
            return when (value.lowercase()) {
                "5.1", "5.1ch", "51" -> "5.1 Surround" // Normalize 5.1 channel label
                "7.1", "7.1ch", "71" -> "7.1 Surround" // Normalize 7.1 channel label
                "2.0", "stereo" -> "Stereo" // Normalize stereo label
                "atmos", "dolby atmos", "dolbyatmos" -> "Dolby Atmos" // Normalize Dolby Atmos label
                else -> value // Pass through unrecognized channel format string
            }
        }
        val album = safeGetString(metadata, MediaMetadata.METADATA_KEY_ALBUM) ?: "" // Inspect album string for format hints
        val channelMatch = Regex("""(5\.1|7\.1|2\.0|stereo|surround|atmos)""", RegexOption.IGNORE_CASE).find(album) // Match channel keyword in album title
        return channelMatch?.value?.replaceFirstChar { it.uppercase() } // Capitalize matched token
    }

    fun getMediaUrl(
        metadata: MediaMetadata,
        packageName: String?,
        extraValues: List<String> = emptyList(),
    ): String? = toDirectRpcMediaUrl(resolveRawDirectMediaUrl(metadata, packageName, extraValues)) // Canonicalize resolved raw URL for RPC

    private fun toDirectRpcMediaUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null // Reject blank URLs
        val decoded = decodeUrlIfNeeded(url.trim()) // Decode percent-encoded URL
        if (!decoded.isUsableDirectUrl()) return null // Reject unusable or non-media URLs
        val canonicalized = canonicalizeDirectMediaHostUrl(decoded) ?: return null // Canonicalize host/path structure
        if (!canonicalized.isUsableDirectUrl()) return null // Re-check usability after canonicalization

        YouTubeResolver.toRpcUrl(canonicalized)?.let { ytUrl ->
            if (ytUrl.isUsableDirectUrl()) return ytUrl // Prefer YouTube RPC canonical URL when applicable
        }

        return canonicalized.takeIf { it.isUsableDirectUrl() } // Return canonical direct media URL
    }

    private fun resolveRawDirectMediaUrl(
        metadata: MediaMetadata,
        packageName: String?,
        extraValues: List<String>,
    ): String? {
        if (MediaServiceResolver.isBrowser(packageName) || MediaServiceResolver.service(packageName) == null) {
            browserPageUrl(metadata, extraValues)?.let { return it } // Extract media page URL from browser/unknown sources
        }
        if (MediaServiceResolver.isYouTube(packageName)) {
            extractDirectYouTubeUrl(metadata)?.let { url ->
                normalizeMediaUrl(url, packageName)?.let { return it } // Resolve direct YouTube URL early for YouTube packages
            }
        }
        val sourceUrl = firstMetadataUrl(metadata, extraValues) // Check primary metadata URL fields
        if (sourceUrl != null && sourceUrl.isUsableDirectUrl()) {
            normalizeMediaUrl(sourceUrl, packageName)?.let { return it } // Normalize primary source URL
        }
        val spotifyTrackUri = listOf(
            METADATA_KEY_SOURCE_URL,
            METADATA_KEY_MEDIA_URI,
            MediaMetadata.METADATA_KEY_MEDIA_ID,
        ).mapNotNull { safeGetString(metadata, it)?.trim() }
            .firstOrNull { it.lowercase().startsWith("spotify:track:") } // Look for Spotify track URI scheme
        if (spotifyTrackUri != null) {
            val id = spotifyTrackUri.substringAfter("spotify:track:").substringBefore('?').trim() // Extract track ID
            if (id.isNotBlank()) return "https://open.spotify.com/track/$id" // Convert Spotify URI to web track URL
        }
        val customKeys = listOf(
            "youtube_url", "video_url", "source_url", "media_url", "content_url",
            "spotify_url", "apple_music_url", "deezer_url", "soundcloud_url", "streetvoice_url",
        ) // Custom provider URL keys
        for (key in customKeys) {
            val value = safeGetString(metadata, key)?.trim() // Read custom URL field
            if (value != null && value.isUsableDirectUrl()) {
                normalizeMediaUrl(value, packageName)?.let { return it } // Normalize valid custom URL
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            if (url.isUsableDirectUrl()) {
                normalizeMediaUrl(url, packageName)?.let { return it } // Fallback to URL found anywhere in metadata
            }
        }
        extraValues.firstOrNull { it.isUsableDirectUrl() }?.let { url ->
            normalizeMediaUrl(url, packageName)?.let { return it } // Fallback to extra candidate URLs
        }
        if (MediaServiceResolver.isYouTube(packageName)) {
            extractDirectYouTubeUrl(metadata)?.let { url ->
                normalizeMediaUrl(url, packageName)?.let { return it } // Final YouTube direct URL extraction attempt
            }
        }
        return null // No raw direct media URL resolved
    }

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
        ) // Ordered metadata keys for track URLs
        for (key in candidateKeys) {
            val value = safeGetString(metadata, key)?.trim() ?: continue // Skip missing keys
            if (value.isEmpty()) continue // Skip empty strings
            resolveDirectTrackCandidate(value, packageName)?.let { return it } // Return first valid track URL
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            resolveDirectTrackCandidate(url, packageName)?.let { return it } // Scan remaining metadata fields for a URL
        }
        return getMediaUrl(metadata, packageName) // Fallback to general media URL resolution
    }

    private fun resolveDirectTrackCandidate(rawValue: String, packageName: String?): String? {
        val decoded = decodeUrlIfNeeded(rawValue.trim()) // Decode percent-encoded candidate
        val lower = decoded.lowercase() // Lowercase copy for prefix checks

        if (lower.startsWith("spotify:track:")) {
            val id = decoded.substringAfter("spotify:track:")
                .substringBefore('?')
                .substringBefore('&')
                .trim() // Extract Spotify track ID without query params
            if (id.isNotBlank()) return "https://open.spotify.com/track/$id" // Convert to canonical Spotify track URL
        }

        if (!decoded.isUsableDirectUrl()) return null // Reject non-usable URLs

        if (YouTubeResolver.isYoutubeFamilyUrl(decoded)) {
            return YouTubeResolver.toRpcUrl(decoded)?.takeIf { it.isUsableDirectUrl() } // Canonicalize YouTube family URLs
        }

        canonicalizeDirectMediaHostUrl(decoded)?.takeIf { it.isUsableDirectUrl() }?.let { return it } // Canonicalize supported hosts
        return normalizeMediaUrl(decoded, packageName)?.takeIf { it.isUsableDirectUrl() } // Fallback general normalization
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
        ) // Candidate keys for album URLs or raw album IDs
        for (key in candidateKeys) {
            val value = safeGetString(metadata, key)?.trim() ?: continue // Skip missing keys
            if (value.isEmpty()) continue // Skip empty values
            val isRawAlbumId = value.startsWith("MPREb", ignoreCase = true) ||
                    value.startsWith("OLAK5uy", ignoreCase = true) ||
                    value.startsWith("spotify:album:", ignoreCase = true) // Detect raw YouTube Music/Spotify album IDs
            if (isRawAlbumId || value.isUsableDirectUrl()) {
                resolveAlbumUrl(value)?.let { return it } // Return first resolved album URL
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            if (url.isUsableDirectUrl()) {
                resolveAlbumUrl(url)?.let { return it } // Check URLs scanned across general metadata fields
            }
        }
        return null // No album URL resolved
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
        ) // Candidate keys for playlist URLs or raw playlist IDs
        for (key in candidateKeys) {
            val value = safeGetString(metadata, key)?.trim() ?: continue // Skip missing keys
            if (value.isEmpty()) continue // Skip empty values
            val isRawPlaylistId = value.startsWith("spotify:playlist:", ignoreCase = true) ||
                    value.startsWith("VLPL", ignoreCase = true) ||
                    value.startsWith("VLRDCLAK", ignoreCase = true) // Detect raw playlist/set IDs
            if (isRawPlaylistId || value.isUsableDirectUrl()) {
                resolvePlaylistUrl(value)?.let { return it } // Return first resolved playlist URL
            }
        }
        scanAllMetadataForUrl(metadata)?.let { url ->
            if (url.isUsableDirectUrl()) {
                resolvePlaylistUrl(url)?.let { return it } // Check URLs scanned across general metadata fields
            }
        }
        return null // No playlist URL resolved
    }

    private fun parseSafeUri(raw: String): URI? = try {
        URI(raw) // Parse raw URI directly
    } catch (_: Exception) {
        try {
            URI(raw.replace(" ", "%20")) // Retry after escaping literal spaces
        } catch (_: Exception) {
            null // Return null when URI cannot be parsed
        }
    }

    private fun canonicalizeDirectMediaHostUrl(rawUrl: String): String? {
        val trimmed = decodeUrlIfNeeded(rawUrl.trim()) // Decode and trim raw URL
        if (!trimmed.isUsableDirectUrl()) return null // Reject unusable URLs

        val uri = parseSafeUri(trimmed) ?: return null // Parse URI components
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null // Normalize host without www.
        val segments = pathSegments(uri) // Extract non-empty path segments
        if (segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS }) return null // Reject non-media subpages

        return when {
            host == "youtube.com" || host == "m.youtube.com" || host == "music.youtube.com" ||
                    host == "youtu.be" || host == "ymusicapp.com" ->
                canonicalYouTubeFamilyUrl(trimmed, uri, segments) // Canonicalize YouTube family URLs

            host == "open.spotify.com" || host == "play.spotify.com" ->
                canonicalSpotifyPathUrl(segments) // Canonicalize Spotify URLs

            host == "music.apple.com" || host == "itunes.apple.com" ->
                canonicalAppleMusicUrl(uri, segments) // Canonicalize Apple Music / iTunes URLs

            host == "on.soundcloud.com" ->
                segments.firstOrNull()
                    ?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
                    ?.let { "https://on.soundcloud.com/$it" } // Canonicalize SoundCloud short share code

            host == "soundcloud.com" || host == "m.soundcloud.com" ->
                canonicalSoundCloudUrl(segments) // Canonicalize SoundCloud URLs

            host == "streetvoice.com" || host == "m.streetvoice.com" ->
                canonicalStreetVoiceUrl(segments) // Canonicalize StreetVoice URLs

            host == "bandcamp.com" || host.endsWith(".bandcamp.com") ->
                canonicalBandcampUrl(trimmed, host, segments) // Canonicalize Bandcamp URLs

            host == "deezer.com" || host.endsWith(".deezer.com") ->
                canonicalTypeIdUrl(segments, setOf("track", "album", "playlist", "artist"), "https://www.deezer.com") // Canonicalize Deezer URLs

            host == "tidal.com" || host == "listen.tidal.com" ->
                canonicalTypeIdUrl(segments, setOf("track", "album", "playlist", "artist"), "https://tidal.com") // Canonicalize Tidal URLs

            host == "music.amazon.com" || host == "music.amazon.co.jp" || host == "amazon.com/music" -> {
                val trackIdx = segments.indexOfFirst { it.equals("track", ignoreCase = true) || it.equals("tracks", ignoreCase = true) } // Locate track segment
                if (trackIdx != -1 && segments.size > trackIdx + 1) {
                    "https://music.amazon.com/track/${segments[trackIdx + 1]}" // Normalize Amazon Music track URL
                } else {
                    null // Return null when track ID is absent
                }
            }

            host == "bilibili.com" || host == "m.bilibili.com" -> {
                val videoIdx = segments.indexOf("video") // Locate /video/ segment
                if (videoIdx != -1 && segments.size > videoIdx + 1) {
                    "https://www.bilibili.com/video/${segments[videoIdx + 1]}" // Normalize Bilibili video URL
                } else {
                    null // Return null when video ID is absent
                }
            }

            host == "b23.tv" ->
                segments.firstOrNull()
                    ?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
                    ?.let { "https://b23.tv/$it" } // Normalize b23.tv short video link

            host == "nicovideo.jp" || host == "sp.nicovideo.jp" -> {
                val watchIdx = segments.indexOf("watch") // Locate /watch/ segment
                if (watchIdx != -1 && segments.size > watchIdx + 1) {
                    "https://www.nicovideo.jp/watch/${segments[watchIdx + 1]}" // Normalize Niconico watch URL
                } else {
                    null // Return null when content ID is absent
                }
            }

            host == "nico.ms" ->
                segments.firstOrNull()
                    ?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
                    ?.let { "https://www.nicovideo.jp/watch/$it" } // Expand nico.ms short ID to watch URL

            trimmed.matchesAnyMediaHost() -> {
                if (segments.isEmpty()) return null // Require at least one path segment
                if (segments.first().lowercase() in NON_PROFILE_SECTION_SLUGS) return null // Reject section root slugs
                val querySuffix = uri.rawQuery?.takeIf { it.isNotBlank() }?.let { "?$it" }.orEmpty() // Preserve query string when present
                "https://$host/${segments.joinToString("/")}$querySuffix" // Return normalized HTTPS URL for any of the 38 media hosts
            }

            else -> null // Unrecognized host
        }
    }

    private fun canonicalStreetVoiceUrl(segments: List<String>): String? {
        if (segments.isEmpty() || isSingleNonProfileSection(segments)) return null // Reject empty or non-profile root segments
        if (segments.any { it.equals("search", ignoreCase = true) || it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS }) {
            return null // Reject search or static subpages
        }
        val channelId = segments.firstOrNull()?.takeIf {
            it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS
        } ?: return null // Extract valid StreetVoice channel slug
        val restSegments = segments.drop(1) // Remaining path segments after channel
        return if (restSegments.isEmpty()) {
            "https://streetvoice.com/$channelId" // Canonical StreetVoice profile URL
        } else {
            "https://streetvoice.com/$channelId/${restSegments.joinToString("/")}" // Canonical StreetVoice song/subpath URL
        }
    }

    private fun canonicalSoundCloudUrl(segments: List<String>): String? {
        if (segments.isEmpty() || isSingleNonProfileSection(segments)) return null // Reject empty or non-profile root segments
        if (segments.any { it.equals("search", ignoreCase = true) || it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS }) {
            return null // Reject search or static subpages
        }
        val creator = segments.firstOrNull()?.takeIf {
            it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS
        } ?: return null // Extract valid SoundCloud creator slug
        val restSegments = segments.drop(1) // Remaining path segments after creator
        return if (restSegments.isEmpty()) {
            "https://soundcloud.com/$creator" // Canonical SoundCloud profile URL
        } else {
            "https://soundcloud.com/$creator/${restSegments.joinToString("/")}" // Canonical SoundCloud track/set URL
        }
    }

    private fun extractSoundCloudSetUrlFromQuery(rawUrl: String): String? {
        val decoded = decodeUrlIfNeeded(rawUrl.trim()) // Decode query parameters
        if (!decoded.isUsableDirectUrl()) return null // Reject unusable URLs
        val uri = parseSafeUri(decoded) ?: return null // Parse URI
        val query = uri.rawQuery ?: uri.query ?: return null // Read query string
        val inParam = query.split("&")
            .firstOrNull { it.startsWith("in=", ignoreCase = true) }
            ?.substringAfter("=")
            ?.let(::decodeUrlIfNeeded)
            ?.trim()
            ?.trim('/')
            ?: return null // Extract and decode ?in= parameter
        val parts = inParam.split("/").filter { it.isNotEmpty() } // Split creator/sets/slug path
        if (parts.size >= 3 &&
            parts[0].lowercase() !in NON_PROFILE_SECTION_SLUGS &&
            parts[1].equals("sets", ignoreCase = true)
        ) {
            return "https://soundcloud.com/${parts.joinToString("/")}" // Build canonical SoundCloud set URL
        }
        return null // Not a valid SoundCloud set reference
    }

    private fun canonicalYouTubeFamilyUrl(trimmed: String, uri: URI, segments: List<String>): String? {
        val browseIdx = segments.indexOf("browse") // Locate /browse/ path segment
        if (browseIdx != -1 && segments.size > browseIdx + 1) {
            val browseId = segments[browseIdx + 1].trim() // Extract browse ID
            if (browseId.isNotEmpty()) {
                return "https://music.youtube.com/browse/$browseId" // Canonicalize YouTube Music browse URL
            }
        }

        val normalizedWatchUrl = trimmed.substringBefore("#").let { noFrag ->
            val qIdx = noFrag.indexOf("?v=", ignoreCase = true).takeIf { it >= 0 }
                ?: noFrag.indexOf("&v=", ignoreCase = true).takeIf { it >= 0 } // Locate v= query parameter without fragment
            if (qIdx != null && (noFrag.contains("/watch", ignoreCase = true) ||
                        noFrag.contains("music.youtube.com", ignoreCase = true) ||
                        noFrag.contains("youtube.com", ignoreCase = true))
            ) {
                val vVal = YouTubeResolver.extractVideoId(noFrag) // Extract video ID from watch URL
                if (vVal != null) "https://youtu.be/$vVal" else noFrag // Normalize to short watch URL when ID is valid
            } else {
                noFrag // Keep fragment-stripped URL as-is
            }
        } // Strip fragments and normalize watch URLs before RPC conversion
        YouTubeResolver.toRpcUrl(normalizedWatchUrl)?.takeIf { it.isUsableDirectUrl() }?.let { return it } // Convert normalized watch URL to RPC URL
        YouTubeResolver.toRpcUrl(trimmed)?.takeIf { it.isUsableDirectUrl() }?.let { return it } // Fallback to original trimmed URL for RPC conversion

        val listParam = (uri.query ?: "")
            .split("&")
            .firstOrNull { it.startsWith("list=", ignoreCase = true) }
            ?.substringAfter("=")
            ?.trim()
            ?.takeIf { it.length >= MIN_PLAYLIST_ID_LENGTH } // Extract playlist ID meeting minimum length
        if (listParam != null) {
            return if (uri.host?.contains("music.youtube.com", ignoreCase = true) == true) {
                "https://music.youtube.com/playlist?list=$listParam" // Canonicalize YouTube Music playlist URL
            } else {
                "https://www.youtube.com/playlist?list=$listParam" // Canonicalize YouTube playlist URL
            }
        }

        val channelId = YouTubeResolver.extractChannelId(trimmed) // Extract channel ID from YouTube URL
        if (channelId != null && channelId.startsWith(CHANNEL_ID_PREFIX) && channelId.length >= MIN_CHANNEL_ID_LENGTH) {
            return "https://www.youtube.com/channel/$channelId" // Canonicalize YouTube channel URL
        }

        return null // Unrecognized YouTube family URL format
    }

    private fun canonicalSpotifyPathUrl(segments: List<String>): String? {
        val types = setOf("track", "album", "playlist", "artist", "episode", "show") // Supported Spotify resource types
        val idx = segments.indexOfFirst { it.lowercase() in types } // Locate resource type segment
        if (idx == -1 || segments.size <= idx + 1) return null // Require type followed by ID
        return "https://open.spotify.com/${segments[idx].lowercase()}/${segments[idx + 1]}" // Build canonical Spotify URL
    }

    private fun canonicalAppleMusicUrl(uri: URI, segments: List<String>): String? {
        val albumIdx = segments.indexOf("album") // Locate /album/ segment
        if (albumIdx != -1 && segments.size > albumIdx + 2) {
            val storefront = if (albumIdx >= 1) segments[0] else "us" // Use storefront code or default to "us"
            val trackParam = (uri.query ?: "")
                .split("&")
                .firstOrNull { it.startsWith("i=") }
                ?.substringAfter("i=")
                ?.takeIf { it.isNotBlank() } // Preserve optional track ID (?i=...)
            val base = "https://music.apple.com/$storefront/album/${segments[albumIdx + 1]}/${segments[albumIdx + 2]}" // Base album URL
            return if (trackParam != null) "$base?i=$trackParam" else base // Append track ID query when present
        }

        val playlistIdx = segments.indexOf("playlist") // Locate /playlist/ segment
        if (playlistIdx != -1 && segments.size > playlistIdx + 2) {
            val storefront = if (playlistIdx >= 1) segments[0] else "us" // Use storefront code or default to "us"
            return "https://music.apple.com/$storefront/playlist/${segments[playlistIdx + 1]}/${segments[playlistIdx + 2]}" // Build canonical playlist URL
        }

        val artistIdx = segments.indexOf("artist") // Locate /artist/ segment
        if (artistIdx != -1 && segments.size > artistIdx + 1) {
            val storefront = if (artistIdx >= 1) segments[0] else "us" // Use storefront code or default to "us"
            val primary = segments[artistIdx + 1] // Primary artist slug/ID
            val maybeId = segments.getOrNull(artistIdx + 2)?.takeIf { it.all(Char::isDigit) } // Optional numeric artist ID
            val artistPath = if (maybeId != null) "$primary/$maybeId" else primary // Combine slug and numeric ID if present
            return "https://music.apple.com/$storefront/artist/$artistPath" // Build canonical artist URL
        }

        return null // Unrecognized Apple Music URL structure
    }

    private fun canonicalBandcampUrl(trimmed: String, host: String, segments: List<String>): String? {
        val hasItemPath = segments.any { it in setOf("track", "album") } // Check for track or album path segment
        if (host.endsWith(".bandcamp.com") && host != "bandcamp.com") {
            return if (hasItemPath) {
                trimmed.substringBefore('?').substringBefore('#') // Strip query/fragment from track or album URL
            } else {
                "https://$host" // Canonicalize artist subdomain root
            }
        }
        val firstSlug = segments.firstOrNull()?.lowercase() ?: return null // Inspect first path segment on root bandcamp.com
        if (firstSlug in NON_PROFILE_SECTION_SLUGS) return null // Reject non-profile section slugs
        return if (hasItemPath && segments.size >= 2) {
            trimmed.substringBefore('?').substringBefore('#') // Strip query/fragment from valid item URL
        } else {
            null // Reject bare or invalid path
        }
    }

    private fun canonicalTypeIdUrl(segments: List<String>, types: Set<String>, baseUrl: String): String? {
        val idx = segments.indexOfFirst { it.lowercase() in types } // Locate matching resource type segment
        if (idx == -1 || segments.size <= idx + 1) return null // Require resource ID after type
        return "$baseUrl/${segments[idx].lowercase()}/${segments[idx + 1]}" // Format canonical resource URL
    }

    private fun resolveAlbumUrl(url: String): String? {
        val trimmed = decodeUrlIfNeeded(url.trim()) // Decode and trim input
        val lower = trimmed.lowercase() // Lowercase copy for matching
        val isRawAlbumId = trimmed.startsWith("MPREb", ignoreCase = true) ||
                trimmed.startsWith("OLAK5uy", ignoreCase = true) ||
                lower.startsWith("spotify:album:") // Check for raw album identifiers
        if (!isRawAlbumId && !trimmed.isUsableDirectUrl()) return null // Reject non-usable non-ID strings

        if (trimmed.startsWith("MPREb", ignoreCase = true)) {
            val id = trimmed.substringBefore('?').substringBefore('&').substringBefore('/') // Extract browse ID
            if (id.isNotBlank()) return "https://music.youtube.com/browse/$id" // Convert to YouTube Music browse URL
        }

        if (trimmed.startsWith("OLAK5uy", ignoreCase = true)) {
            val id = trimmed.substringBefore('?').substringBefore('&').substringBefore('/') // Extract album playlist ID
            if (id.isNotBlank()) return "https://music.youtube.com/playlist?list=$id" // Convert to YouTube Music playlist URL
        }

        if (lower.startsWith("spotify:album:")) {
            val id = trimmed.substringAfter("spotify:album:").substringBefore('?').trim() // Extract Spotify album ID
            if (id.isNotBlank()) return "https://open.spotify.com/album/$id" // Convert to Spotify album URL
        }

        if (lower.contains("youtube.com") || lower.contains("youtu.be") || lower.contains("ymusicapp.com")) {
            val browseIndex = lower.indexOf("/browse/") // Check for explicit /browse/ path
            if (browseIndex != -1) {
                val id = trimmed.substring(browseIndex + "/browse/".length)
                    .substringBefore('?').substringBefore('&').substringBefore('#').substringBefore('/').trim() // Extract browse ID
                if (id.isNotBlank()) return "https://music.youtube.com/browse/$id" // Return YouTube Music browse URL
            }
            val listId = YouTubeResolver.extractPlaylistId(trimmed) // Check for OLAK5uy album list ID
            if (listId != null && listId.startsWith("OLAK5uy")) {
                return "https://music.youtube.com/playlist?list=$listId" // Return YouTube Music playlist URL
            }
        }

        val canonical = canonicalizeDirectMediaHostUrl(trimmed)?.takeIf { it.isUsableDirectUrl() } ?: return null // Canonicalize host URL
        return when {
            canonical.contains("music.youtube.com/browse/", ignoreCase = true) -> canonical // YTM browse album URL
            canonical.contains("open.spotify.com/album/", ignoreCase = true) -> canonical // Spotify album URL
            canonical.contains("music.apple.com/") && canonical.contains("/album/", ignoreCase = true) -> canonical // Apple Music album URL
            canonical.contains("deezer.com/album/", ignoreCase = true) -> canonical // Deezer album URL
            canonical.contains("tidal.com/album/", ignoreCase = true) -> canonical // Tidal album URL
            canonical.contains("bandcamp.com") &&
                    (canonical.contains("/album/", ignoreCase = true) ||
                            canonical.matches(Regex("""^https://[^/]+\.bandcamp\.com$""", RegexOption.IGNORE_CASE))) -> canonical // Bandcamp album/artist URL
            canonical.contains("soundcloud.com/") && canonical.contains("/albums/", ignoreCase = true) -> canonical // SoundCloud album URL
            canonical.contains("streetvoice.com/") &&
                    (canonical.contains("/songs/album/", ignoreCase = true) ||
                            canonical.contains("/albums/", ignoreCase = true)) -> canonical // StreetVoice album URL
            else -> null // Not an album URL
        }
    }

    private fun resolvePlaylistUrl(url: String): String? {
        val trimmed = decodeUrlIfNeeded(url.trim()) // Decode and trim input
        val lower = trimmed.lowercase() // Lowercase copy for matching
        val isRawPlaylistId = trimmed.startsWith("VLPL", ignoreCase = true) ||
                trimmed.startsWith("VLRDCLAK", ignoreCase = true) ||
                lower.startsWith("spotify:playlist:") // Check for raw playlist identifiers
        if (!isRawPlaylistId && !trimmed.isUsableDirectUrl()) return null // Reject non-usable non-ID strings

        if (trimmed.startsWith("VLPL", ignoreCase = true) || trimmed.startsWith("VLRDCLAK", ignoreCase = true)) {
            val listId = trimmed.removePrefix("VL").removePrefix("vl")
                .substringBefore('?').substringBefore('&').substringBefore('/') // Strip VL prefix and query/path noise
            if (listId.isNotBlank()) return "https://music.youtube.com/playlist?list=$listId" // Build YouTube Music playlist URL
        }

        if (lower.startsWith("spotify:playlist:")) {
            val id = trimmed.substringAfter("spotify:playlist:").substringBefore('?').trim() // Extract Spotify playlist ID
            if (id.isNotBlank()) return "https://open.spotify.com/playlist/$id" // Build Spotify playlist URL
        }

        if (YouTubeResolver.isYoutubeFamilyUrl(trimmed)) {
            val playlistId = YouTubeResolver.extractPlaylistId(trimmed) // Extract playlist ID from YouTube URL
            if (playlistId != null) {
                val host = if (lower.contains("music.youtube.com")) "music.youtube.com" else "www.youtube.com" // Choose YTM or YouTube host
                return "https://$host/playlist?list=$playlistId" // Build canonical playlist URL
            }
        }

        if (lower.contains("soundcloud.com")) {
            extractSoundCloudSetUrlFromQuery(trimmed)?.takeIf { it.isUsableDirectUrl() }?.let { return it } // Extract set URL from ?in= param
        }

        val canonical = canonicalizeDirectMediaHostUrl(trimmed)?.takeIf { it.isUsableDirectUrl() } ?: return null // Canonicalize host URL
        return when {
            canonical.contains("/playlist?list=", ignoreCase = true) -> canonical // YouTube/YTM playlist URL
            canonical.contains("open.spotify.com/playlist/", ignoreCase = true) -> canonical // Spotify playlist URL
            canonical.contains("music.apple.com/") && canonical.contains("/playlist/", ignoreCase = true) -> canonical // Apple Music playlist URL
            canonical.contains("deezer.com/playlist/", ignoreCase = true) -> canonical // Deezer playlist URL
            canonical.contains("tidal.com/playlist/", ignoreCase = true) -> canonical // Tidal playlist URL
            canonical.contains("soundcloud.com/") && canonical.contains("/sets/", ignoreCase = true) -> canonical // SoundCloud set URL
            canonical.contains("streetvoice.com/") && canonical.contains("/playlists/", ignoreCase = true) -> canonical // StreetVoice playlist URL
            else -> null // Not a playlist URL
        }
    }

    private suspend fun expandShortUrlIfNeeded(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim()?.takeIf { it.isNotEmpty() && it.isUsableDirectUrl() } ?: return null // Validate raw URL
        val decoded = decodeUrlIfNeeded(trimmed) // Decode URL
        if (!decoded.isUsableDirectUrl()) return null // Re-check usability
        if (!decoded.contains("on.soundcloud.com", ignoreCase = true)) {
            return canonicalizeDirectMediaHostUrl(decoded)?.takeIf { it.isUsableDirectUrl() } // Canonicalize non-short URLs directly
        }

        cacheGet(shortUrlRedirectCache, decoded, SHORT_LINK_CACHE_TTL_MS)?.let { cached ->
            return cached.takeIf { it.isUsableDirectUrl() } // Return cached redirect target if valid
        }

        return try {
            val response = client.get(decoded) {
                headers.append("User-Agent", DESKTOP_USER_AGENT) // Send desktop User-Agent for redirect resolution
            }
            val finalUrl = response.request.url.toString() // Read final redirected URL
            if (!finalUrl.isUsableDirectUrl()) return null // Reject unusable final URL
            val normalized = canonicalizeDirectMediaHostUrl(finalUrl)?.takeIf { it.isUsableDirectUrl() } // Canonicalize redirected URL
            if (normalized != null) {
                cachePut(shortUrlRedirectCache, decoded, normalized, SHORT_LINK_CACHE_TTL_MS) // Cache canonical target
            }
            normalized // Return canonical target
        } catch (e: CancellationException) {
            throw e // Rethrow coroutine cancellation
        } catch (e: Exception) {
            logger.v("MetadataResolver", "Short link expansion failed for $decoded: ${e.message}") // Log non-fatal failure
            canonicalizeDirectMediaHostUrl(decoded)?.takeIf { it.isUsableDirectUrl() } // Fallback to canonicalizing raw short URL
        }
    }

    suspend fun lookupSoundCloudTrackUrlByMetadata(metadata: MediaMetadata): String? {
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty() // Track title
        val artist = getPrimaryArtist(metadata)?.trim().orEmpty() // Primary artist
        if (title.isEmpty() && artist.isEmpty()) return null // Nothing to search when both are empty

        val query = listOf(artist, title).filter { it.isNotEmpty() }.joinToString(" ").trim() // Combined artist + title query
        val primary = lookupTrackUrlWithCache(soundCloudSearchTrackCache, soundCloudSearchInFlight, query) {
            val html = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
                client.get("https://soundcloud.com/search/sounds") {
                    parameter("q", query) // Search query parameter
                    headers.append("User-Agent", DESKTOP_USER_AGENT) // Desktop User-Agent
                    headers.append("Accept-Language", "en-US,en;q=0.9") // Preferred language header
                }.bodyAsText()
            } ?: return@lookupTrackUrlWithCache null // Return null on timeout

            val resolvedTrack = extractFirstSoundCloudTrackUrlFromHtml(html) // Parse first valid track URL from HTML
            logger.d("SoundCloud", "Metadata lookup for '$query' -> ${resolvedTrack ?: "null"}") // Log lookup result
            resolvedTrack // Return resolved track URL
        }
        if (primary != null || title.isEmpty() || artist.isNotEmpty() || title.equals(query, ignoreCase = true)) return primary // Stop if found or no fallback needed

        return lookupTrackUrlWithCache(soundCloudSearchTrackCache, soundCloudSearchInFlight, title) {
            val html = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
                client.get("https://soundcloud.com/search/sounds") {
                    parameter("q", title) // Fallback search using title alone
                    headers.append("User-Agent", DESKTOP_USER_AGENT) // Desktop User-Agent
                    headers.append("Accept-Language", "en-US,en;q=0.9") // Preferred language header
                }.bodyAsText()
            } ?: return@lookupTrackUrlWithCache null // Return null on timeout

            val fallbackTrack = extractFirstSoundCloudTrackUrlFromHtml(html) // Parse track URL from fallback search HTML
            logger.d("SoundCloud", "Fallback title lookup for '$title' -> ${fallbackTrack ?: "null"}") // Log fallback result
            fallbackTrack // Return fallback track URL
        }
    }

    private fun extractFirstSoundCloudTrackUrlFromHtml(html: String): String? {
        val cleaned = html.replace("\\/", "/").replace("&amp;", "&") // Unescape slashes and HTML entities
        val matches = (
                Regex("""https?://(?:m\.|www\.)?soundcloud\.com/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+""")
                    .findAll(cleaned)
                    .map { it.value } +
                        Regex("""/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+""")
                            .findAll(cleaned)
                            .map { "https://soundcloud.com${it.value}" }
                ) // Collect absolute and relative SoundCloud two-segment URLs
            .map { decodeUrlIfNeeded(it).replace("://www.", "://").replace("://m.", "://") } // Normalize host subdomains
            .map { if (it.startsWith("http://")) "https://${it.removePrefix("http://")}" else it } // Upgrade HTTP to HTTPS

        for (candidate in matches) {
            if (!candidate.isUsableDirectUrl()) continue // Skip non-usable URLs
            val uri = parseSafeUri(candidate) ?: continue // Parse candidate URI
            val segments = pathSegments(uri) // Extract path segments
            if (segments.size < 2) continue // Require creator and track slug
            val creator = segments[0].lowercase() // Creator slug
            val trackSlug = segments[1].lowercase() // Track slug
            if (creator in setOf("me", "uploads", "upload", "pages", "articles", "article", "help", "about", "legal", "terms", "privacy", "discover", "search", "stream", "feed", "charts", "pro", "mobile", "community", "press", "jobs", "blog") ||
                trackSlug in setOf("followings", "followers", "likes", "reposts", "tracks", "sets", "albums", "recommended", "stations", "you")
            ) continue // Skip known non-track route segments
            if (creator.contains("sndcdn", ignoreCase = true) ||
                creator.contains("datadome", ignoreCase = true) ||
                creator.contains("soundcloud", ignoreCase = true) ||
                "." in creator ||
                trackSlug.contains("datadome", ignoreCase = true) ||
                creator in setOf("css", "js", "api", "assets", "static") ||
                trackSlug in setOf("js", "css", "api", "assets", "static") ||
                trackSlug.endsWith(".css") ||
                trackSlug.endsWith(".js") ||
                trackSlug.endsWith(".json") ||
                trackSlug.endsWith(".woff2") ||
                trackSlug.endsWith(".svg") ||
                trackSlug.endsWith(".png") ||
                trackSlug.endsWith(".jpg") ||
                trackSlug.endsWith(".webp") ||
                trackSlug.endsWith(".ico") ||
                trackSlug.endsWith(".map")
            ) continue // Skip CDN, anti-bot, and static asset paths
            if (creator in NON_PROFILE_SECTION_SLUGS) continue // Skip non-profile section slugs
            if (trackSlug in NON_MEDIA_SUBPAGE_SLUGS ||
                trackSlug in setOf("sets", "albums", "tracks", "likes", "reposts", "followers", "following")
            ) {
                continue // Skip profile sub-tabs
            }
            return "https://soundcloud.com/${segments[0]}/${segments[1]}" // Return first valid canonical track URL
        }
        return null // No valid SoundCloud track URL found
    }

    private suspend fun lookupStreetVoiceTrackUrlByMetadata(metadata: MediaMetadata): String? {
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty() // Track title
        val artist = getPrimaryArtist(metadata)?.trim().orEmpty() // Primary artist
        if (title.isEmpty() && artist.isEmpty()) return null // Nothing to search when empty

        val query = listOf(artist, title).filter { it.isNotEmpty() }.joinToString(" ").trim() // Build search query
        // StreetVoice's JSON API is far more reliable than scraping their JS-rendered
        // search page, and resolves the canonical /<user>/songs/<id>/ direct track link.
        // Cache positive and negative results (distinct key) so repeated presence ticks do
        // not re-issue API requests.
        lookupTrackUrlWithCache(
            streetVoiceSearchTrackCache,
            streetVoiceSearchInFlight,
            "streetvoice-json|$query",
        ) {
            lookupStreetVoiceTrackUrlViaJsonApi(artist, title, streetVoiceChannelFromArtwork(metadata))
        }?.let { return it }
        return lookupTrackUrlWithCache(streetVoiceSearchTrackCache, streetVoiceSearchInFlight, query) {
            val preferredChannel = streetVoiceChannelFromArtwork(metadata) // Real uploader from cover-art path
            // Exact artist+title search can miss when the title carries a translated suffix.
            for (variant in searchTitleVariants(title).ifEmpty { listOf(title) }) {
                val searchQuery = listOf(artist, variant).filter { it.isNotEmpty() }.joinToString(" ").trim()
                val html = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
                    client.get("https://streetvoice.com/search/") {
                        parameter("q", searchQuery) // Search query parameter
                        headers.append("User-Agent", DESKTOP_USER_AGENT) // Desktop User-Agent
                        headers.append("Accept-Language", "zh-TW,zh;q=0.9,en-US;q=0.8,en;q=0.7") // Traditional Chinese + English accept header
                    }.bodyAsText()
                } ?: continue // Try the next variant on timeout
                val resolvedTrack = extractFirstStreetVoiceTrackUrlFromHtml(
                    html = html,
                    artist = artist,
                    title = variant,
                    preferredChannel = preferredChannel,
                ) // Rank and select best matching song URL
                logger.d("StreetVoice", "Metadata lookup for '$searchQuery' -> ${resolvedTrack ?: "null"}") // Log lookup outcome
                if (resolvedTrack != null) return@lookupTrackUrlWithCache resolvedTrack
            }
            null // No variant matched a song page
        }
    }

    /**
     * Resolves a StreetVoice track's canonical `/<username>/songs/<id>/` link through their
     * public JSON API. StreetVoice's search page is JS-rendered and often yields no song
     * anchors, which left songs with no direct track link; the API returns stable ids.
     */
    private suspend fun lookupStreetVoiceTrackUrlViaJsonApi(
        artist: String,
        title: String,
        preferredChannel: String?,
    ): String? {
        val targetTitle = normalizeStreetVoiceText(title)
        if (targetTitle.isEmpty()) return null
        val channelGuess = preferredChannel?.takeIf { it.isNotBlank() }
            ?: artist.takeIf { it.isNotBlank() }
            ?: return null
        return try {
            val searchJson = fetchStreetVoiceJson(
                "https://streetvoice.com/api/v4/search/?type=user&q=${encodeStreetVoiceQuery(channelGuess)}",
            ) ?: return null
            val users = searchJson["results"]?.jsonArray ?: return null
            val channelNorm = normalizeStreetVoiceText(channelGuess)
            val artistNorm = normalizeStreetVoiceText(artist)
            val matchedUser = users.mapNotNull { it.jsonObject }.firstOrNull { user ->
                val username = user.streetVoiceString("username").orEmpty()
                val nickname = runCatching { user["profile"]?.jsonObject }
                    .getOrNull()?.streetVoiceString("nickname").orEmpty()
                val usernameNorm = normalizeStreetVoiceText(username)
                val nicknameNorm = normalizeStreetVoiceText(nickname)
                usernameNorm == channelNorm || nicknameNorm == artistNorm ||
                    (artistNorm.isNotEmpty() && nicknameNorm.contains(artistNorm))
            } ?: return null
            val username = matchedUser.streetVoiceString("username")?.takeIf { it.isNotBlank() }
                ?: return null
            val userId = matchedUser.streetVoiceString("id")?.takeIf { it.isNotBlank() }
                ?: return null
            val songsJson = fetchStreetVoiceJson(
                "https://streetvoice.com/api/v4/user/$userId/songs/?limit=100",
            ) ?: return null
            val songs = songsJson["results"]?.jsonArray ?: return null
            val songObjects = songs.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
            val match = songObjects.firstOrNull { song ->
                normalizeStreetVoiceText(song.streetVoiceString("name").orEmpty()) == targetTitle
            } ?: songObjects.firstOrNull { song ->
                val name = normalizeStreetVoiceText(song.streetVoiceString("name").orEmpty())
                name.isNotEmpty() && (name.contains(targetTitle) || targetTitle.contains(name))
            } ?: return null
            val songId = match.streetVoiceString("id")?.takeIf { it.isNotBlank() } ?: return null
            val url = "https://streetvoice.com/$username/songs/$songId/"
            logger.d("StreetVoice", "JSON API track link for '$title' -> $url")
            url
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.d("StreetVoice", "JSON API lookup failed for '$title': ${e.message}")
            null
        }
    }

    private fun kotlinx.serialization.json.JsonObject.streetVoiceString(key: String): String? =
        runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull()

    private suspend fun fetchStreetVoiceJson(url: String): kotlinx.serialization.json.JsonObject? {
        val body = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
            client.get(url) {
                headers.append("User-Agent", DESKTOP_USER_AGENT)
                headers.append("Accept-Language", "zh-TW,zh;q=0.9,en-US;q=0.8,en;q=0.7")
                headers.append("Accept", "application/json")
            }.bodyAsText()
        } ?: return null
        return runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
    }

    private fun encodeStreetVoiceQuery(value: String): String = try {
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())
    } catch (_: Exception) {
        value
    }

    private fun normalizeStreetVoiceText(value: String): String =
        value.lowercase().replace(Regex("[\\s\\-_·・,，.。()（）\\[\\]【】]"), "")

    private fun extractStreetVoiceAvatarFromSearchHtml(
        html: String,
        query: String,
    ): String? {
        val cleanedHtml = html.replace("\\/", "/").replace("&amp;", "&") // Unescape slashes and entities
        val pattern = Regex(
            """<a\s+href="(/[A-Za-z0-9._-]+/)"[^>]*>\s*<img\s+src="([^"]+)"[^>]*alt="([^"]*)"""",
            RegexOption.IGNORE_CASE,
        ) // Match profile anchor with avatar img tag
        val tokens = query.lowercase()
            .split(Regex("[\\s,._-]+"))
            .filter { it.length > 1 }
            .toSet() // Tokenize query for candidate scoring
        if (tokens.isEmpty()) return null // Require at least one search token

        data class Candidate(val url: String, val score: Int) // Scored avatar candidate
        val candidates = pattern.findAll(cleanedHtml).mapNotNull { match ->
            val username = match.groupValues[1].trim('/').lowercase() // Profile username slug
            val displayName = htmlUnescape(match.groupValues[3]).lowercase() // Unescaped alt text display name
            val rawUrl = decodeUrlIfNeeded(match.groupValues[2]).trim() // Candidate image URL
            if (!rawUrl.contains("streetvoice.com/profile_images/", ignoreCase = true)) return@mapNotNull null // Require StreetVoice profile image URL
            if (!rawUrl.isUsableDirectUrl()) return@mapNotNull null // Require usable direct URL
            val haystack = "$username $displayName" // Combined text for substring matching
            val score = tokens.sumOf { token ->
                when {
                    username == token || displayName == token -> 3 // Exact token match weight
                    haystack.contains(token) -> 1 // Substring match weight
                    else -> 0 // Non-matching token
                }
            }
            if (score == 0) null else Candidate(rawUrl, score) // Keep only positive-scoring candidates
        }
        return candidates.maxByOrNull { it.score }?.url // Return highest-scoring avatar URL
    }

    private fun htmlUnescape(value: String): String = value
        .replace("&amp;", "&") // Decode ampersand
        .replace("&quot;", "\"") // Decode double quote
        .replace("&#39;", "'") // Decode single quote
        .replace("&lt;", "<") // Decode less-than sign
        .replace("&gt;", ">") // Decode greater-than sign

    private suspend fun lookupStreetVoiceAvatarByQuery(query: String): String? {
        val key = query.lowercase() // Normalized cache key
        cacheGet(streetVoiceSearchAvatarCache, key, AVATAR_CACHE_TTL_MS)?.let { return it } // Return cached avatar if valid
        val existing = streetVoiceSearchAvatarInFlight[key] // Check in-flight lookup
        if (existing != null) return existing.await() // Join existing in-flight lookup

        val deferred = CompletableDeferred<String?>() // Create deferred for concurrent callers
        val raced = streetVoiceSearchAvatarInFlight.putIfAbsent(key, deferred) // Register in-flight deferred atomically
        if (raced != null) return raced.await() // Await winning deferred

        try {
            val html = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
                client.get("https://streetvoice.com/search/") {
                    parameter("q", query) // Search query
                    headers.append("User-Agent", DESKTOP_USER_AGENT) // Desktop User-Agent
                    headers.append("Accept-Language", "zh-TW,zh;q=0.9,en-US;q=0.8,en;q=0.7") // Accept-Language header
                }.bodyAsText()
            }
            val avatar = html?.let { extractStreetVoiceAvatarFromSearchHtml(it, query) } // Extract avatar from search HTML
            if (avatar != null) cachePut(streetVoiceSearchAvatarCache, key, avatar) // Cache resolved avatar
            deferred.complete(avatar) // Complete deferred for waiters
            return avatar // Return resolved avatar
        } catch (e: CancellationException) {
            deferred.cancel(e) // Propagate cancellation to waiters
            throw e // Rethrow CancellationException
        } catch (e: Exception) {
            logger.v("MediaImage", "StreetVoice search avatar lookup failed for '$query': ${e.message}") // Log error
            deferred.complete(null) // Complete deferred with null on failure
            return null // Return null
        } finally {
            streetVoiceSearchAvatarInFlight.remove(key, deferred) // Remove finished deferred from map
        }
    }

    internal fun harvestAvatarFromHtml(
        html: String,
        query: String,
        hostHint: String? = null,
    ): String? {
        val cleaned = html.replace("\\/", "/").replace("&amp;", "&") // Unescape slashes and entities
        val tokens = query.lowercase()
            .split(Regex("[\\s,._-]+"))
            .filter { it.length > 1 }
            .toSet() // Query tokens for candidate scoring

        data class Candidate(val url: String, val score: Int) // Scored image candidate

        val cardPattern = Regex(
            """<a\s+href="([^"]+)"[^>]*>\s*<img\s+src="([^"]+)"[^>]*alt="([^"]*)"""",
            RegexOption.IGNORE_CASE,
        ) // Pattern matching linked artist/profile image cards
        val candidates = buildList {
            cardPattern.findAll(cleaned).forEach { match ->
                val context = "${match.groupValues[1]} ${match.groupValues[3]}" // Combine link href and img alt text
                val rawUrl = decodeUrlIfNeeded(match.groupValues[2]).trim() // Candidate image URL
                if (!isAvatarLikeUrl(rawUrl)) return@forEach // Filter out non-avatar image URLs
                val score = scoreAvatarCandidate(context, tokens, rawUrl, hostHint) // Compute relevance score
                if (score > 0) add(Candidate(rawUrl, score)) // Keep positive-scoring candidates
            }

            // Only use un-scored fallback tags if no query-matched artist card was found.
            // Never do this for YouTube searches: an unscored first yt3.ggpht.com avatar on
            // a search page belongs to an arbitrary channel (ad/suggestion/other result),
            // which previously showed a completely wrong artist icon after a song change.
            // Omitting the small avatar is always better than showing the wrong face.
            val isYouTubeSearch = hostHint?.contains("youtube", ignoreCase = true) == true ||
                hostHint?.contains("ymusic", ignoreCase = true) == true
            if (isEmpty() && !isYouTubeSearch) {
                Regex(
                    """<img[^>]+src="([^"]+)"[^>]*>""",
                    RegexOption.IGNORE_CASE,
                ).findAll(cleaned).forEach { match ->
                    val rawUrl = decodeUrlIfNeeded(match.groupValues[1]).trim() // Image src from fallback <img> tag
                    if (isAvatarLikeUrl(rawUrl)) add(Candidate(rawUrl, 1)) // Add fallback avatar candidate
                }

                Regex(
                    """<meta[^>]+(?:property|name)=["'](?:og:image|twitter:image)["'][^>]+content=["']([^"']+)["']""",
                    RegexOption.IGNORE_CASE,
                ).findAll(cleaned).forEach { match ->
                    val rawUrl = decodeUrlIfNeeded(match.groupValues[1]).trim() // OpenGraph or Twitter image URL
                    if (isAvatarLikeUrl(rawUrl)) add(Candidate(rawUrl, 1)) // Add meta image candidate
                }

                YouTubeChannelAvatarLookup.AVATAR_URL_REGEX.findAll(cleaned).forEach { match ->
                    val rawUrl = match.value.trimEnd(',', ';', '"', '\'') // Trim trailing punctuation from matched URL
                    if (isAvatarLikeUrl(rawUrl)) add(Candidate(rawUrl, 1)) // Add regex-matched avatar candidate
                }
            }
        }

        return candidates
            .filter { it.url.isUsableDirectUrl() } // Require usable direct URLs
            .maxByOrNull { it.score } // Pick highest-scoring candidate
            ?.url // Return best avatar URL or null
    }

    private fun isAvatarLikeUrl(url: String): Boolean {
        if (!url.startsWith("http://", ignoreCase = true) &&
            !url.startsWith("https://", ignoreCase = true)
        ) return false // Require HTTP(S) scheme
        val lower = url.lowercase() // Lowercase copy for marker checks
        if (lower.contains("data:") || lower.endsWith(".svg")) return false // Exclude data URIs and SVG icons
        return AVATAR_URL_MARKERS.any { lower.contains(it) } // Match known avatar URL patterns
    }

    private fun scoreAvatarCandidate(
        context: String,
        tokens: Set<String>,
        url: String,
        hostHint: String?,
    ): Int {
        val lower = context.lowercase() // Lowercase anchor + alt text
        var score = 0 // Accumulate relevance score
        tokens.forEach { token ->
            when {
                lower == token -> score += 3 // Exact match bonus
                lower.contains(token) -> score += 1 // Substring match bonus
            }
        }
        if (!hostHint.isNullOrBlank() && url.contains(hostHint, ignoreCase = true)) score += 2 // Host hint match bonus
        return score // Return total score
    }

    private suspend fun lookupAvatarBySearch(query: String, hostHint: String?): String? {
        val key = "${hostHint.orEmpty()}|${query.lowercase()}" // Cache key combining host hint and query
        if (isNegativeCached(searchAvatarCache, key)) return null // Skip recently failed search avatar lookup
        cacheGet(searchAvatarCache, key, AVATAR_CACHE_TTL_MS)?.let { return it } // Return cached avatar if fresh
        val existing = searchAvatarInFlight[key] // Check in-flight search
        if (existing != null) return existing.await() // Join existing in-flight search

        val deferred = CompletableDeferred<String?>() // Deferred for concurrent callers
        val raced = searchAvatarInFlight.putIfAbsent(key, deferred) // Register in-flight deferred atomically
        if (raced != null) return raced.await() // Await winning deferred

        try {
            // Encode query parameters on Dispatchers.IO so blocking URL encoding stays off UI threads.
            val encoded = withContext(Dispatchers.IO) {
                URLEncoder.encode(query, StandardCharsets.UTF_8.name()) // UTF-8 URL-encode query string
            }
            val searchUrl = when {
                hostHint == null -> "https://html.duckduckgo.com/html/?q=$encoded" // Generic web search fallback
                hostHint.contains("youtube", ignoreCase = true) || hostHint.contains("ymusicapp", ignoreCase = true) ->
                    "https://www.youtube.com/results?search_query=$encoded" // YouTube search URL
                hostHint.contains("soundcloud", ignoreCase = true) ->
                    "https://soundcloud.com/search?q=$encoded" // SoundCloud search URL
                hostHint.contains("streetvoice", ignoreCase = true) ->
                    "https://streetvoice.com/search/?q=$encoded" // StreetVoice search URL
                hostHint.contains("spotify", ignoreCase = true) ->
                    "https://html.duckduckgo.com/html/?q=$encoded" // Spotify search URL
                hostHint.contains("deezer", ignoreCase = true) ->
                    "https://www.deezer.com/search/$encoded" // Deezer search URL
                hostHint.contains("apple.com", ignoreCase = true) ->
                    "https://music.apple.com/us/search?term=$encoded" // Apple Music search URL
                hostHint.contains("amazon.com", ignoreCase = true) ->
                    "https://music.amazon.com/search/$encoded" // Amazon Music search URL
                hostHint.contains("tidal", ignoreCase = true) ->
                    "https://tidal.com/search?q=$encoded" // Tidal search URL
                hostHint.contains("qobuz", ignoreCase = true) ->
                    "https://www.qobuz.com/us-en/search?query=$encoded" // Qobuz search URL
                hostHint.contains("bandcamp", ignoreCase = true) ->
                    "https://bandcamp.com/search?q=$encoded" // Bandcamp search URL
                hostHint.contains("nicovideo", ignoreCase = true) ->
                    "https://www.nicovideo.jp/search/$encoded" // Niconico search URL
                hostHint.contains("bilibili", ignoreCase = true) ->
                    "https://search.bilibili.com/all?keyword=$encoded" // Bilibili search URL
                hostHint.contains("archive.org", ignoreCase = true) ->
                    "https://archive.org/search?query=$encoded" // Internet Archive search URL
                hostHint.contains("line.me", ignoreCase = true) ->
                    "https://music.line.me/search?query=$encoded" // LINE Music search URL
                hostHint.contains("kkbox", ignoreCase = true) ->
                    "https://www.kkbox.com/tw/tc/search.php?word=$encoded" // KKBOX search URL
                hostHint.contains("joox", ignoreCase = true) ->
                    "https://www.joox.com/search?q=$encoded" // JOOX search URL
                hostHint.contains("bugs", ignoreCase = true) ->
                    "https://music.bugs.co.kr/search/integrated?q=$encoded" // Bugs search URL
                hostHint.contains("melon", ignoreCase = true) ->
                    "https://www.melon.com/search/tab/index.htm?q=$encoded" // Melon search URL
                hostHint.contains("genie", ignoreCase = true) ->
                    "https://www.genie.co.kr/search/searchMain?kwd=$encoded" // Genie search URL
                hostHint.contains("vibe.naver", ignoreCase = true) ->
                    "https://vibe.naver.com/search?query=$encoded" // Naver VIBE search URL
                hostHint.contains("chzzk", ignoreCase = true) ->
                    "https://chzzk.naver.com/search?query=$encoded" // CHZZK search URL
                hostHint.contains("sooplive", ignoreCase = true) ->
                    "https://www.sooplive.co.kr/search?q=$encoded" // SOOP search URL
                hostHint.contains("twitch", ignoreCase = true) ->
                    "https://www.twitch.tv/search?query=$encoded" // Twitch search URL
                else -> "https://html.duckduckgo.com/html/?q=$encoded" // Default web search URL
            }
            val html = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
                client.get(searchUrl) {
                    headers.append("User-Agent", DESKTOP_USER_AGENT) // Desktop User-Agent
                    headers.append("Accept-Language", "en-US,en;q=0.9,zh-TW;q=0.8") // Preferred languages
                }.bodyAsText()
            }
            val avatar = html?.let { harvestAvatarFromHtml(it, query, hostHint) } // Harvest avatar from search results HTML
            if (avatar != null) cachePut(searchAvatarCache, key, avatar, AVATAR_CACHE_TTL_MS) else cachePutNegative(searchAvatarCache, key) // Cache hit or negative miss
            logger.v("MediaImage", "Generic search avatar for '$query' ($hostHint) -> ${avatar ?: "null"}") // Log outcome
            deferred.complete(avatar) // Complete deferred for waiters
            return avatar // Return avatar URL or null
        } catch (e: CancellationException) {
            deferred.cancel(e) // Propagate coroutine cancellation
            throw e // Rethrow CancellationException
        } catch (e: Exception) {
            logger.v("MediaImage", "Generic search avatar failed for '$query': ${e.message}") // Log error
            deferred.complete(null) // Complete deferred with null on failure
            return null // Return null
        } finally {
            searchAvatarInFlight.remove(key, deferred) // Clean up in-flight entry
        }
    }

    private fun extractFirstStreetVoiceTrackUrlFromHtml(
        html: String,
        artist: String = "",
        title: String = "",
        preferredChannel: String? = null,
    ): String? {
        val cleaned = html.replace("\\/", "/").replace("&amp;", "&") // Unescape slashes and entities
        fun normalized(value: String): String = value.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
        val artistNorm = normalized(artist)
        val titleNorm = normalized(title)
        val titleTokens = Regex("[\\p{L}\\p{N}]+").findAll(title.lowercase()).map { it.value }.filter { it.length >= 2 }.toSet() // Title tokens for scoring
        // StreetVoice search results use relative URLs such as /goodband/songs/377696/ inside
        // <a href="...">…</a>, so match both relative and absolute forms and score the anchor
        // text (the song title) against the requested title/artist.
        val cardPattern = Regex(
            """<a\s+href=["']((?:https?://(?:m\.|www\.)?streetvoice\.com)?/[A-Za-z0-9._-]+/songs/[A-Za-z0-9._-]+/?)["'][^>]*>([\s\S]*?)</a>""",
            RegexOption.IGNORE_CASE,
        )
        val ranked = linkedMapOf<String, Int>() // Map canonical song URL to highest relevance score
        for (match in cardPattern.findAll(cleaned)) {
            var raw = decodeUrlIfNeeded(match.groupValues[1])
            if (raw.startsWith("/")) raw = "https://streetvoice.com$raw" // Normalize relative URL
            raw = raw.replace("://www.", "://").replace("://m.", "://")
            if (raw.startsWith("http://")) raw = "https://${raw.removePrefix("http://")}"
            if (!raw.isUsableDirectUrl()) continue // Skip non-usable URLs
            val uri = parseSafeUri(raw) ?: continue // Parse URI
            val segments = pathSegments(uri) // Extract path segments
            if (segments.size < 3 || !segments[1].equals("songs", ignoreCase = true)) continue // Require /<channel>/songs/<id>
            val channelId = segments[0] // Channel slug
            val songSlug = segments[2] // Song id/slug
            if (channelId.lowercase() in NON_PROFILE_SECTION_SLUGS || songSlug.lowercase() in NON_MEDIA_SUBPAGE_SLUGS) continue // Skip reserved slugs
            val canonical = "https://streetvoice.com/$channelId/songs/$songSlug" // Canonical StreetVoice song URL
            val anchorRaw = match.groupValues[2]
            // StreetVoice song links often contain only an <img alt="song title">; keep
            // the alt text before stripping tags or the title match would be empty.
            val altText = Regex("""alt=["']([^"']*)["']""", RegexOption.IGNORE_CASE)
                .findAll(anchorRaw).map { it.groupValues[1] }.joinToString(" ")
            val anchorNorm = normalized("$altText ${anchorRaw.replace(Regex("<[^>]+>"), " ")}")
            // Accept a candidate only when the full requested title is present in the
            // anchor, or every title token matches AND the uploader channel matches the
            // credited artist. A single shared token ("wonderland") used to make an
            // unrelated song win, giving the wrong song URL and wrong channel avatar.
            val titleExact = titleNorm.isNotEmpty() && anchorNorm.contains(titleNorm)
            val titleAllTokens = titleTokens.isNotEmpty() && titleTokens.all(anchorNorm::contains)
            val channelNorm = normalized(channelId)
            val artistMatch = when {
                artistNorm.isEmpty() -> 0
                channelNorm == artistNorm -> 6
                artistNorm.length >= 3 && channelNorm.contains(artistNorm) -> 4
                else -> 0
            }
            // An exact title can still belong to a different uploader. Accept the
            // candidate when the credited artist matches the uploader channel, or
            // when the artwork CDN path identifies that channel. Without either
            // signal, an exact title alone is not enough to claim the real song.
            val artworkChannelNorm = preferredChannel?.let(::normalized).orEmpty()
            val artworkMatch = artworkChannelNorm.isNotEmpty() &&
                (channelNorm == artworkChannelNorm ||
                    channelNorm.contains(artworkChannelNorm) ||
                    artworkChannelNorm.contains(channelNorm))
            if (artworkChannelNorm.isNotEmpty() && artistMatch == 0 && !artworkMatch) continue
            if (!titleExact && !titleAllTokens) continue
            val score = (if (titleExact) 4 else 2) + artistMatch + (if (artworkMatch) 5 else 0)
            val prev = ranked[canonical] // Existing score if seen before
            if (prev == null || score > prev) ranked[canonical] = score // Retain highest score for URL
        }
        return ranked.entries.maxByOrNull { it.value }?.key // Return top-scored StreetVoice song URL
    }

    private fun findVideoIdInMetadata(metadata: MediaMetadata): String? {
        val orderedKeys = safeTextKeys(metadata)
        val rankedKeys = orderedKeys.sortedByDescending { key ->
            val k = key.lowercase() // Lowercase key for priority ranking
            when {
                ("video" in k && "id" in k) -> 3 // Highest priority for explicit video ID keys
                ("media" in k && "id" in k) -> 2 // High priority for media ID keys
                k == MediaMetadata.METADATA_KEY_MEDIA_ID.lowercase() -> 2 // Standard MEDIA_ID priority
                ("url" in k || "uri" in k || "link" in k) -> 1 // Secondary priority for URL/URI keys
                else -> 0 // Lowest priority for other text keys
            }
        }

        for (key in orderedKeys) {
            val value = safeGetString(metadata, key)?.trim() ?: continue
            if (value.isEmpty()) continue // Skip empty values
            val lowerKey = key.lowercase()
            val isVideoIdKey = ("video" in lowerKey && "id" in lowerKey) ||
                lowerKey == MediaMetadata.METADATA_KEY_MEDIA_ID.lowercase() ||
                ("media" in lowerKey && "id" in lowerKey)
            // Only explicit ID keys may hold a bare video ID. Accepting an 11-character
            // artist/track name from any metadata field produced bogus youtu.be/<name> links.
            if (isVideoIdKey && YouTubeResolver.isValidBareVideoId(value)) return value
            // YouTube's own app publishes the playing video's thumbnail URL in ALBUM_ART
            // (e.g. https://i.ytimg.com/vi/1QnkSkQJrxE/maxresdefault.jpg). That ID is the
            // exact playing video and is authoritative over any title-based search result,
            // which can otherwise pick an unrelated upload (such as a label's Topic channel).
            val thumbnailId = YOUTUBE_THUMBNAIL_VIDEO_ID_REGEX.find(value)?.groupValues?.get(1)
                ?.takeIf(YouTubeResolver::isValidVideoId)
            if (thumbnailId != null) return thumbnailId
            if (!value.isUsableDirectUrl()) continue // Skip non-URL strings
            val id = YouTubeResolver.extractVideoId(value) ?: continue // Extract video ID from URL
            if (YouTubeResolver.isValidVideoId(id)) return id // Return validated extracted ID
        }
        return null // No YouTube video ID found in metadata
    }

    suspend fun getDirectMediaUrl(metadata: MediaMetadata, packageName: String?): String? {
        if (MediaServiceResolver.isYouTube(packageName)) {
            findVideoIdInMetadata(metadata)?.let { return "https://youtu.be/$it" } // Return short watch URL when video ID is present
            firstMetadataUrl(metadata)?.let { url ->
                if (YouTubeResolver.isYoutubeFamilyUrl(url) && url.isUsableDirectUrl()) {
                    toDirectRpcMediaUrl(url)?.let { return it } // Canonicalize direct YouTube URL from metadata
                }
            }
            val mediaId = safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.trim() // Inspect MEDIA_ID
            if (!mediaId.isNullOrEmpty() && mediaId.isUsableDirectUrl()) {
                if (YouTubeResolver.isYoutubeFamilyUrl(mediaId)) {
                    toDirectRpcMediaUrl(mediaId)?.let { return it } // Canonicalize YouTube family MEDIA_ID URL
                }
                YouTubeResolver.extractVideoId(mediaId)?.let { return "https://youtu.be/$it" } // Extract video ID from URL-like MEDIA_ID
                YouTubeResolver.extractChannelUrl(mediaId)?.let { return it } // Extract channel URL if present
                val playlistId = YouTubeResolver.extractPlaylistId(mediaId) // Extract playlist ID if present
                if (playlistId != null) return "https://www.youtube.com/playlist?list=$playlistId" // Return playlist URL
            }
            val video = resolveYouTubeVideo(metadata, preferYouTubeMusic = prefersYouTubeMusic(packageName)) ?: return null // Fallback to YouTube metadata/title lookup
            return toDirectRpcMediaUrl(video.watchUrl) // Canonicalize resolved video watch URL
        }

        val trackUrl = getTrackUrl(metadata, packageName)?.takeIf { it.isUsableDirectUrl() } // Attempt direct track URL resolution
        if (trackUrl != null) {
            if (trackUrl.contains("on.soundcloud.com", ignoreCase = true)) {
                return expandShortUrlIfNeeded(trackUrl)?.let(::toDirectRpcMediaUrl) // Expand and canonicalize SoundCloud short URL
            }
            return trackUrl // Return resolved direct track URL
        }

        val isSoundCloudSession = MediaServiceResolver.isSoundCloud(packageName) ||
                safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.contains("soundcloud.com", ignoreCase = true) == true ||
                safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.contains("soundcloud.com", ignoreCase = true) == true // Detect SoundCloud session
        if (isSoundCloudSession) {
            return lookupSoundCloudTrackUrlByMetadata(metadata)?.let(::toDirectRpcMediaUrl)
                ?: buildDirectSongUrl(metadata) // Search SoundCloud by metadata or synthesize slug URL fallback
        }

        val isStreetVoiceSession = MediaServiceResolver.isStreetVoice(packageName) ||
                safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.contains("streetvoice.com", ignoreCase = true) == true ||
                safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.contains("streetvoice.com", ignoreCase = true) == true // Detect StreetVoice session
        if (isStreetVoiceSession) {
            return lookupStreetVoiceTrackUrlByMetadata(metadata)?.let(::toDirectRpcMediaUrl)
                ?: buildStreetVoiceSongUrl(metadata) // Search StreetVoice by metadata or synthesize slug URL fallback
        }

        if (MediaServiceResolver.isBrowser(packageName)) {
            resolveYouTubeVideo(metadata, preferYouTubeMusic = prefersYouTubeMusic(packageName))?.watchUrl?.let(::toDirectRpcMediaUrl)?.let { return it } // Fallback to YouTube metadata lookup for URL-less browser sessions
            lookupSoundCloudTrackUrlByMetadata(metadata)?.let(::toDirectRpcMediaUrl)?.let { return it } // Fallback to SoundCloud metadata lookup for URL-less browser sessions
            lookupStreetVoiceTrackUrlByMetadata(metadata)?.let(::toDirectRpcMediaUrl)?.let { return it } // Fallback to StreetVoice metadata lookup for URL-less browser sessions
        }

        logger.d("MetadataResolver", "No direct media URL resolved for pkg=$packageName") // Log unresolved media session
        return null // No direct media URL found
    }

    suspend fun resolveYouTubeVideo(
        metadata: MediaMetadata,
        extraValues: List<String> = emptyList(),
        preferYouTubeMusic: Boolean = false,
    ): YouTubeResolver.Video? {
        val directVideoId = findVideoIdInMetadata(metadata)
            ?: extraValues.firstNotNullOfOrNull { raw ->
                YouTubeResolver.extractVideoId(raw)?.takeIf(YouTubeResolver::isValidVideoId)
            } // Resolve direct video ID from metadata or extra values
        if (directVideoId != null) {
            YouTubeResolver.lookup("https://youtu.be/$directVideoId")?.let { return it } // Look up video details by direct ID
        }

        val sourceUrl = firstMetadataUrl(metadata, extraValues) // Check primary metadata URL
        if (!sourceUrl.isNullOrEmpty() && YouTubeResolver.isYoutubeFamilyUrl(sourceUrl) && sourceUrl.isUsableDirectUrl()) {
            YouTubeResolver.lookup(YouTubeResolver.unwrapYmusicUrl(sourceUrl))?.let { return it } // Unwrap and look up YouTube/YMusic URL
        }

        val secondaryYouTubeUrl = listOf(
            MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE,
            MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION,
            MediaMetadata.METADATA_KEY_ALBUM,
        ).mapNotNull { safeGetString(metadata, it) }
            .flatMap { Regex("https?://[^\\s\"<>]+").findAll(it).map(MatchResult::value) }
            .firstOrNull { YouTubeResolver.isYoutubeFamilyUrl(it) && it.isUsableDirectUrl() } // Scan descriptive fields for YouTube URLs
        if (secondaryYouTubeUrl != null) {
            YouTubeResolver.lookup(YouTubeResolver.unwrapYmusicUrl(secondaryYouTubeUrl))?.let { return it } // Look up secondary YouTube URL
        }

        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim() // Read track/video title
        if (title.isNullOrEmpty()) return null // Title is required for fallback title search
        val artist = getArtistOrAuthor(metadata) // Optional artist/author hint
        // YouTube Music titles frequently append a translated suffix ("曲名 - English title"
        // or bracketed tags). A single exact search often finds nothing, leaving the song
        // with no direct track link; retry with progressively cleaner titles.
        for (variant in searchTitleVariants(title)) {
            val match = YouTubeResolver.lookupByTitle(variant, artist, preferYouTubeMusic)
            // Auto-generated "Label - Topic" uploads are not the credited artist's video.
            // Keep trying cleaner title variants, but never drop the artist credit for a
            // title-only retry: that surfaces the label's Topic upload first and produces
            // the wrong track link, cover art, channel avatar, and channel link.
            if (match != null && !match.isTopicChannel) return match
        }
        return null
    }

    private val youTubeAlbumCache = ConcurrentHashMap<String, Pair<Long, YouTubeResolver.AlbumTracks>>()

    /**
     * Resolves a YouTube Music album playlist URL and its track ids (cached). YT Music
     * sessions expose the album name but not the album link or video id.
     */
    suspend fun resolveYouTubeAlbum(artist: String?, album: String): YouTubeResolver.AlbumTracks? {
        val cleanAlbum = album.trim()
        if (cleanAlbum.isEmpty()) return null
        val key = "${artist.orEmpty().lowercase()}|${cleanAlbum.lowercase()}"
        val now = System.currentTimeMillis()
        youTubeAlbumCache[key]?.let { (timestamp, value) ->
            if (now - timestamp <= TRACK_LOOKUP_CACHE_TTL_MS) return value
            youTubeAlbumCache.remove(key)
        }
        val resolved = YouTubeResolver.lookupAlbumTracks(artist, cleanAlbum) ?: return null
        youTubeAlbumCache[key] = now to resolved
        return resolved
    }

    private val youTubePlaylistCache = ConcurrentHashMap<String, Pair<Long, String>>()

    /**
     * Warms the album cache without blocking the presence hot path. Called when a bounded
     * lookup times out, so the next presence tick gets exact album/track links.
     */
    fun warmYouTubeAlbum(artist: String?, album: String) {
        val cleanAlbum = album.trim()
        if (cleanAlbum.isEmpty()) return
        val key = "${artist.orEmpty().lowercase()}|${cleanAlbum.lowercase()}"
        if (youTubeAlbumCache.containsKey(key)) return
        lookupScope.launch {
            runCatching { resolveYouTubeAlbum(artist, cleanAlbum) }
        }
    }

    /** Warms the playlist cache without blocking the presence hot path. */
    fun warmYouTubePlaylist(artist: String?, playlistName: String) {
        val cleanName = playlistName.trim()
        if (cleanName.isEmpty()) return
        val key = "${artist.orEmpty().lowercase()}|${cleanName.lowercase()}"
        if (youTubePlaylistCache.containsKey(key)) return
        lookupScope.launch {
            runCatching { resolveYouTubePlaylistUrl(artist, cleanName) }
        }
    }

    /** Resolves a YT Music playlist link by name (cached). */
    suspend fun resolveYouTubePlaylistUrl(artist: String?, playlistName: String): String? {
        val cleanName = playlistName.trim()
        if (cleanName.isEmpty()) return null
        val key = "${artist.orEmpty().lowercase()}|${cleanName.lowercase()}"
        val now = System.currentTimeMillis()
        youTubePlaylistCache[key]?.let { (timestamp, value) ->
            if (now - timestamp <= TRACK_LOOKUP_CACHE_TTL_MS) return value
            youTubePlaylistCache.remove(key)
        }
        val resolved = YouTubeResolver.lookupPlaylistUrl(artist, cleanName) ?: return null
        youTubePlaylistCache[key] = now to resolved
        return resolved
    }

    /** YouTube Music sessions should search YTM, whose top result is the album track. */
    private fun prefersYouTubeMusic(packageName: String?): Boolean {
        if (!MediaServiceResolver.isYouTube(packageName)) return false
        val pkg = packageName?.lowercase().orEmpty()
        return pkg.contains("music") || pkg.contains("ymusic") ||
            MediaServiceResolver.isYouTubeWrapper(packageName)
    }

    /** Progressive title variants used when an exact YouTube/search query finds no match. */
    private fun searchTitleVariants(title: String): List<String> {
        val cleaned = listOf(
            title,
            title.substringBefore(" - ").trim(),
            title.substringBefore(" | ").trim(),
            title.replace(Regex("""\s*[\(\[【][^\)\]】]*[\)\]】]\s*"""), " ").trim(),
            title.substringBefore(" - ").replace(Regex("""\s*[\(\[【][^\)\]】]*[\)\]】]\s*"""), " ").trim(),
        )
        return cleaned.filter { it.isNotBlank() }.distinct()
    }

    suspend fun getChannelIconUrl(
        metadata: MediaMetadata,
        packageName: String?,
        extraValues: List<String> = emptyList(),
    ): String? {
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty() // Title for search fallback
        val artist = getArtistOrAuthor(metadata)?.trim().orEmpty() // Artist for search fallback
        val query = listOf(artist, title).filter { it.isNotEmpty() }.joinToString(" ").trim() // Combined search query

        val combinedUrls = buildList {
            addAll(extraValues) // Include caller-provided media/artist/album URLs
            safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.let(::add) // Include session SOURCE_URL if present
            safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.let(::add) // Include session MEDIA_URI if present
        }
        when {
            MediaServiceResolver.isYouTube(packageName) || combinedUrls.any { YouTubeResolver.isYoutubeFamilyUrl(it) } ->
                getChannelAvatarUrl(metadata, packageName, extraValues)?.let { return it } // Delegate YouTube (including browser sessions) to channel avatar resolver
            MediaServiceResolver.isStreetVoice(packageName) || combinedUrls.any { it.contains("streetvoice.com", ignoreCase = true) } ->
                getStreetVoiceChannelAvatarUrl(metadata, packageName)?.let { return it } // Delegate StreetVoice (including browser sessions) to avatar resolver
            MediaServiceResolver.isSoundCloud(packageName) || combinedUrls.any { it.contains("soundcloud.com", ignoreCase = true) } ->
                getSoundCloudChannelAvatarUrl(metadata, packageName, extraValues)?.let { return it } // Delegate SoundCloud (including browser sessions) to avatar resolver
        }

        val hostHint = detectHostHint(metadata, extraValues) ?: hostFromPackage(packageName)
        // Real YouTube/YouTube Music app sessions must only use validated channel lookups;
        // unscored avatars from search pages belong to arbitrary channels. Browser sessions
        // that merely carry a YouTube URL keep the generic host fallbacks below.
        val isYouTubeApp = MediaServiceResolver.isYouTube(packageName)
        val isYouTubeHint = hostHint?.contains("youtube", ignoreCase = true) == true ||
            hostHint?.contains("ymusic", ignoreCase = true) == true
        val isYouTubeSession = isYouTubeApp || isYouTubeHint

        val profileUrl = extraValues.firstOrNull { it.isUsableDirectUrl() }
            ?: getArtistUrl(metadata, packageName)
            ?: extractCanonicalProfileUrlFromMetadata(metadata, extraValues) // Determine profile/artist URL to scrape

        // When the only URL we have is the track/media page (whose og:image is cover art, not
        // an artist avatar), prefer the credited artist's own YouTube channel avatar first.
        // Also prefer it when the profile URL is already that same YouTube channel.
        if (profileUrl == null || !looksLikeArtistProfileUrl(profileUrl) || YouTubeResolver.extractChannelUrl(profileUrl) != null) {
            resolveArtistChannel(artist)?.avatarUrl
                ?.takeIf { it.isUsableDirectUrl() && !isGenericChannelIcon(it) }?.let { return it }
        }

        // For YouTube sessions, a channel URL's page markup can contain unrelated avatars
        // (recommendation shelves), and the dedicated channel lookups above already ran.
        // Only scrape profile HTML for non-YouTube hosts.
        val scrapeProfileHtml = profileUrl != null &&
            profileUrl.isUsableDirectUrl() &&
            !(isYouTubeSession && YouTubeResolver.isYoutubeFamilyUrl(profileUrl))
        if (scrapeProfileHtml) {
            val cacheKey = profileUrl.lowercase() // Normalized profile URL cache key
            if (!isNegativeCached(channelIconCache, cacheKey)) {
                cacheGet(channelIconCache, cacheKey, AVATAR_CACHE_TTL_MS)?.let {
                    if (it.isUsableDirectUrl() && !isGenericChannelIcon(it)) return it // Return cached icon URL if valid
                }
            }

            val fromProfile = try {
                val iconUrl = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
                    client.get(profileUrl) {
                        headers.append("User-Agent", DESKTOP_USER_AGENT) // Desktop User-Agent
                        headers.append("Accept-Language", "en-US,en;q=0.9,zh-TW;q=0.8") // Preferred languages
                    }.bodyAsText()
                }?.let { html -> extractChannelIconUrlFromHtml(html, profileUrl) } // Extract icon URL from profile HTML
                if (iconUrl != null) {
                    cachePut(channelIconCache, cacheKey, iconUrl, AVATAR_CACHE_TTL_MS) // Cache extracted icon URL
                } else {
                    cachePutNegative(channelIconCache, cacheKey) // Negative-cache missing profile icon
                }
                iconUrl // Return extracted icon URL or null
            } catch (e: CancellationException) {
                throw e // Rethrow coroutine cancellation
            } catch (e: Exception) {
                logger.v("MetadataResolver", "Channel icon HTML parse failed for $profileUrl: ${e.message}") // Log parse/network failure
                null // Return null on failure
            }
            if (fromProfile != null) return fromProfile // Return profile icon when found
        }

        if (query.isNotEmpty() && !isYouTubeSession) {
            lookupAvatarBySearch(query, hostHint)?.let { return it } // Search avatar using title/artist and detected media host
        }
        // A real YouTube/YouTube Music app page exposes unrelated channel avatars in its
        // markup; using the page's first yt3 image is exactly how a wrong artist icon was
        // shown for "aruma". Browser sessions with a YouTube URL still use the host page's
        // own og:image (a page icon, not a specific channel face).
        if (hostHint != null && !isYouTubeApp) {
            val hostRootUrl = "https://$hostHint" // Root media host URL for browser/38-host icon fallback
            val hostCacheKey = hostRootUrl.lowercase()
            val hostNegCached = isNegativeCached(channelIconCache, hostCacheKey)
            if (!hostNegCached) {
                cacheGet(channelIconCache, hostCacheKey, AVATAR_CACHE_TTL_MS)?.let {
                    if (it.isUsableDirectUrl() && !isGenericChannelIcon(it)) return it // Return cached host icon when available
                }
            }
            val fromHostRoot = if (hostNegCached) null else try {
                val iconUrl = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
                    client.get(hostRootUrl) {
                        headers.append("User-Agent", DESKTOP_USER_AGENT) // Desktop User-Agent for host root page
                        headers.append("Accept-Language", "en-US,en;q=0.9,zh-TW;q=0.8") // Preferred languages
                    }.bodyAsText()
                }?.let { html -> extractChannelIconUrlFromHtml(html, hostRootUrl) } // Extract icon/og:image from host root HTML
                if (iconUrl != null) {
                    cachePut(channelIconCache, hostCacheKey, iconUrl, AVATAR_CACHE_TTL_MS) // Cache host icon URL
                } else {
                    cachePutNegative(channelIconCache, hostCacheKey) // Negative-cache missing host icon
                }
                iconUrl // Return extracted host icon or null
            } catch (e: CancellationException) {
                throw e // Rethrow coroutine cancellation
            } catch (_: Exception) {
                null // Ignore host root fetch failure
            }
            if (fromHostRoot != null) return fromHostRoot // Return host-level channel/source icon
        }
        // Universal artist fallback: any host can use the credited artist's own YouTube
        // channel avatar, giving every supported host a real artist/channel icon when the
        // host itself does not expose one.
        resolveArtistChannel(artist)?.avatarUrl
            ?.takeIf { it.isUsableDirectUrl() && !isGenericChannelIcon(it) }?.let { return it }
        // Last-resort guarantee: every supported host resolves to a direct service icon so
        // the small channel icon slot is never empty when the channel icon is enabled.
        // Best practice exception: for a real YouTube/YouTube Music app session, a generic
        // service favicon is not a channel avatar. After every real lookup has missed, omit the
        // icon rather than force a placeholder — otherwise the small-image slot shows a generic
        // icon and MediaClickLinks stamps the service root (https://music.youtube.com/) as
        // small_url. Browser/other sessions with a YouTube URL still keep the service fallback.
        if (hostHint != null && !MediaServiceResolver.isYouTube(packageName)) {
            serviceIconUrl(hostHint)?.let { return it }
        }
        return null // No channel icon found
    }

    internal fun detectHostHint(metadata: MediaMetadata, extraValues: List<String>): String? {
        val values = buildList {
            addAll(extraValues) // Include extra candidate strings
            safeTextKeys(metadata).forEach { key -> safeGetString(metadata, key)?.let(::add) } // Include safe metadata values
        }
        for (raw in values) {
            val decoded = decodeUrlIfNeeded(raw.trim()) // Decode candidate string
            if (!decoded.startsWith("http://", ignoreCase = true) &&
                !decoded.startsWith("https://", ignoreCase = true)
            ) continue // Skip non-HTTP(S) strings
            val host = parseSafeUri(decoded)?.host?.lowercase()?.removePrefix("www.") ?: continue // Extract normalized host
            if (MEDIA_HOSTS.any { allowed ->
                    val clean = allowed.removePrefix("www.") // Normalize allowed host
                    host == clean || host.endsWith(".$clean") // Match exact or subdomain
                }
            ) {
                return host // Return first matching media host
            }
        }
        return null // No media host hint detected
    }

    private fun extractCanonicalProfileUrlFromMetadata(
        metadata: MediaMetadata,
        extraValues: List<String>,
    ): String? {
        val rawUrl = firstMetadataUrl(metadata, extraValues) ?: return null // Read first usable metadata URL
        val decoded = decodeUrlIfNeeded(rawUrl.trim()) // Decode URL
        if (!decoded.isUsableDirectUrl()) return null // Reject unusable URLs

        val uri = parseSafeUri(decoded) ?: return null // Parse URI
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null // Normalize host
        val matchesHost = MEDIA_HOSTS.any { allowed ->
            val clean = allowed.removePrefix("www.") // Normalize allowed host
            host == clean || host.endsWith(".$clean") // Match host or subdomain
        }
        if (!matchesHost) return null // Require supported media host

        val segments = pathSegments(uri) // Extract path segments
        if (segments.isEmpty() || segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS }) return null // Reject empty or non-media paths

        if (host == "bandcamp.com") return "https://bandcamp.com" // Root Bandcamp fallback

        if (segments.first().lowercase() in NON_PROFILE_SECTION_SLUGS) return null // Reject section slugs

        return when {
            host == "soundcloud.com" || host == "m.soundcloud.com" ->
                "https://soundcloud.com/${segments.first()}" // SoundCloud creator profile URL
            host == "streetvoice.com" || host == "m.streetvoice.com" ->
                "https://streetvoice.com/${segments.first()}" // StreetVoice creator profile URL
            host.endsWith(".bandcamp.com") && host != "bandcamp.com" ->
                "https://$host" // Bandcamp artist subdomain URL
            else -> canonicalizeDirectMediaHostUrl(decoded) // Fallback to canonical media URL
        }
    }

    private fun extractChannelIconUrlFromHtml(html: String, baseUrl: String): String? {
        val cleanedHtml = html.replace("\\/", "/").replace("&amp;", "&") // Unescape slashes and entities
        extractStreetVoiceAvatarFromHtml(cleanedHtml)?.let { return it } // Check StreetVoice-specific avatar markup first
        extractSoundCloudAvatarFromHtml(cleanedHtml)?.let { return it } // Check SoundCloud-specific avatar markup next

        val candidates = buildList {
            Regex(
                """<meta[^>]+(?:property|name)=["'](?:og:image|twitter:image)["'][^>]+content=["']([^"']+)["']""",
                RegexOption.IGNORE_CASE,
            )
                .findAll(cleanedHtml)
                .mapNotNull { it.groupValues.getOrNull(1) }
                .forEach(::add) // Collect OpenGraph and Twitter card images

            Regex(
                """<img[^>]+(?:class|id|alt)=["'][^"']*(?:avatar|profile|channel|artist)[^"']*["'][^>]+src=["']([^"']+)["']""",
                RegexOption.IGNORE_CASE,
            )
                .findAll(cleanedHtml)
                .mapNotNull { it.groupValues.getOrNull(1) }
                .forEach(::add) // Collect image tags with avatar/profile/channel/artist attributes
        }

        for (raw in candidates) {
            val trimmed = raw.trim() // Trim candidate URL
            if (trimmed.isEmpty() || trimmed.startsWith("data:", ignoreCase = true)) continue // Skip empty or data URIs
            val resolved = when {
                trimmed.startsWith("https://", ignoreCase = true) ||
                        trimmed.startsWith("http://", ignoreCase = true) -> trimmed // Already absolute HTTP(S) URL
                trimmed.startsWith("//") -> "https:$trimmed" // Prefix protocol-relative URL with https:
                trimmed.startsWith("/") -> {
                    if (trimmed.contains('.')) {
                        "https:${trimmed.replaceFirst("/", "//")}" // Handle domain-prefixed relative path
                    } else {
                        val root = parseSafeUri(baseUrl)?.let { u ->
                            val port = if (u.port > 0) ":${u.port}" else "" // Preserve explicit port if present
                            "${u.scheme ?: "https"}://${u.host}$port" // Build origin root from baseUrl
                        }
                        if (root != null) "$root$trimmed" else null // Join root and relative path
                    }
                }
                else -> null // Reject relative paths without leading slash
            } ?: continue

            // A host homepage's og:image is often generic product artwork (e.g. YouTube Music's
            // youtube_music_preview.png), not the artist's avatar. Reject it so a failed channel
            // lookup never clobbers the small-image slot with a meaningless placeholder.
            if (isGenericChannelIcon(resolved)) continue
            if (resolved.isUsableDirectUrl()) {
                return resolved // Return first usable resolved icon URL
            }
        }
        return null // No usable channel icon URL found
    }

    /** True when [url] is a known generic/placeholder asset rather than a real channel avatar. */
    private fun isGenericChannelIcon(url: String): Boolean {
        val lower = url.lowercase()
        return GENERIC_CHANNEL_ICON_MARKERS.any { lower.contains(it) }
    }

    suspend fun getChannelAvatarUrl(
        metadata: MediaMetadata,
        packageName: String?,
        extraValues: List<String> = emptyList(),
        avatarResolver: YouTubeChannelAvatarResolver = defaultYouTubeAvatarResolver
            ?: YouTubeChannelAvatarResolver(logger, client),
    ): String? {
        if (!MediaServiceResolver.isYouTube(packageName)) return null // Only applicable to YouTube media sessions

        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim() ?: "unknown" // Title for diagnostics
        val artist = getArtistOrAuthor(metadata)?.trim() ?: "unknown" // Artist for diagnostics

        // Prefer the credited artist's own channel avatar over the video uploader's avatar.
        // YouTube Music videos are often uploaded by generic topic channels (e.g. "Music9453")
        // whose avatar is unrelated to the actual artist.
        val artistChannel = resolveArtistChannel(artist)
        if (artistChannel != null) {
            artistChannel.avatarUrl
                ?.takeIf { it.isUsableDirectUrl() && !isGenericChannelIcon(it) }?.let { return it }
            YouTubeResolver.lookupChannelAvatarByChannelUrl(artistChannel.channelUrl)
                ?.takeIf { it.isUsableDirectUrl() && !isGenericChannelIcon(it) }?.let { return it }
        }

        val video = resolveYouTubeVideo(metadata, extraValues, preferYouTubeMusic = prefersYouTubeMusic(packageName)) // Resolve YouTube video metadata
        // Best practice: derive the video ID independently of the Video lookup. YouTubeResolver
        // negative-caches a transient oEmbed/non-2xx failure for 2 minutes, so a failed Video
        // lookup would otherwise leave the small-image slot empty for the whole window even
        // though MediaMetadata already carries a valid video ID. The avatar lookup works
        // directly from the ID (InnerTube/channel page) and needs no oEmbed metadata.
        val videoId = video?.let { YouTubeResolver.extractVideoId(it.watchUrl) } // Prefer the resolved watch URL
            ?: findVideoIdInMetadata(metadata) // Fall back to the ID already present in metadata
            ?: extraValues.firstNotNullOfOrNull { raw -> // Or a valid ID embedded in a candidate URL
                YouTubeResolver.extractVideoId(raw)?.takeIf(YouTubeResolver::isValidVideoId)
            }

        if (videoId != null) {
            cacheGet(youtubeChannelAvatarCache, videoId)?.let { cached ->
                if (isGenericChannelIcon(cached)) {
                    // A previously cached generic placeholder (e.g. youtube_music_preview.png)
                    // is not a real avatar; ignore it so this lookup can still resolve a channel.
                    logger.v("MediaImage", "Ignoring generic cached channel icon for $videoId -> $cached")
                } else {
                    logger.v("MediaImage", "Channel avatar cache hit for $videoId -> $cached") // Log cache hit
                    return cached // Return cached channel avatar
                }
            }

            // Don't hammer YouTube endpoints during a DNS/network outage. The cached
            // value (if any) was already returned above; otherwise fail fast and let the
            // per-video cooldown in YouTubeChannelAvatarResolver govern retries.
            if (!isOnline) {
                logger.v("MediaImage", "Skipping YouTube avatar lookup for $videoId while offline")
                return null
            }

            val avatar = try {
                avatarResolver.resolveAvatarUrl(
                    videoId = videoId,
                    fallbackChannelUrl = video?.channelUrl?.takeIf { video.isTopicChannel != true },
                ) // Resolve channel avatar via YouTubeChannelAvatarResolver
            } catch (e: CancellationException) {
                throw e // Rethrow coroutine cancellation
            } catch (e: Exception) {
                logger.v("MediaImage", "Channel avatar resolution failed for $videoId: ${e.message}") // Log error
                null // Return null on failure
            }

            if (avatar != null && isGenericChannelIcon(avatar)) {
                logger.v("MediaImage", "Ignoring generic channel placeholder for $videoId -> $avatar")
                return null // Do not clobber the small-image slot with a generic placeholder
            }
            if (avatar != null) {
                cachePut(youtubeChannelAvatarCache, videoId, avatar) // Cache resolved avatar
            }
            return avatar // Return resolved avatar or null
        }

        val channelUrl = extraValues.firstOrNull { it.isNotBlank() && it.contains("youtube.com", ignoreCase = true) }
            ?: safeGetString(metadata, METADATA_KEY_SOURCE_URL)
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI) // Fallback channel URL candidate
        if (channelUrl?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() } != null) {
            val channelAvatar = YouTubeResolver.lookupChannelAvatarByChannelUrl(channelUrl) // Look up avatar directly by channel URL
            if (channelAvatar != null && !isGenericChannelIcon(channelAvatar)) {
                logger.v("MediaImage", "Channel avatar from channel URL $channelUrl -> $channelAvatar") // Log channel URL lookup
                return channelAvatar // Return channel avatar
            }
        }

        logger.v("MediaImage", "Channel avatar: resolveYouTubeVideo returned null for '$title' by $artist") // Log miss
        return null // No YouTube channel avatar resolved
    }

    suspend fun getStreetVoiceChannelAvatarUrl(metadata: MediaMetadata, packageName: String?): String? {
        val isStreetVoiceSession = MediaServiceResolver.isStreetVoice(packageName) ||
                safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.contains("streetvoice.com", ignoreCase = true) == true ||
                safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.contains("streetvoice.com", ignoreCase = true) == true ||
                safeGetString(metadata, METADATA_KEY_MEDIA_ID)?.contains("streetvoice.com", ignoreCase = true) == true // Detect StreetVoice session
        if (!isStreetVoiceSession) return null // Return null for non-StreetVoice sessions

        val sourceUrl = safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
                ?.takeIf { it.contains("streetvoice.com", ignoreCase = true) }
            ?: scanAllMetadataForUrl(metadata)?.takeIf { it.contains("streetvoice.com", ignoreCase = true) && it.isUsableDirectUrl() }
            ?: lookupStreetVoiceTrackUrlByMetadata(metadata) // Resolve StreetVoice URL from metadata or search

        val channelId = extractStreetVoiceChannelId(sourceUrl)
            ?: streetVoiceChannelFromArtwork(metadata) // Real uploader from cover-art path when the song URL is missing/wrong
        if (channelId != null) {
            lookupStreetVoiceAvatar(channelId)?.let { return it } // Fetch and cache avatar from creator profile page
        }

        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty() // Track title fallback
        val artist = getPrimaryArtist(metadata)?.trim().orEmpty() // Artist fallback
        if (title.isEmpty() && artist.isEmpty()) return null // Cannot search without query terms
        val query = listOf(artist, title).filter { it.isNotEmpty() }.joinToString(" ").trim() // Build search query
        logger.v("MediaImage", "StreetVoice search avatar fallback for '$query'") // Log search fallback
        return lookupStreetVoiceAvatarByQuery(query) // Search StreetVoice for avatar
    }

    /**
     * StreetVoice cover-art URLs carry the uploader's channel slug in the path, e.g.
     * `akstatic.streetvoice.com/song_covers/Ke/n_/Ken_ny_lin/<file>.jpg`. When the
     * session exposes no song URL (or search cannot find the exact song), that slug is
     * the most reliable source of the real artist identity — unlike a loosely matched
     * search result from a different uploader.
     */
    /**
     * Derives a creator profile URL from the cover-art CDN path for any supported host.
     *
     * Search-derived URLs can point at a different uploader when the exact track is not
     * in the result set (StreetVoice's search mixes artist cards and songs from many
     * creators). Artwork URLs frequently embed the real uploader slug — e.g.
     * `akstatic.streetvoice.com/song_covers/Ke/n_/Ken_ny_lin/<file>.jpg` — which is a
     * more reliable source for the artist link and its channel icon. Returns null when
     * no path segment matches the credited artist, so no guessed profile is produced.
     */
    private fun artistProfileUrlFromArtwork(
        metadata: MediaMetadata,
        packageName: String?,
        artist: String?,
    ): String? {
        val artUrl = getCoverArtUrl(metadata, packageName)
            ?: findPublicArtworkUrlInMetadata(metadata)
            ?: return null
        val uri = parseSafeUri(artUrl) ?: return null
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null
        val segments = pathSegments(uri).filter { it.isNotBlank() }
        if (segments.isEmpty()) return null
        fun compact(value: String): String = value.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
        val artistNorm = artist?.let(::compact).orEmpty()

        val slug = if (host.endsWith("bandcamp.com") && host != "bandcamp.com") {
            host.substringBefore(".bandcamp.com")
        } else {
            segments.firstOrNull { segment ->
                val n = compact(segment)
                n.length >= 2 && (
                    artistNorm.isEmpty() ||
                        n == artistNorm ||
                        (artistNorm.length >= 3 && n.contains(artistNorm)) ||
                        (n.length >= 3 && artistNorm.contains(n))
                    )
            }
        } ?: return null

        val base = when {
            host.contains("streetvoice") -> "https://streetvoice.com/"
            host.contains("soundcloud") || host.contains("sndcdn") -> "https://soundcloud.com/"
            host.contains("bandcamp") -> "https://$host"
            else -> "https://$host/"
        }
        val profile = if (base.endsWith("/")) "$base$slug" else "$base/$slug"
        return profile.takeIf { it.isUsableDirectUrl() }
    }

    private fun streetVoiceChannelFromArtwork(metadata: MediaMetadata): String? {
        val artUrl = getCoverArtUrl(metadata, null)
            ?: findPublicArtworkUrlInMetadata(metadata)
            ?: return null
        if (!artUrl.contains("akstatic.streetvoice.com/song_covers/", ignoreCase = true)) return null
        val segments = parseSafeUri(artUrl)?.path?.split('/')?.filter { it.isNotEmpty() }
            ?: return null
        // Last path segment is the file name; the one before it is the channel slug.
        val channel = segments.getOrNull(segments.size - 2)?.takeIf { it.isNotBlank() }
            ?: return null
        return channel.takeIf { it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
    }

    private fun extractStreetVoiceChannelId(url: String?): String? {
        if (url.isNullOrBlank() || !url.isUsableDirectUrl()) return null // Validate input URL
        val decoded = decodeUrlIfNeeded(url.trim()) // Decode URL
        if (!decoded.isUsableDirectUrl()) return null // Re-check usability
        val uri = parseSafeUri(decoded) ?: return null // Parse URI
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null // Normalize host
        if (host != "streetvoice.com" && host != "m.streetvoice.com") return null // Require StreetVoice host
        val segments = pathSegments(uri) // Extract path segments
        if (segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS || it.equals("search", ignoreCase = true) }) {
            return null // Reject search or non-media subpages
        }
        return segments.firstOrNull()?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS } // Return creator slug
    }

    private suspend fun lookupStreetVoiceAvatar(channelId: String): String? {
        if (channelId.isBlank() || channelId.lowercase() in NON_PROFILE_SECTION_SLUGS) return null // Reject invalid channel IDs
        cacheGet(streetVoiceAvatarCache, channelId)?.let { return it } // Return cached avatar if valid
        val profileUrl = "https://streetvoice.com/$channelId/" // Build StreetVoice profile URL
        return try {
            val response = client.get(profileUrl) {
                headers.append("User-Agent", DESKTOP_USER_AGENT) // Desktop User-Agent
                headers.append("Accept-Language", "zh-TW,zh;q=0.9,en-US;q=0.8,en;q=0.7") // Accept-Language header
            }
            if (response.status.value !in 200..299) return null // Ignore non-2xx HTTP responses
            val matched = extractStreetVoiceAvatarFromHtml(response.bodyAsText()) // Extract profile image URL from HTML
            if (matched != null) {
                cachePut(streetVoiceAvatarCache, channelId, matched) // Cache matched avatar URL
            }
            matched // Return matched avatar URL or null
        } catch (e: CancellationException) {
            throw e // Rethrow coroutine cancellation
        } catch (e: Exception) {
            logger.v("MediaImage", "StreetVoice avatar fetch failed for $channelId: ${e.message}") // Log error
            null // Return null on failure
        }
    }

    private fun extractStreetVoiceAvatarFromHtml(html: String): String? {
        val cleanedHtml = html.replace("\\/", "/").replace("&amp;", "&") // Unescape slashes and entities
        val absolutePatterns = listOf(
            Regex("""https://akstatic\.streetvoice\.com/profile_images/[^\s"'<>\\]+"""),
            Regex("""https://streetvoice\.com/profile_images/[^\s"'<>\\]+"""),
        ) // Full HTTPS profile image URL patterns
        for (pattern in absolutePatterns) {
            val rawUrl = pattern.find(cleanedHtml)?.value ?: continue // Find first matching URL
            val cleaned = rawUrl.trimEnd(',', ';', ')', '"', '\'') // Trim trailing delimiters
            if (cleaned.isUsableDirectUrl()) return cleaned // Return first usable avatar URL
        }
        val relativePath = Regex("""["'](/profile_images/[^"']+)["']""")
            .find(cleanedHtml)?.groupValues?.getOrNull(1) ?: return null // Fallback to relative /profile_images/ path
        val normalized = "https://streetvoice.com$relativePath" // Prepend StreetVoice origin
        return normalized.takeIf { it.isUsableDirectUrl() } // Return if usable URL
    }

    suspend fun lookupSoundCloudArtworkUrl(metadata: MediaMetadata, packageName: String?): String? {
        val isSoundCloudSession = MediaServiceResolver.isSoundCloud(packageName) ||
                safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.contains("soundcloud.com", ignoreCase = true) == true ||
                safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.contains("soundcloud.com", ignoreCase = true) == true // Detect SoundCloud session
        if (!isSoundCloudSession) return null // Return null for non-SoundCloud sessions

        // Resolve SoundCloud track/profile URL from metadata or fall back to title/artist search when absent.
        val trackUrl = getTrackUrl(metadata, packageName)?.takeIf { it.isUsableDirectUrl() }
            ?: scanAllMetadataForUrl(metadata)?.takeIf { it.contains("soundcloud.com", ignoreCase = true) && it.isUsableDirectUrl() }
            ?: lookupSoundCloudTrackUrlByMetadata(metadata)?.takeIf { it.isUsableDirectUrl() }
            ?: return null // Return null only when no SoundCloud URL can be resolved


        // Determine if this is a profile URL (soundcloud.com/username) or track URL (soundcloud.com/artist/track)
        val isProfileUrl = trackUrl.split("/").size <= 4 // Distinguish profile page from track page by slash depth

        val expanded = if (trackUrl.contains("on.soundcloud.com", ignoreCase = true)) {
            expandShortUrlIfNeeded(trackUrl) ?: trackUrl // Expand short URL if possible
        } else {
            trackUrl // Use direct SoundCloud URL
        }

        return lookupTrackUrlWithCache(soundCloudArtworkCache, soundCloudArtworkInFlight, expanded) {
            try {
                val html = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
                    client.get(expanded) {
                        headers.append("User-Agent", DESKTOP_USER_AGENT) // Desktop User-Agent
                        headers.append("Accept-Language", "en-US,en;q=0.9") // Preferred language header
                    }.bodyAsText()
                } ?: return@lookupTrackUrlWithCache null // Return null on timeout

                // For profile pages, extract artist avatar from og:image
                // For track pages, extract track artwork from og:image
                extractSoundCloudArtworkFromHtml(html, isProfile = isProfileUrl) // Extract artwork or avatar from page HTML
            } catch (e: CancellationException) {
                throw e // Rethrow coroutine cancellation
            } catch (_: Exception) {
                null // Return null on non-cancellation errors
            }
        }
    }

    private fun extractSoundCloudArtworkFromHtml(html: String, isProfile: Boolean = false): String? {
        val cleaned = html.replace("\\/", "/").replace("&amp;", "&") // Unescape slashes and entities
        // For track pages: prefer track artwork (artworks-*)
        // For profile pages: prefer artist avatar (avatars-*)
        val artworkRegex = if (isProfile) {
            Regex("""https://i[12]\.sndcdn\.com/avatars-[^\s'<>]+""") // SoundCloud avatar CDN pattern
        } else {
            Regex("""https://i[12]\.sndcdn\.com/artworks-[^\s'<>]+""") // SoundCloud artwork CDN pattern
        }

        val artworkUrl = artworkRegex.findAll(cleaned)
            .map { it.value.substringBefore("?").trimEnd('\"', '\u0027', '\\', ',', ';', ')') }
            .firstOrNull { it.isUsableDirectUrl() } // Find first matching CDN artwork/avatar URL
        if (artworkUrl != null) return artworkUrl // Return direct CDN URL if found

        // Fallback: try og:image meta tag (works for both track pages and profile pages)
        return Regex("""<meta[^>]+(?:property|name)=['"](?:og:image|twitter:image)['"][^>]+content=['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE)
            .findAll(cleaned)
            .map { it.groupValues[1].trim().substringBefore("?") }
            .firstOrNull { it.contains("sndcdn.com", ignoreCase = true) && it.isUsableDirectUrl() } // Fallback to sndcdn og:image/twitter:image
    }

    suspend fun getSoundCloudChannelAvatarUrl(
        metadata: MediaMetadata,
        packageName: String?,
        extraValues: List<String> = emptyList(),
    ): String? {
        val isSoundCloudSession = MediaServiceResolver.isSoundCloud(packageName) ||
                extraValues.any { it.contains("soundcloud.com", ignoreCase = true) } ||
                safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.contains("soundcloud.com", ignoreCase = true) == true ||
                safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.contains("soundcloud.com", ignoreCase = true) == true // Detect SoundCloud session
        if (!isSoundCloudSession) return null // Return null for non-SoundCloud sessions

        val rawSourceUrl = extraValues.firstOrNull { it.contains("soundcloud.com", ignoreCase = true) && it.isUsableDirectUrl() }
            ?: safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
                ?.takeIf { it.contains("soundcloud.com", ignoreCase = true) }
            ?: scanAllMetadataForUrl(metadata)?.takeIf { it.contains("soundcloud.com", ignoreCase = true) && it.isUsableDirectUrl() } // Extract SoundCloud URL from metadata

        val expandedUrl = expandShortUrlIfNeeded(rawSourceUrl) // Expand on.soundcloud.com short URL if present
        val resolvedUrl = expandedUrl
            ?: rawSourceUrl
            ?: lookupSoundCloudTrackUrlByMetadata(metadata) // Resolve track URL via search when no URL in metadata

        val scCacheKey = "sc_avatar:${packageName.orEmpty().lowercase()}|${getArtistOrAuthor(metadata).orEmpty().trim().lowercase()}|${safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE).orEmpty().trim().lowercase()}" // Session/artist/title cache key
        cacheGet(soundCloudAvatarCache, scCacheKey, AVATAR_CACHE_TTL_MS)?.let { cached ->
            return if (cached == "__NONE__") null else cached // Return cached avatar or respect negative cache sentinel
        }
        val username = extractSoundCloudUsername(resolvedUrl) // Extract creator username from resolved URL
        val fromProfile = username?.let { lookupSoundCloudAvatar(it) } // Fetch avatar from creator profile page
        val fromArtwork = fromProfile ?: lookupSoundCloudArtworkUrl(metadata, packageName) // Fallback to track/profile artwork
        logger.d("SoundCloud", "ChannelAvatar resolvedUrl=$resolvedUrl username=$username fromProfile=$fromProfile fromArtwork=$fromArtwork") // Log resolution steps
        if (fromArtwork != null) {
            cachePut(soundCloudAvatarCache, scCacheKey, fromArtwork, AVATAR_CACHE_TTL_MS) // Cache resolved avatar
        } else {
            cachePut(soundCloudAvatarCache, scCacheKey, "__NONE__", 30_000L) // Negatively cache unresolved avatar to prevent ~1s retry storms
        }
        return fromArtwork // Return resolved avatar or null
    }

    private fun extractSoundCloudUsername(url: String?): String? {
        if (url.isNullOrBlank() || !url.isUsableDirectUrl()) return null // Validate URL
        val decoded = decodeUrlIfNeeded(url.trim()) // Decode URL
        if (!decoded.isUsableDirectUrl()) return null // Re-check usability
        val uri = parseSafeUri(decoded) ?: return null // Parse URI
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null // Normalize host
        if (host != "soundcloud.com" && host != "m.soundcloud.com") return null // Require SoundCloud host
        val segments = pathSegments(uri) // Extract path segments
        if (segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS || it.equals("search", ignoreCase = true) }) {
            return null // Reject search or non-media subpages
        }
        return segments.firstOrNull()?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS } // Return creator slug
    }

    private suspend fun lookupSoundCloudAvatar(username: String): String? {
        val key = username.trim().lowercase()
        if (key.isEmpty() || key in NON_PROFILE_SECTION_SLUGS) return null
        cacheGet(soundCloudAvatarCache, key)?.let { cached ->
            return if (cached == "__NONE__") null else cached
        }
        val deferred = soundCloudAvatarInFlight.computeIfAbsent(key) {
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO).async {
                try {
                    val profileUrl = "https://soundcloud.com/$username"
                    val response = client.get(profileUrl) {
                        headers.append("User-Agent", DESKTOP_USER_AGENT)
                        headers.append("Accept-Language", "en-US,en;q=0.9")
                    }
                    val matched = if (response.status.value in 200..299) {
                        extractSoundCloudAvatarFromHtml(response.bodyAsText())
                    } else null
                    if (matched != null) {
                        cachePut(soundCloudAvatarCache, key, matched)
                    } else {
                        cachePut(soundCloudAvatarCache, key, "__NONE__", 30_000L)
                    }
                    matched
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    cachePut(soundCloudAvatarCache, key, "__NONE__", 30_000L)
                    null
                } finally {
                    soundCloudAvatarInFlight.remove(key)
                }
            }
        }
        return deferred.await()
    }

    private fun extractSoundCloudAvatarFromHtml(html: String): String? {
        val cleanedHtml = html.replace("\\/", "/").replace("&amp;", "&") // Unescape slashes and entities
        val patterns = listOf(
            Regex("""https://i[12]\.sndcdn\.com/avatars-[^\s"'<>\\]+"""),
            Regex("""https://a[12]\.sndcdn\.com/avatars-[^\s"'<>\\]+"""),
            Regex("""https://[a-z]\.sndcdn\.com/avatars-[^\s"'<>\\]+"""),
            Regex("""["'](https://[^"']*sndcdn\.com/avatars-[^"']+)["']"""),
        ) // Candidate SoundCloud avatar URL patterns
        for (pattern in patterns) {
            val rawUrl = pattern.find(cleanedHtml)?.value ?: continue // Match first avatar URL
            val cleaned = rawUrl.substringBefore('?').trimEnd('\"', '\u0027', '\\', ',', ';', ')') // Strip query and trailing punctuation
            if (cleaned.isUsableDirectUrl()) return cleaned // Return first usable avatar URL
        }
        return null // No SoundCloud avatar found in HTML
    }

    private fun browserPageUrl(metadata: MediaMetadata, extraValues: List<String> = emptyList()): String? {
        val candidates = buildList {
            addAll(extraValues) // Check extra values first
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
                safeGetString(metadata, key)?.takeIf { it.isNotBlank() }?.let(::add) // Add ordered metadata values
            }
            safeTextKeys(metadata).forEach { key ->
                safeGetString(metadata, key)?.takeIf { it.isNotBlank() }?.let(::add) // Add remaining safe text keys
            }
        }

        for (candidate in candidates) {
            val url = Regex("https?://[^\\s\"<>]+").find(candidate)?.value
                ?: candidate.takeIf { it.startsWith("http", ignoreCase = true) }
                ?: continue // Extract HTTP(S) URL from candidate text
            val cleaned = url.trim().trimEnd(')', ',', ']', '"', '\'') // Trim trailing punctuation
            if (!cleaned.isUsableDirectUrl()) continue // Skip non-usable URLs
            if (SKIP_HOSTS.any { host -> cleaned.contains(host, ignoreCase = true) }) continue // Skip CDN/stream/data URLs
            if (cleaned.matchesAnyMediaHost()) {
                toDirectRpcMediaUrl(cleaned)?.let { return it } // Return canonicalized direct URL for any of the 38 media hosts
            }
        }
        return null // No supported media URL found
    }

    private fun firstMetadataUrl(
        metadata: MediaMetadata,
        extraValues: List<String> = emptyList(),
    ): String? {
        extraValues.firstOrNull { it.isUsableDirectUrl() }?.let { return it } // Prefer usable extra URL
        listOf(
            METADATA_KEY_MEDIA_URI,
            METADATA_KEY_SOURCE_URL,
            MediaMetadata.METADATA_KEY_MEDIA_ID,
        ).forEach { key ->
            safeGetString(metadata, key)?.takeIf { it.isUsableDirectUrl() }?.let { return it } // Check standard URL/ID fields
        }
        return scanAllMetadataForUrl(metadata)?.takeIf { it.isUsableDirectUrl() } // Fallback to scanning other fields
    }

    private fun scanAllMetadataForUrl(metadata: MediaMetadata): String? {
        val keys = listOf(
            MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_ARTIST,
            MediaMetadata.METADATA_KEY_ALBUM, MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
            MediaMetadata.METADATA_KEY_AUTHOR, MediaMetadata.METADATA_KEY_GENRE,
            MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION,
            MediaMetadata.METADATA_KEY_MEDIA_ID,
        ) // Text metadata fields that may contain embedded URLs
        for (key in keys) {
            val value = safeGetString(metadata, key)?.trim() // Trim field value
            if (!value.isNullOrEmpty()) {
                if (value.isUsableDirectUrl()) return value // Return direct URL field value
                Regex("https?://[^\\s\"<>]+").find(value)?.value
                    ?.trimEnd(')', ',', ']', '"', '\'')
                    ?.takeIf { it.isUsableDirectUrl() }
                    ?.let { return it } // Return first embedded usable URL
            }
        }
        return null // No URL found in scanned metadata fields
    }

    private fun normalizeMediaUrl(url: String, packageName: String?): String? {
        val trimmed = decodeUrlIfNeeded(url.trim()) // Decode and trim URL
        if (!trimmed.isUsableDirectUrl()) return null // Reject unusable URLs
        if (trimmed.contains("/browse/")) return toDirectRpcMediaUrl(trimmed) // Canonicalize browse URLs directly
        if (YouTubeResolver.isYoutubeFamilyUrl(trimmed) || MediaServiceResolver.isYouTube(packageName)) {
            return YouTubeResolver.toRpcUrl(trimmed)?.takeIf { it.isUsableDirectUrl() } // Convert YouTube URL to RPC URL
        }
        return canonicalizeDirectMediaHostUrl(trimmed)?.takeIf { it.isUsableDirectUrl() } // Canonicalize non-YouTube media host URL
    }

    private fun extractDirectYouTubeUrl(metadata: MediaMetadata): String? {
        findVideoIdInMetadata(metadata)?.let { return "https://youtu.be/$it" } // Return short URL for metadata video ID

        fun fromRaw(raw: String?): String? {
            if (raw.isNullOrBlank() || !raw.isUsableDirectUrl()) return null // Validate raw URL string
            val decoded = decodeUrlIfNeeded(raw.trim()) // Decode URL
            if (YouTubeResolver.isYoutubeFamilyUrl(decoded)) {
                return YouTubeResolver.toRpcUrl(decoded)?.takeIf { it.isUsableDirectUrl() } // Convert YouTube family URL to RPC URL
            }
            YouTubeResolver.extractVideoId(decoded)?.let { return "https://youtu.be/$it" } // Extract video ID if present
            return null // Not a direct YouTube URL
        }

        val mediaId = safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.trim() // Read MEDIA_ID
        fromRaw(mediaId)?.let { return it } // Try extracting from MEDIA_ID URL
        fromRaw(firstMetadataUrl(metadata))?.let { return it } // Try extracting from primary metadata URL

        if (!mediaId.isNullOrEmpty() && mediaId.isUsableDirectUrl()) {
            YouTubeResolver.extractChannelId(mediaId)?.let { return "https://www.youtube.com/channel/$it" } // Return channel URL if ID found
            YouTubeResolver.extractPlaylistId(mediaId)?.let { return "https://www.youtube.com/playlist?list=$it" } // Return playlist URL if ID found
        }

        val youtubeKeys = listOf(
            "youtube_url", "video_url", "source_url", "media_url", "content_url",
            "yt_url", "youtube_video_url", "youtube_watch_url",
        ) // Custom YouTube URL keys
        for (key in youtubeKeys) {
            fromRaw(safeGetString(metadata, key))?.let { return it } // Return first valid YouTube URL from custom keys
        }
        return null // No direct YouTube URL found
    }

    /**
     * Resolves the credited artist's own YouTube channel (canonical direct link + avatar).
     * Returns null when the artist name is unusable or the lookup fails, so callers can keep
     * their existing uploader-channel fallback. Cancellation always propagates.
     */
    private suspend fun resolveArtistChannel(artist: String): YouTubeResolver.ArtistChannel? {
        val candidates = artistLookupCandidates(artist)
        if (candidates.isEmpty()) return null
        // Best practice: try the exact credit first, then progressively cleaner variants.
        // Session artist strings often carry decoration (leading/trailing dashes such as
        // "-sumica-澄花", or "A / B" collaboration suffixes) that suppress exact-match channel
        // lookups. A broader retry lets the credited artist's real channel be found instead of
        // falling through to a generic host-wide icon. lookupArtistChannel negative-caches each
        // failed name, so retrying a handful of variants is cheap.
        for (name in candidates) {
            val channel = try {
                YouTubeResolver.lookupArtistChannel(name, client)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (channel != null) return channel
        }
        return null
    }

    /**
     * Builds progressively broader artist-name candidates for channel lookup, preserving the
     * exact credit first. Splits collaboration credits ("澄花 / ぷろぶる") and strips decorative
     * leading/trailing dashes ("-sumica-澄花" -> "sumica-澄花" -> "澄花").
     */
    private fun artistLookupCandidates(artist: String): List<String> {
        val trimmed = artist.trim()
        if (trimmed.isEmpty() || trimmed.equals("unknown", ignoreCase = true)) return emptyList()
        val result = LinkedHashSet<String>()
        result.add(trimmed)

        // Collaboration credit: keep each named artist, primary first.
        val separator = ARTIST_SEPARATORS.firstOrNull { trimmed.contains(it, ignoreCase = true) }
        if (separator != null) {
            trimmed.split(separator).map { it.trim() }.filter { it.isNotEmpty() }.forEach(result::add)
        }

        // Decorative dashes/brackets around a handle: strip edges, then split inner tokens.
        val unadorned = trimmed.trim('-', ' ', '　', '[', ']', '(', ')')
        if (unadorned.isNotEmpty() && unadorned != trimmed) result.add(unadorned)
        unadorned.split(Regex("[\\s/／、,;\\-]+")).map { it.trim() }.filter { it.length >= 2 }
            .forEach(result::add)

        return result.toList()
    }

    /**
     * Resolves a host domain from the Android package name when metadata carries no URL.
     * Used to guarantee a channel/service icon for every supported media host.
     */
    private fun hostFromPackage(packageName: String?): String? {
        val service = MediaServiceResolver.service(packageName) ?: return null
        val candidate = service.channelUrl ?: service.artistUrlTemplate ?: service.mediaUrlTemplate ?: return null
        return parseSafeUri(candidate)?.host?.lowercase()?.removePrefix("www.")
            ?.takeIf { it.isNotEmpty() }
    }

    /** Deterministic direct icon URL for a media host, used as the last-resort channel icon. */
    private fun serviceIconUrl(host: String): String? {
        val cleanHost = host.trim().lowercase().removePrefix("www.").takeIf { it.isNotEmpty() } ?: return null
        return "https://www.google.com/s2/favicons?domain=$cleanHost&sz=128"
    }

    /** True when [url] points at an artist/creator/channel profile rather than a track page. */
    private fun looksLikeArtistProfileUrl(url: String): Boolean {
        val decoded = decodeUrlIfNeeded(url.trim())
        val lower = decoded.lowercase()
        if (lower.contains("/@")) return true
        val path = parseSafeUri(decoded)?.path?.lowercase() ?: return false
        return PROFILE_PATH_MARKERS.any { marker ->
            path.contains("/$marker/") || path.endsWith("/$marker")
        }
    }

    suspend fun getArtistUrl(metadata: MediaMetadata, packageName: String?): String? {
        val artist = getArtistOrAuthor(metadata) // Artist or author is required to resolve an artist URL
        if (artist.isNullOrEmpty()) return null // Return null when no artist/author is present

        val artists = getAllArtists(metadata) // Parsed list of artists
        val rawArtistString = safeGetString(metadata, MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_AUTHOR)?.takeIf { it.isNotBlank() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_ALBUM_ARTIST) // Raw artist string for collaboration check
        val collaborators = parseCollaboratingArtists(rawArtistString) // Split collaborating artist names
        val isMultiArtist = artists.size > 1 || collaborators.size > 1 // True when multiple artists are credited
        val pkg = packageName?.lowercase().orEmpty() // Lowercase package name for service matching

        val rawSourceUrl = safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isNotBlank() && it.isUsableDirectUrl() }
            ?: scanAllMetadataForUrl(metadata) // Resolve raw source URL from metadata
        val sourceUrl = if (rawSourceUrl?.contains("on.soundcloud.com", ignoreCase = true) == true) {
            expandShortUrlIfNeeded(rawSourceUrl) ?: rawSourceUrl // Expand SoundCloud short URL before parsing creator slug
        } else {
            rawSourceUrl // Use source URL directly
        }

        val parsedArtistUrl = when {
            "soundcloud" in pkg || sourceUrl?.contains("soundcloud.com", ignoreCase = true) == true -> {
                val directCreatorUrl = extractPathSegmentUrl(
                    sourceUrl = sourceUrl,
                    hostMarker = "soundcloud.com",
                    segmentIndex = 0,
                    prefix = "https://soundcloud.com/",
                ) // Extract creator slug directly from SoundCloud URL
                directCreatorUrl ?: lookupSoundCloudTrackUrlByMetadata(metadata)?.let { foundTrackUrl ->
                    extractPathSegmentUrl(
                        sourceUrl = foundTrackUrl,
                        hostMarker = "soundcloud.com",
                        segmentIndex = 0,
                        prefix = "https://soundcloud.com/",
                    ) // Fallback to creator slug from searched SoundCloud track URL
                }
            }

            "spotify" in pkg || sourceUrl?.contains("spotify.com", ignoreCase = true) == true ->
                spotifyArtistUrl(sourceUrl) // Extract Spotify artist/resource URL

            "bandcamp" in pkg || sourceUrl?.contains("bandcamp.com", ignoreCase = true) == true ->
                bandcampArtistUrl(sourceUrl) // Extract Bandcamp artist subdomain URL

            MediaServiceResolver.isYouTube(packageName) ||
                    "youtube" in pkg || "ymusic" in pkg || "simpmusic" in pkg ||
                    "vimusic" in pkg || "innertune" in pkg ||
                    (sourceUrl != null && YouTubeResolver.isYoutubeFamilyUrl(sourceUrl)) ->
                youtubeArtistUrl(sourceUrl) // Extract YouTube channel URL

            "spotube" in pkg -> if (sourceUrl?.contains("spotify.com", ignoreCase = true) == true) {
                spotifyArtistUrl(sourceUrl) // Use Spotify URL when Spotube source is Spotify
            } else {
                youtubeArtistUrl(sourceUrl) // Fallback to YouTube channel URL for Spotube
            }

            "deezer" in pkg || sourceUrl?.contains("deezer.com", ignoreCase = true) == true ->
                extractSlugAfterKey(sourceUrl, "deezer.com", "artist", "https://www.deezer.com/artist/") // Extract Deezer artist URL

            "apple" in pkg || sourceUrl?.contains("music.apple.com", ignoreCase = true) == true ->
                appleMusicArtistUrl(sourceUrl) // Extract Apple Music artist URL

            "streetvoice" in pkg || sourceUrl?.contains("streetvoice.com", ignoreCase = true) == true ->
                streetVoiceArtistUrl(sourceUrl) // Extract StreetVoice creator URL
                    ?: streetVoiceChannelFromArtwork(metadata)?.let { channel ->
                        "https://streetvoice.com/$channel" // Cover-art path names the real uploader
                    }
                    ?: lookupStreetVoiceTrackUrlByMetadata(metadata)?.let { foundTrackUrl ->
                        streetVoiceArtistUrl(foundTrackUrl) // Fallback to creator slug from searched track URL
                    } // Search-page SOURCE_URL has no creator slug; use the resolved track URL

            "tidal" in pkg || sourceUrl?.contains("tidal.com", ignoreCase = true) == true ->
                extractSlugAfterKey(sourceUrl, "tidal.com", "artist", "https://tidal.com/artist/") // Extract Tidal artist URL

            else -> extractGenericHostProfileUrl(sourceUrl) // Generic profile fallback for other media hosts
        }
        // Hosts with a dedicated creator-profile URL shape already produced a genuine artist page.
        val dedicatedProfileHost = "soundcloud" in pkg || sourceUrl?.contains("soundcloud.com", ignoreCase = true) == true ||
            "streetvoice" in pkg || sourceUrl?.contains("streetvoice.com", ignoreCase = true) == true ||
            "bandcamp" in pkg || sourceUrl?.contains("bandcamp.com", ignoreCase = true) == true
        val parsedIsGenuineProfile = parsedArtistUrl != null &&
            parsedArtistUrl.isUsableDirectUrl() &&
            (dedicatedProfileHost || looksLikeArtistProfileUrl(parsedArtistUrl))
        if (parsedIsGenuineProfile) return parsedArtistUrl

        // Prefer the credited artist's own YouTube channel — a canonical direct link, never a
        // search URL — so the channel icon and its click target stay aligned for every host
        // (including hosts whose own URL is only a track/section page).
        if (!isMultiArtist) {
            resolveArtistChannel(artist)?.channelUrl?.takeIf { it.isUsableDirectUrl() }?.let { return it }
        }
        // All hosts: when source/search URLs expose no artist page, the artwork CDN
        // path often embeds the real uploader slug. This avoids the wrong-artist link
        // and mismatched small icon that weak search matches can produce.
        artistProfileUrlFromArtwork(metadata, packageName, artist)?.let { return it }
        if (parsedArtistUrl != null && parsedArtistUrl.isUsableDirectUrl()) return parsedArtistUrl // Return valid artist URL

        if ((MediaServiceResolver.isYouTube(packageName) && !isMultiArtist) || MediaServiceResolver.isBrowser(packageName)) {
            val video = resolveYouTubeVideo(metadata, preferYouTubeMusic = prefersYouTubeMusic(packageName)) // Resolve YouTube video for artist/channel fallback
            if (video != null && !video.isTopicChannel && video.channelUrl.isNotBlank() && video.channelUrl.isUsableDirectUrl()) {
                return video.channelUrl // Return channel URL from resolved YouTube video
            }
        }

        return null // No artist URL resolved
    }

    private fun extractGenericHostProfileUrl(sourceUrl: String?): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null // Decode source URL
        if (!url.isUsableDirectUrl()) return null // Reject unusable URLs
        val uri = parseSafeUri(url) ?: return null // Parse URI
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return null // Normalize host
        val matchesHost = MEDIA_HOSTS.any { allowed ->
            val clean = allowed.removePrefix("www.") // Normalize allowed host
            host == clean || host.endsWith(".$clean") // Match host or subdomain
        }
        if (!matchesHost) return null // Require supported media host
        val segments = pathSegments(uri) // Extract path segments
        if (segments.isEmpty() || segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS }) return null // Reject empty or non-media paths
        val first = segments.first() // First path segment
        if (first.lowercase() in NON_PROFILE_SECTION_SLUGS) return null // Reject non-profile section slugs
        return "https://$host/$first" // Return generic profile URL
    }

    private fun parseCollaboratingArtists(rawArtistString: String?): List<String> {
        if (rawArtistString.isNullOrBlank()) return emptyList() // Return empty list for blank input
        return splitArtists(rawArtistString) // Split artist string using configured separators
    }

    private fun youtubeArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl?.let { YouTubeResolver.unwrapYmusicUrl(decodeUrlIfNeeded(it)) } ?: return null // Decode and unwrap YMusic URL
        if (!YouTubeResolver.isYoutubeFamilyUrl(url) || !url.isUsableDirectUrl()) return null // Require usable YouTube family URL
        return YouTubeResolver.extractChannelUrl(url)?.takeIf { it.isUsableDirectUrl() } // Extract channel URL if present
    }

    private fun spotifyArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null // Decode source URL
        if (!url.contains("spotify.com") || !url.isUsableDirectUrl()) return null // Require usable Spotify URL
        val segments = pathSegments(parseSafeUri(url) ?: return null) // Extract path segments
        val typeIndex = segments.indexOfFirst { it in listOf("artist", "album", "playlist") } // Locate resource type segment
        return if (typeIndex != -1 && segments.size > typeIndex + 1) {
            "https://open.spotify.com/${segments[typeIndex]}/${segments[typeIndex + 1]}" // Build canonical Spotify resource URL
        } else {
            null // Missing resource ID
        }
    }

    private fun bandcampArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null // Decode source URL
        if (!url.contains("bandcamp.com") || !url.isUsableDirectUrl()) return null // Require usable Bandcamp URL
        val host = parseSafeUri(url)?.host?.lowercase() ?: return null // Extract lowercase host
        return if (host.endsWith(".bandcamp.com") && host != "bandcamp.com") "https://$host" else null // Return artist subdomain root
    }

    private fun appleMusicArtistUrl(sourceUrl: String?): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null // Decode source URL
        if (!url.contains("music.apple.com") || !url.isUsableDirectUrl()) return null // Require usable Apple Music URL
        val segments = pathSegments(parseSafeUri(url) ?: return null) // Extract path segments
        val artistIndex = segments.indexOf("artist") // Locate /artist/ segment
        if (artistIndex != -1 && segments.size > artistIndex + 1) {
            val storefront = if (artistIndex >= 1) segments[0] else "us" // Storefront code or default "us"
            val primary = segments[artistIndex + 1] // Primary artist slug/ID
            val maybeId = segments.getOrNull(artistIndex + 2)?.takeIf { it.all(Char::isDigit) } // Optional numeric ID
            val artistPath = if (maybeId != null) "$primary/$maybeId" else primary // Build artist path
            return "https://music.apple.com/$storefront/artist/$artistPath" // Return canonical Apple Music artist URL
        }
        return null // No artist segment found
    }

    private fun streetVoiceArtistUrl(sourceUrl: String?): String? {
        val channelId = extractStreetVoiceChannelId(sourceUrl) ?: return null // Extract StreetVoice channel slug
        return "https://streetvoice.com/$channelId" // Return canonical StreetVoice creator URL
    }

    private fun extractPathSegmentUrl(
        sourceUrl: String?,
        hostMarker: String,
        segmentIndex: Int,
        prefix: String,
    ): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null // Decode source URL
        if (!url.contains(hostMarker, ignoreCase = true) || !url.isUsableDirectUrl()) return null // Require matching host and usable URL
        val segments = pathSegments(parseSafeUri(url) ?: return null) // Extract path segments
        if (segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS || it.equals("search", ignoreCase = true) }) {
            return null // Reject search or non-media subpages
        }
        return segments.getOrNull(segmentIndex)
            ?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
            ?.let { "$prefix$it" } // Build prefixed URL from target segment
    }

    private fun extractSlugAfterKey(
        sourceUrl: String?,
        hostMarker: String,
        keySegment: String,
        prefix: String,
    ): String? {
        val url = sourceUrl?.let(::decodeUrlIfNeeded) ?: return null // Decode source URL
        if (!url.contains(hostMarker, ignoreCase = true) || !url.isUsableDirectUrl()) return null // Require matching host and usable URL
        val segments = pathSegments(parseSafeUri(url) ?: return null) // Extract path segments
        if (segments.any { it.lowercase() in NON_MEDIA_SUBPAGE_SLUGS || it.equals("search", ignoreCase = true) }) {
            return null // Reject search or non-media subpages
        }
        val idx = segments.indexOf(keySegment) // Find key segment index
        return if (idx != -1 && segments.size > idx + 1) "$prefix${segments[idx + 1]}" else null // Return prefixed slug after key
    }

    private fun decodeUrlIfNeeded(value: String): String {
        if (!value.contains('%')) return value // Skip decoding if no percent-encoded sequences exist
        return try {
            URLDecoder.decode(value, StandardCharsets.UTF_8.name()) // Decode UTF-8 percent-encoded string
        } catch (_: Exception) {
            value // Return original value if decoding fails
        }
    }

    private fun pathSegments(uri: URI): List<String> =
        (uri.path ?: "").split("/").filter { it.isNotEmpty() } // Split URI path into non-empty segments

    private fun isSingleNonProfileSection(segments: List<String>): Boolean =
        segments.size == 1 && segments.first().lowercase() in NON_PROFILE_SECTION_SLUGS // True when path is a single non-profile section slug

    private fun String?.isValidMediaUrl(): Boolean {
        if (this.isNullOrBlank()) return false // Reject null or blank strings
        val lower = lowercase() // Lowercase copy for scheme check
        return lower.startsWith("http://") || lower.startsWith("https://") // Allow HTTP and HTTPS URLs
    }

    private fun String.isUsableDirectUrl(): Boolean =
        isValidMediaUrl() && !isSearchUrl() && !isNonMediaStaticPageUrl() // Exclude search and static informational URLs

    /**
     * Guards the coarse "first HTTP(S) URL in metadata" artwork heuristic: YouTube/Google
     * image CDNs, common art hosts, or explicit image path/query markers are accepted,
     * while track/channel page URLs (e.g. `https://youtu.be/<id>`) are rejected because
     * Discord renders them as a broken '?' large-image placeholder.
     */
    private fun String.isLikelyImageUrl(): Boolean {
        val lower = lowercase()
        val host = runCatching { parseSafeUri(this)?.host?.lowercase()?.removePrefix("www.") }.getOrNull()
        val imageHosts = listOf(
            "ytimg.com", "ggpht.com", "googleusercontent.com", "sndcdn.com",
            "scdn.co", "mzstatic.com", "coverartarchive.org", "fastly.net",
            "akamaized.net", "cloudfront.net", "imgur.com", "fbcdn.net",
        )
        if (host != null && imageHosts.any { host == it || host.endsWith(".$it") }) return true
        val path = substringBefore('?').substringBefore('#').lowercase()
        return listOf(".jpg", ".jpeg", ".png", ".webp", ".gif", "/artwork", "/cover", "/thumbnail")
            .any { path.contains(it) } ||
            lower.contains("image=") || lower.contains("artwork=") || lower.contains("cover=")
    }

    private fun String.matchesAnyMediaHost(): Boolean {
        val uri = parseSafeUri(decodeUrlIfNeeded(trim())) ?: return false // Decode and parse URI
        val host = uri.host?.lowercase()?.removePrefix("www.") ?: return false // Normalize host
        val fullTarget = "$host${uri.path.orEmpty()}" // Combined host + path for path-prefixed entries
        return MEDIA_HOSTS.any { allowed ->
            val clean = allowed.removePrefix("www.") // Normalize allowed host
            host == clean || host.endsWith(".$clean") || fullTarget.startsWith(clean) // Match host, subdomain, or target prefix
        }
    }

    private fun String.isNonMediaStaticPageUrl(): Boolean {
        val uri = parseSafeUri(decodeUrlIfNeeded(trim())) ?: return false // Decode and parse URI
        val segments = pathSegments(uri).map { it.lowercase() } // Lowercase path segments
        if (segments.isEmpty()) return false // Root path handled separately
        if (segments.singleOrNull() == "watch" &&
            uri.query?.contains(Regex("(^|&)v=")) == true
        ) {
            return false // Watch URLs with v= parameter are media URLs
        }
        return segments.any { it in NON_MEDIA_SUBPAGE_SLUGS } ||
                (segments.size == 1 && segments.first() in NON_PROFILE_SECTION_SLUGS) // Match static subpages or single non-profile section slugs
    }

    private fun String.isSearchUrl(): Boolean {
        val lower = lowercase() // Lowercase copy for query/path checks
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
                lower.contains("&search=") // Match common search routes and query parameters
    }

    private fun buildDirectSongUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null // Require artist/author
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim() ?: return null // Require title
        if (artist.isBlank() || title.isBlank()) return null // Reject blank artist or title

        val artistSlug = slugifyUrlSegment(artist).takeIf { it.isNotEmpty() } ?: return null // Slugify artist name
        val titleSlug = slugifyUrlSegment(title).takeIf { it.isNotEmpty() } ?: return null // Slugify track title

        val encodedArtist = URLEncoder.encode(artistSlug, StandardCharsets.UTF_8.name()) // Encode artist slug
        val encodedTitle = URLEncoder.encode(titleSlug, StandardCharsets.UTF_8.name()) // Encode title slug
        return "https://soundcloud.com/$encodedArtist/$encodedTitle" // Synthesize SoundCloud song URL
    }

    private fun slugifyUrlSegment(value: String): String {
        return value.lowercase()
            .replace(Regex("[\\s_]+"), "-") // Replace whitespace and underscores with hyphens
            .replace(Regex("[^a-z0-9\\-]"), "") // Strip characters outside ASCII alphanumeric and hyphen
            .replace(Regex("-{2,}"), "-") // Collapse consecutive hyphens
            .replace(Regex("^-|-$"), "") // Trim leading and trailing hyphens
    }

    private fun buildStreetVoiceSongUrl(metadata: MediaMetadata): String? {
        // StreetVoice song URLs use platform-assigned IDs or slugs rather than
        // deterministically slugified titles, so never synthesize a guessed song URL.
        return null
    }
}