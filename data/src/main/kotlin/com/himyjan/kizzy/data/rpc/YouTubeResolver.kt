/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * YouTubeResolver.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.rpc

import android.util.Log
import com.himyjan.kizzy.domain.interfaces.LogTags
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Resolves canonical video, channel, and playlist links—as well as metadata and
 * channel avatars—for YouTube and YMusic media sessions.
 *
 * Avoids unreliable search pages or guessed `@handle` URLs by extracting canonical
 * identifiers, querying YouTube's oEmbed endpoint, and parsing watch/channel pages
 * only when channel IDs or avatars are required.
 */
object YouTubeResolver {

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Resolved metadata for a YouTube video.
     */
    data class Video(
        val watchUrl: String,
        val channelUrl: String,
        val title: String,
        val thumbnailUrl: String,
        /** Avatar URL of the uploader/channel, or empty when not found. */
        val avatarUrl: String = "",
        /** True when the uploader appears to be a single channel rather than a multi-artist credit. */
        val isSingleChannel: Boolean = false,
        /** True for auto-generated "Artist - Topic" label uploaders, not the artist's own channel. */
        val isTopicChannel: Boolean = false,
    )

    /**
     * A channel resolved by searching for an artist name.
     *
     * YouTube Music tracks are often uploaded by generic topic channels (e.g.
     * `@music9453songyinyue`) that have nothing to do with the credited artist, so the
     * video uploader cannot be used as the artist's channel link or avatar.
     */
    data class ArtistChannel(
        /** Canonical direct channel URL, e.g. `https://www.youtube.com/channel/UC...`. */
        val channelUrl: String,
        /** Avatar URL extracted from the search result, when available. */
        val avatarUrl: String? = null,
        /** Display name of the matched channel. */
        val name: String = "",
    )

    /**
     * Normalized display metadata derived from raw YouTube/media fields.
     */
    data class NormalizedYouTubeMeta(
        val title: String? = null,
        val primaryArtistOrChannel: String? = null,
        val hostingChannel: String? = null,
        val isMultiChannelHint: Boolean = false,
    )

    private const val OEMBED_URL = "https://www.youtube.com/oembed"
    private const val YT_MUSIC_INNERTUBE_SEARCH = "https://music.youtube.com/youtubei/v1/search"
    private const val SEARCH_URL_PREFIX = "https://www.youtube.com/results?search_query="
    private const val WATCH_URL_PREFIX = "https://www.youtube.com/watch?v="
    private const val SHORT_URL_PREFIX = "https://youtu.be/"
    private const val CHANNEL_URL_PREFIX = "https://www.youtube.com/channel/"
    private const val HANDLE_URL_PREFIX = "https://www.youtube.com/@"
    private const val PLAYLIST_URL_PREFIX = "https://www.youtube.com/playlist?list="
    private const val CANONICAL_YT_ORIGIN = "https://www.youtube.com"

    private const val MIN_VIDEO_ID_LENGTH = 10
    private const val MAX_VIDEO_ID_LENGTH = 12
    private const val CHANNEL_ID_PREFIX = "UC"
    private const val CHANNEL_ID_LENGTH = 24
    private const val MIN_CHANNEL_ID_LENGTH = 22
    private const val MIN_HANDLE_LENGTH = 3
    private const val MAX_HANDLE_LENGTH = 30
    private const val MIN_PLAYLIST_ID_LENGTH = 10

    private const val MAX_CACHE_ENTRIES = 256
    private const val AVATAR_CACHE_TTL_MS = 10L * 60L * 1_000L
    private const val NEGATIVE_CACHE_TTL_MS = 2L * 60L * 1_000L
    // A 200 response whose HTML did not match (bot-check page, A/B layout change) is a
    // transient parse miss, not a dead endpoint. Keep the retry window short so channel
    // icons and channel URLs recover in seconds instead of after the long failure backoff.
    private const val PARSE_MISS_CACHE_TTL_MS = 15L * 1_000L
    private const val POSITIVE_CACHE_TTL_MS = 30L * 60L * 1_000L

    private val VIDEO_ID_LENGTH_RANGE: IntRange = MIN_VIDEO_ID_LENGTH..MAX_VIDEO_ID_LENGTH
    private val HANDLE_LENGTH_RANGE: IntRange = MIN_HANDLE_LENGTH..MAX_HANDLE_LENGTH

    private val YOUTUBE_FAMILY_DOMAINS = listOf("youtube.com", "youtu.be", "ymusicapp.com")
    private val VIDEO_PATH_MARKERS = listOf("/shorts/", "/live/", "/embed/", "/watch/")
    private val LEGACY_CHANNEL_MARKERS = listOf("/c/", "/user/")

    // Matches "videoId":"ID" and escaped variants (\"videoId\":\"ID\") inside ytInitialData payloads.
    private val VIDEO_ID_PATTERN = Regex("""\\?"videoId\\?":\\?"([A-Za-z0-9_-]{10,12})\\?"""")

    // Parses individual videoRenderer cards from a YouTube search-results page so the result
    // can be matched against the requested title/artist instead of blindly taking the first
    // videoId on the page (which may be an ad, Short, or loosely related video).
    private val VIDEO_RENDERER_SPLIT = "\"videoRenderer\":"
    private val VIDEO_ID_IN_BLOCK_REGEX = Regex("\"videoId\":\"([A-Za-z0-9_-]{11})\"")
    private val VIDEO_TITLE_RUNS_REGEX = Regex("\"title\":\\{\"runs\":\\[\\{\"text\":\"((?:[^\"\\\\]|\\\\.)*)\"")
    private val VIDEO_TITLE_SIMPLE_REGEX = Regex("\"title\":\\{\"simpleText\":\"((?:[^\"\\\\]|\\\\.)*)\"")
    private val VIDEO_OWNER_RUNS_REGEX = Regex("\"(?:ownerText|longBylineText|shortBylineText)\":\\{\"runs\":\\[\\{\"text\":\"((?:[^\"\\\\]|\\\\.)*)\"")

    private data class VideoSearchCandidate(
        val videoId: String,
        val title: String,
        val owner: String,
    )

    // Matches the "official artist card" on a YouTube search-results page and captures the
    // channel display name, its canonical channel id, and its avatar. The bounded gaps keep
    // the match inside a single card instead of bleeding into neighbouring results.
    private val ARTIST_CHANNEL_PATTERN = Regex(
        """"officialCardViewModel":\{[\s\S]{0,800}?"content":"([^"]+)"[\s\S]{0,6000}?"browseEndpoint":\{"browseId":"(UC[A-Za-z0-9_-]{20,})"[\s\S]{0,3000}?"contentPreviewImageViewModel":\{"image":\{"sources":\[\{"url":"(https://yt3[^"]+)""",
    )

    // Matches channel IDs in both JSON payloads and HTML meta/itemprop attributes.
    private val CHANNEL_ID_PATTERN =
        Regex("""(?:"channelId"\s*:\s*"|itemprop=["']channelId["']\s+content=["'])(UC[A-Za-z0-9_-]{20,})""")

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0.0.0 Safari/537.36"
    private const val CONSENT_COOKIE = "SOCS=CAISNQgDEitib3FfaWRlbnRpdHlmcm9udGVuZHVpX2EwMjAyMzExMDIxMklQ"
    private const val AVATAR_SIZE_SUFFIX = "=s240-c-k-c0x00ffffff-no-rj"

    @Volatile
    private var client: HttpClient = HttpClient(OkHttp) {
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            requestTimeoutMillis = 30_000
            socketTimeoutMillis = 30_000
        }
        engine {
            config {
                followRedirects(true)
                retryOnConnectionFailure(true)
            }
        }
        expectSuccess = false
    }

