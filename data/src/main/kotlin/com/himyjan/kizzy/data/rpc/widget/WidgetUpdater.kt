package com.himyjan.kizzy.data.rpc.widget

import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.WidgetConfig
import com.himyjan.kizzy.preference.WidgetPatchRequest
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.min
import kotlin.time.Duration.Companion.milliseconds

/**
 * Result of a widget update attempt.
 *
 * Returned by [WidgetUpdater.updateWidget] instead of a bare Boolean so callers can
 * surface exact HTTP outcomes to the user (e.g., Snackbar messages) without guessing
 * from HTTP status codes.
 */
sealed interface WidgetUpdateResult {
    /** Update accepted by Discord. Contains the HTTP status code (200 / 201 / 204). */
    data class Success(val statusCode: Int) : WidgetUpdateResult

    /** Rate limited by Discord (HTTP 429). Contains retry-after seconds. */
    data class RateLimited(val retryAfterSeconds: Long) : WidgetUpdateResult

    /** Forbidden (HTTP 403): missing `application_identities.write` scope or invalid bot token. */
    data object Forbidden : WidgetUpdateResult

    /** Bad request (HTTP 400): payload > 10 KB, too many fields, or invalid field names. */
    data object BadRequest : WidgetUpdateResult

    /** Update skipped: widget disabled or within debounce window. */
    data object Skipped : WidgetUpdateResult

    /** Network or other unexpected error. */
    data object Error : WidgetUpdateResult
}

/**
 * Widget update client for Discord Custom Profile Widgets.
 *
 * Sends PATCH requests to Discord's profile endpoint using a **Bot Token** (not the
 * user's personal OAuth2 token). Keeps the two token systems strictly isolated per
 * Kizzy Enhanced's security model.
 *
 * ## Rate Limiting & Debouncing
 *
 * - Trailing debounce of 30 seconds between automatic track/media updates per widget.
 * - Honors Discord's `Retry-After` header on HTTP 429, per-appId.
 * - Each widget config has its own Bot Token and App ID, so each gets its own
 *   independent Discord REST rate-limit bucket.
 *
 * ## Threat Model
 *
 * ✅ Protects against accidental user-token leakage (widget uses `Bot` header only).
 * ❌ Cannot protect against rooted/Frida/ART live instrumentation of the bot token
 *    stored in memory. Store tokens encrypted at rest via SecurePrefs.
 * ❌ Cannot protect against Bot Token theft if the device is compromised.
 *
 * @property client Ktor HTTP client for REST requests.
 * @property scope Coroutine scope for background dispatching.
 */
