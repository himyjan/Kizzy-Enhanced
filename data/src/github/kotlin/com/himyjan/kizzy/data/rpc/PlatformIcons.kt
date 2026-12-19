/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * PlatformIcons.kt is part of Kizzy (GitHub Release variant)
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 */

package com.himyjan.kizzy.data.rpc

/**
 * GitHub Release variant platform icons and spoofing constants.
 *
 * Includes copyrighted platform icon SVGs proxied through wsrv.nl (rasterized to 512x512 PNG
 * for Discord's external media proxy), full SPOOF_PLATFORMS mapping, and spoofIdentifyProperties
 * for Gateway User-Token RPC connections.
 *
 * Repository must be public so wsrv.nl servers can fetch the raw .svg without auth.
 *
 * NOTE: No android.R or app R references here — library flavor source sets cannot resolve R.
 * Resource-dependent constants (ACTIVITY_STATUS using R.string) live in main Constants.kt.
 */
object PlatformIcons {

    /**
     * Base URL for wsrv.nl image proxy service.
     *
     * wsrv.nl fetches remote images (e.g. SVG from GitHub raw) and rasterizes them into
     * Discord-compatible PNGs. Required because Discord's external media proxy supports
     * raster PNGs but not raw SVGs.
     */
    private const val WSRV = "https://wsrv.nl"


    /**
     * Platform icon links proxied through wsrv.nl → 512×512 PNG.
     *
     * Each URL resolves to:
     *   https://wsrv.nl/?url=<GH_RAW>/<filename>.svg&w=512&h=512&output=png
     *
     * Force 1:1 square raster PNG so Discord's external media proxy renders them reliably
     * as Rich Presence cover art / small images.
     *
     * Matching SVG files must exist in the public GitHub repo at the exact filenames below.
     */
    const val NINTENDO_LINK = "https://pbs.twimg.com/profile_images/823439425593954305/j0L7_KyW_400x400.jpg"
    const val NINTENDO_SWITCH_LINK = "$WSRV/?url=https://upload.wikimedia.org/wikipedia/commons/c/c9/Nintendo_Switch_2_logo.svg?utm_source=commons.wikimedia.org&utm_campaign=imageinfo&utm_content=original&w=512&h=512&output=png"
    const val XBOX_LINK = "https://www.xbox.com/favicon.svg"
    const val PS5_LINK = "$WSRV/?url=https://www.playstation.com/favicon.svg&w=512&h=512&output=png"
    const val PS4_LINK = "$WSRV/?url=https://www.playstation.com/favicon.svg&w=512&h=512&output=png"
    const val DROIDDECK_LINK = "$WSRV/?url=https://raw.githubusercontent.com/Droid-Deck/DroidDeck/refs/heads/main/artwork/droiddeck-mark.svg&w=512&h=512&output=png"
    const val EDEN_LINK = "$WSRV/?url=https://git.eden-emu.dev/assets/img/logo.svg&w=512&h=512&output=png"
    const val SAMSUNG_LINK = "https://resources.samsung.com/etc.clientlibs/samsung/clientlibs/consumer/global/clientlib-common/resources/images/Favicon.png"
    const val IOS_LINK = "$WSRV/?url=https://www.apple.com/favicon.ico&w=512&h=512&output=png"
    const val ANDROID_LINK = "$WSRV/?url=https://www.gstatic.com/devrel-devsite/prod/v44f2b410b630921124fa07b0778c464f7712d8f06e1bd27c873fa41e09eb5079/android/images/favicon.svg&w=512&h=512&output=png"

    const val NINTENDO = "Nintendo Switch"
    const val NINTENDO_SWITCH_2 = "Nintendo Switch 2"
    const val NINTENDO_3DS = "Nintendo-3DS"
    const val WII_U = "Wii-U"
    const val XBOX = "Xbox"
    const val ANDROID = "Android"
    const val DROIDDECK = "DroidDeck"
    const val EDEN = "Eden"

    const val APPLICATION_ID = "1522589499903840448"
    const val IMGUR_CLIENT_ID = "d70305e7c3ac5c6"
    const val APP_DIRECTORY = "App Directory"
    const val DOWNLOADS_DIRECTORY = "Downloads Directory"
    const val MAX_ALLOWED_CHARACTER_LENGTH = 32

    // Discord snowflake IDs are 64-bit unsigned integers, typically 18-19 decimal digits.
    val MAX_APPLICATION_ID_LENGTH_RANGE: IntRange = 18..19

    // Activity types exposed in UI pickers that Discord renders as Rich Presence cards.
    val ACTIVITY_TYPE: Map<String, Int> = mapOf(
        "Playing" to 0,
        "Streaming" to 1,
        "Listening" to 2,
        "Watching" to 3,
        "Competing" to 5,
    )

    // Full set of `discordpp::ActivityTypes` IDs, including non-card profile/voice types (4, 6).
    val KNOWN_ACTIVITY_TYPES: Set<Int> = setOf(0, 1, 2, 3, 4, 5, 6)

    val ACTIVITY_PLATFORMS: Map<String, String> = mapOf(
        "Android" to "android",
        "Desktop" to "desktop",
        "DroidDeck" to "droideck",
        "Eden" to "eden",
        "Embedded" to "embedded",
        "IOS" to "ios",
        "Nintendo Switch 2" to "nintendo-switch-2",
        "PlayStation 4" to "ps4",
        "PlayStation 5" to "ps5",
        "Samsung" to "samsung",
        "Xbox" to "xbox",
    )

    /**
     * Platform-indicator spoofing options (`label` -> `platformId`) used to set gateway
     * `IDENTIFY` client properties. An empty value leaves desktop/default behavior.
     */
    val SPOOF_PLATFORMS: Map<String, String> = linkedMapOf(
        "None (Default)" to "",
        "Desktop" to "desktop",
        "Web" to "web",
        "Android" to "android",
        "iOS" to "ios",
        "Xbox" to "xbox",
        "PlayStation 4" to "ps4",
        "PlayStation 5" to "ps5",
        "VR" to "vr",
    )

    /**
     * Timestamp source options (`label` -> `modeId`) for Manual RPC.
     */
    val TIMESTAMP_MODES: Map<String, String> = linkedMapOf(
        "Media / App (default)" to "default",
        "Same as current time of day" to "current",
        "Custom" to "custom",
    )

    /**
     * Maps a spoof platform identifier to `(browser, os, device)` properties sent during
     * Discord gateway `IDENTIFY`. Mobile targets use platform-specific `os`/`device` values
     * so mobile status indicators are recognized properly.
     */
    fun spoofIdentifyProperties(platform: String): Triple<String, String, String> = when (platform) {
        "desktop" -> Triple("Discord Client", "Windows", "ktor")
        "web" -> Triple("Discord Web", "Windows", "ktor")
        "android" -> Triple("Discord Android", "Android", "Discord Android")
        "ios" -> Triple("Discord iOS", "iOS", "Discord iOS")
        "samsung" -> Triple("Discord Android", "Android", "Samsung")
        "xbox",
        "ps4",
        "ps5",
        "nintendo-switch",
        "nintendo-switch-2",
        "eden",
        "playstation", -> Triple("Discord Embedded", "Windows", "ktor")
        "droideck" -> Triple("Discord Android", "Android", "DroidDeck")
        "vr" -> Triple("Discord VR", "Windows", "ktor")
        else -> Triple("Discord Client", "Windows", "ktor")
    }
}