    /**
     * Replaces or attaches the shared [HttpClient] (useful for DI and unit testing so
     * `lookupChannelAvatar` reuses a configured client instead of creating one per call).
     */
    fun attachClient(client: HttpClient) {
        this.client = client
    }

    private data class TimedEntry<T>(val value: T, val timestamp: Long)

    private val videoCache = ConcurrentHashMap<String, TimedEntry<Video>>()
    private val failedLookups = ConcurrentHashMap<String, TimedEntry<Boolean>>()
    private val channelAvatarCache = ConcurrentHashMap<String, TimedEntry<String?>>()
    // Separate failure map so a cached "no avatar" is distinguishable from a cache miss.
    // A cached null in channelAvatarCache cannot be read by getCached() (?.let skips null),
    // which made every tick re-download the same page (e.g. non-YouTube channel URLs).
    private val channelAvatarFailures = ConcurrentHashMap<String, TimedEntry<Boolean>>()
    // Artist -> canonical channel (direct link + avatar), resolved via a name lookup. Keeps
    // the per-tick presence loop from re-searching YouTube for the same artist.
    private val artistChannelCache = ConcurrentHashMap<String, TimedEntry<ArtistChannel>>()
    private val artistChannelFailures = ConcurrentHashMap<String, TimedEntry<Boolean>>()

    // Pre-compiled and ordered from most specific (channel owner avatar) to broader fallbacks.
    private val CHANNEL_AVATAR_REGEXES: List<Regex> = listOf(
        Regex(""""avatar"\s*:\s*\{[\s\S]{0,500}?"url"\s*:\s*"(https://yt3[^"]+)"[\s\S]{0,500}?"a11yLabel"\s*:\s*"Go to channel""""),
        Regex(""""avatarViewModel"\s*:\s*\{[\s\S]{0,300}?"sources"\s*:\s*\[\{\s*"url"\s*:\s*"(https://yt3[^"]+)""""),
        Regex("""avatar[\s\S]{0,300}?(https://yt3[^"]+)"""),
    )

    private val ymusicHostRegex = Regex("(?i)^(?:https?://)?(?:www\\.)?ymusicapp\\.com")
    private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{10,12}$")
    private val HANDLE_REGEX = Regex("^[A-Za-z0-9._-]+$")
    private val COLLAB_SEPARATOR_REGEX = Regex("""\b(feat\.?|ft\.?|x|vs\.?)\b|[&,]""", RegexOption.IGNORE_CASE)

    /**
     * Clears all in-memory YouTube resolution caches. Call when the app moves to background
     * or memory is tight so a stale negative entry or a wrong video/channel avatar resolved
     * earlier (e.g. a topic-channel uploader) cannot linger across track switches.
     */
    fun clearCaches() {
        videoCache.clear()
        failedLookups.clear()
        channelAvatarCache.clear()
        channelAvatarFailures.clear()
        artistChannelCache.clear()
        artistChannelFailures.clear()
    }

    private fun <K, V> pruneIfNeeded(
        map: ConcurrentHashMap<K, TimedEntry<V>>,
        ttlMs: Long,
        now: Long,
    ) {
        if (map.size < MAX_CACHE_ENTRIES) return
        val iterator = map.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (now - entry.timestamp > ttlMs) {
                iterator.remove()
            }
        }
        while (map.size >= MAX_CACHE_ENTRIES) {
            val oldestKey = map.entries.minByOrNull { it.value.timestamp }?.key ?: break
            map.remove(oldestKey)
        }
    }

    private fun <K, V> getCached(
        map: ConcurrentHashMap<K, TimedEntry<V>>,
        key: K,
        ttlMs: Long,
    ): V? {
        val entry = map[key] ?: return null
        if (System.currentTimeMillis() - entry.timestamp > ttlMs) {
            map.remove(key, entry)
            return null
        }
        return entry.value
    }

    private fun <K, V> putCached(
        map: ConcurrentHashMap<K, TimedEntry<V>>,
        key: K,
        value: V,
        ttlMs: Long,
    ) {
        val now = System.currentTimeMillis()
        pruneIfNeeded(map, ttlMs, now)
        map[key] = TimedEntry(value, now)
    }

    /**
     * Returns `true` if [id] looks like a valid YouTube video identifier while
     * rejecting blank values, placeholder strings, or sentinel tokens.
     */
    fun isValidVideoId(id: String?): Boolean {
        if (id.isNullOrBlank()) return false
        val clean = id.trim()
        if (clean.contains("YtVideo", ignoreCase = true) || clean.contains("___")) return false
        return clean.length in VIDEO_ID_LENGTH_RANGE && clean.matches(VIDEO_ID_REGEX)
    }

    /**
     * Stricter check for *unstructured* video IDs (bare metadata values, `youtu.be/<id>`
     * links, manual overrides). YouTube IDs are random base64url strings and essentially
     * always include a digit, `_`, or `-`; requiring that rejects plain alphabetic artist
     * or track names (e.g. "Harusaruhi", "GARASUMIYA") that previously produced bogus
     * `https://youtu.be/<name>` links and 404 `i.ytimg.com/vi/<name>/...` thumbnails.
     * Structured sources (`?v=`, `/shorts/`, JSON `videoId`) still use [isValidVideoId].
     */
    fun isValidBareVideoId(id: String?): Boolean =
        isValidVideoId(id) && id!!.trim().any { it.isDigit() || it == '_' || it == '-' }

    /**
     * Returns `true` when [url] points to YouTube, `youtu.be`, or YMusic (including subdomains).
     */
    fun isYoutubeFamilyUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val candidate = normalizeScheme(url.trim())
        val host = runCatching { URI(candidate).host?.lowercase() }.getOrNull() ?: return false
        return YOUTUBE_FAMILY_DOMAINS.any { domain ->
            host == domain || host.endsWith(".$domain")
        }
    }

