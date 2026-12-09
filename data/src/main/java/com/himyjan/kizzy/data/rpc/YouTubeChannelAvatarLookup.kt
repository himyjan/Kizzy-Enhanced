package com.himyjan.kizzy.data.rpc

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Resolves a YouTube channel avatar URL (`yt3.ggpht.com` / `yt3.googleusercontent.com`)
 * for a given [videoId] using InnerTube `/youtubei/v1/player` first and falling back
 * to watch/channel HTML scraping if needed.
 *
 * Treats YouTube's internal endpoints as best-effort: every network/parse step is wrapped
 * in try/catch, [CancellationException] propagates immediately, and `null` is returned
 * when no avatar can be determined so Rich Presence updates never break on schema changes.
 */
object YouTubeChannelAvatarLookup {

    private const val INNERTUBE_PLAYER_URL = "https://www.youtube.com/youtubei/v1/player"
    private const val CHANNEL_URL_PREFIX = "https://www.youtube.com/channel/"

    private const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/124.0.0.0 Safari/537.36"
    private const val ANDROID_CLIENT_VERSION = "19.29.37"
    private const val ANDROID_CLIENT_NAME_HEADER = "3" // InnerTube client ID for ANDROID
    private const val ANDROID_USER_AGENT =
        "com.google.android.youtube/$ANDROID_CLIENT_VERSION (Linux; U; Android 14; en_US) gzip"

    private val json = Json { ignoreUnknownKeys = true }

    // Matches YouTube avatar CDN URLs commonly used for channel profile icons.
    internal val AVATAR_URL_REGEX = Regex(
        """https://yt[0-9]\.(?:ggpht|googleusercontent)\.com/[A-Za-z0-9_\-./=?&%,~]+""",
    )

    // Matches explicit channel IDs (UC...) in JSON or HTML payloads.
    private val CHANNEL_ID_REGEX = Regex(
        """(?:"externalChannelId"|"channelId"|"/channel/")\s*:?\s*"?(UC[A-Za-z0-9_-]{20,})""",
    )

    private val INVALID_AVATAR_PATH_MARKERS = listOf(
        "default_avatar",
        "anonymous",
        "no_profile",
    )

    private val TRAILING_PUNCTUATION = charArrayOf(',', ';', '"', '\'', ')', ']', '\\')

