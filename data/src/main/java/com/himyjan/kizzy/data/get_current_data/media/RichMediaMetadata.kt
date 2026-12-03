/*
 *
 * ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * RichMediaMetadata.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 */

package com.himyjan.kizzy.data.get_current_data.media

import com.himyjan.kizzy.data.rpc.RpcImage
import kotlin.time.Duration

/**
 * Rich snapshot of an active Android media session resolved for Discord Rich Presence
 * and UI preview rendering.
 *
 * Fields use Discord Social SDK naming:
 * - `details` -> what the player is doing (song title)
 * - `state` -> their current status (artist name)
 * - `largeImage` / `largeText` -> large artwork + hover text
 * - `smallImage` / `smallText` -> small artwork + hover text
 */
data class RichMediaMetadata(
    val appName: String? = null,
    val packageName: String = "",
    val title: String? = null,
    val artist: String? = null,
    /** What the player is doing -> Discord `details` field. */
    val details: String? = null,
    /** Their current status -> Discord `state` field. */
    val state: String? = null,
    val album: String? = null,
    /**
     * Best-effort playlist name, used for the large image text when the track
     * has no album (players rarely publish it).
     */
    val playlistName: String? = null,
    /**
     * Resolved hover text for the large image (album name or playlist name).
     * -> Discord `assets.largeText`.
     */
    val largeText: String? = null,
    /**
     * `true` when [largeText] came from a playlist name rather than an album title.
     */
    val largeTextIsPlaylist: Boolean = false,
    val coverArt: RpcImage? = null,
    val appIcon: RpcImage? = null,
    val playbackStateIcon: RpcImage? = null,
    val smallImage: RpcImage? = null,
    /**
     * Hover/tooltip text for the small image -> Discord `assets.smallText`.
     */
    val smallText: String? = null,
    val smallImageChannelUrl: String? = null,
    val playbackState: Int? = null,
    val duration: Long = 0L,
    val position: Long = 0L,
    val startOffset: Duration? = null,
    val audioChannels: String? = null,
    val allArtists: List<String> = emptyList(),
    /**
     * Whether the media session carries artist or album metadata, indicating
     * a music track rather than a generic video.
     */
    val isMusicMetadata: Boolean = false,
    /**
     * Direct URL of the track or video when resolved (never a search URL).
     */
    val mediaUrl: String? = null,
    /**
     * Clickable URL for the details line (direct [mediaUrl] with search fallback).
     * -> Discord `detailsUrl`.
     */
    val detailsUrl: String? = null,
    /**
     * Clickable URL for the state line (artist/channel page or artist search fallback).
     * -> Discord `stateUrl`.
     */
    val stateUrl: String? = null,
    /**
     * URL of the artist or uploader channel when known.
     */
    val artistUrl: String? = null,
    /**
     * URL of the album when published by the session.
     */
    val albumUrl: String? = null,
    /**
     * URL of the playlist when published by the session.
     */
    val playlistUrl: String? = null,
    /**
     * URL of the channel used as a fallback link.
     */
    val channelUrl: String? = null,
    val statusDisplayType: Int? = null,
)