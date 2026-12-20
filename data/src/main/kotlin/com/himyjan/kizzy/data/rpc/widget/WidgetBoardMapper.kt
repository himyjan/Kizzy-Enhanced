package com.himyjan.kizzy.data.rpc.widget

import com.himyjan.kizzy.data.rpc.CustomRpcBoardItem
import com.himyjan.kizzy.preference.WidgetPatchRequest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * Maps a reusable [CustomRpcBoardItem] preset onto Discord's Custom Profile Widget PATCH
 * payload. The board remains the single source of truth for the *content* of a widget;
 * credentials (bot token / identity id) stay exclusively in [WidgetConfig].
 *
 * Dynamic fields are sent as strings (Discord's widget data values are strings, max 100
 * chars each). Blank preset fields are omitted so a partial preset does not wipe stats
 * that were set elsewhere. Full replacement semantics still apply to the data object.
 */
fun CustomRpcBoardItem.toWidgetPatchRequest(): WidgetPatchRequest {
    val fields = linkedMapOf<String, JsonElement>()

    fun put(key: String, value: String) {
        val trimmed = value.trim()
        // Never send local file/content URIs to Discord — they cannot be resolved and
        // only burn the debounce/429 budget. Real assets must first go through
        // WidgetAssetUploader, which returns an authentic mp:<id> reference.
        if (trimmed.isBlank() || isLocalUri(trimmed) || isUnverifiedRawIcon(trimmed)) return
        fields[key] = JsonPrimitive(trimmed.take(MAX_FIELD_CHARS))
    }

    put("name", name)
    put("details", details)
    put("state", state)
    put("large_image", largeImage)
    put("large_text", largeText)
    put("small_image", smallImage)
    put("small_text", smallText)
    put("button_1_label", button1Label)
    put("button_1_url", button1Url)
    put("button_2_label", button2Label)
    put("button_2_url", button2Url)
    put("activity_type", activityType.toString())
    put("timestamp_mode", timestampMode)
    customStartMs?.let { put("custom_start_ms", it.toString()) }

    return WidgetPatchRequest.fromDynamic(dynamicValues = fields)
}

/**
 * Null-safe variant for UI code that should show an error badge instead of throwing when
 * a preset produces an oversized (>10 KB UTF-8) payload.
 */
fun CustomRpcBoardItem.toWidgetPatchRequestOrNull(): WidgetPatchRequest? = runCatching {
    toWidgetPatchRequest()
}.getOrNull()

private fun isLocalUri(value: String): Boolean {
    val lower = value.lowercase()
    return lower.startsWith("content://") ||
        lower.startsWith("file://") ||
        lower.startsWith("file:") ||
        lower.startsWith("/")
}

/**
 * Raw .ico/.svg URLs are intentionally not sent: proxies/CDNs frequently reject them or
 * require explicit rasterization, and routing widget art through a third-party proxy
 * leaks the origin and adds another rate-limit point. Verified first-party refs
 * (`mp:` / `attachments:`) and ordinary raster URLs pass through unchanged.
 */
private fun isUnverifiedRawIcon(value: String): Boolean {
    val lower = value.lowercase().substringBefore("?").substringBefore("#")
    return lower.endsWith(".svg") || lower.endsWith(".ico")
}

private const val MAX_FIELD_CHARS = 100
