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

package com.himyjan.kizzy.data.rpc

import android.media.MediaMetadata
import android.media.session.PlaybackState
import java.util.Locale

import com.himyjan.kizzy.data.get_current_data.media.MediaMetadataReader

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
    /** Current lyric line from the active media session or lyrics provider. */
    const val LYRICS = "{{lyrics}}"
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
    /** Current lyric line, if any. Only substituted when [TemplateKeys.LYRICS] appears in the template. */
    private val lyricLine: String? = null,
) {
    private val unresolvedMediaOrAppTokenRegex = Regex("""\{\{(media|app)_[^}]+\}\}""")

    /**
     * Resolves all known placeholders in [template], or returns `null` when [template] is blank.
     */
    fun process(template: String?): String? {
        if (template.isNullOrBlank()) return null

        // Explicitly typed as non-null String after the null/blank guard above.
        var result: String = template
        val metadata = mediaMetadata
        val appName = mediaPlayerAppName

        // Resolve media tokens whenever metadata exists — an overridden {{media_*}} template
        // must track live media data even when the platform omits packageName/appName.
        if (metadata != null) {
            result = result
                .replace(TemplateKeys.MEDIA_TITLE, MediaMetadataReader.safeText(metadata, MediaMetadata.METADATA_KEY_TITLE).orEmpty())
                .replace(TemplateKeys.MEDIA_ARTIST, MediaMetadataReader.safeText(metadata, MediaMetadata.METADATA_KEY_ARTIST).orEmpty())
                .replace(TemplateKeys.MEDIA_AUTHOR, MediaMetadataReader.safeText(metadata, MediaMetadata.METADATA_KEY_AUTHOR).orEmpty())
                .replace(TemplateKeys.MEDIA_ALBUM, MediaMetadataReader.safeText(metadata, MediaMetadata.METADATA_KEY_ALBUM).orEmpty())
                .replace(
                    TemplateKeys.MEDIA_ALBUM_ARTIST,
                    MediaMetadataReader.safeText(metadata, MediaMetadata.METADATA_KEY_ALBUM_ARTIST).orEmpty(),
                )
                .replace(TemplateKeys.MEDIA_WRITER, MediaMetadataReader.safeText(metadata, MediaMetadata.METADATA_KEY_WRITER).orEmpty())
                .replace(
                    TemplateKeys.MEDIA_COMPOSER,
                    MediaMetadataReader.safeText(metadata, MediaMetadata.METADATA_KEY_COMPOSER).orEmpty(),
                )
                .replace(
                    TemplateKeys.MEDIA_DURATION,
                    formatDuration(safeGetDuration(metadata)),
                )
        }
        if (appName != null) {
            result = result.replace(TemplateKeys.APP_NAME, appName)
        } else if (detectedAppInfo != null) {
            // App-detection context has no media session. Media tokens are intentionally
            // left for the generic strip below instead of being mapped to app fields:
            // a media-specific template should fall back to the app's own details/state
            // rather than display misleading values.
            result = result.replace(TemplateKeys.APP_NAME, detectedAppInfo.name)
        }

        batteryLevel?.let { level ->
            result = result.replace(TemplateKeys.BATTERY, "$level%")
        }
        // Substitute {{lyrics}} with the current lyric line when available.
        // Unlike other tokens, lyrics are left as-is when blank so callers can
        // decide their own fallback (empty string, track title, etc.).
        lyricLine?.let { line ->
            val cleaned = line
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString(" · ")
            if (cleaned.isNotEmpty()) {
                result = result.replace(TemplateKeys.LYRICS, cleaned)
            }
        }

        result = result.replace(TemplateKeys.PLAYBACK, playbackSymbol())

        result = result.replace(unresolvedMediaOrAppTokenRegex, "")
        result = result.replace(TemplateKeys.BATTERY, "")
        // Strip any remaining unresolved {{...}} tokens so literal placeholders never
        // leak into the presence text shown on Discord.
        result = result.replace(Regex("""\{\{[^}]*\}\}"""), "")

        return result
    }

    private fun safeGetDuration(metadata: MediaMetadata): Long {
        return try {
            metadata.getLong(MediaMetadata.METADATA_KEY_DURATION)
        } catch (_: Exception) {
            MediaMetadataReader.safeText(metadata, MediaMetadata.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        }
    }

    private fun formatDuration(durationMs: Long): String {
        if (durationMs <= 0L) return ""
        val totalSeconds = durationMs / 1000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.ROOT, "%d:%02d", minutes, seconds)
    }

    private fun playbackSymbol(): String = when (playbackState) {
        PlaybackState.STATE_PLAYING -> "▶"
        PlaybackState.STATE_PAUSED -> "⏸"
        else -> ""
    }
}

/** Separators that can remain when every substituted metadata field was blank. */
private val PRESENCE_SEPARATOR_REGEX = Regex("[\\s\\-–—•|·:]+")

/**
 * Treats blank, separator-only, or still-tokenized template output as unresolved so callers
 * can fall back to real presence text instead of showing stray punctuation like " – " on
 * Discord. Kept as a pure top-level function so it can be unit tested without an Android
 * service or a media session.
 */
fun String?.resolvedPresenceTextOr(fallback: String?): String? {
    val resolved = this?.trim()
    if (resolved.isNullOrEmpty() || resolved.startsWith("{")) return fallback
    if (resolved.replace(PRESENCE_SEPARATOR_REGEX, "").isEmpty()) return fallback
    return resolved
}