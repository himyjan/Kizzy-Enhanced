package com.himyjan.kizzy.data.get_current_data.media

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.media.MediaMetadata
import com.himyjan.kizzy.data.rpc.MediaServiceResolver
import com.himyjan.kizzy.data.rpc.NotificationCoverArtStore
import com.himyjan.kizzy.data.rpc.YouTubeChannelAvatarLookup
import com.himyjan.kizzy.data.rpc.YouTubeChannelAvatarResolver
import com.himyjan.kizzy.data.rpc.YouTubeResolver
import com.himyjan.kizzy.data.utils.toMaxResolutionUrl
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Resolves media metadata, direct cover/avatar URLs, artist credits, and canonical
 * direct media/artist/album/playlist URLs without uploading image bytes.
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

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        val clearAll = level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
            level == ComponentCallbacks2.TRIM_MEMORY_BACKGROUND

        if (clearAll) {
            streetVoiceAvatarCache.clear()
            soundCloudAvatarCache.clear()
            spotifyAvatarCache.clear()
            youtubeChannelAvatarCache.clear()
            channelIconCache.clear()
            shortUrlRedirectCache.clear()
            soundCloudSearchTrackCache.clear()
            streetVoiceSearchTrackCache.clear()
            streetVoiceSearchAvatarCache.clear()
            searchAvatarCache.clear()
            providerArtworkCache.clear()
        } else {
            val now = System.currentTimeMillis()
            evictExpired(streetVoiceAvatarCache, now, AVATAR_CACHE_TTL_MS)
            evictExpired(soundCloudAvatarCache, now, AVATAR_CACHE_TTL_MS)
            evictExpired(spotifyAvatarCache, now, AVATAR_CACHE_TTL_MS)
            evictExpired(youtubeChannelAvatarCache, now, AVATAR_CACHE_TTL_MS)
            evictExpired(channelIconCache, now, AVATAR_CACHE_TTL_MS)
            evictExpired(shortUrlRedirectCache, now, SHORT_LINK_CACHE_TTL_MS)
            evictExpired(soundCloudSearchTrackCache, now, TRACK_LOOKUP_CACHE_TTL_MS)
            evictExpired(streetVoiceSearchTrackCache, now, TRACK_LOOKUP_CACHE_TTL_MS)
            evictExpired(streetVoiceSearchAvatarCache, now, AVATAR_CACHE_TTL_MS)
            evictExpired(searchAvatarCache, now, AVATAR_CACHE_TTL_MS)
            evictExpired(providerArtworkCache, now, TRACK_LOOKUP_CACHE_TTL_MS)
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
        // A failed web/avatar search is cached this long before retrying. Web searches
        // (DuckDuckGo) are slow and rate-limited; 15s caused a fresh request on nearly
        // every presence tick for an unchanged song with no available avatar. 2 min keeps
        // retries possible while eliminating the per-tick network churn.
        private const val AVATAR_NEGATIVE_CACHE_TTL_MS = 2L * 60L * 1_000L
        private const val SHORT_LINK_CACHE_TTL_MS = 30L * 60L * 1_000L
        private const val TRACK_LOOKUP_CACHE_TTL_MS = 30L * 60L * 1_000L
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

        private val NON_PROFILE_SECTION_SLUGS = setOf(
            "tracks", "sets", "search", "discover", "sessions",
            "music", "discovery", "activity", "songs", "playlists", "albums",
            "you", "stream", "upload", "settings", "messages", "notifications", "pro",
            "pages", "terms", "terms-of-use", "privacy", "cookies", "imprint",
            "legal", "help", "support", "about", "jobs", "press", "creators",
            "artists", "labels", "developers", "community", "charts", "popular",
            "genres", "account", "login", "signup", "download", "apps", "feed",
            "video", "watch", "ranking", "tag",
            "images", "image", "sc-icons", "assets", "static", "css", "js", "dist",
            "media", "icon", "icons", "img", "pics", "photos", "graphics", "artwork",
            "avatars", "banners", "logos", "fonts", "mobile", "mobile-apps", "desktop",
            "api", "widget", "player", "embed",
            // Bot-challenge / block pages are not profiles. Without these, a DataDome
            // challenge body was parsed as a SoundCloud URL (`docs.datadome.co`).
            "docs", "datadome", "datadome.co", "captcha", "challenge", "blocked",
        )

        private val NON_MEDIA_SUBPAGE_SLUGS = setOf(
            "privacy", "terms", "terms-of-use", "cookies", "imprint",
            "legal", "help", "support", "about", "jobs", "press", "contact",
            "policy", "policies", "faq", "status", "download", "apps",
            "images", "image", "sc-icons", "assets", "static", "css", "js", "dist",
            "media", "icon", "icons", "img", "pics", "photos", "graphics", "artwork",
            "avatars", "banners", "logos", "fonts", "mobile", "mobile-apps", "desktop",
            "api", "widget", "player", "embed",
            "docs", "datadome", "datadome.co", "captcha", "challenge", "blocked",
        )

        private val ARTIST_SEPARATORS = listOf(
            " ft. ", " feat. ", " featuring ", " x ", " × ", " vs. ", " / ", "／", " & ", "、", ", ", "; ",
        )

        private val MEDIA_HOSTS = listOf(
            "music.apple.com", "itunes.apple.com", "open.spotify.com", "play.spotify.com",
            "youtube.com", "youtu.be", "ymusicapp.com",
            "music.youtube.com", "deezer.com", "soundcloud.com", "on.soundcloud.com",
            "music.amazon.com", "music.amazon.co.jp", "amazon.com/music",
            "tidal.com", "bandcamp.com", "qobuz.com", "play.qobuz.com",
            "nicovideo.jp", "sp.nicovideo.jp", "bilibili.com", "m.bilibili.com",
            "twitch.tv", "netflix.com", "disneyplus.com",
            "music.163.com", "y.qq.com", "streetvoice.com",
            "kkbox.com", "music.line.me", "music-tw.line.me", "joox.com",
            "bugs.co.kr", "melon.com", "genie.co.kr", "flo-music.co.kr",
            "vibe.naver.com", "archive.org",
        )

        private val SKIP_HOSTS = listOf(
            "blob:", "data:", "googlevideo.com", "mzstatic.com", "googleusercontent.com",
            "ytimg.com", "ggpht.com", "akamaized.net", "hdslb.com",
        )

        private val AVATAR_URL_MARKERS = listOf(
            "yt3.ggpht.com", "yt3.googleusercontent.com", "ggpht.com/",
            "sndcdn.com/avatars", "profile_images", "avatar", "/profiles/",
            "akstatic.streetvoice.com/profile_images", "cdn-icons", "user.jpg",
            // Spotify serves artist/user images from i.scdn.co/image/<hash>.
            "i.scdn.co/image", "scdn.co/image",
        )

        /** Matches Spotify's image CDN URLs (artist/user avatars) in HTML or embedded JSON. */
        private val SPOTIFY_IMAGE_URL_REGEX =
            Regex("""https?:\\?/\\?/(?:i|d)\.scdn\.co/image/[A-Za-z0-9_-]+""", RegexOption.IGNORE_CASE)

        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/124.0.0.0 Safari/537.36"

        /** Minimum similarity score for an HTML-harvested URL to be accepted. */
        private const val MIN_HARVEST_SIMILARITY_SCORE = 2
    }

    private val streetVoiceAvatarCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val soundCloudAvatarCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val spotifyAvatarCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val youtubeChannelAvatarCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val channelIconCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val shortUrlRedirectCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val soundCloudSearchTrackCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val streetVoiceSearchTrackCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val streetVoiceSearchAvatarCache = ConcurrentHashMap<String, CachedStringEntry>()
    private val searchAvatarCache = ConcurrentHashMap<String, CachedStringEntry>()

    private val soundCloudSearchInFlight = ConcurrentHashMap<String, Deferred<String?>>()
    private val streetVoiceSearchInFlight = ConcurrentHashMap<String, Deferred<String?>>()
    private val streetVoiceSearchAvatarInFlight = ConcurrentHashMap<String, Deferred<String?>>()
    private val searchAvatarInFlight = ConcurrentHashMap<String, Deferred<String?>>()
    private val soundCloudAvatarInFlight = ConcurrentHashMap<String, Deferred<String?>>()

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
            map.remove(key, entry)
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
            while (map.size >= MAX_CACHE_ENTRIES) {
                val oldestKey = map.entries.minByOrNull { it.value.timestamp }?.key ?: break
                map.remove(oldestKey)
            }
        }
        map[key] = CachedStringEntry(value, now)
    }

    /**
     * True when the response is a bot-challenge/block page rather than real provider
     * HTML. Parsing these pages produced bogus track URLs (`soundcloud.com/docs.datadome.co`)
     * and an endless 404 refetch loop on every presence tick.
     */
    private fun String.isProviderBlockPage(): Boolean {
        val lower = lowercase()
        return lower.contains("datadome") ||
            lower.contains("captcha-delivery") ||
            lower.contains("cf-chl-") ||
            lower.contains("just a moment") ||
            lower.contains("access denied") ||
            lower.contains("request blocked")
    }

    /** Distinguishes a cached result from a cached failure — [cacheGet] returns null for both. */
    private fun hasSuccessfulCacheEntry(
        map: ConcurrentHashMap<String, CachedStringEntry>,
        key: String,
    ): Boolean {
        val entry = map[key] ?: return false
        if (System.currentTimeMillis() - entry.timestamp > AVATAR_CACHE_TTL_MS) {
            map.remove(key, entry)
            return false
        }
        return !entry.value.isNullOrBlank()
    }

    private fun hasNegativeCacheEntry(
        map: ConcurrentHashMap<String, CachedStringEntry>,
        key: String,
    ): Boolean {
        val entry = map[key] ?: return false
        if (System.currentTimeMillis() - entry.timestamp > AVATAR_CACHE_TTL_MS) {
            map.remove(key, entry)
            return false
        }
        return entry.value.isNullOrBlank()
    }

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
            // A cancelled caller (debounce job restart, service shutdown) must NOT cancel
            // the shared Deferred: the built-in and cloned RPC instances await the same
            // lookup. Completing with null lets every waiter finish cleanly; cache the
            // negative result so the next tick does not re-issue the HTTP request.
            cache[key] = CachedStringEntry(null, System.currentTimeMillis())
            deferred.complete(null)
            throw e
        } catch (_: Exception) {
            cache[key] = CachedStringEntry(null, System.currentTimeMillis())
            deferred.complete(null)
            return null
        } finally {
            inFlight.remove(key, deferred)
        }
    }

    /** Delegates safely to [MediaMetadataReader.safeText] so non-string keys never throw. */
    private fun safeGetString(metadata: MediaMetadata, key: String): String? =
        MediaMetadataReader.safeText(metadata, key)

    private fun safeTextKeys(metadata: MediaMetadata): List<String> = try {
        metadata.keySet().filterNot(MediaMetadataReader::isLikelyNumericKey)
    } catch (_: Exception) {
        emptyList()
    }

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

    /**
     * Returns the best usable local cover-art bitmap for the current track, checking
     * (1) the notification/session art store captured from the active media notification
     * and (2) MediaMetadata bitmaps (ALBUM_ART / ART). Both sources are preferred over
     * remote search because local art matches the exact release being played.
     *
     * Bitmaps that are recycled or smaller than [minSizePx] are ignored (they are
     * usually app badges / tiny status icons rather than real cover art).
     */
    fun getLocalCoverArt(
        metadata: MediaMetadata,
        packageName: String?,
        title: String?,
        artist: String?,
        minSizePx: Int = NotificationCoverArtStore.MIN_COVER_ART_SIZE_PX,
    ): Bitmap? {
        val fromNotification = if (!packageName.isNullOrBlank() && !title.isNullOrBlank()) {
            NotificationCoverArtStore.get(packageName, title, artist)
        } else {
            null
        }
        val fromMetadata = getCoverArt(metadata)
        // Apply the same placeholder filter to both sources so a flat "?" / launcher icon
        // never becomes the presence's large image; that must fall back to remote search.
        return listOfNotNull(fromNotification, fromMetadata)
            .firstOrNull { bitmap ->
                !bitmap.isRecycled &&
                    bitmap.width >= minSizePx &&
                    bitmap.height >= minSizePx &&
                    NotificationCoverArtStore.isUsableCoverArt(bitmap)
            }
    }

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
     * Returns a direct `http(s)://` cover URL from metadata or a known YouTube video ID.
     */
    fun getCoverArtUrl(
        metadata: MediaMetadata,
        packageName: String?,
        resolvedVideoId: String? = null,
    ): String? {
        val artworkUri = getArtworkUri(metadata)
        if (artworkUri?.isUsableDirectUrl() == true) {
            return artworkUri
        }

        findPublicArtworkUrlInMetadata(metadata)?.let { return it }

        if (MediaServiceResolver.isYouTube(packageName)) {
            val videoId = resolvedVideoId?.takeIf(YouTubeResolver::isValidVideoId)
                ?: findVideoIdInMetadata(metadata)
            if (videoId != null) {
                return "https://i.ytimg.com/vi/$videoId/maxresdefault.jpg"
            }
        }
        return null
    }

    private fun findPublicArtworkUrlInMetadata(metadata: MediaMetadata): String? {
        val values = safeTextKeys(metadata).mapNotNull { key ->
            safeGetString(metadata, key)
                ?.replace("\\/", "/")
                ?.replace("&amp;", "&")
                ?.trim()
                ?.takeIf { it.length <= 2048 }
        }

        return values.asSequence()
            .filter { url ->
                (url.startsWith("http://", ignoreCase = true) ||
                    url.startsWith("https://", ignoreCase = true)) &&
                    url.isUsableDirectUrl()
            }
            .firstOrNull()
    }

    suspend fun harvestProviderArtworkUrl(
        metadata: MediaMetadata,
        packageName: String?,
        mediaUrl: String? = null,
    ): String? {
        // For SoundCloud, construct the profile URL from any SoundCloud URL found in metadata,
        // then fetch the profile page HTML to extract the artist avatar as cover art.
        if (MediaServiceResolver.isSoundCloud(packageName)) {
            // Try to get a track URL from MediaMetadata first, but also accept the
            // already-resolved mediaUrl passed from MediaSessionPayloadBuilder.
            val soundCloudUrl = scanAllMetadataForUrl(metadata)
                ?.takeIf { it.contains("soundcloud.com", ignoreCase = true) && it.isUsableDirectUrl() }
                ?: firstMetadataUrl(metadata, extraValues = emptyList())
                ?.takeIf { it.contains("soundcloud.com", ignoreCase = true) && it.isUsableDirectUrl() }
                ?: getTrackUrl(metadata, packageName)
                ?.takeIf { it.contains("soundcloud.com", ignoreCase = true) && it.isUsableDirectUrl() }
                ?: mediaUrl
                ?.takeIf { it.contains("soundcloud.com", ignoreCase = true) && it.isUsableDirectUrl() }

            // Prefer a track URL directly from metadata (e.g. soundcloud.com/artist/track-name)
            // over building a profile URL — track pages embed the actual track artwork, not
            // just the artist avatar.
            val trackUrl = soundCloudUrl?.takeIf { it.lowercase().contains("/track/") || soundCloudUrl.split("/").size > 3 }

            val cacheKey = (soundCloudUrl ?: "").lowercase()
            if (cacheKey.isNotBlank()) {
                if (hasSuccessfulCacheEntry(providerArtworkCache, cacheKey)) {
                    return cacheGet(providerArtworkCache, cacheKey)
                }
                if (hasNegativeCacheEntry(providerArtworkCache, cacheKey)) return null
            }

            // Fetch track page directly when we have a track URL — it embeds the track artwork.
            if (trackUrl != null) {
                val result = withContext(NonCancellable) {
                    runCatching {
                        extractArtworkFromSoundCloudTrackPage(trackUrl, cacheKey)
                    }.getOrNull()
                }
                if (result != null) return result
                cachePut(providerArtworkCache, cacheKey, null, TRACK_LOOKUP_NEGATIVE_TTL_MS)
                return null
            }

            // No usable SoundCloud URL — cache the miss so we don't re-scan metadata
            // every presence tick.
            cachePut(providerArtworkCache, cacheKey, null, TRACK_LOOKUP_NEGATIVE_TTL_MS)
            return null
        }

        val canonicalProfileUrl = extractCanonicalProfileUrlFromMetadata(metadata, emptyList())
            ?.takeIf { it.isUsableDirectUrl() }

        val sourceUrl = firstMetadataUrl(metadata, extraValues = emptyList())
            ?.takeIf {
                it.isUsableDirectUrl() &&
                    !it.contains("/search", ignoreCase = true) &&
                    it.matchesAnyMediaHost()
            }
            ?: canonicalProfileUrl
            ?: return null

        // For SoundCloud and similar providers, use the canonical profile URL
        // to fetch the HTML page so we can extract the channel/artist avatar.
        val fetchUrl = canonicalProfileUrl?.takeIf { it != sourceUrl } ?: sourceUrl

        val cacheKey = fetchUrl.lowercase()
        if (hasSuccessfulCacheEntry(providerArtworkCache, cacheKey)) {
            return cacheGet(providerArtworkCache, cacheKey)
        }
        if (hasNegativeCacheEntry(providerArtworkCache, cacheKey)) return null
        val response = runCatching {
            client.get(fetchUrl) {
                headers.append("User-Agent", DESKTOP_USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9")
            }
        }.getOrNull() ?: return null
        if (response.status.value !in 200..299) {
            cachePut(providerArtworkCache, cacheKey, null, TRACK_LOOKUP_NEGATIVE_TTL_MS)
            return null
        }
        val html = response.bodyAsText()
        if (html.isProviderBlockPage()) {
            cachePut(providerArtworkCache, cacheKey, null, TRACK_LOOKUP_NEGATIVE_TTL_MS)
            return null
        }

        return extractChannelIconUrlFromHtml(html, fetchUrl)
            ?.takeIf { it.startsWith("https://", ignoreCase = true) }
            ?.also { cached -> cachePut(providerArtworkCache, cacheKey, cached) }
            ?: run {
                cachePut(providerArtworkCache, cacheKey, null, TRACK_LOOKUP_NEGATIVE_TTL_MS)
                null
            }
    }

    /**
     * When a SoundCloud profile page 404s, fetch the actual track page URL resolved
     * from search metadata and extract artwork (avatar or track artwork) from it.
     */
    private suspend fun extractArtworkFromSoundCloudTrackPage(
        trackUrl: String,
        cacheKey: String,
    ): String? {
        val response = withContext(NonCancellable) {
            runCatching {
                client.get(trackUrl) {
                    headers.append("User-Agent", DESKTOP_USER_AGENT)
                    headers.append("Accept-Language", "en-US,en;q=0.9")
                }
            }.getOrNull()
        } ?: return null
        if (response.status.value !in 200..299) {
            cachePut(providerArtworkCache, cacheKey, null, TRACK_LOOKUP_NEGATIVE_TTL_MS)
            return null
        }
        val html = response.bodyAsText()
        if (html.isProviderBlockPage()) {
            cachePut(providerArtworkCache, cacheKey, null, TRACK_LOOKUP_NEGATIVE_TTL_MS)
            return null
        }
        return extractSoundCloudAvatarFromHtml(html)
            ?.takeIf { it.startsWith("https://", ignoreCase = true) }
            ?.also { cached -> cachePut(providerArtworkCache, cacheKey, cached) }
            ?: run {
                cachePut(providerArtworkCache, cacheKey, null, TRACK_LOOKUP_NEGATIVE_TTL_MS)
                null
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
        val safeMax = maxLength.coerceAtLeast(0)
        val artists = getAllArtists(metadata)
        return when {
            artists.isEmpty() -> ""
            artists.size == 1 -> artists[0].take(safeMax)
            else -> artists.joinToString(", ").take(safeMax)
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
        return safeTextKeys(metadata).firstNotNullOfOrNull { key ->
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

    private fun resolveAlbumUrl(url: String): String? {
        val trimmed = decodeUrlIfNeeded(url.trim())
        val lower = trimmed.lowercase()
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
            val response = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
                client.get("https://soundcloud.com/search/sounds") {
                    parameter("q", query)
                    headers.append("User-Agent", DESKTOP_USER_AGENT)
                    headers.append("Accept-Language", "en-US,en;q=0.9")
                }
            } ?: return@lookupTrackUrlWithCache null
            // Block/challenge responses are not search results. Parse them like real
            // HTML and they produce bogus URLs such as soundcloud.com/docs.datadome.co.
            if (response.status.value !in 200..299) return@lookupTrackUrlWithCache null
            val html = response.bodyAsText()
            if (html.isProviderBlockPage()) return@lookupTrackUrlWithCache null

            val expectedTokens = metadataSimilarityTokens(title, artist)
            val resolvedTrack = extractFirstSoundCloudTrackUrlFromHtml(html, expectedTokens)
            logger.d("SoundCloud", "Metadata lookup for '$query' -> ${resolvedTrack ?: "null"}")
            resolvedTrack
        }
    }

    /**
     * Harvests the best SoundCloud track URL from search HTML, scoring each candidate
     * against the playing metadata's artist/title tokens so an unrelated track is
     * rejected instead of silently used.
     */
    private fun extractFirstSoundCloudTrackUrlFromHtml(
        html: String,
        expectedTokens: Set<String> = emptySet(),
    ): String? {
        if (html.isProviderBlockPage()) return null
        val cleaned = html.replace("\\/", "/").replace("&amp;", "&")
        data class Candidate(val url: String, val score: Int)
        val candidates = (
            Regex("""https?://(?:m\.|www\.)?soundcloud\.com/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+""")
                .findAll(cleaned)
                .map { it.value } +
                Regex("""/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+""")
                    .findAll(cleaned)
                    .map { "https://soundcloud.com${it.value}" }
            )
            .map { decodeUrlIfNeeded(it).replace("://www.", "://").replace("://m.", "://") }
            .map { if (it.startsWith("http://")) "https://${it.removePrefix("http://")}" else it }
            .mapNotNull { candidate ->
                if (!candidate.isUsableDirectUrl()) return@mapNotNull null
                val uri = parseSafeUri(candidate) ?: return@mapNotNull null
                val segments = pathSegments(uri)
                if (segments.size < 2) return@mapNotNull null
                val creator = segments[0].lowercase()
                val trackSlug = segments[1].lowercase()
                if (creator.contains("sndcdn", ignoreCase = true)) return@mapNotNull null
                if (creator in NON_PROFILE_SECTION_SLUGS) return@mapNotNull null
                val ext = trackSlug.substringAfterLast('.', "")
                val staticAssetExtensions = setOf(
                    "png", "jpg", "jpeg", "gif", "svg", "css", "js", "ico", "webp", "woff", "woff2", "ttf",
                )
                if (ext.isNotEmpty() && ext in staticAssetExtensions) return@mapNotNull null
                if (trackSlug in NON_MEDIA_SUBPAGE_SLUGS ||
                    trackSlug in setOf("sets", "albums", "tracks", "likes", "reposts", "followers", "following")
                ) return@mapNotNull null
                val score = if (expectedTokens.isEmpty()) 1 else
                    scoreTextSimilarity("$creator $trackSlug", expectedTokens)
                if (score < MIN_HARVEST_SIMILARITY_SCORE) return@mapNotNull null
                Candidate("https://soundcloud.com/${segments[0]}/${segments[1]}", score)
            }
        return candidates.maxByOrNull { it.score }?.url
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

            val expectedTokens = metadataSimilarityTokens(title, artist)
            val resolvedTrack = extractFirstStreetVoiceTrackUrlFromHtml(html, expectedTokens)
            logger.d("StreetVoice", "Metadata lookup for '$query' -> ${resolvedTrack ?: "null"}")
            resolvedTrack
        }
    }

    private fun extractStreetVoiceAvatarFromSearchHtml(
        html: String,
        query: String,
    ): String? {
        val cleanedHtml = html.replace("\\/", "/").replace("&amp;", "&")
        val pattern = Regex(
            """<a\s+href="(/[A-Za-z0-9._-]+/)"[^>]*>\s*<img\s+src="([^"]+)"[^>]*alt="([^"]*)"""",
            RegexOption.IGNORE_CASE,
        )
        val tokens = query.lowercase()
            .split(Regex("[\\s,._-]+"))
            .filter { it.length > 1 }
            .toSet()
        if (tokens.isEmpty()) return null

        data class Candidate(val url: String, val score: Int)
        val candidates = pattern.findAll(cleanedHtml).mapNotNull { match ->
            val username = match.groupValues[1].trim('/').lowercase()
            val displayName = htmlUnescape(match.groupValues[3]).lowercase()
            val rawUrl = decodeUrlIfNeeded(match.groupValues[2]).trim()
            if (!rawUrl.contains("streetvoice.com/profile_images/", ignoreCase = true)) return@mapNotNull null
            if (!rawUrl.isUsableDirectUrl()) return@mapNotNull null
            val haystack = "$username $displayName"
            val score = tokens.sumOf { token ->
                when {
                    username == token || displayName == token -> 3
                    haystack.contains(token) -> 1
                    else -> 0
                }
            }
            if (score == 0) null else Candidate(rawUrl, score)
        }
        return candidates.maxByOrNull { it.score }?.url
    }

    private fun htmlUnescape(value: String): String = value
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")

    /**
     * Normalizes text for similarity comparison: lowercase, punctuation/separators to
     * spaces, collapse whitespace. Keeps CJK text intact (only separators are split).
     */
    private fun normalizeForSimilarity(value: String): String = value.lowercase()
        .replace(Regex("[\\p{Punct}_\\uFF0F\\uFF5C]+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    /** Builds comparison tokens from the playing metadata's title and artist. */
    private fun metadataSimilarityTokens(title: String?, artist: String?): Set<String> =
        listOfNotNull(title, artist)
            .flatMap { normalizeForSimilarity(it).split(" ") }
            .filter { it.length > 1 || it.any { c -> c.code > 127 } }
            .toSet()

    /**
     * Scores how well an HTML harvest candidate (URL path + its own anchor text) matches
     * the playing metadata's artist/title tokens. Returns 0 for a completely different
     * track, which callers must reject so a wrong video/song is never used.
     */
    private fun scoreTextSimilarity(candidateText: String, expectedTokens: Set<String>): Int {
        if (candidateText.isBlank() || expectedTokens.isEmpty()) return 0
        val normalized = normalizeForSimilarity(candidateText)
        val candidateTokens = normalized.split(" ")
            .filter { it.isNotBlank() && (it.length > 1 || it.any { c -> c.code > 127 }) }
            .toSet()
        if (candidateTokens.isEmpty()) return 0
        var score = 0
        for (token in expectedTokens) {
            when {
                token in candidateTokens -> score += 3
                candidateTokens.any { it.contains(token) || token.contains(it) } -> score += 2
                normalized.contains(token) -> score += 1
            }
        }
        return score
    }

    private suspend fun lookupStreetVoiceAvatarByQuery(query: String): String? {
        val key = query.lowercase()
        cacheGet(streetVoiceSearchAvatarCache, key, AVATAR_CACHE_TTL_MS)?.let { return it }
        val existing = streetVoiceSearchAvatarInFlight[key]
        if (existing != null) return existing.await()

        val deferred = CompletableDeferred<String?>()
        val raced = streetVoiceSearchAvatarInFlight.putIfAbsent(key, deferred)
        if (raced != null) return raced.await()

        try {
            val html = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
                client.get("https://streetvoice.com/search/") {
                    parameter("q", query)
                    headers.append("User-Agent", DESKTOP_USER_AGENT)
                    headers.append("Accept-Language", "zh-TW,zh;q=0.9,en-US;q=0.8,en;q=0.7")
                }.bodyAsText()
            }
            val avatar = html?.let { extractStreetVoiceAvatarFromSearchHtml(it, query) }
            if (avatar != null) cachePut(streetVoiceSearchAvatarCache, key, avatar)
            deferred.complete(avatar)
            return avatar
        } catch (e: CancellationException) {
            deferred.cancel(e)
            throw e
        } catch (e: Exception) {
            logger.v("MediaImage", "StreetVoice search avatar lookup failed for '$query': ${e.message}")
            deferred.complete(null)
            return null
        } finally {
            streetVoiceSearchAvatarInFlight.remove(key, deferred)
        }
    }

    private fun harvestAvatarFromHtml(
        html: String,
        query: String,
        hostHint: String? = null,
    ): String? {
        val cleaned = html.replace("\\/", "/").replace("&amp;", "&")
        val tokens = query.lowercase()
            .split(Regex("[\\s,._-]+"))
            .filter { it.length > 1 }
            .toSet()

        data class Candidate(val url: String, val score: Int)

        val cardPattern = Regex(
            """<a\s+href="([^"]+)"[^>]*>\s*<img\s+src="([^"]+)"[^>]*alt="([^"]*)"""",
            RegexOption.IGNORE_CASE,
        )
        val candidates = buildList {
            cardPattern.findAll(cleaned).forEach { match ->
                val context = "${match.groupValues[1]} ${match.groupValues[3]}"
                val rawUrl = decodeUrlIfNeeded(match.groupValues[2]).trim().toMaxResolutionUrl()
                if (!isAvatarLikeUrl(rawUrl)) return@forEach
                val score = scoreAvatarCandidate(context, tokens, rawUrl, hostHint)
                if (score > 0) add(Candidate(rawUrl, score))
            }

            // Only use un-scored fallback tags if no query-matched artist card was found.
            if (isEmpty()) {
                Regex(
                    """<img[^>]+src="([^"]+)"[^>]*>""",
                    RegexOption.IGNORE_CASE,
                ).findAll(cleaned).forEach { match ->
                    val rawUrl = decodeUrlIfNeeded(match.groupValues[1]).trim().toMaxResolutionUrl()
                    if (isAvatarLikeUrl(rawUrl)) add(Candidate(rawUrl, 1))
                }

                Regex(
                    """<meta[^>]+(?:property|name)=["'](?:og:image|twitter:image)["'][^>]+content=["']([^"']+)["']""",
                    RegexOption.IGNORE_CASE,
                ).findAll(cleaned).forEach { match ->
                    val rawUrl = decodeUrlIfNeeded(match.groupValues[1]).trim().toMaxResolutionUrl()
                    if (isAvatarLikeUrl(rawUrl)) add(Candidate(rawUrl, 1))
                }

                YouTubeChannelAvatarLookup.AVATAR_URL_REGEX.findAll(cleaned).forEach { match ->
                    val rawUrl = match.value.trimEnd(',', ';', '"', '\'').toMaxResolutionUrl()
                    if (isAvatarLikeUrl(rawUrl)) add(Candidate(rawUrl, 1))
                }

                // Spotify artist/user avatars are served from i.scdn.co/image/<hash>, often
                // embedded in scripts/JSON rather than plain <img> tags. Pick them up from
                // DuckDuckGo harvest results too.
                SPOTIFY_IMAGE_URL_REGEX.findAll(cleaned).forEach { match ->
                    val rawUrl = decodeUrlIfNeeded(match.value)
                        .trimEnd(',', ';', '"', '\'', '\\')
                        .toMaxResolutionUrl()
                    if (isAvatarLikeUrl(rawUrl)) add(Candidate(rawUrl, 1))
                }
            }
        }

        return candidates
            .filter { it.url.isUsableDirectUrl() }
            .maxByOrNull { it.score }
            ?.url
    }

    private fun isAvatarLikeUrl(url: String): Boolean {
        if (!url.startsWith("http://", ignoreCase = true) &&
            !url.startsWith("https://", ignoreCase = true)
        ) return false
        val lower = url.lowercase()
        if (lower.contains("data:") || lower.endsWith(".svg")) return false
        return AVATAR_URL_MARKERS.any { lower.contains(it) }
    }

    private fun scoreAvatarCandidate(
        context: String,
        tokens: Set<String>,
        url: String,
        hostHint: String?,
    ): Int {
        val lower = context.lowercase()
        var score = 0
        tokens.forEach { token ->
            when {
                lower == token -> score += 3
                lower.contains(token) -> score += 1
            }
        }
        if (!hostHint.isNullOrBlank() && url.contains(hostHint, ignoreCase = true)) score += 2
        return score
    }

    /**
     * Last-resort web avatar search. Only invoked when the local notification/session cover art
     * is blank or unavailable — the caller decides whether to fall back here.
     */
    private suspend fun lookupAvatarBySearch(query: String, hostHint: String?): String? {
        val key = "${hostHint.orEmpty()}|${query.lowercase()}"
        val cachedEntry = searchAvatarCache[key]
        if (cachedEntry != null) {
            val ttl = if (cachedEntry.value.isNullOrBlank()) {
                AVATAR_NEGATIVE_CACHE_TTL_MS
            } else {
                AVATAR_CACHE_TTL_MS
            }
            if (System.currentTimeMillis() - cachedEntry.timestamp <= ttl) return cachedEntry.value
            searchAvatarCache.remove(key, cachedEntry)
        }
        val existing = searchAvatarInFlight[key]
        if (existing != null) return existing.await()

        val deferred = CompletableDeferred<String?>()
        val raced = searchAvatarInFlight.putIfAbsent(key, deferred)
        if (raced != null) return raced.await()

        try {
            val encoded = withContext(Dispatchers.IO) {
                URLEncoder.encode(query, StandardCharsets.UTF_8.name())
            }
            val searchUrl = when {
                hostHint == null -> "https://html.duckduckgo.com/html/?q=$encoded"
                hostHint.contains("youtube", ignoreCase = true) ->
                    "https://www.youtube.com/results?search_query=$encoded"
                hostHint.contains("soundcloud", ignoreCase = true) ->
                    "https://soundcloud.com/search?q=$encoded"
                hostHint.contains("streetvoice", ignoreCase = true) ->
                    "https://streetvoice.com/search/?q=$encoded"
                hostHint.contains("spotify", ignoreCase = true) ->
                    "https://open.spotify.com/search/$encoded"
                hostHint.contains("deezer", ignoreCase = true) ->
                    "https://www.deezer.com/search/$encoded"
                hostHint.contains("apple.com", ignoreCase = true) ->
                    "https://music.apple.com/us/search?term=$encoded"
                hostHint.contains("amazon.com", ignoreCase = true) ->
                    "https://music.amazon.com/search/$encoded"
                hostHint.contains("tidal", ignoreCase = true) ->
                    "https://tidal.com/search?q=$encoded"
                hostHint.contains("qobuz", ignoreCase = true) ->
                    "https://www.qobuz.com/us-en/search?query=$encoded"
                hostHint.contains("bandcamp", ignoreCase = true) ->
                    "https://bandcamp.com/search?q=$encoded"
                hostHint.contains("nicovideo", ignoreCase = true) ->
                    "https://www.nicovideo.jp/search/$encoded"
                hostHint.contains("bilibili", ignoreCase = true) ->
                    "https://search.bilibili.com/all?keyword=$encoded"
                hostHint.contains("archive.org", ignoreCase = true) ->
                    "https://archive.org/search?query=$encoded"
                else -> "https://html.duckduckgo.com/html/?q=$encoded"
            }
            val html = withTimeoutOrNull(HTML_LOOKUP_TIMEOUT_MS) {
                client.get(searchUrl) {
                    headers.append("User-Agent", DESKTOP_USER_AGENT)
                    headers.append("Accept-Language", "en-US,en;q=0.9,zh-TW;q=0.8")
                }.bodyAsText()
            }
            val avatar = html?.let { harvestAvatarFromHtml(it, query, hostHint) }
            cachePut(
                searchAvatarCache,
                key,
                avatar,
                if (avatar == null) AVATAR_NEGATIVE_CACHE_TTL_MS else AVATAR_CACHE_TTL_MS,
            )
            logger.v("MediaImage", "Generic search avatar for '$query' ($hostHint) -> ${avatar ?: "null"}")
            deferred.complete(avatar)
            return avatar
        } catch (e: CancellationException) {
            deferred.cancel(e)
            throw e
        } catch (e: Exception) {
            logger.v("MediaImage", "Generic search avatar failed for '$query': ${e.message}")
            cachePut(searchAvatarCache, key, null, AVATAR_NEGATIVE_CACHE_TTL_MS)
            deferred.complete(null)
            return null
        } finally {
            searchAvatarInFlight.remove(key, deferred)
        }
    }

    /**
     * Harvests the best StreetVoice track URL from search HTML. Every candidate is
     * scored against the playing metadata's artist/title tokens; a completely different
     * track (score below [MIN_HARVEST_SIMILARITY_SCORE]) is rejected so DuckDuckGo /
     * search noise never yields a wrong song.
     */
    private fun extractFirstStreetVoiceTrackUrlFromHtml(
        html: String,
        expectedTokens: Set<String> = emptySet(),
    ): String? {
        val cleaned = html.replace("\\/", "/").replace("&amp;", "&")
        // Capture the username and song id/slug directly. Parsing raw path segments
        // would put the literal "songs" in the slug slot (e.g. /user/songs/123 ->
        // segments = [user, songs, 123]) and produce a dead /user/songs/songs URL.
        val pattern = Regex(
            """https?://(?:m\.|www\.)?streetvoice\.com/([A-Za-z0-9._-]+)/songs/([A-Za-z0-9._-]+)""",
            RegexOption.IGNORE_CASE,
        )

        data class Candidate(val url: String, val score: Int)
        val candidates = pattern.findAll(cleaned).mapNotNull { match ->
            // Preserve original case: StreetVoice usernames are case-sensitive.
            val channelId = match.groupValues[1]
            val songSlug = match.groupValues[2]
            if (channelId.lowercase() in NON_PROFILE_SECTION_SLUGS ||
                songSlug.lowercase() in NON_MEDIA_SUBPAGE_SLUGS
            ) return@mapNotNull null
            val candidate = "https://streetvoice.com/$channelId/songs/$songSlug"
            if (!candidate.isUsableDirectUrl()) return@mapNotNull null
            // Score only THIS link's own anchor text — a wide +/-200 char window would
            // swallow neighboring search-result cards and make an unrelated track look
            // similar just because the correct title appears in the next card.
            val anchorStart = cleaned.lastIndexOf("<a", match.range.first)
            val anchorEnd = cleaned.indexOf("</a>", match.range.last)
            val anchorText = if (anchorStart >= 0 && anchorEnd > anchorStart) {
                cleaned.substring(anchorStart, anchorEnd + 4)
            } else ""
            val score = if (expectedTokens.isEmpty()) 1 else
                scoreTextSimilarity("$channelId $songSlug $anchorText", expectedTokens)
            if (score < MIN_HARVEST_SIMILARITY_SCORE) return@mapNotNull null
            Candidate(candidate, score)
        }
        return candidates.maxByOrNull { it.score }?.url
    }

    /**
     * Extracts the real StreetVoice username from a profile-image URL found in metadata
     * or search HTML. StreetVoice avatar URLs embed the canonical username:
     * `akstatic.streetvoice.com/profile_images/Ge/or/GeorginaGasol/...` -> `GeorginaGasol`.
     * This is needed because the artist display name (e.g. "9Gna") slugs to a dead URL.
     */
    private fun extractStreetVoiceUsernameFromAvatarUrl(value: String): String? {
        if (value.isBlank()) return null
        val decoded = decodeUrlIfNeeded(value.replace("\\/", "/").replace("&amp;", "&"))
        val match = Regex(
            """streetvoice\.com/profile_images/[A-Za-z0-9._-]+/[A-Za-z0-9._-]+/([A-Za-z0-9._-]+)""",
            RegexOption.IGNORE_CASE,
        ).find(decoded) ?: return null
        val username = match.groupValues.getOrNull(1) ?: return null
        return username.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
    }

    /** Scans all metadata values for a StreetVoice avatar URL and extracts the real username. */
    private fun streetVoiceUsernameFromMetadata(metadata: MediaMetadata): String? {
        val keys = listOf(
            MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI,
            MediaMetadata.METADATA_KEY_ALBUM_ART_URI,
            MediaMetadata.METADATA_KEY_ART_URI,
        ) + safeTextKeys(metadata)
        return keys.firstNotNullOfOrNull { key ->
            safeGetString(metadata, key)?.let(::extractStreetVoiceUsernameFromAvatarUrl)
        }
    }

    private fun findVideoIdInMetadata(metadata: MediaMetadata): String? {
        val orderedKeys = safeTextKeys(metadata).sortedByDescending { key ->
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
            val value = safeGetString(metadata, key)?.trim() ?: continue
            if (value.isEmpty()) continue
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
            // Don't make HTML search lookups for SoundCloud - they get cancelled every
            // presence tick and never complete. Fall back to building a direct song URL
            // from the metadata instead.
            return buildDirectSongUrl(metadata)
        }

        val isStreetVoiceSession = MediaServiceResolver.isStreetVoice(packageName) ||
            safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.contains("streetvoice.com", ignoreCase = true) == true ||
            safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.contains("streetvoice.com", ignoreCase = true) == true
        if (isStreetVoiceSession) {
            // Priority matters: the StreetVoice search page returns the REAL canonical
            // URL with the artist's actual username and numeric song id
            // (e.g. streetvoice.com/GeorginaGasol/songs/869467/), while metadata URLs and
            // slugified constructions only have the display name slug
            // (e.g. streetvoice.com/9gna/songs/lits-demo) which is a dead link.
            val searchedUrl = lookupStreetVoiceTrackUrlByMetadata(metadata)?.let(::toDirectRpcMediaUrl)
            if (searchedUrl != null) return searchedUrl

            val directUrl = extractStreetVoiceUrlFromMetadata(metadata)
                ?.let { canonicalizeDirectMediaHostUrl(it) }
                ?.takeIf { it.isUsableDirectUrl() }
            if (directUrl != null) return directUrl

            // Last resort: if the avatar URL reveals the real username but we couldn't
            // resolve the exact song URL, return the real artist page instead of a
            // slugified song URL that would be a dead link.
            streetVoiceUsernameFromMetadata(metadata)?.let { username ->
                return "https://streetvoice.com/$username"
            }

            return buildStreetVoiceSongUrl(metadata)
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

    suspend fun getChannelIconUrl(
        metadata: MediaMetadata,
        packageName: String?,
        extraValues: List<String> = emptyList(),
    ): String? {
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist = getArtistOrAuthor(metadata)?.trim().orEmpty()

        when {
            MediaServiceResolver.isYouTube(packageName) ->
                getChannelAvatarUrl(metadata, packageName, extraValues)?.let { return it }
            MediaServiceResolver.isStreetVoice(packageName) ->
                getStreetVoiceChannelAvatarUrl(metadata, packageName)
                    ?.let { return it }
                    ?: harvestProviderArtworkUrl(metadata, packageName)
                    ?.let { return it }
            MediaServiceResolver.isSoundCloud(packageName) ->
                getSoundCloudChannelAvatarUrl(metadata, packageName)
                    ?.let { return it }
                    ?: harvestProviderArtworkUrl(metadata, packageName)
                    ?.let { return it }
            MediaServiceResolver.isSpotify(packageName) ||
                safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.contains("spotify.com", ignoreCase = true) == true ||
                safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.contains("spotify.com", ignoreCase = true) == true ->
                getSpotifyChannelAvatarUrl(metadata, packageName)
                    ?.let { return it }
                    ?: harvestProviderArtworkUrl(metadata, packageName)
                    ?.let { return it }
        }

        // No web search for channel icons by default — only direct profile URLs from metadata.
        // If nothing direct exists, fall back to web search so a channel avatar still appears
        // when local cover art is blank.
        val profileUrl = extraValues.firstOrNull { it.isUsableDirectUrl() }
            ?: getArtistUrl(metadata, packageName)
            ?: extractCanonicalProfileUrlFromMetadata(metadata, extraValues)

        if (profileUrl != null && profileUrl.isUsableDirectUrl()) {
            val cacheKey = profileUrl.lowercase()
            cacheGet(channelIconCache, cacheKey, AVATAR_CACHE_TTL_MS)?.let { cached ->
                if (cached.isUsableDirectUrl()) return cached
            }

            val html = runCatching {
                client.get(profileUrl) {
                    headers.append("User-Agent", DESKTOP_USER_AGENT)
                    headers.append("Accept-Language", "en-US,en;q=0.9")
                }.bodyAsText()
            }.getOrNull()

            val avatarUrl = html?.let { extractChannelIconUrlFromHtml(it, profileUrl) }
            if (avatarUrl != null && avatarUrl.isUsableDirectUrl()) {
                cachePut(channelIconCache, cacheKey, avatarUrl, AVATAR_CACHE_TTL_MS)
                return avatarUrl
            }
        }

        // Last resort: web search (DuckDuckGo etc.) for a channel avatar.
        val query = listOf(artist, title).filter { it.isNotEmpty() }.joinToString(" ").trim()
        if (query.isNotEmpty()) {
            return lookupAvatarBySearch(query, detectHostHint(metadata, extraValues))
        }
        return null
    }

    internal fun detectHostHint(metadata: MediaMetadata, extraValues: List<String>): String? {
        val values = buildList {
            addAll(extraValues)
            safeTextKeys(metadata).forEach { key -> safeGetString(metadata, key)?.let(::add) }
        }
        for (raw in values) {
            val decoded = decodeUrlIfNeeded(raw.trim())
            if (!decoded.startsWith("http://", ignoreCase = true) &&
                !decoded.startsWith("https://", ignoreCase = true)
            ) continue
            val host = parseSafeUri(decoded)?.host?.lowercase()?.removePrefix("www.") ?: continue
            if (MEDIA_HOSTS.any { allowed ->
                    val clean = allowed.removePrefix("www.")
                    host == clean || host.endsWith(".$clean")
                }
            ) {
                return host
            }
        }
        return null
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

        if (host == "bandcamp.com") return "https://bandcamp.com"

        if (segments.first().lowercase() in NON_PROFILE_SECTION_SLUGS) return null

        return when {
            host == "soundcloud.com" || host == "m.soundcloud.com" ->
                "https://soundcloud.com/${segments.first()}"
            host == "streetvoice.com" || host == "m.streetvoice.com" ->
                "https://streetvoice.com/${segments.first()}"
            host.endsWith(".bandcamp.com") && host != "bandcamp.com" ->
                "https://$host"
            else -> canonicalizeDirectMediaHostUrl(decoded)
        }
    }

    private fun extractChannelIconUrlFromHtml(html: String, baseUrl: String): String? {
        val cleanedHtml = html.replace("\\/", "/").replace("&amp;", "&")
        extractStreetVoiceAvatarFromHtml(cleanedHtml)?.let { return it }
        extractSoundCloudAvatarFromHtml(cleanedHtml)?.let { return it }
        extractSpotifyAvatarFromHtml(cleanedHtml)?.let { return it }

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

        val channelId = extractStreetVoiceChannelId(sourceUrl)
        if (channelId != null) {
            lookupStreetVoiceAvatar(channelId)?.let { return it }
        }

        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist = getPrimaryArtist(metadata)?.trim().orEmpty()
        if (title.isEmpty() && artist.isEmpty()) return null
        val query = listOf(artist, title).filter { it.isNotEmpty() }.joinToString(" ").trim()
        logger.v("MediaImage", "StreetVoice search avatar fallback for '$query'")
        return lookupStreetVoiceAvatarByQuery(query)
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
            val response = client.get(profileUrl) {
                headers.append("User-Agent", DESKTOP_USER_AGENT)
                headers.append("Accept-Language", "zh-TW,zh;q=0.9,en-US;q=0.8,en;q=0.7")
            }
            if (response.status.value !in 200..299) return null
            val matched = extractStreetVoiceAvatarFromHtml(response.bodyAsText())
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
        val relativePath = Regex("""["'](/profile_images/[^"']+)["']""")
            .find(cleanedHtml)?.groupValues?.getOrNull(1) ?: return null
        val normalized = "https://streetvoice.com$relativePath"
        return normalized.takeIf { it.isUsableDirectUrl() }
    }

    suspend fun getSoundCloudChannelAvatarUrl(metadata: MediaMetadata, packageName: String?): String? {
        val isSoundCloudSession = MediaServiceResolver.isSoundCloud(packageName) ||
            safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.contains("soundcloud.com", ignoreCase = true) == true ||
            safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.contains("soundcloud.com", ignoreCase = true) == true ||
            safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.contains("soundcloud.com", ignoreCase = true) == true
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
        // For SoundCloud, the first segment is always the username/profile,
        // regardless of whether it's a profile page (single segment) or a track page (multiple segments).
        return segments.firstOrNull()?.takeIf { it.isNotBlank() && it.lowercase() !in NON_PROFILE_SECTION_SLUGS }
    }

    private suspend fun lookupSoundCloudAvatar(username: String): String? {
        if (username.isBlank() || username.lowercase() in NON_PROFILE_SECTION_SLUGS) return null
        if (hasSuccessfulCacheEntry(soundCloudAvatarCache, username)) {
            return cacheGet(soundCloudAvatarCache, username)
        }
        if (hasNegativeCacheEntry(soundCloudAvatarCache, username)) return null

        val cacheKey = username.lowercase()
        val now = System.currentTimeMillis()

        // Return cached entry if still valid.
        soundCloudAvatarCache[cacheKey]?.let { entry ->
            if (entry.timestamp + TRACK_LOOKUP_NEGATIVE_TTL_MS > now) return entry.value
            soundCloudAvatarCache.remove(cacheKey, entry)
        }

        // Join existing in-flight fetch if any.
        val existing = soundCloudAvatarInFlight[cacheKey]
        if (existing != null) return existing.await()

        val created = CoroutineScope(Dispatchers.IO).async {
            try {
                val profileUrl = "https://soundcloud.com/$username"
                val response = withContext(NonCancellable) {
                    client.get(profileUrl) {
                        headers.append("User-Agent", DESKTOP_USER_AGENT)
                        headers.append("Accept-Language", "en-US,en;q=0.9")
                    }
                }
                if (response.status.value !in 200..299) {
                    withContext(NonCancellable) {
                        cachePut(soundCloudAvatarCache, cacheKey, null, TRACK_LOOKUP_NEGATIVE_TTL_MS)
                    }
                    null
                } else {
                    val html = response.bodyAsText()
                    if (html.isProviderBlockPage()) {
                        withContext(NonCancellable) {
                            cachePut(soundCloudAvatarCache, cacheKey, null, TRACK_LOOKUP_NEGATIVE_TTL_MS)
                        }
                        null
                    } else {
                        val matched = extractSoundCloudAvatarFromHtml(html)
                        if (matched != null) {
                            withContext(NonCancellable) {
                                cachePut(soundCloudAvatarCache, cacheKey, matched)
                            }
                        } else {
                            withContext(NonCancellable) {
                                cachePut(soundCloudAvatarCache, cacheKey, null, TRACK_LOOKUP_NEGATIVE_TTL_MS)
                            }
                        }
                        matched
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            } finally {
                withContext(NonCancellable) {
                    soundCloudAvatarInFlight.remove(cacheKey)
                }
            }
        }

        val winner = soundCloudAvatarInFlight.putIfAbsent(cacheKey, created)
        return if (winner != null) {
            created.cancel()
            winner.await()
        } else {
            created.await()
        }
    }

    private fun extractSoundCloudAvatarFromHtml(html: String): String? {
        val cleanedHtml = html.replace("\\/", "/").replace("&amp;", "&")
        // SoundCloud profile pages embed both avatar (avatars-...) and cover artwork
        // (artworks-...) URLs. harvestProviderArtworkUrl calls this for artwork, so match
        // both URL families.
        val patterns = listOf(
            Regex("""https://i[12]\.sndcdn\.com/(?:avatars|artworks)-[^\s"'<>\\]+"""),
            Regex("""https://a[12]\.sndcdn\.com/(?:avatars|artworks)-[^\s"'<>\\]+"""),
            Regex("""https://[a-z]\.sndcdn\.com/(?:avatars|artworks)-[^\s"'<>\\]+"""),
            Regex("""["'](https://[^"']*sndcdn\.com/(?:avatars|artworks)-[^"']+)["']"""),
        )
        for (pattern in patterns) {
            val rawUrl = pattern.find(cleanedHtml)?.value ?: continue
            val cleaned = rawUrl.substringBefore('?').trimEnd(',', ';', ')', '"', '\'')
            if (cleaned.isUsableDirectUrl()) return cleaned
        }
        return null
    }

    /**
     * Resolves a Spotify artist/channel avatar for the "show channel icon" slot.
     *
     * Spotify serves artist images from `i.scdn.co/image/<hash>`. We first try the artist
     * profile page (og:image or embedded img), then fall back to DuckDuckGo HTML harvest
     * via the generic [lookupAvatarBySearch] with no host hint so the DuckDuckGo path is used.
     */
    suspend fun getSpotifyChannelAvatarUrl(metadata: MediaMetadata, packageName: String?): String? {
        val isSpotifySession = MediaServiceResolver.isSpotify(packageName) ||
            safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.contains("spotify.com", ignoreCase = true) == true ||
            safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.contains("spotify.com", ignoreCase = true) == true ||
            safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.contains("spotify.com", ignoreCase = true) == true ||
            safeGetString(metadata, "spotify_url")?.contains("spotify.com", ignoreCase = true) == true
        if (!isSpotifySession) return null

        // Artist profile URL from metadata (track/album/playlist URLs all embed the artist id).
        val sourceUrl = safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.takeIf { it.isUsableDirectUrl() }
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.takeIf { it.isUsableDirectUrl() }
            ?: safeGetString(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID)?.takeIf { it.isUsableDirectUrl() }
            ?: scanAllMetadataForUrl(metadata)?.takeIf { it.contains("spotify.com", ignoreCase = true) }
            ?: getArtistUrl(metadata, packageName)

        val artistUrl = sourceUrl?.let { spotifyArtistUrl(it) }
            ?: sourceUrl?.takeIf { it.contains("open.spotify.com/artist", ignoreCase = true) }
        if (artistUrl != null && artistUrl.isUsableDirectUrl()) {
            lookupSpotifyAvatar(artistUrl)?.let { return it }
        }

        // Last resort: DuckDuckGo HTML harvest for the artist name.
        val artist = getPrimaryArtist(metadata)?.trim().orEmpty()
        val title = safeGetString(metadata, MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val query = listOf(artist, "spotify").filter { it.isNotEmpty() }.joinToString(" ").trim()
            .ifEmpty { listOf(title, "spotify").filter { it.isNotEmpty() }.joinToString(" ").trim() }
        if (query.isNotEmpty()) {
            logger.v("MediaImage", "Spotify search avatar fallback for '$query'")
            // hostHint = null forces DuckDuckGo HTML harvest.
            return lookupAvatarBySearch(query, null)
        }
        return null
    }

    private suspend fun lookupSpotifyAvatar(artistUrl: String): String? {
        val cacheKey = artistUrl.lowercase()
        cacheGet(spotifyAvatarCache, cacheKey, AVATAR_CACHE_TTL_MS)?.let { cached ->
            if (cached.isUsableDirectUrl()) return cached
        }
        if (hasNegativeCacheEntry(spotifyAvatarCache, cacheKey)) return null

        return try {
            val response = client.get(artistUrl) {
                headers.append("User-Agent", DESKTOP_USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9")
            }
            if (response.status.value !in 200..299) {
                cachePut(spotifyAvatarCache, cacheKey, null, TRACK_LOOKUP_NEGATIVE_TTL_MS)
                return null
            }
            val html = response.bodyAsText()
            if (html.isProviderBlockPage()) {
                cachePut(spotifyAvatarCache, cacheKey, null, TRACK_LOOKUP_NEGATIVE_TTL_MS)
                return null
            }
            val matched = extractSpotifyAvatarFromHtml(html)
            if (matched != null) {
                cachePut(spotifyAvatarCache, cacheKey, matched)
            } else {
                cachePut(spotifyAvatarCache, cacheKey, null, TRACK_LOOKUP_NEGATIVE_TTL_MS)
            }
            matched
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun extractSpotifyAvatarFromHtml(html: String): String? {
        val cleanedHtml = html.replace("\\/", "/").replace("&amp;", "&")
        // Spotify artist pages embed the artist image as og:image (i.scdn.co/image/...) and
        // also inside Next.js JSON payloads. The generic regex catches both.
        SPOTIFY_IMAGE_URL_REGEX.findAll(cleanedHtml).forEach { match ->
            val raw = match.value
                .trimEnd(',', ';', '"', '\'', '\\')
            val cleaned = decodeUrlIfNeeded(raw).toMaxResolutionUrl()
            if (cleaned.isUsableDirectUrl()) return cleaned
        }
        // og:image fallback (may be a non-CDN proxy, still usable).
        Regex(
            """<meta[^>]+(?:property|name)=["'](?:og:image|twitter:image)["'][^>]+content=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE,
        ).findAll(cleanedHtml).forEach { match ->
            val raw = match.groupValues.getOrNull(1)?.toMaxResolutionUrl() ?: return@forEach
            if (raw.isUsableDirectUrl() && raw.contains("scdn.co", ignoreCase = true)) return raw
        }
        return null
    }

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
            safeTextKeys(metadata).forEach { key ->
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
        // Search ALL string values in metadata for URLs — SoundCloud stores track URLs
        // in various keys (source_url, media_uri, details_url, etc.) and we can't
        // predict which one will contain the track URL.
        metadata.keySet().forEach { key ->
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
                } ?: buildDirectSoundCloudProfileUrl(metadata)
            }

            "spotify" in pkg || sourceUrl?.contains("spotify.com", ignoreCase = true) == true ->
                spotifyArtistUrl(sourceUrl)
                    ?: buildDirectSpotifyProfileUrl(metadata)

            "bandcamp" in pkg || sourceUrl?.contains("bandcamp.com", ignoreCase = true) == true ->
                bandcampArtistUrl(sourceUrl)
                    ?: buildDirectBandcampProfileUrl(metadata)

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
                    ?: buildDirectDeezerProfileUrl(metadata)

            "apple" in pkg || sourceUrl?.contains("music.apple.com", ignoreCase = true) == true ->
                appleMusicArtistUrl(sourceUrl)
                    ?: buildDirectAppleMusicProfileUrl(metadata)

            "kkbox" in pkg || sourceUrl?.contains("kkbox.com", ignoreCase = true) == true ->
                buildDirectKkboxProfileUrl(metadata)

            "amazon" in pkg || sourceUrl?.contains("music.amazon", ignoreCase = true) == true ->
                buildDirectAmazonMusicProfileUrl(metadata)

            "line" in pkg || sourceUrl?.contains("music.line.me", ignoreCase = true) == true ||
                "line-music" in pkg || sourceUrl?.contains("line.me", ignoreCase = true) == true ->
                buildDirectLineMusicProfileUrl(metadata)

            "qobuz" in pkg || sourceUrl?.contains("qobuz.com", ignoreCase = true) == true ->
                buildDirectQobuzProfileUrl(metadata)

            "anghami" in pkg || sourceUrl?.contains("anghami.com", ignoreCase = true) == true ->
                buildDirectAnghamiProfileUrl(metadata)

            "melon" in pkg || sourceUrl?.contains("melon.com", ignoreCase = true) == true ->
                buildDirectMelonProfileUrl(metadata)

            "genie" in pkg || sourceUrl?.contains("genie.co.kr", ignoreCase = true) == true ->
                buildDirectGenieProfileUrl(metadata)

            "flo" in pkg || sourceUrl?.contains("music-flo", ignoreCase = true) == true ||
                sourceUrl?.contains("flo-music.co.kr", ignoreCase = true) == true ->
                buildDirectFloProfileUrl(metadata)

            "bugs" in pkg || sourceUrl?.contains("bugs.co.kr", ignoreCase = true) == true ->
                buildDirectBugsProfileUrl(metadata)

            "vibe" in pkg || sourceUrl?.contains("vibe.naver.com", ignoreCase = true) == true ->
                buildDirectVibeProfileUrl(metadata)

            "awa" in pkg || sourceUrl?.contains("awa.fm", ignoreCase = true) == true ->
                buildDirectAwaProfileUrl(metadata)

            "zing" in pkg || sourceUrl?.contains("zingmp3.vn", ignoreCase = true) == true ||
                sourceUrl?.contains("zing.mp3", ignoreCase = true) == true ->
                buildDirectZingMp3ProfileUrl(metadata)

            "nhaccuatui" in pkg || sourceUrl?.contains("nhaccuatui.com", ignoreCase = true) == true ->
                buildDirectNhaccuatuiProfileUrl(metadata)

            "langit" in pkg || sourceUrl?.contains("langitmusik", ignoreCase = true) == true ->
                buildDirectLangitMusikProfileUrl(metadata)

            "trebel" in pkg || sourceUrl?.contains("trebel", ignoreCase = true) == true ->
                buildDirectTrebelProfileUrl(metadata)

            "jiosaavn" in pkg || sourceUrl?.contains("jiosaavn.com", ignoreCase = true) == true ||
                "saavn" in pkg ->
                buildDirectJioSaavnProfileUrl(metadata)

            "gaana" in pkg || sourceUrl?.contains("gaana.com", ignoreCase = true) == true ->
                buildDirectGaanaProfileUrl(metadata)

            "wynk" in pkg || sourceUrl?.contains("wynk.in", ignoreCase = true) == true ->
                buildDirectWynkProfileUrl(metadata)

            "hungama" in pkg || sourceUrl?.contains("hungama.com", ignoreCase = true) == true ->
                buildDirectHungamaProfileUrl(metadata)

            "audiomack" in pkg || sourceUrl?.contains("audiomack.com", ignoreCase = true) == true ->
                buildDirectAudiomackProfileUrl(metadata)

            "claro" in pkg || sourceUrl?.contains("claromusica.com", ignoreCase = true) == true ->
                buildDirectClaroMusicaProfileUrl(metadata)

            "nugs" in pkg || sourceUrl?.contains("nugs.net", ignoreCase = true) == true ->
                buildDirectNugsNetProfileUrl(metadata)

            "mixcloud" in pkg || sourceUrl?.contains("mixcloud.com", ignoreCase = true) == true ->
                buildDirectMixcloudProfileUrl(metadata)

            "qqmusic" in pkg || sourceUrl?.contains("y.qq.com", ignoreCase = true) == true ||
                sourceUrl?.contains("qq.com", ignoreCase = true) == true ->
                buildDirectQQMusicProfileUrl(metadata)

            "netease" in pkg || sourceUrl?.contains("music.163.com", ignoreCase = true) == true ->
                buildDirectNetEaseProfileUrl(metadata)

            "kugou" in pkg || sourceUrl?.contains("kugou.com", ignoreCase = true) == true ->
                buildDirectKugouProfileUrl(metadata)

            "kuwo" in pkg || sourceUrl?.contains("kuwo.cn", ignoreCase = true) == true ->
                buildDirectKuwoProfileUrl(metadata)

            "migu" in pkg || sourceUrl?.contains("music.migu.cn", ignoreCase = true) == true ->
                buildDirectMiguProfileUrl(metadata)

            "kuainyin" in pkg || sourceUrl?.contains("poizon.com", ignoreCase = true) == true ->
                buildDirectKuaiyinProfileUrl(metadata)

            "streetvoice" in pkg || sourceUrl?.contains("streetvoice.com", ignoreCase = true) == true ->
                // Search first: the real channel username (e.g. GeorginaGasol) is only
                // in the search result. The slugified source URL (9gna) is a dead link.
                lookupStreetVoiceTrackUrlByMetadata(metadata)?.let { foundTrackUrl ->
                    streetVoiceArtistUrl(foundTrackUrl)
                }
                    ?: streetVoiceUsernameFromMetadata(metadata)?.let { username ->
                        "https://streetvoice.com/$username"
                    }
                    ?: streetVoiceArtistUrl(sourceUrl)
                    ?: streetVoiceArtistUrl(extractStreetVoiceUrlFromMetadata(metadata))
                    ?: buildDirectStreetVoiceProfileUrl(metadata)

            "tidal" in pkg || sourceUrl?.contains("tidal.com", ignoreCase = true) == true ->
                extractSlugAfterKey(sourceUrl, "tidal.com", "artist", "https://tidal.com/artist/")
                    ?: buildDirectTidalProfileUrl(metadata)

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

    /**
     * Extracts a StreetVoice URL from metadata [SOURCE_URL] or [MEDIA_URI] if present.
     * Accepts both song URLs (streetvoice.com/username/songs/slug) and profile URLs
     * (streetvoice.com/username/), returning the decoded URL string, or null if none found.
     */
    private fun extractStreetVoiceUrlFromMetadata(metadata: MediaMetadata): String? {
        val sourceUrl = safeGetString(metadata, METADATA_KEY_SOURCE_URL)?.trim()
            ?: safeGetString(metadata, METADATA_KEY_MEDIA_URI)?.trim()
            ?: return null
        val decoded = decodeUrlIfNeeded(sourceUrl)
        if (!decoded.isUsableDirectUrl()) return null
        val lower = decoded.lowercase()
        if (!lower.contains("streetvoice.com")) return null
        // Must be an artist profile or song page, not search or other sections
        val uri = parseSafeUri(decoded) ?: return null
        val segments = pathSegments(uri)
        if (segments.isEmpty()) return null
        if (segments.any { it.lowercase() in NON_PROFILE_SECTION_SLUGS || it.equals("search", ignoreCase = true) }) return null
        return decoded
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
        // Spotify serves artist/user images from i.scdn.co/image/<hash>. The "image"
        // segment is in NON_MEDIA_SUBPAGE_SLUGS (it usually denotes a static page),
        // but on the Spotify image CDN it is a real, directly usable image URL.
        val host = uri.host?.lowercase()?.removePrefix("www.").orEmpty()
        if ((host == "i.scdn.co" || host == "d.scdn.co") &&
            pathSegments(uri).firstOrNull()?.lowercase() == "image"
        ) {
            return false
        }
        val segments = pathSegments(uri).map { it.lowercase() }
        if (segments.isEmpty()) return false
        if (segments.singleOrNull() == "watch" &&
            uri.query?.contains(Regex("(^|&)v=")) == true
        ) {
            return false
        }
        val lastSegment = segments.last()
        val ext = lastSegment.substringAfterLast('.', "")
        if (ext in setOf("png", "jpg", "jpeg", "gif", "webp", "svg")) {
            return false
        }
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

    private fun buildDirectSoundCloudProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val artistSlug = slugifyUrlSegment(artist).takeIf { it.isNotEmpty() } ?: return null
        val encodedArtist = URLEncoder.encode(artistSlug, StandardCharsets.UTF_8.name())
        return "https://soundcloud.com/$encodedArtist"
    }

    private fun buildDirectStreetVoiceProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val artistSlug = slugifyUrlSegment(artist).takeIf { it.isNotEmpty() } ?: return null
        val encodedArtist = URLEncoder.encode(artistSlug, StandardCharsets.UTF_8.name())
        return "https://streetvoice.com/$encodedArtist"
    }

    private fun buildDirectSpotifyProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://open.spotify.com/search/$encodedArtist"
    }

    private fun buildDirectAppleMusicProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://music.apple.com/us/search?term=$encodedArtist"
    }

    private fun buildDirectDeezerProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://www.deezer.com/search/$encodedArtist"
    }

    private fun buildDirectKkboxProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://www.kkbox.com/search?query=$encodedArtist"
    }

    private fun buildDirectTidalProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://listen.tidal.com/search?query=$encodedArtist"
    }

    private fun buildDirectBandcampProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://bandcamp.com/search?q=$encodedArtist"
    }

    private fun buildDirectAmazonMusicProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://music.amazon.com/search/$encodedArtist"
    }

    private fun buildDirectLineMusicProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://music.line.me/search?keyword=$encodedArtist"
    }

    private fun buildDirectQobuzProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://www.qobuz.com/search?query=$encodedArtist"
    }

    private fun buildDirectAnghamiProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://anghami.com/search?type=artists&q=$encodedArtist"
    }

    private fun buildDirectMelonProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://www.melon.com/search/total/index?q=$encodedArtist"
    }

    private fun buildDirectGenieProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://www.genie.co.kr/search/searchMain?query=$encodedArtist"
    }

    private fun buildDirectFloProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://www.music-flo.com/search?query=$encodedArtist"
    }

    private fun buildDirectBugsProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://music.bugs.co.kr/search/integrated?q=$encodedArtist"
    }

    private fun buildDirectVibeProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://vibe.naver.com/search?query=$encodedArtist"
    }

    private fun buildDirectAwaProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://awa.fm/search?query=$encodedArtist"
    }

    private fun buildDirectZingMp3ProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://zingmp3.vn/tim-kiem?query=$encodedArtist"
    }

    private fun buildDirectNhaccuatuiProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://www.nhaccuatui.com/tim-kiem/bai-hat?q=$encodedArtist"
    }

    private fun buildDirectLangitMusikProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://langitmusik.com/search?q=$encodedArtist"
    }

    private fun buildDirectTrebelProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://trebel.io/search?q=$encodedArtist"
    }

    private fun buildDirectJioSaavnProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://www.jiosaavn.com/search/$encodedArtist"
    }

    private fun buildDirectGaanaProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://gaana.com/search/$encodedArtist"
    }

    private fun buildDirectWynkProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://wynk.in/music/search/$encodedArtist"
    }

    private fun buildDirectHungamaProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://www.hungama.com/search?q=$encodedArtist"
    }

    private fun buildDirectAudiomackProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://audiomack.com/search?q=$encodedArtist"
    }

    private fun buildDirectClaroMusicaProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://www.claromusica.com/search?q=$encodedArtist"
    }

    private fun buildDirectNugsNetProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://www.nugs.net/search?q=$encodedArtist"
    }

    private fun buildDirectMixcloudProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://www.mixcloud.com/search/$encodedArtist/"
    }

    private fun buildDirectQQMusicProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://y.qq.com/portal/search.html#keyword=$encodedArtist"
    }

    private fun buildDirectNetEaseProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://music.163.com/#/search/m/?s=$encodedArtist&type=100"
    }

    private fun buildDirectKugouProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://www.kugou.com/yy/html/search.html#$encodedArtist"
    }

    private fun buildDirectKuwoProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://www.kuwo.cn/search/list?key=$encodedArtist"
    }

    private fun buildDirectMiguProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://music.migu.cn/v3/search/search?keyword=$encodedArtist"
    }

    private fun buildDirectKuaiyinProfileUrl(metadata: MediaMetadata): String? {
        val artist = getArtistOrAuthor(metadata)?.trim() ?: return null
        if (artist.isBlank()) return null
        val encodedArtist = URLEncoder.encode(artist, StandardCharsets.UTF_8.name())
        return "https://www.poizon.com/search?keyword=$encodedArtist"
    }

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
}