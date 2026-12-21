/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * Constants.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 */

/**
 * Shared constants, platform/activity mappings, and gateway `IDENTIFY` spoofing rules
 * used across Discord Rich Presence components.
 *
 * Flavor-specific overrides (platform icon URLs, display names, SPOOF_PLATFORMS,
 * spoofIdentifyProperties) are provided by [PlatformIcons] in each flavor source set:
 * - data/src/github/.../PlatformIcons.kt (github flavor): copyrighted icons + spoofing
 * - data/src/play/.../PlatformIcons.kt (play flavor): generic icons + no spoofing
 *
 * Resource-dependent constants (ACTIVITY_STATUS using R.string) and shared non-flavor
 * constants (APPLICATION_ID, IMGUR_CLIENT_ID, etc.) live here in main.
 */
package com.himyjan.kizzy.data.rpc

import com.himyjan.kizzy.resources.R
import android.util.SparseArray
import androidx.core.util.sparseArrayOf

object Constants {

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

    // Lazy so JVM unit tests can read the pure-Kotlin constants (KNOWN_ACTIVITY_TYPES,
    // ACTIVITY_PLATFORMS, ...) without initializing Android's SparseArray.
    val ACTIVITY_STATUS: SparseArray<String> by lazy {
        sparseArrayOf(
            R.string.status_online to "online",
            R.string.status_idle to "idle",
            R.string.status_dnd to "dnd",
            R.string.status_offline to "offline",
            R.string.status_invisible_offline to "invisible",
        )
    }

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
     * Timestamp source options (`label` -> `modeId`) for Manual RPC.
     */
    val TIMESTAMP_MODES: Map<String, String> = linkedMapOf(
        "Media / App (default)" to "default",
        "Same as current time of day" to "current",
        "Custom" to "custom",
    )
}
