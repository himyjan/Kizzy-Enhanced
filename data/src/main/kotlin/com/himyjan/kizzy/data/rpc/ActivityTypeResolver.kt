/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ActivityTypeResolver.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.rpc

import android.os.SystemClock
import com.himyjan.kizzy.preference.Prefs

private const val OVERRIDE_CACHE_TTL_MS = 5_000L

/**
 * Resolves Discord activity types and known app display names for a given package name.
 *
 * Resolution precedence in [resolve]:
 * 1. Explicit per-app user override from [Prefs].
 * 2. Built-in package and package-signature classification (when [useAutomaticDetection] is true).
 * 3. Media session metadata hint ([isMusicMetadata] -> [LISTENING], when [useAutomaticDetection] is true).
 * 4. Caller-supplied [fallback].
 */
object ActivityTypeResolver {

    const val PLAYING = 0
    const val STREAMING = 1
    const val LISTENING = 2
    const val WATCHING = 3

    // Valid Discord activity type IDs beyond standard media/game cards.
    const val CUSTOM_STATUS = 4
    const val COMPETING = 5
    const val HANG_STATUS = 6

    /** All valid Discord activity type IDs accepted during validation/import. */
    val KNOWN_TYPES: Set<Int> = setOf(
        PLAYING,
        STREAMING,
        LISTENING,
        WATCHING,
        CUSTOM_STATUS,
        COMPETING,
        HANG_STATUS,
    )

    /** Sentinel value indicating no resolved activity type yet. */
    const val DEFAULT_TYPE = -1

    /** Known music streaming and local music player package names. */
    val MUSIC_APPS: Set<String> = setOf(
        "com.spotify.music",
        "com.google.android.apps.youtube.music",
        "com.google.android.apps.googlemusic",
        "com.google.android.music",
        "com.amazon.mp3",
        "com.amazon.music",
        "com.apple.android.music",
        "com.soundcloud.android",
        "com.soundcloud.android.app",
        "deezer.android.app",
        "com.aspiro.tidal",
        "com.pandora.android",
        "com.rhapsody",
        "com.mixcloud.mixcloud.player",
        "com.mixcloud.android",
        "com.bandcamp.android",
        "com.qobuz.music",
        "com.anghmm.android",
        "com.kakao.music",
        "com.tencent.qqmusic",
        "com.netease.cloudmusic",
        "com.ximalaya.ting.android",
        "com.luna.music",
        "com.shazam.android",
        "com.himalaya.android",
        "com.ting.android.music",
        "com.musicradio.radiostation",
        "com.jrtstudio.AnotherMusicPlayer",
        "com.tbig.playerpro",
        "com.maxmpz.audioplayer",
        "com.sec.android.app.music",
        "com.sec.android.app.samsungapps",
        "com.sonyericsson.music",
        "org.oxycblt.auxio",
        "com.github.patrykandpatrick.vime",
        "code.name.monkey.retromusic",
        "com.simplecity.amp_library",
    )

    /** Known video streaming and local/network video player package names. */
    val VIDEO_APPS: Set<String> = setOf(
        "com.google.android.youtube",
        "com.google.android.apps.youtube.kids",
        "com.google.android.apps.youtube.unplugged",
        "com.google.android.youtube.tv",
        "com.google.android.youtube.googletv",
        "com.google.android.youtube.vr",
        "com.google.android.apps.mediashell",
        "com.google.android.videos",
        "com.google.android.apps.youtube.music.pipe",
        "app.morphe.android.youtube",
        "anddea.youtube",
        "org.schabi.newpipe",
        "com.netflix.mediaclient",
        "com.amazon.avod",
        "com.amazon.amazonvideo.livingroom",
        "com.disney.disneyplus",
        "com.hulu.plus",
        "com.hbo.hbonow",
        "com.wbd.stream",
        "tv.twitch.android.app",
        "com.plexapp.android",
        "org.jellyfin.mobile",
        "com.crunchyroll.crunchyroll",
        "jp.nicovideo.android",
        "tv.danmaku.bili",
        "com.bilibili.app.in",
        "com.iqiyi.i18n",
        "com.wetv.tv",
        "com.viki.android",
        "air.tv.abema.abemaTV",
        "com.zhiliaoapp.musically",
        "com.ss.android.ugc.trill",
        "com.instagram.android",
        "com.mxtech.videoplayer.ad",
        "com.mxtech.videoplayer.pro",
        "org.videolan.vlc",
        "is.xyz.mpv",
        "com.brouken.player",
    )

    /** Known live streaming platform package names. */
    val LIVESTREAM_APPS: Set<String> = setOf(
        "tv.twitch.android.app",
        "tv.twitch.android.viewer",
        "com.kick.mobile",
        "com.kick.android",
        "jp.nicovideo.android",
        "com.google.android.youtube",
    )

