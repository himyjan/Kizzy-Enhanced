package com.himyjan.kizzy.data.rpc.widget

import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.WidgetConfig
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** Outcome of uploading a widget artwork asset. */
sealed interface WidgetAssetUploadResult {
    data class Success(val assetKey: String) : WidgetAssetUploadResult
    data class RateLimited(val retryAfterMs: Long) : WidgetAssetUploadResult
    data object Forbidden : WidgetAssetUploadResult
    data object Error : WidgetAssetUploadResult
}

/**
 * Uploads artwork bytes to Discord's application-asset endpoint using the widget's own
 * Bot token (`Authorization: Bot <token>`). No user token is ever involved.
 *
 * The uploader keeps an independent 429 backoff per app id, mirroring [WidgetUpdater]'s
 * rate-limit isolation, so one bot's cooldown never blocks another widget.
 */
class WidgetAssetUploader(private val client: HttpClient) {

    private val retryAfterMillisByApp = mutableMapOf<String, Long>()

    /** Remaining backoff for [appId] in ms (0 when the bucket is clear). */
    fun retryAfterMsFor(appId: String): Long =
        ((retryAfterMillisByApp[appId] ?: 0L) - System.currentTimeMillis()).coerceAtLeast(0L)

    /** Clears backoff state for one widget without affecting siblings. */
    fun cancelForWidget(config: WidgetConfig) {
        retryAfterMillisByApp.remove(config.appId)
    }

    suspend fun upload(
        config: WidgetConfig,
        bytes: ByteArray,
        fileName: String = "widget_artwork.png",
    ): WidgetAssetUploadResult {
        if (!Prefs[Prefs.ENABLE_PROFILE_WIDGETS, false]) return WidgetAssetUploadResult.Error
        if (config.botToken.isBlank()) return WidgetAssetUploadResult.Forbidden

        val remaining = retryAfterMsFor(config.appId)
        if (remaining > 0L) return WidgetAssetUploadResult.RateLimited(remaining)

        val url = "https://discord.com/api/v10/applications/${config.appId}/assets"
        val response = try {
            client.put(url) {
                header(HttpHeaders.Authorization, "Bot ${config.botToken}")
                setBody(
                    MultiPartFormDataContent(
                        formData {
                            append(
                                "file",
                                bytes,
                                Headers.build {
                                    append(
                                        HttpHeaders.ContentDisposition,
                                        "form-data; name=\"file\"; filename=\"$fileName\"",
                                    )
                                },
                            )
                        },
                    ),
                )
            }
        } catch (_: Exception) {
            return WidgetAssetUploadResult.Error
        }

        return when (response.status) {
            HttpStatusCode.OK, HttpStatusCode.Created -> {
                val id = runCatching {
                    Json.decodeFromString<JsonObject>(response.bodyAsText())["id"]
                        ?.toString()?.removeSurrounding("\"")
                }.getOrNull()
                if (id.isNullOrBlank()) {
                    WidgetAssetUploadResult.Error
                } else {
                    WidgetAssetUploadResult.Success("mp:$id")
                }
            }

            HttpStatusCode.TooManyRequests -> {
                val delayMs = response.headers[HttpHeaders.RetryAfter]
                    ?.toDoubleOrNull()
                    ?.let { (it * 1000.0).toLong() }
                    ?: 60_000L
                val capped = delayMs.coerceAtMost(300_000L)
                retryAfterMillisByApp[config.appId] = System.currentTimeMillis() + capped
                WidgetAssetUploadResult.RateLimited(capped)
            }

            HttpStatusCode.Forbidden -> WidgetAssetUploadResult.Forbidden
            else -> WidgetAssetUploadResult.Error
        }
    }
}
