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

package com.my.kizzy.data.rpc

import com.my.kizzy.domain.interfaces.LogTags
import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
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
 * Resolves real video, channel, and playlist links for YouTube and YMusic media.
 *
 * Avoids unreliable search result pages or guessed `@handle` links by resolving
 * canonical identifiers, querying YouTube's oEmbed endpoint, and scraping watch
 * or channel pages when channel IDs or avatars are needed.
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
        /** True when the uploader is a single channel (not a multi-artist track). */
        val isSingleChannel: Boolean = false,
    )

    private const val OEMBED_URL = "https://www.youtube.com/oembed"
    private const val SEARCH_URL_PREFIX = "https://www.youtube.com/results?search_query="
    private const val MIN_VIDEO_ID_LENGTH = 10
    private const val MAX_VIDEO_ID_LENGTH = 12
    private const val CHANNEL_ID_PREFIX = "UC"
    private const val CHANNEL_ID_LENGTH = 24
    private const val MIN_HANDLE_LENGTH = 3
    private const val MAX_HANDLE_LENGTH = 30
    private const val MIN_PLAYLIST_ID_LENGTH = 10

    // IntRange cannot be `const val` in Kotlin; use `val` for range checks.
    private val VIDEO_ID_LENGTH_RANGE: IntRange = MIN_VIDEO_ID_LENGTH..MAX_VIDEO_ID_LENGTH
    private val HANDLE_LENGTH_RANGE: IntRange = MIN_HANDLE_LENGTH..MAX_HANDLE_LENGTH

    // Matches "videoId":"ID" and escaped variants (\"videoId\":\"ID\") inside ytInitialData payloads.
    private val VIDEO_ID_PATTERN = Regex("""\\?"videoId\\?":\\?"([A-Za-z0-9_-]{11})\\?"""")

    // Matches channel IDs in both JSON payloads and HTML meta/itemprop attributes.
    private val CHANNEL_ID_PATTERN =
        Regex("""(?:"channelId"\s*:\s*"|itemprop=["']channelId["']\s+content=["'])(UC[A-Za-z0-9_-]{22})""")

    // Desktop User-Agent avoids stripped mobile/consent HTML responses that omit ytInitialData.
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Safari/537.36"

    private val client by lazy {
        HttpClient(OkHttp) {
            expectSuccess = false
            followRedirects = true
        }
    }

    private val cache = ConcurrentHashMap<String, Video>()
    private val failed = ConcurrentHashMap<String, Boolean>()
    private val avatarCache = ConcurrentHashMap<String, AvatarCacheEntry>()
    private val channelAvatarCache = ConcurrentHashMap<String, AvatarCacheEntry>()

    private const val AVATAR_CACHE_TTL_MS = 10L * 60 * 1000 // 10 minutes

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
        map[key] = AvatarCacheEntry(value, System.currentTimeMillis())
    }

    // Ordered from most specific (owner avatar with channel label) to broader fallbacks
    // because YouTube watch page markup varies by experiment and locale.
    private val CHANNEL_AVATAR_PATTERNS = listOf(
        """"avatar"\s*:\s*\{[\s\S]{0,500}?"url"\s*:\s*"(https://yt3[^"]+)"[\s\S]{0,500}?"a11yLabel"\s*:\s*"Go to channel""",
        """"avatarViewModel"\s*:\s*\{[\s\S]{0,300}?"sources"\s*:\s*\[\{\s*"url"\s*:\s*"(https://yt3[^"]+)"""",
        """avatar[\s\S]{0,300}?(https://yt3[^"]+)""",
    )

    private val ymusicHostRegex = Regex("(?i)^(?:https?://)?(?:www\\.)?ymusicapp\\.com")
    private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{10,12}$")
    private val HANDLE_REGEX = Regex("^[A-Za-z0-9._-]+$")
    private val COLLAB_SEPARATOR_REGEX = Regex("""\b(feat\.?|ft\.?|x|vs\.?)\b|[&,]""", RegexOption.IGNORE_CASE)

    /**
     * Returns true if [id] looks like a valid YouTube video identifier while rejecting
     * placeholder strings or sentinel tokens.
     */
    fun isValidVideoId(id: String?): Boolean {
        if (id.isNullOrBlank()) return false
        val clean = id.trim()
        if (clean.contains("YtVideo", ignoreCase = true) || clean.contains("___")) return false
        return clean.length in VIDEO_ID_LENGTH_RANGE && clean.matches(VIDEO_ID_REGEX)
    }

    /**
     * Returns true when [url] points to YouTube, youtu.be, or YMusic (including subdomains).
     */
    fun isYoutubeFamilyUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val candidate = normalizeScheme(url.trim())
        val host = runCatching { URI(candidate).host?.lowercase() }.getOrNull() ?: return false
        return listOf("youtube.com", "youtu.be", "ymusicapp.com").any { domain ->
            host == domain || host.endsWith(".$domain")
        }
    }

    /**
     * Normalizes YMusic wrapper URLs to canonical `https://www.youtube.com` URLs.
     */
    fun unwrapYmusicUrl(url: String): String =
        url.replace(ymusicHostRegex, "https://www.youtube.com")

    /**
     * Converts a YouTube/YMusic URL into its canonical RPC link:
     * - Video -> `https://youtu.be/<id>`
     * - Channel -> `https://www.youtube.com/channel/<id>` or `/@<handle>`
     * - Playlist -> `https://www.youtube.com/playlist?list=<id>`
     */
    fun toRpcUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val trimmed = url.trim()
        if (!isYoutubeFamilyUrl(trimmed)) return null

        val unwrapped = unwrapYmusicUrl(trimmed)

        extractVideoId(unwrapped)?.let { return "https://youtu.be/$it" }
        extractVideoId(trimmed)?.let { return "https://youtu.be/$it" }

        extractChannelUrl(unwrapped)?.let { return it }
        extractChannelUrl(trimmed)?.let { return it }

        extractPlaylistId(unwrapped)?.let { return "https://www.youtube.com/playlist?list=$it" }
        extractPlaylistId(trimmed)?.let { return "https://www.youtube.com/playlist?list=$it" }

        return null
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
        if (isValidVideoId(trimmed)) return "https://youtu.be/$trimmed"

        // Only treat explicit `@` prefixes as handles so arbitrary artist names are never guessed.
        if (trimmed.startsWith("@")) {
            val handle = trimmed.removePrefix("@")
            if (isValidHandle(handle)) return "https://www.youtube.com/@$handle"
        }

        toRpcUrl(trimmed)?.let { return sanitizeHttpsUrl(it) }

        val plain = sanitizeHttpsUrl(trimmed) ?: return null
        if (plain.contains("/results?", ignoreCase = true) ||
            plain.contains("/search?", ignoreCase = true)
        ) {
            return null
        }
        return plain
    }

    private fun isBareChannelId(value: String): Boolean =
        value.length == CHANNEL_ID_LENGTH &&
                value.startsWith(CHANNEL_ID_PREFIX) &&
                value.substring(2).all { it.isLetterOrDigit() || it == '_' || it == '-' }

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

        val shortIndex = unwrapped.indexOf("youtu.be/", ignoreCase = true)
        if (shortIndex != -1) {
            val id = unwrapped.substring(shortIndex + "youtu.be/".length)
                .substringBefore('?')
                .substringBefore('&')
                .substringBefore('#')
                .substringBefore('/')
                .trim()
            if (isValidVideoId(id)) return id
        }

        for (marker in listOf("/shorts/", "/live/", "/embed/", "/watch/")) {
            val markerIndex = unwrapped.indexOf(marker, ignoreCase = true)
            if (markerIndex != -1) {
                val id = unwrapped.substring(markerIndex + marker.length)
                    .substringBefore('?')
                    .substringBefore('&')
                    .substringBefore('#')
                    .substringBefore('/')
                    .trim()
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

        val id = segmentAfter(unwrapped, "/channel/")
        return id.takeIf { it.isNotBlank() && it.startsWith(CHANNEL_ID_PREFIX) && it.length >= 22 }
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
            val id = segmentAfter(unwrapped, "/channel/")
            if (id.startsWith("@")) {
                val handle = id.removePrefix("@")
                if (isValidHandle(handle)) return "https://www.youtube.com/@$handle"
            }
            if (id.startsWith(CHANNEL_ID_PREFIX) && id.length >= 22) {
                return "https://www.youtube.com/channel/$id"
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
            if (isValidHandle(handle)) return "https://www.youtube.com/@$handle"
            return null
        }

        for (marker in listOf("/c/", "/user/")) {
            if (lower.contains(marker)) {
                val name = segmentAfter(unwrapped, marker)
                if (name.isNotBlank()) return "https://www.youtube.com$marker$name"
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
    fun watchUrl(videoId: String): String = "https://www.youtube.com/watch?v=$videoId"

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
        val key = "${title.trim()}::${artist?.trim().orEmpty()}"
        cache[key]?.let { return it }
        if (failed.containsKey(key)) return null

        return try {
            val query = if (artist.isNullOrBlank()) title else "$title $artist"
            val videoId = scrapeFirstVideoId(query)
            val video = videoId?.let { lookupById(it) }
            if (video != null) {
                cache[key] = video
            } else {
                failed[key] = true
            }
            video
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed[key] = true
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
     * Resolves video metadata via YouTube's oEmbed endpoint, enriched with canonical channel URL.
     */
    suspend fun lookupById(videoId: String): Video? {
        cache[videoId]?.let { return it }
        if (failed.containsKey(videoId)) return null

        return try {
            val target = watchUrl(videoId)
            val response = client.get("$OEMBED_URL?url=$target&format=json")
            if (response.status.value !in 200..299) return null

            val body = response.bodyAsText()
            val obj = json.parseToJsonElement(body).jsonObject

            val authorUrl = obj["author_url"]?.jsonPrimitive?.content
            val thumbnail = obj["thumbnail_url"]?.jsonPrimitive?.content
            val title = obj["title"]?.jsonPrimitive?.content
            val channelUrl = lookupChannelId(videoId)?.let(::channelUrl)
                ?: authorUrl?.let { extractChannelId(it)?.let(::channelUrl) ?: normalizeChannelUrl(it) }

            Video(
                watchUrl = target,
                channelUrl = channelUrl.orEmpty(),
                title = title.orEmpty(),
                thumbnailUrl = thumbnail.orEmpty(),
            ).also { cache[videoId] = it }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed[videoId] = true
            null
        }
    }

    private suspend fun lookupChannelId(videoId: String): String? =
        try {
            val body = client.get(watchUrl(videoId)) {
                headers.append("User-Agent", USER_AGENT)
            }.bodyAsText()
            CHANNEL_ID_PATTERN.find(body)?.groupValues?.getOrNull(1)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    /**
     * Attempts to extract a channel avatar URL from a video's watch page.
     * Prefer [lookupChannelAvatarByChannelUrl] when a channel URL is available.
     */
    suspend fun lookupChannelAvatar(videoId: String): String? {
        cacheGet(avatarCache, videoId)?.let { return it }
        return try {
            val body = client.get(watchUrl(videoId)) {
                headers.append("User-Agent", USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9")
            }.bodyAsText()
            Log.d(LogTags.YOUTUBE, "lookupChannelAvatar $videoId: watch page body length=${body.length}")

            val matched = extractAvatarFromHtml(body)
            if (matched != null) {
                cachePut(avatarCache, videoId, matched)
                return matched
            }
            cachePut(avatarCache, videoId, null)
            Log.d(LogTags.YOUTUBE, "lookupChannelAvatar $videoId: no pattern matched")
            null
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
        if (channelUrl.isNullOrBlank()) return null
        cacheGet(channelAvatarCache, channelUrl)?.let { return it }

        return try {
            val body = client.get(channelUrl) {
                headers.append("User-Agent", USER_AGENT)
                headers.append("Accept-Language", "en-US,en;q=0.9")
            }.bodyAsText()
            Log.d(LogTags.YOUTUBE, "lookupChannelAvatarByChannelUrl $channelUrl: body length=${body.length}")

            val matched = extractAvatarFromHtml(body)
            if (matched != null) {
                cachePut(channelAvatarCache, channelUrl, matched)
                return matched
            }
            cachePut(channelAvatarCache, channelUrl, null)
            Log.d(LogTags.YOUTUBE, "lookupChannelAvatarByChannelUrl $channelUrl: no pattern matched")
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun extractAvatarFromHtml(html: String): String? {
        for (patternStr in CHANNEL_AVATAR_PATTERNS) {
            val avatar = patternStr.toRegex().find(html)?.groupValues?.getOrNull(1)
            if (avatar != null) {
                // Strip size suffix parameters (e.g., =s88-...) so external clients fetch a clean image.
                return avatar.substringBefore('=')
            }
        }
        return null
    }

    private fun channelUrl(channelId: String): String =
        "https://www.youtube.com/channel/$channelId"

    private fun normalizeChannelUrl(raw: String): String {
        val decoded = try {
            URLDecoder.decode(raw, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            raw
        }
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
     * Normalized display metadata derived from raw YouTube/media fields.
     */
    data class NormalizedYouTubeMeta(
        val title: String? = null,
        val primaryArtistOrChannel: String? = null,
        val hostingChannel: String? = null,
        val isMultiChannelHint: Boolean = false,
    )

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

    private fun extractQueryParam(rawUrl: String, key: String): String? {
        val queryPart = rawUrl.substringAfter('?', "").substringBefore('#')
        if (queryPart.isEmpty()) return null
        return queryPart.split('&').firstNotNullOfOrNull { pair ->
            val name = pair.substringBefore('=')
            if (name.equals(key, ignoreCase = true) && '=' in pair) {
                pair.substringAfter('=')
            } else {
                null
            }
        }
    }
}