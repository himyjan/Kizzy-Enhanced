package kizzy.gateway

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Coherent client fingerprint definition shared by User-Agent, Gateway IDENTIFY,
 * and X-Super-Properties so platform, OS, and version fields never contradict one another.
 *
 * Best practices implemented here:
 *   1. Single source of truth for identity fields (os, operatingSystem, browser,
 *      device, clientVersion, clientBuildNumber, systemVersion). All three
 *      outbound representations (User-Agent header, IDENTIFY payload, X-Super-Properties)
 *      derive from this one data class, preventing contradictions like an Android
 *      browser paired with Windows OS.
 *   2. Factory methods produce internally consistent profiles:
 *      - androidDefault: os=Android, operatingSystem=android, browser=Discord Android
 *      - desktopDefault: os=Windows, operatingSystem=windows, browser=Discord Client
 *      - webDefault: os=Windows, operatingSystem=windows, browser=Discord Web
 *   3. [isConsistent] validation catches mismatches before they hit the wire.
 *   4. No synthetic flags (developer_mode, browser_automatic_tracker) or library
 *      version leaks that could fingerprint the client as non-official.
 *   5. Immutable data class — safe to share across coroutines and threads.
 *
 * NOTE: Android-specific values (Build.MODEL, Build.VERSION.RELEASE) are NOT
 * referenced here. Callers (e.g. GatewayModule) inject device-specific strings
 * so this class remains pure-JVM testable without Android framework dependencies.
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

    /**
     * Builds the minimal `{os, browser, device}` properties block used by upstream Kizzy
     * for raw user/self-bot account tokens. No fabricated `client_version` /
     * `client_build_number` spoofing fields are emitted.
     */
    fun toMinimalIdentifyProperties(): MinimalIdentifyProperties = MinimalIdentifyProperties(
        os = os,
        browser = browser,
        device = device,
    )

    /** Builds the base64-encoded X-Super-Properties header value (extended profile). */
    fun encodeSuperPropertiesBase64(json: Json): String {
        val payload = json.encodeToString(toIdentifyProperties())
        return java.util.Base64.getEncoder().encodeToString(payload.toByteArray(StandardCharsets.UTF_8))
    }

    /** Builds the base64-encoded X-Super-Properties header value (minimal profile). */
    fun encodeMinimalSuperPropertiesBase64(json: Json): String {
        val payload = json.encodeToString(toMinimalIdentifyProperties())
        return java.util.Base64.getEncoder().encodeToString(payload.toByteArray(StandardCharsets.UTF_8))
    }

    /** Builds a minimal User-Agent without version/build spoofing fields. */
    fun buildMinimalUserAgent(): String =
        "Mozilla/5.0 ($os; $operatingSystem $systemVersion) $browser"

    /**
     * Validates internal consistency of this profile so mismatched platform/OS/
     * browser combinations are caught before sending to Discord.
     *
     * Returns null when consistent, or a human-readable description of the
     * first inconsistency found.
     */
    /** Alias for the runtime IDENTIFY guard used by [IdentityProfileMatrix.validate]. */
    fun validateIdentifyProfile(): String? = consistencyCheck()

    fun consistencyCheck(): String? {
        val osLower = os.lowercase()
        val browserLower = browser.lowercase()
        val opSysLower = operatingSystem.lowercase()

        // Android browser must pair with Android OS.
        if (browserLower.contains("android") && osLower != "android") {
            return "Browser '$browser' is Android but os='$os' is not Android"
        }
        // Discord Client browser must pair with Windows/macOS/Linux, not Android.
        if (browserLower.contains("discord client") && osLower == "android") {
            return "Browser 'Discord Client' should not pair with os='Android'"
        }
        // operatingSystem must match os family.
        if (osLower == "android" && opSysLower != "android") {
            return "os='Android' but operatingSystem='$operatingSystem' is not 'android'"
        }
        if (osLower == "windows" && opSysLower != "windows") {
            return "os='Windows' but operatingSystem='$operatingSystem' is not 'windows'"
        }

        // Discord Android uses mobile client versions ("250.16 (4538)") and modern build
        // numbers (>= 100_000). Pairing it with a desktop-style SemVer ("16.3.8") and a
        // low desktop/iOS build (16388) is a fabricated hybrid that Discord's gateway
        // anti-abuse rejects with 4004 Authentication failed.
        val desktopSemVer = Regex("\\d+\\.\\d+\\.\\d+")
        if (browserLower.contains("android") &&
            (desktopSemVer.matches(clientVersion) || clientBuildNumber < 100_000)
        ) {
            return "Android browser '$browser' requires a mobile client version/build, " +
                "got version='$clientVersion' build=$clientBuildNumber"
        }
        // Discord Web identifies with browser_version + client_build_number, not a desktop
        // client_version string.
        if (browserLower.contains("discord web") && clientVersion.isNotBlank()) {
            return "Discord Web must omit client_version (got '$clientVersion')"
        }
        // Discord iOS uses mobile client versions and modern build numbers.
        if (browserLower.contains("ios") &&
            (desktopSemVer.matches(clientVersion) || clientBuildNumber < 100_000)
        ) {
            return "Discord iOS requires a mobile client version/build, " +
                "got version='$clientVersion' build=$clientBuildNumber"
        }
        // Discord Client (desktop) uses "1.0.x" versions with modern desktop build numbers.
        if (browserLower.contains("discord client") &&
            (!clientVersion.startsWith("1.0.") || clientBuildNumber < 100_000)
        ) {
            return "Discord Client requires a desktop version/build, " +
                "got version='$clientVersion' build=$clientBuildNumber"
        }
        return null
    }

    companion object {
        /**
         * Android mobile client profile. All values are injected by the caller
         * (typically from Build.MODEL / Build.VERSION.RELEASE on Android, or
         * hardcoded defaults in JVM tests) so this class has no android.os
         * dependency and remains pure-JVM testable.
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

/**
 * Minimal gateway IDENTIFY / X-Super-Properties block for raw user/self-bot account tokens,
 * matching upstream Kizzy. Only `os`, `browser`, and `device` are sent — no spoofed
 * `client_version` or `client_build_number` that could be flagged by Discord's gateway
 * anti-abuse checks.
 */
@Serializable
data class MinimalIdentifyProperties(
    val os: String,
    val browser: String,
    val device: String,
)
