package kizzy.gateway

/**
 * Single source of truth for coherent Discord Gateway IDENTIFY profiles.
 *
 * Discord's gateway rejects fabricated hybrid fingerprints (e.g. `Discord Client` on Windows
 * paired with the Android/iOS `16.3.8` / `16388` pair) with OP 10 HELLO followed by a
 * heartbeat-only zombie socket that never reaches READY. Every built-in preset here pairs
 * matching browser, OS, version, and build numbers; callers must use [forPlatform] rather
 * than assembling ad-hoc profiles from raw version/build constants.
 */
object IdentityProfileMatrix {

    const val DESKTOP_CLIENT_VERSION = "1.0.9175"
    const val DESKTOP_CLIENT_BUILD_NUMBER = 354120
    const val ACCOUNT_WEB_CLIENT_BUILD_NUMBER = 354120

    const val ANDROID_CLIENT_VERSION = "250.16 (4538)"
    const val ANDROID_CLIENT_BUILD_NUMBER = 253810

    const val WEB_CLIENT_VERSION = ""
    const val WEB_CLIENT_BUILD_NUMBER = 354120

    /** Coherent desktop profile (OAuth2 Bearer / Bot tokens). */
    val DESKTOP: ClientIdentityProfile = ClientIdentityProfile.desktopDefault(
        clientVersion = DESKTOP_CLIENT_VERSION,
        clientBuildNumber = DESKTOP_CLIENT_BUILD_NUMBER,
    )

    /** Coherent Android mobile profile. */
    val ANDROID: ClientIdentityProfile = ClientIdentityProfile.androidDefault(
        clientVersion = ANDROID_CLIENT_VERSION,
        clientBuildNumber = ANDROID_CLIENT_BUILD_NUMBER,
    )

    /** Coherent Discord Web profile (no desktop client_version string). */
    val WEB: ClientIdentityProfile = ClientIdentityProfile.webDefault(
        clientVersion = WEB_CLIENT_VERSION,
        clientBuildNumber = WEB_CLIENT_BUILD_NUMBER,
    ).copy(device = "Windows")

    /**
     * Coherent profile for raw user/self-bot account tokens. IDENTIFY and X-Super-Properties
     * emit the minimal `{os, browser, device}` block; the version/build are kept consistent
     * solely for local validation and User-Agent construction.
     */
    val ACCOUNT_TOKEN: ClientIdentityProfile = ClientIdentityProfile(
        os = "Windows",
        operatingSystem = "windows",
        systemVersion = "10.0.22631",
        browser = "Discord Web",
        device = "Windows",
        clientVersion = WEB_CLIENT_VERSION,
        clientBuildNumber = ACCOUNT_WEB_CLIENT_BUILD_NUMBER,
    )

    /**
     * Resolves a coherent profile for the user's platform spoof selection. Preset pairs are
     * immutable: a stale DataStore version/build override can never be mixed into a preset.
     */
    fun forPlatform(
        platform: String?,
        device: String? = null,
    ): ClientIdentityProfile {
        val base = when (platform?.trim()?.lowercase()) {
            "android", "samsung", "droideck" -> ANDROID
            "web" -> WEB
            "desktop", "", null -> DESKTOP
            // iOS, VR, embedded console targets run on desktop/Web-compatible builds.
            else -> DESKTOP
        }
        return if (device.isNullOrBlank()) base else base.copy(device = device)
    }

    /** Validates a profile with the exact runtime validator used before OP 2 IDENTIFY. */
    fun validate(profile: ClientIdentityProfile): String? = profile.consistencyCheck()

    /** All built-in presets, for matrix validation in tests. */
    val ALL_PRESETS: List<ClientIdentityProfile> = listOf(DESKTOP, ANDROID, WEB, ACCOUNT_TOKEN)
}
