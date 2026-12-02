package kizzy.gateway.entities

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Payload sent for Gateway opcode 2 (`IDENTIFY`) to authenticate a session and advertise
 * client environment properties.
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
    val properties: Properties,
    @SerialName("token")
    val token: String,
    // Required by the Social SDK presence flow (and ignored by account tokens).
    @SerialName("intents")
    val intents: Int = 0,
) {
    companion object {
        private const val DEFAULT_CAPABILITIES = 65
        private const val DEFAULT_LARGE_THRESHOLD = 100
        private const val DEFAULT_BROWSER = "Discord Client"
        private const val DEFAULT_OS = "Windows"
        private const val DEFAULT_DEVICE = "ktor"

        /**
         * Builds an [Identify] payload using explicit or overridden `browser`, `os`, and `device` values.
         */
        fun String.toIdentifyPayload(
            browser: String = DEFAULT_BROWSER,
            os: String = DEFAULT_OS,
            device: String = DEFAULT_DEVICE,
        ): Identify = Identify(
            capabilities = DEFAULT_CAPABILITIES,
            compress = false,
            largeThreshold = DEFAULT_LARGE_THRESHOLD,
            properties = Properties(
                browser = browser.takeIf { it.isNotBlank() } ?: DEFAULT_BROWSER,
                device = device.takeIf { it.isNotBlank() } ?: DEFAULT_DEVICE,
                os = os.takeIf { it.isNotBlank() } ?: DEFAULT_OS,
            ),
            token = this,
        )
    }
}

/**
 * Client metadata embedded inside an [Identify] payload.
 */
@Serializable
data class Properties(
    @SerialName("browser")
    val browser: String,
    @SerialName("device")
    val device: String,
    @SerialName("os")
    val os: String,
)