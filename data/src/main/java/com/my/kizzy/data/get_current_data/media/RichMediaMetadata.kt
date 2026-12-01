/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * RichMediaMetadata.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 */

package com.my.kizzy.data.get_current_data.media

import com.my.kizzy.data.rpc.RpcImage
import com.my.kizzy.data.rpc.Timestamps

/**
 * Rich snapshot of an active Android media session resolved for Discord Rich Presence
 * and UI preview rendering[cite: 22].
 */
data class RichMediaMetadata(
    val appName: String? = null,
    val packageName: String = "",
    val title: String? = null,
    val artist: String? = null,
    /** Song title shown as Line 1 / details on Discord RPC[cite: 22]. */
    val songTitle: String? = null,
    /** Artist name shown as Line 2 / state on Discord RPC[cite: 22]. */
    val artistName: String? = null,
    val state: String? = null,
    val album: String? = null,
    /**
     * Best-effort playlist name, used for the large image text when the track
     * has no album (players rarely publish it)[cite: 22].
     */
    val playlistName: String? = null,
    /**
     * Resolved hover text for the large image (album name or playlist name)[cite: 22].
     */
    val albumName: String? = null,
    /**
     * `true` when [albumName] came from a playlist name rather than an album title[cite: 22].
     */
    val largeTextIsPlaylist: Boolean = false,
    val coverArt: RpcImage? = null,
    val appIcon: RpcImage? = null,
    val playbackStateIcon: RpcImage? = null,
    val smallImage: RpcImage? = null,
    val playbackStatusText: String? = null,
    val smallImageChannelUrl: String? = null,
    val playbackState: Int? = null,
    val duration: Long = 0L,
    val position: Long = 0L,
    val timestamps: Timestamps? = null,
    val audioChannels: String? = null,
    val allArtists: List<String> = emptyList(),
    /**
     * Whether the media session carries artist or album metadata, indicating
     * a music track rather than a generic video[cite: 22].
     */
    val isMusicMetadata: Boolean = false,
    /**
     * Direct URL of the track or video when resolved (never a search URL)[cite: 22].
     */
    val mediaUrl: String? = null,
    /**
     * Clickable URL for the details line (direct [mediaUrl] with search fallback)[cite: 22].
     */
    val detailsUrl: String? = null,
    /**
     * Clickable URL for the state line (artist/channel page or artist search fallback)[cite: 22].
     */
    val stateUrl: String? = null,
    /**
     * URL of the artist or uploader channel when known[cite: 22].
     */
    val artistUrl: String? = null,
    /**
     * URL of the album when published by the session[cite: 22].
     */
    val albumUrl: String? = null,
    /**
     * URL of the playlist when published by the session[cite: 22].
     */
    val playlistUrl: String? = null,
    /**
     * URL of the channel used as a fallback link[cite: 22].
     */
    val channelUrl: String? = null,
    val statusDisplayType: Int? = null,
)