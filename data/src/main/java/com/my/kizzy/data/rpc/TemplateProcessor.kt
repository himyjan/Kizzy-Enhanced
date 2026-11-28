/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * TemplateProcessor.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.my.kizzy.data.rpc

import android.media.MediaMetadata
import android.media.session.PlaybackState
import java.util.Locale

/**
 * Supported placeholder tokens for dynamic RPC text templates.
 */
object TemplateKeys {
    const val MEDIA_TITLE = "{{media_title}}"
    const val MEDIA_ARTIST = "{{media_artist}}"
    const val MEDIA_AUTHOR = "{{media_author}}"
    const val MEDIA_ALBUM = "{{media_album}}"
    const val MEDIA_ALBUM_ARTIST = "{{media_album_artist}}"
    const val MEDIA_DURATION = "{{media_duration}}"
    const val MEDIA_WRITER = "{{media_writer}}"
    const val MEDIA_COMPOSER = "{{media_composer}}"
    const val APP_NAME = "{{app_name}}"
    const val BATTERY = "{{battery}}"
    const val PLAYBACK = "{{playback}}"
}

/**
 * Expands media, app, battery, and playback placeholders inside RPC strings and strips
 * any remaining unresolved tokens.
 */
class TemplateProcessor(
    private val mediaMetadata: MediaMetadata? = null,
    private val mediaPlayerAppName: String? = null,
    private val mediaPlayerPackageName: String? = null,
    private val detectedAppInfo: CommonRpc? = null,
    private val batteryLevel: Int? = null,
    private val playbackState: Int? = null,
) {
    private val unresolvedMediaOrAppTokenRegex = Regex("""\{\{(media|app)_[^}]+\}\}""")

    /**
     * Resolves all known placeholders in [template], or returns `null` when [template] is blank.
     */
    fun process(template: String?): String? {
        if (template.isNullOrBlank()) return null

        var result = template

        if (mediaMetadata != null && mediaPlayerAppName != null && mediaPlayerPackageName != null) {
            result = result
                .replace(TemplateKeys.MEDIA_TITLE, mediaMetadata.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty())
                .replace(TemplateKeys.MEDIA_ARTIST, mediaMetadata.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty())
                .replace(TemplateKeys.MEDIA_AUTHOR, mediaMetadata.getString(MediaMetadata.METADATA_KEY_AUTHOR).orEmpty())
                .replace(TemplateKeys.MEDIA_ALBUM, mediaMetadata.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty())
                .replace(
                    TemplateKeys.MEDIA_ALBUM_ARTIST,
                    mediaMetadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST).orEmpty(),
                )
                .replace(TemplateKeys.MEDIA_WRITER, mediaMetadata.getString(MediaMetadata.METADATA_KEY_WRITER).orEmpty())
                .replace(
                    TemplateKeys.MEDIA_COMPOSER,
                    mediaMetadata.getString(MediaMetadata.METADATA_KEY_COMPOSER).orEmpty(),
                )
                .replace(
                    TemplateKeys.MEDIA_DURATION,
                    formatDuration(mediaMetadata.getLong(MediaMetadata.METADATA_KEY_DURATION)),
                )
                .replace(TemplateKeys.APP_NAME, mediaPlayerAppName)
        } else if (detectedAppInfo != null) {
            result = result.replace(TemplateKeys.APP_NAME, detectedAppInfo.name)
        }

        // Global placeholders apply regardless of whether active media or app context is present.
        batteryLevel?.let { level ->
            result = result.replace(TemplateKeys.BATTERY, "$level%")
        }
        result = result.replace(TemplateKeys.PLAYBACK, playbackSymbol())

        // Remove any unexpanded media/app placeholders and any leftover battery token when unknown.
        result = result.replace(unresolvedMediaOrAppTokenRegex, "")
        result = result.replace(TemplateKeys.BATTERY, "")

        return result
    }

    private fun formatDuration(durationMs: Long): String {
        if (durationMs <= 0L) return ""
        val totalSeconds = durationMs / 1000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        // Use Locale.ROOT so digits stay standard ASCII across all system locales.
        return String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
    }

    private fun playbackSymbol(): String = when (playbackState) {
        PlaybackState.STATE_PLAYING -> "▶"
        PlaybackState.STATE_PAUSED -> "⏸"
        else -> ""
    }
}