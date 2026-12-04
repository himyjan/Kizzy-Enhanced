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
import io.ktor.client.statement.bodyAsText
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
    private const val POSITIVE_CACHE_TTL_MS = 30L * 60L * 1_000L

    // IntRange cannot be `const val` in Kotlin; use `val` for range checks.
    private val VIDEO_ID_LENGTH_RANGE: IntRange = MIN_VIDEO_ID_LENGTH..MAX_VIDEO_ID_LENGTH
    private val HANDLE_LENGTH_RANGE: IntRange = MIN_HANDLE_LENGTH..MAX_HANDLE_LENGTH

    private val YOUTUBE_FAMILY_DOMAINS = listOf("youtube.com", "youtu.be", "ymusicapp.com")
    private val VIDEO_PATH_MARKERS = listOf("/shorts/", "/live/", "/embed/", "/watch/")
    private val LEGACY_CHANNEL_MARKERS = listOf("/c/", "/user/")

    // Matches "videoId":"ID" and escaped variants (\"videoId\":\"ID\") inside ytInitialData payloads.
    private val VIDEO_ID_PATTERN = Regex("""\\?"videoId\\?":\\?"([A-Za-z0-9_-]{11})\\?"""")

    // Matches channel IDs in both JSON payloads and HTML meta/itemprop attributes.
    private val CHANNEL_ID_PATTERN =
        Regex("""(?:"channelId"\s*:\s*"|itemprop=["']channelId["']\s+content=["'])(UC[A-Za-z0-9_-]{22})""")

    // Desktop User-Agent + consent cookie avoids consent/interstitial shells that omit ytInitialData.
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0.0.0 Safari/537.36"
    private const val CONSENT_COOKIE = "SOCS=CAISNQgDEitib3FfaWRlbnRpdHlmcm9udGVuZHVpX2EwMjAyMzExMDIxMklQ"
    private const val AVATAR_SIZE_SUFFIX = "=s240-c-k-c0x00ffffff-no-rj"

    private val client by lazy {
        HttpClient(OkHttp) {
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
    }

    private data class TimedEntry<T>(val value: T, val timestamp: Long)

    private val videoCache = ConcurrentHashMap<String, TimedEntry<Video>>()
    private val failedLookups = ConcurrentHashMap<String, TimedEntry<Boolean>>()
    private val avatarCache = ConcurrentHashMap<String, TimedEntry<String?>>()
    private val channelAvatarCache = ConcurrentHashMap<String, TimedEntry<String?>>()

    // Pre-compiled and ordered from most specific (channel owner avatar) to broader fallbacks.
    private val CHANNEL_AVATAR_REGEXES: List<Regex> = listOf(
        Regex(""""avatar"\s*:\s*\{[\s\S]{0,500}?"url"\s*:\s*"(https://yt3[^"]+)"[\s\S]{0,500}?"a11yLabel"\s*:\s*"Go to channel"""),
        Regex(""""avatarViewModel"\s*:\s*\{[\s\S]{0,300}?"sources"\s*:\s*\[\{\s*"url"\s*:\s*"(https://yt3[^"]+)""""),
        Regex("""avatar[\s\S]{0,300}?(https://yt3[^"]+)"""),
    )

    private val ymusicHostRegex = Regex("(?i)^(?:https?://)?(?:www\\.)?ymusicapp\\.com")
    private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{10,12}$")
    private val HANDLE_REGEX = Regex("^[A-Za-z0-9._-]+$")
    private val COLLAB_SEPARATOR_REGEX = Regex("""\b(feat\.?|ft\.?|x|vs\.?)\b|[&,]""", RegexOption.IGNORE_CASE)

    /**
     * Evicts expired entries and enforces a hard entry cap so caches stay bounded over long sessions.
     */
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
     *
     * Returns `null` when a `youtu.be` URL is missing a valid video ID or malformed.
     */
    fun toRpcUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val trimmed = url.trim()
        if (!isYoutubeFamilyUrl(trimmed)) return null

        val unwrapped = unwrapYmusicUrl(trimmed)

        // Check video ID first; reject malformed youtu.be URLs rather than emitting broken links.
        extractVideoId(unwrapped)?.let { id ->
            if (isValidVideoId(id)) return "$SHORT_URL_PREFIX$id"
        }
        extractVideoId(trimmed)?.let { id ->
            if (isValidVideoId(id)) return "$SHORT_URL_PREFIX$id"
        }
        if (isMalformedShortUrl(trimmed) || isMalformedShortUrl(unwrapped)) {
            return null
        }

        extractChannelUrl(unwrapped)?.let { return it }
        extractChannelUrl(trimmed)?.let { return it }

        extractPlaylistId(unwrapped)?.let { return "$PLAYLIST_URL_PREFIX$it" }
        extractPlaylistId(trimmed)?.let { return "$PLAYLIST_URL_PREFIX$it" }

        return null
    }

    /**
     * Returns `true` when [url] targets the `youtu.be` short domain without a valid video ID.
     */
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

    /**
     * Resolves a direct, non-search URL from a raw link or explicit identifier.
     */
    private fun directUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val trimmed = url.trim()
        if (isBareChannelId(trimmed)) return channelUrl(trimmed)
        if (isValidVideoId(trimmed)) return "$SHORT_URL_PREFIX$trimmed"

        // Only treat explicit `@` prefixes as handles so arbitrary artist names are never guessed.
        if (trimmed.startsWith("@")) {
            val handle = trimmed.removePrefix("@")
            if (isValidHandle(handle)) return "$HANDLE_URL_PREFIX$handle"
        }

        // If a youtu.be URL is malformed, return null immediately instead of falling through.
        if (isMalformedShortUrl(trimmed)) return null

        toRpcUrl(trimmed)?.let { return sanitizeHttpsUrl(it) }

        val plain = sanitizeHttpsUrl(trimmed) ?: return null
        // Reject all search/results pages (query-based or path-based) — they are not
        // direct media links and should never be used as Discord activity URLs.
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

    /**
     * Returns the highest-priority direct media URL across [mediaUrl], [albumUrl], and [channelUrl].
     */
    fun primaryMediaUrl(mediaUrl: String?, albumUrl: String?, channelUrl: String?): String? =
        directUrl(mediaUrl) ?: directUrl(albumUrl) ?: directUrl(channelUrl)

    /**
     * Returns the highest-priority direct cover/image link across [albumUrl], [playlistUrl], and [mediaUrl].
     */
    fun largeImageUrl(
        mediaUrl: String?,
        albumUrl: String?,
        playlistUrl: String?,
    ): String? = directUrl(albumUrl) ?: directUrl(playlistUrl) ?: directUrl(mediaUrl)

    /**
     * Extracts and validates the video ID from a `youtu.be/<id>` URL.
     */
    private fun extractShortVideoId(url: String): String? {
        if (!url.contains("youtu.be/", ignoreCase = true)) return null
        val afterShort = url.substringAfterLast("youtu.be/", "")
            .trimStart('/')
        val candidate = afterShort
            .substringBefore('?')
            .substringBefore('&')
            .substringBefore('#')
            .trim()
        val idSegment = candidate.substringBefore('/')
        return idSegment.takeIf(::isValidVideoId)
    }

    /**
     * Extracts a valid YouTube video ID from a bare ID, watch URL (`?v=`), short link (`youtu.be/`),
     * or path segment (`/shorts/`, `/live/`, `/embed/`, `/watch/`).
     */
    fun extractVideoId(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        if (isValidVideoId(trimmed)) return trimmed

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
    suspend fun lookupByTitle(title: String, artist: String? = null): Video? {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return null
        val cleanArtist = artist?.trim().orEmpty()
        val key = "$cleanTitle::$cleanArtist"

        getCached(videoCache, key, POSITIVE_CACHE_TTL_MS)?.let { return it }
        if (getCached(failedLookups, key, NEGATIVE_CACHE_TTL_MS) == true) return null

        return try {
            val query = if (cleanArtist.isEmpty()) cleanTitle else "$cleanTitle $cleanArtist"
            val videoId = scrapeFirstVideoId(query)
            val video = videoId?.let { lookupById(it) }
            if (video != null) {
                putCached(videoCache, key, video, POSITIVE_CACHE_TTL_MS)
            } else {
                putCached(failedLookups, key, true, NEGATIVE_CACHE_TTL_MS)
            }
            video
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            putCached(failedLookups, key, true, NEGATIVE_CACHE_TTL_MS)
            null
        }
    }

    private suspend fun scrapeFirstVideoId(query: String): String? {
        val encoded = withContext(Dispatchers.IO) {
            URLEncoder.encode(query, StandardCharsets.UTF_8.name())
        }
        val body = client.get("$SEARCH_URL_PREFIX$encoded") {
            headers.append("User-Agent", USER_AGENT)
            headers.append("Accept-Language", "en-US,en;q=0.9")
        }.bodyAsText()

        return VIDEO_ID_PATTERN.find(body)?.groupValues?.getOrNull(1)
    }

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

            Video(
                watchUrl = target,
                channelUrl = channelUrl.orEmpty(),
                title = title.orEmpty(),
                thumbnailUrl = thumbnail.orEmpty(),
                isSingleChannel = singleChannel,
            ).also { putCached(videoCache, videoId, it, POSITIVE_CACHE_TTL_MS) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            putCached(failedLookups, videoId, true, NEGATIVE_CACHE_TTL_MS)
            null
        }
    }

    private suspend fun lookupChannelId(videoId: String): String? =
        try {
            val body = client.get(watchUrl(videoId)) {
                headers.append("User-Agent", USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9")
                headers.append("Cookie", CONSENT_COOKIE)
            }.bodyAsText()
            CHANNEL_ID_PATTERN.find(body)?.groupValues?.getOrNull(1)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    /**
     * Attempts to extract a channel avatar URL from a video's watch page.
     * Prefer [lookupChannelAvatarByChannelUrl] when a channel URL is already available.
     */
    suspend fun lookupChannelAvatar(videoId: String): String? {
        if (!isValidVideoId(videoId)) return null
        getCached(avatarCache, videoId, AVATAR_CACHE_TTL_MS)?.let { return it }
        return try {
            val body = client.get(watchUrl(videoId)) {
                headers.append("User-Agent", USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9")
                headers.append("Cookie", CONSENT_COOKIE)
            }.bodyAsText()
            Log.d(LogTags.YOUTUBE, "lookupChannelAvatar $videoId: watch page body length=${body.length}")

            val matched = extractAvatarFromHtml(body)
            putCached(avatarCache, videoId, matched, AVATAR_CACHE_TTL_MS)
            if (matched == null) {
                Log.d(LogTags.YOUTUBE, "lookupChannelAvatar $videoId: no pattern matched")
            }
            matched
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Extracts and caches a channel's avatar URL from its channel page.
     */
    suspend fun lookupChannelAvatarByChannelUrl(channelUrl: String?): String? {
        val cleanUrl = sanitizeHttpsUrl(channelUrl) ?: return null
        getCached(channelAvatarCache, cleanUrl, AVATAR_CACHE_TTL_MS)?.let { return it }

        return try {
            val body = client.get(cleanUrl) {
                headers.append("User-Agent", USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9")
                headers.append("Cookie", CONSENT_COOKIE)
            }.bodyAsText()
            Log.d(LogTags.YOUTUBE, "lookupChannelAvatarByChannelUrl $cleanUrl: body length=${body.length}")

            val matched = extractAvatarFromHtml(body)
            putCached(channelAvatarCache, cleanUrl, matched, AVATAR_CACHE_TTL_MS)
            if (matched == null) {
                Log.d(LogTags.YOUTUBE, "lookupChannelAvatarByChannelUrl $cleanUrl: no pattern matched")
            }
            matched
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun extractAvatarFromHtml(html: String): String? {
        for (regex in CHANNEL_AVATAR_REGEXES) {
            val rawAvatar = regex.find(html)?.groupValues?.getOrNull(1) ?: continue
            val unescaped = rawAvatar
                .replace("\\/", "/")
                .replace("\\u0026", "&")
            // Normalize size suffix on yt3 CDN URLs so external clients receive a valid image size.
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

    /**
     * Builds a URL-encoded YouTube search URL for [query].
     */
    @Suppress("unused")
    fun searchUrl(query: String): String {
        val encoded = URLEncoder.encode(query, StandardCharsets.UTF_8.name())
        return "$SEARCH_URL_PREFIX$encoded"
    }

    /**
     * Normalizes raw title, artist, channel, and uploader fields into [NormalizedYouTubeMeta].
     */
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

    private fun segmentAfter(source: String, marker: String): String =
        source.substringAfter(marker, "")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('&')
            .substringBefore('#')
            .trim()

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