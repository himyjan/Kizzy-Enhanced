package com.himyjan.kizzy.rpc.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

class ArtworkBitmapResolver(
    private val httpClient: HttpClient,
    private val youtubeResolver: YouTubeThumbnailResolver,
    private val webhookResolver: WebhookBitmapResolver,
    private val cloudflareWorkerUrl: String = "",
    private val fetchTimeoutMs: Long = 5_000L,
) {
    suspend fun resolveLargeFromUrl(rawUrl: String): String? = resolveFromUrl(rawUrl, IconSlot.LARGE)

    suspend fun resolveSmallFromUrl(rawUrl: String): String? = resolveFromUrl(rawUrl, IconSlot.SMALL)

    suspend fun resolveFromUrl(rawUrl: String, slot: IconSlot): String? {
        val targetUrl = youtubeResolver.resolveUrl(rawUrl)
        val bitmap = fetchNativeBitmap(targetUrl)
        val webhookMp = bitmap?.let { bmp ->
            try {
                webhookResolver.resolveBitmap(bmp, slot)?.takeIf { isValidMp(it) }
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
        if (webhookMp != null) return webhookMp
        return resolveViaCloudflareWorker(targetUrl)?.takeIf { isValidMp(it) }
    }

    private suspend fun resolveViaCloudflareWorker(imageUrl: String): String? {
        val endpoint = cloudflareWorkerUrl.trim()
        if (endpoint.isBlank() || imageUrl.isBlank()) return null
        val entries: List<WorkerAssetEntry> = runCatching<List<WorkerAssetEntry>> {
            httpClient.post(endpoint) {
                contentType(ContentType.Application.Json)
                setBody(mapOf("urls" to listOf(imageUrl)))
                timeout { requestTimeoutMillis = fetchTimeoutMs; connectTimeoutMillis = fetchTimeoutMs }
            }.body()
        }.getOrNull() ?: return null
        val rawPath = entries.firstOrNull()?.externalAssetPath?.trim()?.removePrefix("mp:")?.takeIf { it.isNotBlank() } ?: return null
        return "mp:$rawPath"
    }

    private suspend fun fetchNativeBitmap(url: String): Bitmap? {
        val bytes: ByteArray = runCatching<ByteArray> {
            httpClient.get(url) {
                timeout { requestTimeoutMillis = fetchTimeoutMs; connectTimeoutMillis = fetchTimeoutMs }
            }.body<ByteArray>()
        }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        val opts = BitmapFactory.Options().apply { inSampleSize = 1; inScaled = false }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
    }

    private fun isValidMp(asset: String): Boolean {
        val trimmed = asset.trim()
        return trimmed.startsWith("mp:") && trimmed.length > 3 && !trimmed.contains("test.png", ignoreCase = true)
    }
}

@Serializable
private data class WorkerAssetEntry(
    val url: String = "",
    @SerialName("external_asset_path") val externalAssetPath: String = "",
)
