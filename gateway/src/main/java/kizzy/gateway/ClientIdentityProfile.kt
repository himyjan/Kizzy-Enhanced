package kizzy.gateway

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.min
import kotlin.random.Random
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Coherent client fingerprint definition shared by User-Agent, Gateway IDENTIFY,
 * and X-Super-Properties so platform, OS, and version fields never contradict one another.
 *
 * All fields must be mutually consistent: a Discord Android browser should pair with an
 * Android OS, never with Windows or iOS; a Discord Desktop browser should pair with
 * Windows/macOS/Linux OS, never with Android or iOS.
 */
data class ClientIdentityProfile(
    val os: String,
    val operatingSystem: String,
    val systemVersion: String,
    val browser: String,
    val device: String,
    val clientVersion: String,
    val clientBuildNumber: Int,
) {

    /** Builds the WebSocket User-Agent header value. */
    fun buildUserAgent(): String =
        "Mozilla/5.0 ($os; $operatingSystem $systemVersion) $browser/$clientVersion"

    /** Builds IDENTIFY payload client properties for Discord gateway OP 2. */
    fun toIdentifyProperties(): IdentifyClientProperties = IdentifyClientProperties(
        os = os,
        browser = browser,
        device = device,
        systemVersion = systemVersion,
        clientBuildNumber = clientBuildNumber,
        clientVersion = clientVersion,
        operatingSystem = operatingSystem,
    )

    /** Builds the base64-encoded X-Super-Properties header value. */
    fun encodeSuperPropertiesBase64(json: Json): String {
        val payload = json.encodeToString(toIdentifyProperties())
        return java.util.Base64.getEncoder().encodeToString(payload.toByteArray(StandardCharsets.UTF_8))
    }

    companion object {
        /**
         * Android mobile client profile.
         */
        fun androidDefault(
            clientVersion: String,
            clientBuildNumber: Int,
            deviceModel: String = "Android",
            releaseVersion: String = "14",
        ): ClientIdentityProfile = ClientIdentityProfile(
            os = "Android",
            operatingSystem = "android",
            systemVersion = releaseVersion,
            browser = "Discord Android",
            device = deviceModel,
            clientVersion = clientVersion,
            clientBuildNumber = clientBuildNumber,
        )

        /**
         * Desktop client profile for Windows/macOS/Linux.
         */
        fun desktopDefault(
            clientVersion: String,
            clientBuildNumber: Int,
            systemVersion: String = "10.0.22631",
        ): ClientIdentityProfile = ClientIdentityProfile(
            os = "Windows",
            operatingSystem = "windows",
            systemVersion = systemVersion,
            browser = "Discord Client",
            device = "Desktop",
            clientVersion = clientVersion,
            clientBuildNumber = clientBuildNumber,
        )

        /**
         * Web client profile.
         */
        fun webDefault(
            clientVersion: String,
            clientBuildNumber: Int,
        ): ClientIdentityProfile = ClientIdentityProfile(
            os = "Windows",
            operatingSystem = "windows",
            systemVersion = "10.0.22631",
            browser = "Discord Web",
            device = "Desktop",
            clientVersion = clientVersion,
            clientBuildNumber = clientBuildNumber,
        )
    }
}

/**
 * IDENTIFY payload client properties sent to Discord gateway OP 2.
 */
@Serializable
data class IdentifyClientProperties(
    val os: String,
    val browser: String,
    val device: String,
    @SerialName("system_version") val systemVersion: String,
    @SerialName("client_build_number") val clientBuildNumber: Int,
    @SerialName("client_version") val clientVersion: String,
    @SerialName("operating_system") val operatingSystem: String,
)
