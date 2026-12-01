/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * CommonRpc.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.my.kizzy.data.rpc

/**
 * Normalized internal representation of a Discord Rich Presence activity and its
 * associated media, link, and display metadata prior to gateway serialization.
 *
 * @property name Primary activity name displayed on the presence.
 * @property type Discord activity type ID (`0` = Playing, `1` = Streaming, `2` = Listening,
 * `3` = Watching, `5` = Competing), or `null` to fall back to defaults.
 * @property details First secondary text line (e.g., track title or current action).
 * @property state Second secondary text line (e.g., artist name or session state).
 * @property detailsUrl Optional URL linked from the details line.
 * @property stateUrl Optional URL linked from the state line.
 * @property partyCurrentSize Current party/lobby size when party metadata is active.
 * @property partyMaxSize Maximum party/lobby size when party metadata is active.
 * @property largeImage Large artwork source (application icon, bitmap, Discord asset, or URL).
 * @property smallImage Small artwork source (e.g., player badge or channel avatar).
 * @property largeUrl Click target URL associated with the large image.
 * @property smallUrl Click target URL associated with the small image.
 * @property smallImageChannelUrl Channel URL used when the small image links to a channel.
 * @property largeText Tooltip/label text for the large image.
 * @property smallText Tooltip/label text for the small image.
 * @property songTitle The song title displayed as details.
 * @property artistName The artist name displayed as state.
 * @property albumName The album name shown as large image hover text.
 * @property playbackStatusText The playback status shown as small image hover text.
 * @property time Start/end timestamps for elapsed or remaining progress bars.
 * @property packageName Raw or legacy-prefixed package identifier from the source tracker.
 * @property platform Optional platform label for the activity.
 * @property mediaUrl Direct track/video/stream URL when available.
 * @property albumUrl Direct album URL used as a fallback link.
 * @property playlistUrl Direct playlist URL preferred for cover/playlist links.
 * @property largeTextIsPlaylist `true` when [largeText] holds a playlist name rather than an album.
 * @property channelUrl Direct artist or channel URL used as a final link fallback.
 * @property playbackState Android `PlaybackState` constant describing current playback status.
 * @property appPackage Clean package name of the source app without legacy prefixes.
 * @property appName Human-readable application name (e.g., `"YouTube Music"`).
 * @property isMusicMetadata `true` when media session metadata indicates a music track.
 * @property statusDisplayType Member-list status display selector (`0` = name, `1` = details,
 * `2` = state), or `null` for default.
 */
data class CommonRpc(
    val name: String = "",
    val type: Int? = null,
    val songTitle: String? = "",
    val artistName: String? = "",
    val detailsUrl: String? = null,
    val stateUrl: String? = null,
    val partyCurrentSize: Int? = null,
    val partyMaxSize: Int? = null,
    val largeImage: RpcImage? = null,
    val smallImage: RpcImage? = null,
    val largeUrl: String? = null,
    val smallUrl: String? = null,
    val smallImageChannelUrl: String? = null,
    var albumName: String? = null,
    var playbackStatusText: String? = null,
    val time: Timestamps? = null,
    val packageName: String = "",
    val platform: String? = null,
    val mediaUrl: String? = null,
    val albumUrl: String? = null,
    val playlistUrl: String? = null,
    val largeTextIsPlaylist: Boolean = false,
    val channelUrl: String? = null,
    val playbackState: Int? = null,
    val appPackage: String = "",
    val appName: String = "",
    val isMusicMetadata: Boolean = false,
    val statusDisplayType: Int? = null,
)