/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * Constants.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.rpc

import com.himyjan.kizzy.resources.R
import android.util.SparseArray
import androidx.core.util.sparseArrayOf

/**
 * Shared constants, platform/activity mappings, and gateway `IDENTIFY` spoofing rules
 * used across Discord Rich Presence components.
 */
object Constants {
    private const val WSRV = "https://wsrv.nl"
    private const val GH_RAW = "https://raw.githubusercontent.com/himyjan/Kizzy-Enhanced/master"

    const val NINTENDO_LINK = "https://www.nintendo.com/eu/media/images/01_website_elements/icons/Nintendo_Website_icon_144x144.png"
    const val NINTENDO_SWITCH_LINK = "https://thumb.wikimedia.org/wikipedia/commons/thumb/0/04/Nintendo_Switch_logo%2C_square.png/960px-Nintendo_Switch_logo%2C_square.png?utm_source=commons.wikimedia.org&utm_campaign=index&utm_content=thumbnail&_=20161020164732"
    const val NINTENDO_SWITCH_2_LINK = "https://thumb.wikimedia.org/wikipedia/commons/thumb/c/c9/Nintendo_Switch_2_logo.svg/960px-Nintendo_Switch_2_logo.svg.png?utm_source=commons.wikimedia.org&utm_campaign=index&utm_content=thumbnail&_=20250705022719"
    const val XBOX_LINK = "https://cms-assets.xboxservices.com/assets/88/28/882818d2-515c-48e6-b986-e7ebeed35bdd.png?n=Xbox-App_App-Icon-0_360x360.png"
    const val Play_Station_LINK = "https://gmedia.playstation.com/is/image/SIEPDC/ps-logo-favicon?\$icon-196-196--t$"
    const val DROIDDECK_LINK = "https://droid-deck.dev/assets/img/icon-512.png"
    const val EDEN_LINK = "https://wsrv.nl/?url=git.eden-emu.dev/assets/img/logo.svg&output=png&w=512&h=512"
    const val SAMSUNG_LINK = "https://developer.android.com/static/images/brand/android-head_flat.png"
    const val IOS_LINK = "https://developer.apple.com/assets/elements/icons/ios-27-num/ios-27-num-256x256_2x.png"
    const val ANDROID_LINK = "https://developer.android.com/static/images/brand/android-head_flat.png"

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

    val ACTIVITY_STATUS: SparseArray<String> = sparseArrayOf(
        R.string.status_online to "online",
        R.string.status_idle to "idle",
        R.string.status_dnd to "dnd",
        R.string.status_offline to "offline",
        R.string.status_invisible_offline to "invisible",
    )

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