class WidgetUpdater(
    private val client: HttpClient,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO),
) {

    companion object {
        /** Trailing debounce window for automatic updates (30 seconds). */
        const val DEBOUNCE_MILLIS: Long = 30_000L

        /** Discord API base URL. */
        private const val DISCORD_API_BASE = "https://discord.com/api/v10"

        /** Consecutive 403 failures before a widget config is auto-paused. */
        const val FORBIDDEN_AUTO_PAUSE_THRESHOLD: Int = 3
    }

    private val updateMutex = Mutex()

    // Per-app rate limiting: one bot = one independent rate-limit bucket
    private val lastUpdateMillisByApp = mutableMapOf<String, Long>()
    private val retryAfterMillisByApp = mutableMapOf<String, Long>()

    // Consecutive 403 failures per (appId, providerIssuedUserId) widget identity.
    // Reaching [FORBIDDEN_AUTO_PAUSE_THRESHOLD] triggers [onAutoPaused] so the widget is
    // disabled and stops burning Discord's IP-wide invalid-request budget.
    private val consecutiveForbiddenByWidget = mutableMapOf<WidgetKey, Int>()

    /** In-flight update jobs, kept so deleting a widget can cancel its queued work. */
    private val activeJobs = mutableMapOf<WidgetKey, Job>()

    /** Uniquely identifies a linked widget identity across bots sharing the same App ID. */
    private data class WidgetKey(
        val widgetId: String,
        val appId: String,
        val providerIssuedUserId: String,
    )

    /**
     * Sends a widget profile update using [config]'s Bot Token.
     *
     * Respects debouncing: if an update was sent within [DEBOUNCE_MILLIS] for this appId,
     * this call returns [WidgetUpdateResult.Skipped] unless [forceRefresh] is true.
     *
     * On [WidgetUpdateResult.Forbidden] the consecutive failure counter for this widget
     * identity is incremented; reaching [FORBIDDEN_AUTO_PAUSE_THRESHOLD] invokes [onAutoPaused]
     * so the caller can persist `enabled = false` via [WidgetPrefs.setWidgetEnabled].
     *
     * @param config Widget configuration (contains appId, userId, providerIssuedUserId, botToken).
     * @param request The PATCH request payload.
     * @param forceRefresh If true, bypasses the debounce window.
     * @param onAutoPaused Optional callback invoked when this widget is auto-paused due to
     *   repeated 403 failures. The caller should persist `enabled = false` via
     *   [WidgetPrefs.setWidgetEnabled] and notify the user.
     * @return A [WidgetUpdateResult] describing the outcome.
     */
    suspend fun updateWidget(
        config: WidgetConfig,
        request: WidgetPatchRequest,
        forceRefresh: Boolean = false,
        onAutoPaused: ((WidgetConfig) -> Unit)? = null,
    ): WidgetUpdateResult {
        // Global master switch short-circuits before any network work. This is the same
        // Prefs flag the board UI toggles, so "Master Off" is authoritative everywhere.
        if (!Prefs[Prefs.ENABLE_PROFILE_WIDGETS, false]) return WidgetUpdateResult.Skipped
        if (!config.enabled) return WidgetUpdateResult.Skipped

        // Enforce Discord's 10 KB UTF-8 payload cap even for requests built without
        // WidgetPatchRequest.fromDynamic (which already validates at construction time).
        val payloadBytes = Json.encodeToString(request).toByteArray(Charsets.UTF_8).size
        if (payloadBytes > WidgetPatchRequest.MAX_PAYLOAD_SIZE_BYTES) {
            return WidgetUpdateResult.BadRequest
        }

        return withContext(Dispatchers.IO) {
            updateMutex.withLock {
                val now = System.currentTimeMillis()
                val appId = config.appId
                val key = WidgetKey(config.widgetId, config.appId, config.providerIssuedUserId)
                val job = currentCoroutineContext()[Job]
                if (job != null) activeJobs[key] = job

                try {
                val lastUpdate = lastUpdateMillisByApp[appId] ?: 0L
                val retryAfter = retryAfterMillisByApp[appId] ?: 0L

                // Honor Discord Retry-After backoff for this app
                if (now < retryAfter && !forceRefresh) {
                    WidgetUpdateResult.Skipped
                }
                // Enforce debounce for automatic updates for this app
                else if (now - lastUpdate < DEBOUNCE_MILLIS && !forceRefresh) {
                    WidgetUpdateResult.Skipped
                }
                else {
                    val result = sendPatch(config, request)
                    when (result) {
                        is WidgetUpdateResult.Success -> {
                            lastUpdateMillisByApp[appId] = now
                            consecutiveForbiddenByWidget.remove(key)
                        }
                        WidgetUpdateResult.Forbidden -> {
                            val count = (consecutiveForbiddenByWidget[key] ?: 0) + 1
                            consecutiveForbiddenByWidget[key] = count
                            if (count >= FORBIDDEN_AUTO_PAUSE_THRESHOLD) {
                                consecutiveForbiddenByWidget.remove(key)
                                onAutoPaused?.invoke(config)
                            }
                        }
                        else -> Unit
                    }
                    result
                }
                } finally {
                    activeJobs.remove(key)
                }
            }
        }
    }

    /**
     * Cancels in-flight work and clears debounce / 429 / 403 state for one widget.
     * Called from the delete flow so stale cooldown badges never linger and no PATCH is
     * sent after a widget is removed. Sibling widgets keep their independent buckets.
     */
    fun cancelWidgetWork(config: WidgetConfig) {
        val key = WidgetKey(config.widgetId, config.appId, config.providerIssuedUserId)
        activeJobs.remove(key)?.cancel()
        consecutiveForbiddenByWidget.remove(key)
        // Per-appId debounce / 429 buckets are intentionally left untouched: sibling
        // widgets sharing the same application id must keep their independent backoff.
    }

    /**
     * Executes the PATCH request and maps the HTTP status to a [WidgetUpdateResult].
     *
     * @return A [WidgetUpdateResult] mapping response.status directly.
     */
    private suspend fun sendPatch(config: WidgetConfig, request: WidgetPatchRequest): WidgetUpdateResult {
        val url =
            "https://discord.com/api/v10/applications/${config.appId}/users/${config.userId}/identities/${config.providerIssuedUserId}/profile"

        val serializedBody = Json.encodeToString(request)

        val response: HttpResponse = try {
            client.patch(url) {
                header(HttpHeaders.Authorization, "Bot ${config.botToken}")
                header(HttpHeaders.ContentType, "application/json")
                setBody(serializedBody)
            }
        } catch (e: Exception) {
            // Network or client error — do not leak details
            return WidgetUpdateResult.Error
        }

        return when (response.status) {
            HttpStatusCode.OK, HttpStatusCode.Created, HttpStatusCode.NoContent -> {
                WidgetUpdateResult.Success(response.status.value)
            }
            HttpStatusCode.TooManyRequests -> {
                // Honor Retry-After header for this app
                val retryAfter = response.headers[HttpHeaders.RetryAfter]
                    ?.toDoubleOrNull()
                    ?.let { (it * 1000.0).toLong() }
                    ?: 60_000L
                retryAfterMillisByApp[config.appId] =
                    System.currentTimeMillis() + min(retryAfter, 300_000L)
                WidgetUpdateResult.RateLimited(min(retryAfter, 300_000L) / 1000)
            }
            HttpStatusCode.Forbidden -> {
                // 403: Missing application_identities.write scope or invalid bot token
                WidgetUpdateResult.Forbidden
            }
            HttpStatusCode.BadRequest -> {
                // 400: Payload > 10 KB, too many fields, or invalid field names
                WidgetUpdateResult.BadRequest
            }
            else -> {
                WidgetUpdateResult.Error
            }
        }
    }

    /**
     * Remaining 429 backoff for [appId], in milliseconds (0 when the bucket is clear).
     * Used by the board UI to render a live cooldown badge without triggering a PATCH.
     */
    fun retryAfterMsFor(appId: String): Long =
        ((retryAfterMillisByApp[appId] ?: 0L) - System.currentTimeMillis()).coerceAtLeast(0L)

    /**
     * Convenience: update widget from a flat dynamic field map.
     *
     * @see WidgetPatchRequest.fromDynamic
     */
    suspend fun updateWidgetDynamic(
        config: WidgetConfig,
        username: String? = null,
        dynamicValues: Map<String, kotlinx.serialization.json.JsonElement>? = null,
        primary: kotlinx.serialization.json.JsonElement? = null,
        forceRefresh: Boolean = false,
    ): WidgetUpdateResult {
        val request = WidgetPatchRequest.fromDynamic(
            username = username,
            dynamicValues = dynamicValues,
            primary = primary,
        )
        return updateWidget(config, request, forceRefresh = forceRefresh)
    }
}