    /**
     * Attempts InnerTube player lookup first, then falls back to watch/channel HTML parsing.
     * Rethrows [CancellationException] immediately so coroutine cancellation is never swallowed.
     */
    suspend fun lookupChannelAvatar(
        client: HttpClient,
        videoId: String,
    ): String? {
        val cleanId = videoId.trim()
        if (!YouTubeResolver.isValidVideoId(cleanId)) return null

        // 1. Primary path: InnerTube /youtubei/v1/player JSON.
        try {
            lookupViaInnerTube(client, cleanId)?.let { candidate ->
                sanitizeAvatarUrl(candidate)?.let { return it }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Fall through to HTML fallback on network/parse errors.
        }

        // 2. Fallback path: Watch page HTML (and /channel/<id> if a channel ID is found).
        return try {
            lookupViaWatchAndChannelHtml(client, cleanId)?.let(::sanitizeAvatarUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** Queries InnerTube `/youtubei/v1/player` with an Android client context and searches for avatar URLs. */
    private suspend fun lookupViaInnerTube(
        client: HttpClient,
        videoId: String,
    ): String? {
        val payload = """
            {
              "context": {
                "client": {
                  "clientName": "ANDROID",
                  "clientVersion": "$ANDROID_CLIENT_VERSION",
                  "androidSdkVersion": 34,
                  "hl": "en",
                  "gl": "US"
                }
              },
              "videoId": "$videoId",
              "contentCheckOk": true,
              "racyCheckOk": true
            }
        """.trimIndent()

        val response = client.post(INNERTUBE_PLAYER_URL) {
            contentType(ContentType.Application.Json)
            header("User-Agent", ANDROID_USER_AGENT)
            header("X-Goog-Api-Format-Version", "2")
            header("X-YouTube-Client-Name", ANDROID_CLIENT_NAME_HEADER)
            header("X-YouTube-Client-Version", ANDROID_CLIENT_VERSION)
            setBody(payload)
        }
        if (response.status.value !in 200..299) return null

        val rawBody = response.bodyAsText()
        if (rawBody.isBlank()) return null

        val rootElement = try {
            json.parseToJsonElement(rawBody)
        } catch (_: Exception) {
            return extractAvatarFromRawText(rawBody)
        }

        val root = rootElement as? JsonObject ?: return extractAvatarFromRawText(rawBody)

        // Prefer structured thumbnail fields in microformat / videoDetails if present.
        extractAvatarFromJsonNode(root["microformat"])?.let { return it }
        extractAvatarFromJsonNode(root["videoDetails"])?.let { return it }

        // Recursive scan of the JSON tree for yt3.* avatar URLs as a resilient schema-agnostic check.
        findAvatarUrlInJsonElement(root)?.let { return it }

        return extractAvatarFromRawText(rawBody)
    }

    /** Fetches `watch?v=<videoId>` HTML; if no avatar is found there, tries `/channel/<UC...>` HTML. */
    private suspend fun lookupViaWatchAndChannelHtml(
        client: HttpClient,
        videoId: String,
    ): String? {
        val watchUrl = YouTubeResolver.watchUrl(videoId)
        val watchResponse = client.get(watchUrl) {
            header("User-Agent", DESKTOP_USER_AGENT)
            header("Accept-Language", "en-US,en;q=0.9")
        }
        if (watchResponse.status.value !in 200..299) return null

        val watchHtml = watchResponse.bodyAsText()
        extractAvatarFromRawText(watchHtml)?.let { return it }

        val channelId = CHANNEL_ID_REGEX.find(watchHtml.replace("\\/", "/"))?.groupValues?.getOrNull(1)
            ?: return null

        val channelResponse = client.get("$CHANNEL_URL_PREFIX$channelId") {
            header("User-Agent", DESKTOP_USER_AGENT)
            header("Accept-Language", "en-US,en;q=0.9")
        }
        if (channelResponse.status.value !in 200..299) return null

        return extractAvatarFromRawText(channelResponse.bodyAsText())
    }

    private fun extractAvatarFromJsonNode(element: JsonElement?): String? {
        if (element == null) return null
        return findAvatarUrlInJsonElement(element)
    }

    private fun findAvatarUrlInJsonElement(element: JsonElement): String? {
        return when (element) {
            is JsonObject -> {
                // Check explicit thumbnail/avatar/icon branches first before scanning other fields.
                for ((key, value) in element) {
                    val lowerKey = key.lowercase()
                    if ("avatar" in lowerKey || "thumbnail" in lowerKey || "icon" in lowerKey) {
                        findAvatarUrlInJsonElement(value)?.let { return it }
                    }
                }
                for ((_, value) in element) {
                    findAvatarUrlInJsonElement(value)?.let { return it }
                }
                null
            }
            is JsonArray -> element.firstNotNullOfOrNull(::findAvatarUrlInJsonElement)
            is JsonPrimitive -> element.contentOrNull?.takeIf(::looksLikeChannelAvatarUrl)
        }
    }

    private fun extractAvatarFromRawText(text: String): String? {
        val normalized = normalizeRawUrlText(text)
        return AVATAR_URL_REGEX.findAll(normalized)
            .map { it.value.trimEnd(*TRAILING_PUNCTUATION) }
            .firstOrNull(::looksLikeChannelAvatarUrl)
    }

    private fun looksLikeChannelAvatarUrl(candidate: String): Boolean {
        val lower = candidate.lowercase()
        if (!lower.startsWith("https://")) return false
        if (!("yt3.ggpht.com" in lower || "yt3.googleusercontent.com" in lower)) return false
        if (INVALID_AVATAR_PATH_MARKERS.any { it in lower }) return false

        // Reject explicit banner dimensions unless a square sizing token (`=s...`) is also present.
        val hasExplicitWidth = Regex("""[=/]w\d{3,}""").containsMatchIn(lower)
        val hasSquareSizing = Regex("""[=/]s\d{2,4}""").containsMatchIn(lower)
        return !(hasExplicitWidth && !hasSquareSizing)
    }

    private fun normalizeRawUrlText(raw: String): String = raw
        .replace("\\/", "/")
        .replace("\\u0026", "&")
        .replace("&amp;", "&")

    private fun sanitizeAvatarUrl(rawUrl: String): String? {
        val cleaned = normalizeRawUrlText(rawUrl)
            .trim()
            .trimEnd(*TRAILING_PUNCTUATION)
        return cleaned.takeIf(::looksLikeChannelAvatarUrl)
    }
}