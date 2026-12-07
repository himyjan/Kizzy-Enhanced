package kizzy.gateway.entities

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kizzy.gateway.IdentifyClientProperties

/**
 * Payload sent for Gateway opcode 2 (`IDENTIFY`) to authenticate a session and advertise
 * client environment properties.
 *
 * Best practice: [properties] is the same [IdentifyClientProperties] profile used for
 * User-Agent and X-Super-Properties, so IDENTIFY can never contradict those headers
 * (previously it carried only browser/os/device and fell back to a "ktor" string).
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
    val properties: IdentifyClientProperties,
    @SerialName("token")
    val token: String,
    // Required by the Social SDK presence flow (and ignored by account tokens).
    @SerialName("intents")
    val intents: Int = 0,
) {
    companion object {
        private const val DEFAULT_CAPABILITIES = 65
        private const val DEFAULT_LARGE_THRESHOLD = 100

        /** Builds an [Identify] payload from the single unified identity profile. */
        fun String.toIdentifyPayload(properties: IdentifyClientProperties): Identify = Identify(
            capabilities = DEFAULT_CAPABILITIES,
            compress = false,
            largeThreshold = DEFAULT_LARGE_THRESHOLD,
            properties = properties,
            token = this,
        )
    }
}