    // Substring signatures matched against lowercased package names for music/YouTube clients.
    private val MUSIC_SIGNATURES: List<String> = listOf(
        "youtube.music",
        "kapp.youtube",
        "metrolist",
        "archivetune",
        "natune",
        "intertune",
        "astertune",
        "metrofuse",
        "innertune",
        "outertune",
        "mist",
        "meld",
        "bitchord",
        "bitcord",
        "lastwave",
        "convx",
        "vivimusic",
        "dollbloom",
        "limusic",
        "sekaitune",
        "lunartune",
        "smusic",
        "simpletube",
        "kreate",
        "vitune",
        "simpmusic",
        "ymusic",
        "ymusicapp",
        "harmony",
        "harmonymusic",
        "gyawun",
        "musify",
        "namida",
        "bloomee",
        "vimusic",
        "spotube",
        "morphe",
        "anddea",
        "revanced",
        "newpipe",
        "pipepipe",
        "tubular",
        "libretube",
        "clipious",
        "skytube",
        "grayjay",
        "noutube",
        "freetube",
        "bravepipe",
        "spotify",
        "soundcloud",
        "deezer",
        "tidal",
        "pandora",
        "bandcamp",
        "qobuz",
        "mixcloud",
        "poweramp",
        "musicolet",
        "amazon.mp3",
        "amazon.music",
        "apple.android.music",
        "google.android.music",
        "music",
        "streetvoice",
        "nicobox",
    )

    private val VIDEO_SIGNATURES: List<String> = listOf(
        "youtube",
        "netflix",
        "vlc",
        "mxtech",
        "disneyplus",
        "crunchyroll",
        "primevideo",
        "amazon.avod",
        "mediashell",
        "videolan",
    )

    private val LIVESTREAM_SIGNATURES: List<String> = listOf(
        "twitch",
        "kick.mobile",
        "kick.android",
    )

    private val knownAppNames: Map<String, String> = mapOf(
        "jp.nicovideo.nicobox" to "ボカコレ",
    )

    private val knownTypes: Map<String, Int> = buildMap {
        MUSIC_APPS.forEach { put(it, LISTENING) }
        VIDEO_APPS.forEach { put(it, WATCHING) }
        LIVESTREAM_APPS.forEach { put(it, STREAMING) }
    }

    private data class OverrideCacheEntry(
        val overrides: Map<String, Int>,
        val cachedAtMs: Long,
    )

    private val cacheLock = Any()

    @Volatile
    private var overrideCache: OverrideCacheEntry? = null

    /**
     * Returns the human-readable label for a Discord activity type ID.
     *
     * Used to build RPC titles like "Playing Google" or "Listening Spotify"
     * so the presence name includes the activity verb instead of just the app name.
     *
     * @param type Discord activity type ID ([PLAYING], [STREAMING], [LISTENING],
     * [WATCHING], [COMPETING], or other).
     * @return Capitalized label (e.g., "Playing", "Streaming", "Listening"),
     *         or "Activity" for unknown types.
     */
    fun activityTypeLabel(type: Int): String = when (type) {
        PLAYING -> "Playing"
        STREAMING -> "Streaming"
        LISTENING -> "Listening"
        WATCHING -> "Watching"
        COMPETING -> "Competing"
        CUSTOM_STATUS -> "Custom Status"
        HANG_STATUS -> "Hang Status"
        else -> "Activity"
    }

    /** Returns `true` if [type] is a known Discord activity type identifier. */
    fun isKnownType(type: Int): Boolean = type in KNOWN_TYPES

    /** Returns a preferred fallback display name for [packageName] when known, or `null`. */
    fun knownAppName(packageName: String?): String? {
        val normalized = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return knownAppNames[normalized]
    }

    private fun overrides(): Map<String, Int> = synchronized(cacheLock) {
        val now = SystemClock.elapsedRealtime()
        val current = overrideCache
        if (current != null && now - current.cachedAtMs < OVERRIDE_CACHE_TTL_MS) {
            return@synchronized current.overrides
        }
        val fresh = Prefs.getAppActivityTypes()
        overrideCache = OverrideCacheEntry(overrides = fresh, cachedAtMs = now)
        return@synchronized fresh
    }

    /** Invalidates the cached per-app user activity type overrides. */
    fun invalidateCache() = synchronized(cacheLock) {
        overrideCache = null
    }

    /**
     * Returns the built-in activity type for [packageName] from exact package maps or
     * package signatures, or `null` if no built-in rule matches.
     */
    fun knownType(packageName: String?): Int? {
        val normalized = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        knownTypes[normalized]?.let { return it }

        val lowerPkg = normalized.lowercase()
        // Evaluate livestream and music signatures before video so packages like "youtube.music"
        // resolve as LISTENING rather than generic WATCHING.
        return when {
            LIVESTREAM_SIGNATURES.any { lowerPkg.contains(it) } -> STREAMING
            MUSIC_SIGNATURES.any { lowerPkg.contains(it) } -> LISTENING
            VIDEO_SIGNATURES.any { lowerPkg.contains(it) } -> WATCHING
            else -> null
        }
    }

    /**
     * Resolves the Discord activity type for [packageName] using user overrides, built-in
     * app classification, session metadata hints, and [fallback].
     */
    fun resolve(
        packageName: String?,
        isMusicMetadata: Boolean = false,
        fallback: Int = DEFAULT_TYPE,
        useAutomaticDetection: Boolean = true,
    ): Int {
        val normalized = packageName?.trim()?.takeIf { it.isNotEmpty() }
        if (normalized != null) {
            overrides()[normalized]?.let { return it }
            if (useAutomaticDetection) {
                knownType(normalized)?.let { return it }
            }
        }
        if (useAutomaticDetection && isMusicMetadata) return LISTENING
        return fallback
    }
}