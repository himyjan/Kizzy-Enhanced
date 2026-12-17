/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * PlatformIcons.kt is part of Kizzy (Google Play Store variant)
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 */

package com.himyjan.kizzy.data.rpc

/**
 * Google Play Store variant platform icons and spoofing constants.
 *
 * Removes copyrighted platform icon SVGs (Nintendo, Xbox, PlayStation, Wii U, 3DS, etc.)
 * to avoid trademark/IP infringement. Platform icon links resolve to generic, non-trademarked
 * placeholder SVGs proxied through wsrv.nl so Discord Rich Presence cards render without
 * copyrighted artwork.
 *
 * SPOOF_PLATFORMS and spoofIdentifyProperties are intentionally minimal — the Play variant
 * does not support Gateway User-Token RPC connections, so platform badge spoofing is not needed.
 *
 * NOTE: No android.R or app R references here — library flavor source sets cannot resolve R.
 * Resource-dependent constants (ACTIVITY_STATUS, etc.) live in main Constants.kt.
 */
object PlatformIcons {

    /**
     * Base URL for wsrv.nl image proxy service.
     *
     * wsrv.nl fetches remote images (e.g. SVG from GitHub raw) and rasterizes them into
     * Discord-compatible PNGs.
     */
    private const val WSRV = "https://wsrv.nl"

    /**
     * Raw GitHub content host for generic platform icon SVGs.
     *
     * Repository: himyjan/Kizzy-Enhanced, branch: master.
     * Files must be public-domain or CC0-licensed (no trademarked logos).
     */
    private const val GH_RAW = "https://raw.githubusercontent.com/himyjan/Kizzy-Enhanced/master"

    /**
     * Generic platform icon links for Play Store compliance.
     *
     * All links resolve to the same generic placeholder SVG. Replace with your own
     * public-domain or CC0-licensed SVG assets as needed.
     */
    const val NINTENDO_LINK = "$WSRV/?url=$GH_RAW/generic-console.svg&w=512&h=512&output=png"
    const val NINTENDO_SWITCH_LINK = "$WSRV/?url=$GH_RAW/generic-console.svg&w=512&h=512&output=png"
    const val NINTENDO_SWITCH_2_LINK = "$WSRV/?url=$GH_RAW/generic-console.svg&w=512&h=512&output=png"
    const val WII_U_LINK = "$WSRV/?url=$GH_RAW/generic-console.svg&w=512&h=512&output=png"
    const val N3DS_LINK = "$WSRV/?url=$GH_RAW/generic-console.svg&w=512&h=512&output=png"
    const val XBOX_LINK = "$WSRV/?url=$GH_RAW/generic-console.svg&w=512&h=512&output=png"
    const val PS5_LINK = "$WSRV/?url=$GH_RAW/generic-console.svg&w=512&h=512&output=png"
    const val PS4_LINK = "$WSRV/?url=$GH_RAW/generic-console.svg&w=512&h=512&output=png"
    const val DROIDDECK_LINK = "$WSRV/?url=$GH_RAW/generic-console.svg&w=512&h=512&output=png"
    const val EDEN_LINK = "$WSRV/?url=$GH_RAW/generic-console.svg&w=512&h=512&output=png"
    const val SAMSUNG_LINK = "$WSRV/?url=$GH_RAW/generic-console.svg&w=512&h=512&output=png"
    const val IOS_LINK = "$WSRV/?url=$GH_RAW/generic-console.svg&w=512&h=512&output=png"
    const val ANDROID_LINK = "$WSRV/?url=$GH_RAW/generic-console.svg&w=512&h=512&output=png"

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

    // Play Store variant does not support Gateway User-Token RPC,
    // so platform badge spoofing is intentionally removed.
    val SPOOF_PLATFORMS: Map<String, String> = emptyMap()

    /**
     * Timestamp source options (`label` -> `modeId`) for Manual RPC.
     */
    val TIMESTAMP_MODES: Map<String, String> = linkedMapOf(
        "Media / App (default)" to "default",
        "Same as current time of day" to "current",
        "Custom" to "custom",
    )

    /**
     * Play Store variant does not support Gateway User-Token RPC connections,
     * so spoofIdentifyProperties always returns default values.
     */
    fun spoofIdentifyProperties(platform: String): Triple<String, String, String> =
        Triple("Discord Client", "Windows", "ktor")
}