    /**
     * Normalizes YMusic wrapper URLs to canonical `https://www.youtube.com` URLs.
     */
    fun unwrapYmusicUrl(url: String): String =
        url.replace(ymusicHostRegex, CANONICAL_YT_ORIGIN)

    /**
     * Converts a YouTube/YMusic URL into its canonical RPC link:
     * - Video -> `https://youtu.be/<id>` (only when the video ID is valid)
     * - Channel -> `https://www.youtube.com/channel/<id>` or `https://www.youtube.com/@<handle>`
     * - Playlist -> `https://www.youtube.com/playlist?list=<id>`
     */
    fun toRpcUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val trimmed = url.trim()
        if (!isYoutubeFamilyUrl(trimmed)) return null

        val unwrapped = unwrapYmusicUrl(trimmed)

        if (isMalformedShortUrl(trimmed) || isMalformedShortUrl(unwrapped)) {
            return null
        }
        extractVideoId(unwrapped)?.let { id ->
            if (isValidVideoId(id)) return "$SHORT_URL_PREFIX$id"
        }
        extractVideoId(trimmed)?.let { id ->
            if (isValidVideoId(id)) return "$SHORT_URL_PREFIX$id"
        }

        extractChannelUrl(unwrapped)?.let { return it }
        extractChannelUrl(trimmed)?.let { return it }

        extractPlaylistId(unwrapped)?.let { return "$PLAYLIST_URL_PREFIX$it" }
        extractPlaylistId(trimmed)?.let { return "$PLAYLIST_URL_PREFIX$it" }

