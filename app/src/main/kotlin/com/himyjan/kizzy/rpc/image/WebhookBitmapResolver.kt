package com.himyjan.kizzy.rpc.image

import android.graphics.Bitmap
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.request.delete
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.himyjan.kizzy.preference.SecretBytes
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.text.Charsets.UTF_8

enum class IconSlot(val tag: String) { LARGE("large"), SMALL("small") }

class WebhookBitmapResolver(
    private val httpClient: HttpClient,
    private val webhookUrl: String,
    private val appId: String,
    private val authHeader: String,
    private val autoDeleteMessage: Boolean = true,
    private val maxRetries: Int = 2,
    private val maxElapsedMs: Long = 6_000L,
    private val maxConsecutiveFailures: Int = 3,
    private val cooldownMs: Long = 45_000L,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mpCache = ConcurrentHashMap<String, String>()
    private val inFlight = ConcurrentHashMap<String, Deferred<String?>>()
    private val lock = Mutex()
    @Volatile private var consecutiveFailures: Int = 0
    @Volatile private var cooldownUntilMs: Long = 0L
    private fun nowMs(): Long = System.nanoTime() / 1_000_000L
    private fun isInCooldown(): Boolean { val until = cooldownUntilMs; if (until <= 0L) return false; if (nowMs() >= until) { cooldownUntilMs = 0L; return false }; return true }
    private fun recordSuccess() { consecutiveFailures = 0; cooldownUntilMs = 0L }
    private fun recordFailure() { val next = consecutiveFailures + 1; consecutiveFailures = next; if (next >= maxConsecutiveFailures) cooldownUntilMs = nowMs() + cooldownMs }

    suspend fun resolveLargeBitmap(bitmap: Bitmap): String? = resolveBitmap(bitmap, IconSlot.LARGE)

    suspend fun resolveSmallBitmap(bitmap: Bitmap): String? = resolveBitmap(bitmap, IconSlot.SMALL)

    suspend fun resolveBitmap(bitmap: Bitmap, slot: IconSlot): String? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0 || webhookUrl.isBlank() || isInCooldown()) return null
        val key = "${slot.tag}:${bitmap.sha256PixelHash()}"
        mpCache[key]?.let { return it }
        val task = lock.withLock {
            mpCache[key]?.let { return@withLock null }
            inFlight[key] ?: scope.async {
                try {
                    val resolved = runCatching { uploadAndResolveMp(bitmap, slot) }.getOrNull()
                    if (resolved != null) { recordSuccess(); mpCache[key] = resolved } else { recordFailure() }
                    resolved
                } finally {
                    lock.withLock { inFlight.remove(key) }
                }
            }.also { inFlight[key] = it }
        } ?: return mpCache[key]
        return task.await()
    }

    private suspend fun uploadAndResolveMp(bitmap: Bitmap, slot: IconSlot): String? {
        val pngBytes = bitmap.toMaxLosslessPngBytes(maxBytes = 9_500_000) ?: return null
        val cleanWebhook = webhookUrl.substringBefore("?").trim()
        if (cleanWebhook.isBlank()) return null
        val fileName = "${slot.tag}_artwork.png"
        val payloadJson = "{\"attachments\":[{\"id\":0,\"filename\":\"$fileName\"}]}"
        val deadlineMs = nowMs() + maxElapsedMs
        val msg: WebhookMessageResponse = retryOn429(deadlineMs) {
            httpClient.submitFormWithBinaryData(
                url = "$cleanWebhook?wait=true",
                formData = formData {
                    append("payload_json", payloadJson)
                    append("files[0]", pngBytes, Headers.build {
                        append(HttpHeaders.ContentType, ContentType.Image.PNG.toString())
                        append(HttpHeaders.ContentDisposition, ContentDisposition.File.withParameter("filename", fileName).toString())
                    })
                },
            ).body()
        }
        val cdnUrl = msg.attachments.firstOrNull()?.url ?: return null
        // Zeroing boundary: build the Authorization header inside SecretBytes.use so the
        // transient plaintext ByteArray is wiped after the request completes (including retries).
        val assets: List<ExternalAssetResponse> = SecretBytes.from(authHeader.toByteArray(UTF_8)).use { bytes ->
            val headerValue = String(bytes, UTF_8)
            retryOn429(deadlineMs) {
                httpClient.post("https://discord.com/api/v10/applications/$appId/external-assets") {
                    header(HttpHeaders.Authorization, headerValue)
                    contentType(ContentType.Application.Json)
                    setBody(mapOf("urls" to listOf(cdnUrl)))
                }.body()
            }
        }
        val rawPath = assets.firstOrNull()?.externalAssetPath?.trim()?.removePrefix("mp:")?.takeIf { it.isNotBlank() } ?: return null
        val mpPath = "mp:$rawPath".asValidMpAsset() ?: return null
        if (autoDeleteMessage && msg.id.isNotBlank()) {
            scope.launch { runCatching { httpClient.delete("$cleanWebhook/messages/${msg.id}") }.fold({ }, { }) }
        }
        return mpPath
    }

    private suspend fun <T> retryOn429(deadlineMs: Long, block: suspend () -> T): T {
        var attempt = 0
        while (true) {
            try { return block() } catch (e: ClientRequestException) {
                val rem = deadlineMs - nowMs()
                if (e.response.status != HttpStatusCode.TooManyRequests || attempt >= maxRetries || rem <= 200L) throw e
                val rawMs = e.response.headers[HttpHeaders.RetryAfter]?.toDoubleOrNull()?.let { (it * 1000.0).toLong() } ?: (400L * (1L shl attempt))
                val sleepMs = rawMs.coerceIn(200L, 2_000L).coerceAtMost(rem - 50L)
                if (sleepMs <= 0L) throw e; delay(sleepMs); attempt++
            }
        }
    }

    private fun Bitmap.toMaxLosslessPngBytes(maxBytes: Int = 9_500_000): ByteArray? {
        if (isRecycled || width <= 0 || height <= 0) return null
        val out = ByteArrayOutputStream()
        compress(Bitmap.CompressFormat.PNG, 100, out)
        val bytes = out.toByteArray()
        return bytes.takeIf { it.isNotEmpty() && it.size <= maxBytes }
    }

    private fun String.asValidMpAsset(): String? = trim().takeIf { it.startsWith("mp:") && it.length > 3 && !it.contains("test.png", ignoreCase = true) }

    private fun Bitmap.sha256PixelHash(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(ByteBuffer.allocate(8).putInt(width).putInt(height).array())
        val buf = ByteBuffer.allocate(byteCount)
        copyPixelsToBuffer(buf)
        digest.update(buf.array())
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

@Serializable data class WebhookMessageResponse(val id: String = "", val attachments: List<WebhookAttachment> = emptyList())
@Serializable data class WebhookAttachment(val id: String, val url: String)
@Serializable data class ExternalAssetResponse(val url: String = "", @SerialName("external_asset_path") val externalAssetPath: String = "")
