/*
 *
 * ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * LiveLyricsHolder.kt is part of Kizzy
 *  *  * and can not be copied and/or distributed without the express
 *  *  * permission of himyjan(Vaibhav)
 *  ******************************************************************
 *
 */

package com.himyjan.kizzy.data.rpc

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Holds the current live lyric line and track context so that [ManualRpcService]
 * and [MediaRpcService] can render {{lyrics}} templates without coupling directly
 * to MediaController callbacks.
 *
 * Tracks [trackKey] so lyrics are cleared immediately when the track changes,
 * preventing stale lines from one song leaking into the next.
 */
data class LiveLyricsState(
    /** Stable key identifying the current track (title|artist|album). */
    val trackKey: String = "",
    /** Current lyric line, trimmed and normalized. Null when no lyrics are available. */
    val lyricLine: String? = null,
    /** Whether playback is currently active. Lyrics are cleared when paused/stopped. */
    val isPlaying: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LiveLyricsState) return false
        return trackKey == other.trackKey &&
            lyricLine == other.lyricLine &&
            isPlaying == other.isPlaying
    }

    override fun hashCode(): Int {
        var result = trackKey.hashCode()
        result = 31 * result + (lyricLine?.hashCode() ?: 0)
        result = 31 * result + isPlaying.hashCode()
        return result
    }
}

/**
 * Singleton holder for live lyrics state. Media extraction code (MediaController
 * listener, NotificationListenerService, etc.) publishes here; RPC services observe
 * only changes that affect {{lyrics}} templates.
 */
object LiveLyricsHolder {
    private val _state = MutableStateFlow(LiveLyricsState())
    val state: StateFlow<LiveLyricsState> = _state.asStateFlow()

    /**
     * Updates the current lyric line for a given track key.
     *
     * @param trackKey Stable key identifying the current track (e.g. "title|artist|album").
     *                 When this differs from the previous track key, stale lyrics are cleared.
     * @param rawLyric Raw lyric text from the media session / notification extras. Blank
     *                 or null clears the current line.
     * @param isPlaying Whether playback is active. Lyrics are suppressed when paused/stopped.
     */
    fun updateLyric(
        trackKey: String,
        rawLyric: String?,
        isPlaying: Boolean,
    ) {
        val cleaned = rawLyric
            ?.lineSequence()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.joinToString(" · ")
            ?.takeIf { it.isNotEmpty() }

        val prev = _state.value
        val nextLyric = when {
            // Track changed: reset unless the new track already supplied a line.
            prev.trackKey != trackKey -> cleaned
            // Same track: keep latest non-blank lyric, or clear if explicitly null.
            else -> cleaned
        }

        val next = LiveLyricsState(
            trackKey = trackKey,
            lyricLine = if (isPlaying) nextLyric else null,
            isPlaying = isPlaying,
        )

        if (next != prev) {
            _state.value = next
        }
    }

    /** Clears all lyrics state (called when playback stops or listener disconnects). */
    fun clear() {
        if (_state.value != LiveLyricsState()) {
            _state.value = LiveLyricsState()
        }
    }
}
