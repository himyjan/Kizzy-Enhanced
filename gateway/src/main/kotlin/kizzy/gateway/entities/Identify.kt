package kizzy.gateway.entities

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kizzy.gateway.IdentifyClientProperties
import kizzy.gateway.MinimalIdentifyProperties

/**
 * Payload sent for Gateway opcode 2 (`IDENTIFY`) to authenticate a session and advertise
 * client environment properties.
 *
 * `properties` is stored as [JsonElement] so the caller can choose between:
 * - [MinimalIdentifyProperties] (`{os, browser, device}`) for raw user/self-bot account
 *   tokens, matching upstream Kizzy and avoiding fabricated version/build spoofing;
 * - [IdentifyClientProperties] (extended) for OAuth2 Bearer / Bot tokens, sharing the
 *   same [kizzy.gateway.ClientIdentityProfile] used for headers.
 */
@Serializable
data class Identify(
    @SerialName("capabilities")
    val capabilities: Int,
    @SerialName("compress")
    val compress: Boolean,
    @SerialName("largeThreshold")
    val largeThreshold: Int,
    @SerialName("properties")
    val properties: JsonElement,
    @SerialName("token")
    val token: String,
    // Required by the Social SDK OAuth2 presence flow; omitted for raw account tokens
    // to match upstream Kizzy's user-token IDENTIFY payload.
    @SerialName("intents")
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val intents: Int? = null,
) {
    companion object {
        private const val DEFAULT_CAPABILITIES = 65
        private const val DEFAULT_LARGE_THRESHOLD = 100
        private const val OAUTH2_INTENTS = 0

        /** Builds an [Identify] payload with extended properties (OAuth2/Bearer). */
        fun String.toIdentifyPayload(
            properties: IdentifyClientProperties,
            json: Json = Json,
        ): Identify = Identify(
            capabilities = DEFAULT_CAPABILITIES,
            compress = false,
            largeThreshold = DEFAULT_LARGE_THRESHOLD,
            properties = Json.parseToJsonElement(json.encodeToString(properties)),
            token = this,
            intents = OAUTH2_INTENTS,
        )

        /** Builds an [Identify] payload with minimal properties (raw account tokens). */
        fun String.toMinimalIdentifyPayload(
            properties: MinimalIdentifyProperties,
            json: Json = Json,
        ): Identify = Identify(
            capabilities = DEFAULT_CAPABILITIES,
            compress = false,
            largeThreshold = DEFAULT_LARGE_THRESHOLD,
            properties = Json.parseToJsonElement(json.encodeToString(properties)),
            token = this,
        )
    }
}
