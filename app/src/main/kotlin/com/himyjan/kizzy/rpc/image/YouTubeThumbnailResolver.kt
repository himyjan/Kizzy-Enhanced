package com.himyjan.kizzy.rpc.image

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.head
import io.ktor.http.isSuccess
import java.util.concurrent.ConcurrentHashMap

class YouTubeThumbnailResolver(
    private val httpClient: HttpClient,
    private val timeoutMs: Long = 1_500L,
) {
    private val hasMaxResCache = ConcurrentHashMap<String, Boolean>()

    suspend fun resolveUrl(rawUrl: String): String {
        val normalized = normalizeScheme(rawUrl)
        val videoId = extractVideoId(normalized) ?: return normalized
        val maxUrl = "https://i.ytimg.com/vi/$videoId/maxresdefault.jpg"
        val hqUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        hasMaxResCache[videoId]?.let { ok -> return if (ok) maxUrl else hqUrl }
        val available = runCatching {
            val resp = httpClient.head(maxUrl) { timeout { requestTimeoutMillis = timeoutMs; connectTimeoutMillis = timeoutMs } }
            resp.status.isSuccess()
        }.getOrDefault(false)
        hasMaxResCache[videoId] = available
        return if (available) maxUrl else hqUrl
    }

    private fun normalizeScheme(url: String): String {
        val trimmed = url.trim()
        val stripped = trimmed.replace(Regex("^https?:/*", RegexOption.IGNORE_CASE), "")
        return if (stripped.isEmpty()) trimmed else "https://$stripped"
    }

    private fun extractVideoId(url: String): String? {
        val match = Regex("(?:i\\.ytimg\\.com/vi/|youtu\\.be/|youtube\\.com/watch[?&]v=)([A-Za-z0-9_-]{6,})").find(url)
        return match?.groupValues?.getOrNull(1)
    }
}
