package com.himyjan.kizzy.preference

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlin.text.Charsets.UTF_8

/**
 * Request payload for Discord's Custom Profile Widget PATCH endpoint.
 *
 * Endpoint:
 *   PATCH https://discord.com/api/v10/applications/{app_id}/users/{user_id}/identities/{provider_issued_user_id}/profile
 *
 * Headers:
 *   Authorization: Bot <bot_token>
 *   Content-Type: application/json
 *
 * ## Payload Rules (Critical)
 *
 * - **Full replacement semantics**: Every PATCH that includes `data` replaces the entire
 *   `data` object. Always send the complete field set, or omit `data` to leave existing
 *   stats untouched.
 * - **Serialized data size limit**: 10 KB max. Exceeding returns HTTP 400.
 *   Measured in UTF-8 bytes ([encodeToByteArray].size), not UTF-16 char count, because
 *   CJK song titles/artists can exceed 10 KB in UTF-8 while looking smaller in .length.
 * - **Dynamic field limit**: Up to 30 fields. Field names max 100 chars, string values
 *   max 100 chars.
 * - **Rate limits**: Discord global rate limit ~50 requests/sec. Honor `Retry-After` on
 *   HTTP 429.
 *
 * @property username Optional username override (max 1,024 chars).
 * @property data The widget data object. Null/empty = leave existing untouched.
 */
@Serializable
data class WidgetPatchRequest(
    @SerialName("username")
    val username: String? = null,

    @SerialName("data")
    val data: WidgetPatchData? = null,
) {

    @Serializable
    data class WidgetPatchData(
        @SerialName("dynamic")
        val dynamic: Map<String, JsonElement>? = null,

        @SerialName("primary")
        val primary: JsonElement? = null,
    )

    companion object {
        /** Discord's maximum serialized widget payload size in bytes (UTF-8). */
        const val MAX_PAYLOAD_SIZE_BYTES = 10_240

        /**
         * Creates a [WidgetPatchRequest] with dynamic fields and validates payload size.
         *
         * @param username Optional username override.
         * @param dynamicValues Field name → value map for `data.dynamic`.
         * @param primary Optional primary stat override.
         * @throws IllegalArgumentException if serialized payload exceeds 10 KB.
         */
        fun fromDynamic(
            username: String? = null,
            dynamicValues: Map<String, JsonElement>? = null,
            primary: JsonElement? = null,
        ): WidgetPatchRequest {
            val request = WidgetPatchRequest(
                username = username,
                data = WidgetPatchData(
                    dynamic = dynamicValues,
                    primary = primary,
                ),
            )

            // Measure UTF-8 byte length, not UTF-16 char count, because CJK characters
            // occupy 3 bytes in UTF-8 but 1 Char in Kotlin.
            val serializedBytes = Json.encodeToString(request).toByteArray(UTF_8)
            if (serializedBytes.size > MAX_PAYLOAD_SIZE_BYTES) {
                throw IllegalArgumentException(
                    "Widget payload size ${serializedBytes.size} bytes exceeds Discord 10 KB limit",
                )
            }
            return request
        }
    }
}