        return null
    }

    private fun isMalformedShortUrl(url: String): Boolean {
        val candidate = normalizeScheme(url.trim())
        val host = runCatching { URI(candidate).host?.lowercase() }.getOrNull() ?: return false
        if (host != "youtu.be" && !host.endsWith(".youtu.be")) return false
        return extractShortVideoId(url) == null
    }

    /**
     * Keeps only explicit `http://` or `https://` URLs so non-HTTP schemes never leak into RPC fields.
     */
    fun sanitizeHttpsUrl(url: String?): String? =
        url?.trim()?.takeIf {
            it.startsWith("https://", ignoreCase = true) ||
                it.startsWith("http://", ignoreCase = true)
        }

    private fun directUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val trimmed = url.trim()
        if (isBareChannelId(trimmed)) return channelUrl(trimmed)
        if (isValidBareVideoId(trimmed)) return "$SHORT_URL_PREFIX$trimmed"

        if (trimmed.startsWith("@")) {
            val handle = trimmed.removePrefix("@")
            if (isValidHandle(handle)) return "$HANDLE_URL_PREFIX$handle"
        }

        if (isMalformedShortUrl(trimmed)) return null

        // YouTube family URLs must always resolve to a concrete video, channel, or playlist
        // link. Never pass a bare homepage (e.g. https://music.youtube.com/) through as a
        // "direct" media URL — clickable RPC slots must point at the actual track/channel.
        if (isYoutubeFamilyUrl(trimmed)) {
            return toRpcUrl(trimmed)?.let(::sanitizeHttpsUrl)
        }

        toRpcUrl(trimmed)?.let { return sanitizeHttpsUrl(it) }

        val plain = sanitizeHttpsUrl(trimmed) ?: return null
        val lower = plain.lowercase()
        if (lower.contains("/results?") ||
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
        ) {
            return null
        }
        return plain
    }

    private fun isBareChannelId(value: String): Boolean =
        value.length == CHANNEL_ID_LENGTH &&
            value.startsWith(CHANNEL_ID_PREFIX) &&
            value.substring(CHANNEL_ID_PREFIX.length).all { it.isLetterOrDigit() || it == '_' || it == '-' }

    fun primaryMediaUrl(mediaUrl: String?, albumUrl: String?, channelUrl: String?): String? =
        directUrl(mediaUrl) ?: directUrl(albumUrl) ?: directUrl(channelUrl)

    fun largeImageUrl(
        mediaUrl: String?,
        albumUrl: String?,
        playlistUrl: String?,
    ): String? = directUrl(albumUrl) ?: directUrl(playlistUrl) ?: directUrl(mediaUrl)

    private fun extractShortVideoId(url: String): String? {
        if (!url.contains("youtu.be/", ignoreCase = true)) return null
        val afterShort = url.substringAfterLast("youtu.be/", "").trimStart('/')
        val candidate = afterShort
            .substringBefore('?')
            .substringBefore('&')
            .substringBefore('#')
            .trim()
        val idSegment = candidate.substringBefore('/')
        return idSegment.takeIf(::isValidBareVideoId)
    }

    /**
     * Extracts a valid YouTube video ID from a bare ID, watch URL (`?v=`), short link (`youtu.be/`),
     * or path segment (`/shorts/`, `/live/`, `/embed/`, `/watch/`).
     */
    fun extractVideoId(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        if (isValidBareVideoId(trimmed)) return trimmed

        val unwrapped = unwrapYmusicUrl(trimmed)
        val lower = unwrapped.lowercase()
        if (lower.contains("/channel/") || lower.contains("/playlist?") || lower.contains("/playlist/")) {
            return null
        }

        extractQueryParam(unwrapped, "v")?.let { id ->
            val clean = id.trim()
            if (isValidVideoId(clean)) return clean
        }

        extractShortVideoId(unwrapped)?.let { return it }
        extractShortVideoId(trimmed)?.let { return it }

        for (marker in VIDEO_PATH_MARKERS) {
            if (unwrapped.contains(marker, ignoreCase = true)) {
                val id = segmentAfterIgnoreCase(unwrapped, marker)
                if (isValidVideoId(id)) return id
            }
        }

        return null
    }

    /**
     * Extracts a `UC...` channel ID from a YouTube-family `/channel/` URL.
     */
    fun extractChannelId(url: String): String? {
        val unwrapped = unwrapYmusicUrl(url)
        if (unwrapped.isEmpty() || !isYoutubeFamilyUrl(unwrapped)) return null
        if (!unwrapped.contains("/channel/", ignoreCase = true)) return null

        val id = segmentAfterIgnoreCase(unwrapped, "/channel/")
        return id.takeIf {
            it.isNotBlank() &&
                it.startsWith(CHANNEL_ID_PREFIX) &&
                it.length >= MIN_CHANNEL_ID_LENGTH
        }
    }

    /**
     * Extracts a canonical channel URL from `/channel/`, `/@handle`, `/c/`, or `/user/` URLs.
     */
    fun extractChannelUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val unwrapped = unwrapYmusicUrl(url)
        if (unwrapped.isEmpty() || !isYoutubeFamilyUrl(unwrapped)) return null
        val lower = unwrapped.lowercase()

        if (lower.contains("/channel/")) {
            val id = segmentAfterIgnoreCase(unwrapped, "/channel/")
            if (id.startsWith("@")) {
                val handle = id.removePrefix("@")
                if (isValidHandle(handle)) return "$HANDLE_URL_PREFIX$handle"
            }
            if (id.startsWith(CHANNEL_ID_PREFIX) && id.length >= MIN_CHANNEL_ID_LENGTH) {
                return "$CHANNEL_URL_PREFIX$id"
            }
            return null
        }

        val atIndex = lower.indexOf("/@")
        if (atIndex != -1) {
            val handle = unwrapped.substring(atIndex + 2)
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('&')
                .substringBefore('#')
                .trim()
            if (isValidHandle(handle)) return "$HANDLE_URL_PREFIX$handle"
            return null
        }

        for (marker in LEGACY_CHANNEL_MARKERS) {
            if (lower.contains(marker)) {
                val name = segmentAfterIgnoreCase(unwrapped, marker)
                if (name.isNotBlank()) return "$CANONICAL_YT_ORIGIN$marker$name"
            }
        }

        return null
    }

    private fun isValidHandle(handle: String): Boolean =
        handle.length in HANDLE_LENGTH_RANGE && handle.matches(HANDLE_REGEX)

    /**
     * Extracts a playlist ID from the `list` query parameter of a YouTube-family URL.
     */
    fun extractPlaylistId(url: String): String? {
        val unwrapped = unwrapYmusicUrl(url)
        if (unwrapped.isEmpty() || !isYoutubeFamilyUrl(unwrapped)) return null
        val id = extractQueryParam(unwrapped, "list")?.trim() ?: return null
        return id.takeIf { it.isNotEmpty() && it.length >= MIN_PLAYLIST_ID_LENGTH }
    }

    /**
     * Builds the canonical watch URL for [videoId].
     */
    fun watchUrl(videoId: String): String = "$WATCH_URL_PREFIX$videoId"

    /**
     * Looks up video metadata from a YouTube URL.
     */
    suspend fun lookup(url: String): Video? {
        val videoId = extractVideoId(url) ?: return null
        return lookupById(videoId)
    }

    /**
     * Searches YouTube for [title] and optional [artist], caching positive and negative results.
     */
    suspend fun lookupByTitle(
        title: String,
        artist: String? = null,
        preferYouTubeMusic: Boolean = false,
    ): Video? {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return null
        val cleanArtist = artist?.trim().orEmpty()
        val key = "$cleanTitle::$cleanArtist::$preferYouTubeMusic"

        getCached(videoCache, key, POSITIVE_CACHE_TTL_MS)?.let { return it }
        if (getCached(failedLookups, key, NEGATIVE_CACHE_TTL_MS) == true) return null

        return try {
            val query = if (cleanArtist.isEmpty()) cleanTitle else "$cleanTitle $cleanArtist"
            val videoId = scrapeBestVideoId(query, cleanTitle, cleanArtist, preferYouTubeMusic)
            val video = videoId?.let { lookupById(it) }
            if (video != null) {
                putCached(videoCache, key, video, POSITIVE_CACHE_TTL_MS)
            } else {
                // Search returned 200 but no usable match: retry soon instead of pinning
                // the failure for the full backoff window.
                putCached(failedLookups, key, true, PARSE_MISS_CACHE_TTL_MS)
            }
            video
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            putCached(failedLookups, key, true, NEGATIVE_CACHE_TTL_MS)
            null
        }
    }

    private suspend fun scrapeBestVideoId(
        query: String,
        title: String,
        artist: String,
        preferYouTubeMusic: Boolean,
    ): String? {
        val encoded = withContext(Dispatchers.IO) {
            URLEncoder.encode(query, StandardCharsets.UTF_8.name())
        }
        // YT Music's InnerTube search API is the authoritative source and returns the exact
        // playing track as the first result (public HTML search often omits it entirely,
        // e.g. "Liar" b6dD0w7sZZM, or lists unrelated songs with the same title).
        if (preferYouTubeMusic) {
            searchYouTubeMusicInnerTube(query, title, artist)?.let { return it }
        }
        // YouTube Music search returns the album/track upload. Regular youtube.com search
        // often surfaces live versions, MVs, or re-uploads first (e.g. "Signal" picked a
        // different video than YT Music's F58QUS4pMSg), so YT Music sessions search YTM.
        val searchUrl = if (preferYouTubeMusic) {
            "https://music.youtube.com/search?q=$encoded"
        } else {
            "$SEARCH_URL_PREFIX$encoded"
        }
        val response = client.get(searchUrl) {
            headers.append("User-Agent", USER_AGENT)
            headers.append("Accept-Language", "en-US,en;q=0.9")
            // Without the consent cookie YouTube can redirect searches through an
            // endless consent loop ("Too many follow-up requests: 21"), which makes
            // title lookups — and therefore channel avatars — fail entirely.
            headers.append("Cookie", CONSENT_COOKIE)
        }
        if (response.status.value !in 200..299) return null
        // YouTube Music escapes JSON quotes as \x22; without decoding, videoId patterns and
        // renderer splits never match and every YT Music track lost its direct link.
        val html = decodeYouTubeHexEscapes(response.bodyAsText())
        if (preferYouTubeMusic) {
            selectCardShelfVideoId(html, title, artist)?.let { return it }
        }
        return selectBestVideoId(html, title, artist)
            ?: if (preferYouTubeMusic) selectBestMusicVideoId(html, title, artist) else null
    }

    /** Decodes `\xNN` JSON escapes used by YouTube/YT Music HTML payloads. */
    private fun decodeYouTubeHexEscapes(html: String): String {
        if (!html.contains("\\x")) return html
        return Regex("""\\x([0-9A-Fa-f]{2})""").replace(html) { match ->
            match.groupValues[1].toInt(16).toChar().toString()
        }
    }

    /**
     * Searches YouTube Music via its public InnerTube `WEB_REMIX` endpoint, which returns
     * the exact track as the first result even when the HTML search page does not.
     */
    private suspend fun searchYouTubeMusicInnerTube(
        query: String,
        title: String,
        artist: String,
    ): String? {
        return try {
            val body = """{"context":{"client":{"clientName":"WEB_REMIX","clientVersion":"1.20241201.01.00","hl":"en","gl":"US"}},"query":"${query.escapeJson()}"}"""
            val response = client.post("$YT_MUSIC_INNERTUBE_SEARCH?prettyPrint=false") {
                contentType(ContentType.Application.Json)
                headers.append("User-Agent", USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9")
                setBody(body)
            }
            if (response.status.value !in 200..299) return null
            val html = decodeYouTubeHexEscapes(response.bodyAsText())
            // The "top result" card (musicCardShelfRenderer) links straight to the exact
            // playing track; list results below may contain unrelated same-title songs.
            selectCardShelfVideoId(html, title, artist)
                ?: selectBestMusicVideoId(html, title, artist)
                ?: VIDEO_ID_PATTERN.find(html)?.groupValues?.getOrNull(1)?.takeIf(::isValidVideoId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun String.escapeJson(): String = buildString(length + 8) {
        for (ch in this@escapeJson) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    /** Album playlist URL and per-title track ids resolved from YouTube Music. */
    data class AlbumTracks(val playlistUrl: String?, val trackIdsByTitle: Map<String, String>)

    /**
     * Resolves a YouTube Music album (by artist + album name) into its playable album
     * playlist URL and track video ids. Album tracks are often absent from public search
     * but present in the album's own browse response.
     */
    suspend fun lookupAlbumTracks(artist: String?, album: String): AlbumTracks? {
        val cleanAlbum = album.trim()
        if (cleanAlbum.isEmpty()) return null
        return try {
            val query = listOfNotNull(artist?.trim()?.takeIf { it.isNotEmpty() }, cleanAlbum)
                .joinToString(" ")
            val searchHtml = innerTubeSearch(query) ?: return null
            val playlistId = Regex("(OLAK5uy_[A-Za-z0-9_-]{10,})")
                .find(searchHtml)?.groupValues?.getOrNull(1)
            val browseId = Regex("(MPRE[a-zA-Z0-9_-]{6,})")
                .find(searchHtml)?.groupValues?.getOrNull(1)
            val playlistUrl = playlistId?.let { "https://music.youtube.com/playlist?list=$it" }
            val tracks = if (browseId != null) albumTrackIds(browseId) else emptyMap()
            if (playlistUrl == null && tracks.isEmpty()) return null
            AlbumTracks(playlistUrl, tracks)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Resolves a YouTube Music playlist URL by name (e.g. when the session exposes a
     * playlist title but no id). Returns the direct `music.youtube.com/playlist` link.
     */
    suspend fun lookupPlaylistUrl(artist: String?, playlistName: String): String? {
        val cleanName = playlistName.trim()
        if (cleanName.isEmpty()) return null
        return try {
            val query = listOfNotNull(artist?.trim()?.takeIf { it.isNotEmpty() }, cleanName)
                .joinToString(" ")
            val html = innerTubeSearch(query) ?: return null
            val playlistId = Regex("((?:VL|OLAK5uy_|PL|RD)[A-Za-z0-9_-]{10,})")
                .findAll(html)
                .map { it.groupValues[1] }
                .firstOrNull { id -> id.startsWith("OLAK5uy_") || id.startsWith("VLPL") || id.startsWith("VLOLAK") }
                ?.removePrefix("VL")
                ?: Regex("(OLAK5uy_[A-Za-z0-9_-]{10,})").find(html)?.groupValues?.getOrNull(1)
                ?: return null
            "https://music.youtube.com/playlist?list=$playlistId"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun albumTrackIds(browseId: String): Map<String, String> {
        val body = """{"context":{"client":{"clientName":"WEB_REMIX","clientVersion":"1.20241201.01.00","hl":"en","gl":"US"}},"browseId":"${browseId.escapeJson()}"}"""
        val response = client.post("https://music.youtube.com/youtubei/v1/browse?prettyPrint=false") {
            contentType(ContentType.Application.Json)
            headers.append("User-Agent", USER_AGENT)
            setBody(body)
        }
        if (response.status.value !in 200..299) return emptyMap()
        val html = decodeYouTubeHexEscapes(response.bodyAsText())
        val result = mutableMapOf<String, String>()
        for (block in html.split("\"musicResponsiveListItemRenderer\":").drop(1)) {
            val id = Regex("\"videoId\":\"([A-Za-z0-9_-]{10,12})\"")
                .find(block.take(6000))?.groupValues?.getOrNull(1)
                ?.takeIf(::isValidVideoId) ?: continue
            val title = Regex("\"text\":\"((?:[^\"\\\\]|\\\\.)*)\"")
                .find(block.take(4000))?.groupValues?.getOrNull(1)
                ?.let(::unescapeSearchText) ?: continue
            val key = normalizeArtistName(title)
            if (key.isNotEmpty()) result.putIfAbsent(key, id)
        }
        return result
    }

    private suspend fun innerTubeSearch(query: String): String? {
        val body = """{"context":{"client":{"clientName":"WEB_REMIX","clientVersion":"1.20241201.01.00","hl":"en","gl":"US"}},"query":"${query.escapeJson()}"}"""
        val response = client.post("$YT_MUSIC_INNERTUBE_SEARCH?prettyPrint=false") {
            contentType(ContentType.Application.Json)
            headers.append("User-Agent", USER_AGENT)
            headers.append("Accept-Language", "en-US,en;q=0.9")
            setBody(body)
        }
        if (response.status.value !in 200..299) return null
        return decodeYouTubeHexEscapes(response.bodyAsText())
    }

    /**
     * Picks the video id from YouTube Music's "top result" card
     * (`musicCardShelfRenderer`), which links the exact track via `watchEndpoint`.
     */
    internal fun selectCardShelfVideoId(html: String, title: String, artist: String?): String? {
        val block = html.substringAfter("\"musicCardShelfRenderer\":", "")
            .takeIf { it.isNotBlank() } ?: return null
        val id = Regex("\"videoId\":\"([A-Za-z0-9_-]{10,12})\"")
            .find(block.take(8000))?.groupValues?.getOrNull(1)
            ?.takeIf(::isValidVideoId) ?: return null
        val texts = Regex("\"text\":\"((?:[^\"\\\\]|\\\\.)*)\"")
            .findAll(block.take(4000))
            .map { unescapeSearchText(it.groupValues[1]) }
            .joinToString(" ")
        val normText = normalizeArtistName(texts)
        val normTitle = normalizeArtistName(title)
        val normArtist = normalizeArtistName(artist.orEmpty())
        val titleOk = normTitle.isEmpty() || normText.contains(normTitle)
        val artistOk = normArtist.isEmpty() || normText.contains(normArtist)
        return id.takeIf { titleOk && artistOk }
    }

    /**
     * Picks the best candidate from YouTube Music markup, whose entries use
     * `musicResponsiveListItemRenderer` blocks instead of `videoRenderer`.
     */
    internal fun selectBestMusicVideoId(html: String, title: String, artist: String?): String? {
        val cleaned = html.replace("""\/""", "/").replace("""\u0026""", "&").replace("&amp;", "&")
        val blocks = cleaned.split("\"musicResponsiveListItemRenderer\":").drop(1)
        if (blocks.isEmpty()) return null
        val normTitle = normalizeArtistName(title)
        val normArtist = normalizeArtistName(artist.orEmpty())
        data class Candidate(val id: String, val text: String, val albumTrack: Boolean)
        val candidates = blocks.mapNotNull { block ->
            val id = VIDEO_ID_PATTERN.find(block)?.groupValues?.getOrNull(1)
                ?.takeIf(::isValidVideoId) ?: return@mapNotNull null
            val texts = Regex("\"text\":\"((?:[^\"\\\\]|\\\\.)*)\"")
                .findAll(block.take(6000))
                .map { unescapeSearchText(it.groupValues[1]) }
                .toList()
            // MUSIC_VIDEO_TYPE_ATV marks the official album/track upload YT Music plays.
            val albumTrack = block.contains("MUSIC_VIDEO_TYPE_ATV")
            Candidate(id, texts.joinToString(" "), albumTrack)
        }.sortedByDescending { it.albumTrack }
        return candidates.firstOrNull { cand ->
            val text = normalizeArtistName(cand.text)
            (normTitle.isEmpty() || text.contains(normTitle)) &&
                (normArtist.isEmpty() || text.contains(normArtist))
        }?.id
            ?: candidates.firstOrNull { cand ->
                val text = normalizeArtistName(cand.text)
                normTitle.isNotEmpty() && text.contains(normTitle)
            }?.id
    }

    /**
     * Picks the search result whose title/owner best matches the requested [title] and
     * [artist]. Exposed internally so the selection can be unit-tested offline.
     */
    internal fun selectBestVideoId(html: String, title: String, artist: String? = null): String? {
        val cleaned = html.replace("""\/""", "/").replace("""\u0026""", "&").replace("&amp;", "&")
        val allCandidates = parseVideoCandidates(cleaned)
        // Prefer the artist's own channel over auto-generated "Label - Topic" uploads.
        val nonTopic = allCandidates.filterNot { isTopicChannelName(it.owner) }
        val candidates = nonTopic.ifEmpty { allCandidates }
        val normTitle = normalizeArtistName(title)
        val normArtist = normalizeArtistName(artist.orEmpty())
        val minScore = when {
            normTitle.isNotEmpty() && normArtist.isNotEmpty() -> 110
            normTitle.isNotEmpty() -> 60
            else -> 1
        }
        val best = candidates
            .map { it to scoreVideoCandidate(it, title, artist.orEmpty()) }
            .filter { (cand, score) ->
                val candTitle = normalizeArtistName(cand.title)
                val candOwner = normalizeArtistName(cand.owner)
                val titleOk = normTitle.isEmpty() || candTitle == normTitle || candTitle.contains(normTitle) || normTitle.contains(candTitle)
                val artistOk = normArtist.isEmpty() || candOwner == normArtist || candOwner.contains(normArtist) || normArtist.contains(candOwner) || searchTokens(artist.orEmpty()).any { candOwner.contains(it) }
                titleOk && artistOk && score >= minScore
            }
            .maxByOrNull { it.second }
        if (best != null) return best.first.videoId
        if (candidates.isEmpty() && normArtist.isEmpty()) {
            val htmlTitle = VIDEO_TITLE_SIMPLE_REGEX.find(cleaned)?.groupValues?.getOrNull(1)
            val titleMatches = normTitle.isEmpty() || htmlTitle?.let { normalizeArtistName(it) == normTitle } == true
            if (titleMatches) {
                return VIDEO_ID_PATTERN.find(cleaned)?.groupValues?.getOrNull(1)?.takeIf(::isValidVideoId)
            }
        }
        return null
    }

    private fun parseVideoCandidates(html: String): List<VideoSearchCandidate> {
        val parts = html.split(VIDEO_RENDERER_SPLIT)
        if (parts.size <= 1) return emptyList()
        val result = mutableListOf<VideoSearchCandidate>()
        for (part in parts.drop(1)) {
            val block = part.take(12_000)
            val id = VIDEO_ID_IN_BLOCK_REGEX.find(block)?.groupValues?.getOrNull(1)
                ?.takeIf(::isValidVideoId) ?: continue
            val rawTitle = VIDEO_TITLE_RUNS_REGEX.find(block)?.groupValues?.getOrNull(1)
                ?: VIDEO_TITLE_SIMPLE_REGEX.find(block)?.groupValues?.getOrNull(1)
                ?: ""
            val rawOwner = VIDEO_OWNER_RUNS_REGEX.find(block)?.groupValues?.getOrNull(1) ?: ""
            result += VideoSearchCandidate(id, unescapeSearchText(rawTitle), unescapeSearchText(rawOwner))
        }
        return result
    }

    private fun scoreVideoCandidate(
        candidate: VideoSearchCandidate,
        title: String,
        artist: String,
    ): Int {
        val normTitle = normalizeArtistName(title)
        val normArtist = normalizeArtistName(artist)
        val candTitle = normalizeArtistName(candidate.title)
        val candOwner = normalizeArtistName(candidate.owner)
        var score = 0
        if (normTitle.isNotEmpty() && candTitle.isNotEmpty()) {
            when {
                candTitle == normTitle -> score += 100
                candTitle.contains(normTitle) || normTitle.contains(candTitle) -> score += 60
            }
            score += searchTokens(title).count { candTitle.contains(it) } * 5
        }
        if (normArtist.isNotEmpty() && candOwner.isNotEmpty()) {
            when {
                candOwner == normArtist -> score += 80
                candOwner.contains(normArtist) || normArtist.contains(candOwner) -> score += 60
            }
            score += searchTokens(artist).count { candOwner.contains(it) } * 10
        }
        if (isTopicChannelName(candidate.owner)) score -= 120
        return score
    }

    private fun searchTokens(value: String): Set<String> =
        value.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }.toSet()

    private fun unescapeSearchText(raw: String): String {
        if ('\\' !in raw) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                when (raw[i + 1]) {
                    '"' -> { out.append('"'); i += 2 }
                    '\\' -> { out.append('\\'); i += 2 }
                    '/' -> { out.append('/'); i += 2 }
                    'n' -> { out.append('\n'); i += 2 }
                    't' -> { out.append('\t'); i += 2 }
                    'u' -> {
                        val hex = raw.substring(i + 2, (i + 6).coerceAtMost(raw.length))
                        val code = hex.toIntOrNull(16)
                        if (code != null && hex.length == 4) {
                            out.append(code.toChar())
                            i += 6
                        } else {
                            out.append(ch)
                            i++
                        }
                    }
                    else -> { out.append(ch); i++ }
                }
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }

    /**
     * Resolves the artist's own channel by looking up the artist name on YouTube.
     *
     * This is required for YouTube Music tracks whose video is uploaded by a generic topic
     * channel (for example `Music9453 鬆音樂` / `@music9453songyinyue` for `陳嫺靜`). The
     * returned [ArtistChannel.channelUrl] is always a canonical channel **direct link** —
     * never a `results?search_query=...` URL — so it is safe for clickable RPC assets.
     */
    suspend fun lookupArtistChannel(
        artist: String,
        client: HttpClient = this.client,
    ): ArtistChannel? {
        val name = artist.trim()
        if (name.isEmpty()) return null
        val key = name.lowercase()
        getCached(artistChannelCache, key, POSITIVE_CACHE_TTL_MS)?.let { return it }
        if (getCached(artistChannelFailures, key, NEGATIVE_CACHE_TTL_MS) == true) return null

        return try {
            val encoded = withContext(Dispatchers.IO) {
                URLEncoder.encode(name, StandardCharsets.UTF_8.name())
            }
            val response = client.get("$SEARCH_URL_PREFIX$encoded") {
                headers.append("User-Agent", USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9,zh-TW;q=0.8")
                headers.append("Cookie", CONSENT_COOKIE)
            }
            if (response.status.value !in 200..299) {
                putCached(artistChannelFailures, key, true, NEGATIVE_CACHE_TTL_MS)
                return null
            }
            val result = parseArtistChannel(response.bodyAsText(), name)
            if (result != null) {
                putCached(artistChannelCache, key, result, POSITIVE_CACHE_TTL_MS)
            } else {
                // 200 with no matching channel card is usually a transient HTML/consent
                // variation, not a dead artist. Retry quickly on the next presence ticks.
                putCached(artistChannelFailures, key, true, PARSE_MISS_CACHE_TTL_MS)
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            putCached(artistChannelFailures, key, true, NEGATIVE_CACHE_TTL_MS)
            null
        }
    }

    /** Parses the first official channel card whose display name matches [artist]. */
    internal fun parseArtistChannel(html: String, artist: String): ArtistChannel? {
        val cleaned = html.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
        val needle = normalizeArtistName(artist)
        for (match in ARTIST_CHANNEL_PATTERN.findAll(cleaned)) {
            val name = match.groupValues[1].trim()
            val channelId = match.groupValues[2]
            // Ignore unrelated channels returned alongside the artist (covers / fan pages).
            val matchedName = normalizeArtistName(name)
            if (matchedName != needle && !matchedName.contains(needle) && !needle.contains(matchedName)) continue
            val channelUrl = channelUrl(channelId)
            val avatarUrl = match.groupValues[3].trim()
                .trimEnd(',', ';', '"', '\'', ')', ']')
                .takeIf { it.startsWith("https://yt3.ggpht.com/") || it.startsWith("https://yt3.googleusercontent.com/") }
            return ArtistChannel(channelUrl = channelUrl, avatarUrl = avatarUrl, name = name)
        }
        return null
    }

    private fun normalizeArtistName(name: String): String =
        name.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")

    /**
     * Resolves video metadata via YouTube's oEmbed endpoint, enriched with a canonical channel URL.
     */
    suspend fun lookupById(videoId: String): Video? {
        if (!isValidVideoId(videoId)) return null
        getCached(videoCache, videoId, POSITIVE_CACHE_TTL_MS)?.let { return it }
        if (getCached(failedLookups, videoId, NEGATIVE_CACHE_TTL_MS) == true) return null

        return try {
            val target = watchUrl(videoId)
            val encodedTarget = withContext(Dispatchers.IO) {
                URLEncoder.encode(target, StandardCharsets.UTF_8.name())
            }
            val response = client.get("$OEMBED_URL?url=$encodedTarget&format=json") {
                headers.append("User-Agent", USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9")
                headers.append("Cookie", CONSENT_COOKIE)
            }
            if (response.status.value !in 200..299) {
                putCached(failedLookups, videoId, true, NEGATIVE_CACHE_TTL_MS)
                return null
            }

            val body = response.bodyAsText()
            val obj = json.parseToJsonElement(body).jsonObject

            val authorName = obj["author_name"]?.jsonPrimitive?.content.orEmpty()
            val authorUrl = obj["author_url"]?.jsonPrimitive?.content
            val thumbnail = obj["thumbnail_url"]?.jsonPrimitive?.content
            val title = obj["title"]?.jsonPrimitive?.content
            val normalizedAuthorUrl = authorUrl?.let {
                extractChannelUrl(it) ?: extractChannelId(it)?.let(::channelUrl) ?: normalizeChannelUrl(it)
            }
            val channelUrl = normalizedAuthorUrl
                ?: lookupChannelId(videoId)?.let(::channelUrl)
            val singleChannel = authorName.isNotBlank() &&
                !COLLAB_SEPARATOR_REGEX.containsMatchIn(authorName)
            val isTopicChannel = isTopicChannelName(authorName)

            Video(
                watchUrl = target,
                channelUrl = channelUrl.orEmpty(),
                title = title.orEmpty(),
                thumbnailUrl = thumbnail.orEmpty(),
                isSingleChannel = singleChannel,
                isTopicChannel = isTopicChannel,
            ).also { putCached(videoCache, videoId, it, POSITIVE_CACHE_TTL_MS) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            putCached(failedLookups, videoId, true, NEGATIVE_CACHE_TTL_MS)
            null
        }
    }

    /** True for YouTube's auto-generated label uploaders such as "The Hit House - Topic". */
    internal fun isTopicChannelName(name: String?): Boolean =
        name?.trim()?.let { trimmed ->
            trimmed.endsWith(" - Topic", ignoreCase = true) ||
                trimmed.endsWith(" - Topics", ignoreCase = true) ||
                trimmed.equals("Topic", ignoreCase = true)
        } ?: false

    private suspend fun lookupChannelId(videoId: String): String? =
        try {
            val response = client.get(watchUrl(videoId)) {
                headers.append("User-Agent", USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9")
                headers.append("Cookie", CONSENT_COOKIE)
            }
            if (response.status.value !in 200..299) null
            else CHANNEL_ID_PATTERN.find(response.bodyAsText())?.groupValues?.getOrNull(1)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    /**
     * Looks up a YouTube channel avatar URL (`yt3.ggpht.com` / `yt3.googleusercontent.com`)
     * for [videoId] using InnerTube first and falling back to watch/channel HTML parsing.
     */
    suspend fun lookupChannelAvatar(
        videoId: String,
        client: HttpClient = this.client,
    ): String? = YouTubeChannelAvatarLookup.lookupChannelAvatar(
        client = client,
        videoId = videoId,
    )

    /**
     * Extracts and caches a channel's avatar URL from its channel page.
     */
    suspend fun lookupChannelAvatarByChannelUrl(channelUrl: String?): String? {
        val cleanUrl = sanitizeHttpsUrl(channelUrl) ?: return null
        // Positive hit.
        getCached(channelAvatarCache, cleanUrl, AVATAR_CACHE_TTL_MS)?.let { return it }
        // Negative hit: a previously failed lookup (including non-YouTube pages) is cached
        // in a separate map so it can actually be consumed. Without this, a cached null is
        // invisible to getCached() and the same page is re-fetched on every presence tick.
        if (getCached(channelAvatarFailures, cleanUrl, NEGATIVE_CACHE_TTL_MS) == true) return null

        return try {
            val response = client.get(cleanUrl) {
                headers.append("User-Agent", USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9")
                headers.append("Cookie", CONSENT_COOKIE)
            }
            if (response.status.value !in 200..299) {
                putCached(channelAvatarFailures, cleanUrl, true, NEGATIVE_CACHE_TTL_MS)
                return null
            }

            val body = response.bodyAsText()
            Log.d(LogTags.YOUTUBE, "lookupChannelAvatarByChannelUrl $cleanUrl: body length=${body.length}")

            val matched = extractAvatarFromHtml(body)
            if (matched != null) {
                putCached(channelAvatarCache, cleanUrl, matched, AVATAR_CACHE_TTL_MS)
            } else {
                // Page loaded but no avatar pattern matched; retry soon rather than waiting
                // the full failure window (the schema/consent page may change at any time).
                putCached(channelAvatarFailures, cleanUrl, true, PARSE_MISS_CACHE_TTL_MS)
                Log.d(LogTags.YOUTUBE, "lookupChannelAvatarByChannelUrl $cleanUrl: no pattern matched")
            }
            matched
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Cache transient failures too so a flaky host is not retried every tick.
            putCached(channelAvatarFailures, cleanUrl, true, NEGATIVE_CACHE_TTL_MS)
            null
        }
    }

    private fun extractAvatarFromHtml(html: String): String? {
        for (regex in CHANNEL_AVATAR_REGEXES) {
            val rawAvatar = regex.find(html)?.groupValues?.getOrNull(1) ?: continue
            val unescaped = rawAvatar
                .replace("\\/", "/")
                .replace("\\u0026", "&")
                .trimEnd(',', ';', '"', '\'', ')', ']')
            val baseUrl = unescaped.substringBefore('=')
            return if (baseUrl.contains("yt3.", ignoreCase = true)) {
                "$baseUrl$AVATAR_SIZE_SUFFIX"
            } else {
                baseUrl
            }
        }
        return null
    }

    private fun channelUrl(channelId: String): String =
        "$CHANNEL_URL_PREFIX$channelId"

    private fun normalizeChannelUrl(raw: String): String {
        val decoded = runCatching {
            URLDecoder.decode(raw, StandardCharsets.UTF_8.name())
        }.getOrDefault(raw)
        return decoded.trimEnd('/')
    }

    @Suppress("unused")
    fun searchUrl(query: String): String {
        val encoded = URLEncoder.encode(query, StandardCharsets.UTF_8.name())
        return "$SEARCH_URL_PREFIX$encoded"
    }

    @Suppress("unused")
    fun normalizeYouTubeMetadata(
        rawTitle: String?,
        rawArtist: String?,
        rawChannel: String?,
        rawUploader: String?,
    ): NormalizedYouTubeMeta {
        val cleanTitle = rawTitle?.trim()?.takeIf { it.isNotEmpty() }
        val hostingChannel = (rawChannel ?: rawUploader)?.trim()?.takeIf { it.isNotEmpty() }
        val cleanArtist = rawArtist
            ?.trim()
            ?.removeSuffix(" - Topic")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val combinedText = listOfNotNull(cleanTitle, cleanArtist, hostingChannel).joinToString(" ")
        val hasCollabSeparator = COLLAB_SEPARATOR_REGEX.containsMatchIn(combinedText)

        val primaryArtistOrChannel = cleanArtist
            ?: hostingChannel?.removeSuffix(" - Topic")?.trim()?.takeIf { it.isNotEmpty() }

        return NormalizedYouTubeMeta(
            title = cleanTitle,
            primaryArtistOrChannel = primaryArtistOrChannel,
            hostingChannel = hostingChannel,
            isMultiChannelHint = hasCollabSeparator,
        )
    }

    private fun normalizeScheme(value: String): String =
        if (value.contains("://")) value else "https://$value"

    private fun segmentAfterIgnoreCase(source: String, marker: String): String {
        val idx = source.indexOf(marker, ignoreCase = true)
        if (idx == -1) return ""
        return source.substring(idx + marker.length)
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('&')
            .substringBefore('#')
            .trim()
    }

    private fun extractQueryParam(rawUrl: String, key: String): String? {
        val queryPart = rawUrl.substringAfter('?', "").substringBefore('#')
        if (queryPart.isEmpty()) return null
        val rawValue = queryPart.split('&').firstNotNullOfOrNull { pair ->
            val name = pair.substringBefore('=')
            if (name.equals(key, ignoreCase = true) && '=' in pair) {
                pair.substringAfter('=')
            } else {
                null
            }
        } ?: return null

        return runCatching {
            URLDecoder.decode(rawValue, StandardCharsets.UTF_8.name())
        }.getOrDefault(rawValue)
    }
}