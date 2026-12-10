package com.himyjan.kizzy.data.get_current_data.media

import android.media.MediaMetadata
import android.os.Build

/**
 * Defensive reader for [MediaMetadata] fields that playback apps may store in
 * inconsistent types (for example, `IS_EXPLICIT` or video dimensions stored as `Long`
 * instead of a `CharSequence`).
 *
 * Calling `MediaMetadata.getString()` or `MediaMetadata.getText()` on a `Long` entry
 * triggers `ClassCastException` inside `BaseBundle` and logs warnings on every lookup.
 * Centralizing metadata reads here keeps type-mismatch handling safe and consistent.
 */
object MediaMetadataReader {

    /** Explicit flag key used by YouTube Music / Morphe / similar clients across API levels. */
    internal const val KEY_IS_EXPLICIT = "android.media.IS_EXPLICIT"

    /** YouTube / YouTube Music custom dimension keys (both legacy and MEDIA_METADATA_ prefixed). */
    internal const val YOUTUBE_KEY_VIDEO_WIDTH_PX = "com.google.android.youtube.VIDEO_WIDTH_PX"
    internal const val YOUTUBE_KEY_VIDEO_HEIGHT_PX = "com.google.android.youtube.VIDEO_HEIGHT_PX"
    internal const val YOUTUBE_MEDIA_METADATA_VIDEO_WIDTH_PX =
        "com.google.android.youtube.MEDIA_METADATA_VIDEO_WIDTH_PX"
    internal const val YOUTUBE_MEDIA_METADATA_VIDEO_HEIGHT_PX =
        "com.google.android.youtube.MEDIA_METADATA_VIDEO_HEIGHT_PX"

    /** Keys known to hold non-string payloads (bitmaps, ratings, numeric counters/durations, flags). */
    private val NON_STRING_KEYS: Set<String> = setOfNotNull(
        MediaMetadata.METADATA_KEY_DURATION,
        MediaMetadata.METADATA_KEY_NUM_TRACKS,
        MediaMetadata.METADATA_KEY_TRACK_NUMBER,
        MediaMetadata.METADATA_KEY_DISC_NUMBER,
        MediaMetadata.METADATA_KEY_YEAR,
        MediaMetadata.METADATA_KEY_BT_FOLDER_TYPE,
        MediaMetadata.METADATA_KEY_USER_RATING,
        MediaMetadata.METADATA_KEY_RATING,
        MediaMetadata.METADATA_KEY_ALBUM_ART,
        MediaMetadata.METADATA_KEY_ART,
        MediaMetadata.METADATA_KEY_DISPLAY_ICON,
        KEY_IS_EXPLICIT,
        YOUTUBE_KEY_VIDEO_WIDTH_PX,
        YOUTUBE_KEY_VIDEO_HEIGHT_PX,
        YOUTUBE_MEDIA_METADATA_VIDEO_WIDTH_PX,
        YOUTUBE_MEDIA_METADATA_VIDEO_HEIGHT_PX,
    )

    /**
     * Safely reads a trimmed, non-blank string metadata field from [metadata].
     *
     * Returns `null` when [metadata] is null, [key] is blank/missing/non-string,
     * the value is blank, or the underlying bundle value has an incompatible type.
     */
    fun safeText(metadata: MediaMetadata?, key: String): String? {
        if (metadata == null || key.isBlank() || key in NON_STRING_KEYS) return null
        // Never call getString/getText on keys that hold a Long/numeric extra (for example
        // YouTube's MEDIA_METADATA_VIDEO_WIDTH_PX / MEDIA_METADATA_VIDEO_HEIGHT_PX). Doing so
        // triggers a Bundle ClassCastException warning on every lookup even when caught.
        if (isLikelyNumericKey(key)) return null

        // Check keySet() rather than containsKey(): both work on real MediaMetadata, but on
        // MockK relaxed mocks containsKey() returns false for every key while keySet() returns
        // the explicitly stubbed entries. Skipping absent keys prevents getText() from returning
        // mock CharSequence objects for keys that were never set.
        val hasKey = try {
            metadata.keySet().contains(key)
        } catch (_: Exception) {
            return null
        }
        if (!hasKey) return null

        return try {
            // Prefer getString() first because standard string fields are typically stored as String.
            val str = metadata.getString(key)
            if (str != null) {
                val trimmed = str.trim()
                if (trimmed.isNotEmpty()) return trimmed
            }

            // Fall back to getText() for Spannable / CharSequence metadata entries.
            val text = metadata.getText(key)?.toString()
            if (text != null) {
                val trimmed = text.trim()
                if (trimmed.isNotEmpty()) return trimmed
            }

            null
        } catch (_: ClassCastException) {
            // Non-string bundle value (e.g., Long or Rating); treat as absent string.
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Returns true when [key] is almost certainly a numeric/dimension extra rather than a
     * text/URL field. Used to skip `getString`/`getText` on keys that hold a `Long` and avoid
     * Bundle `ClassCastException` warnings during [MetadataResolver.findPublicArtworkUrlInMetadata]
     * and [MetadataResolver.findVideoIdInMetadata], which iterate over `metadata.keySet()`.
     *
     * URL/URI/media/video-id keys are deliberately excluded so real string fields such as
     * "video_url", "source_url" or "media_id" are still read.
     */
    internal fun isLikelyNumericKey(key: String): Boolean {
        if (key in NON_STRING_KEYS) return true
        val lower = key.lowercase()
        if (lower.contains("url") || lower.contains("uri") || lower.contains("link") ||
            lower.contains("media_id") || lower.contains("video_id")
        ) {
            return false
        }
        return lower.contains("width") || lower.contains("height") ||
            lower.contains("duration") || lower.contains("_px") ||
            lower.contains("_pixels") || lower.contains("bitrate") ||
            lower.contains("sample_rate") || lower.contains("track_number") ||
            lower.contains("disc_number") || lower.contains("year")
    }

    /**
     * Safely reads an explicit-content flag from [metadata].
     *
     * Supports numeric flags (`Long` / `Number`, where non-zero means explicit) as well as
     * string/text representations (`"1"`, `"true"`, `"yes"`, `"explicit"` vs `"0"`, `"false"`, etc.).
     * Returns `null` if missing or unrecognized.
     */
    fun safeExplicit(metadata: MediaMetadata?, key: String = KEY_IS_EXPLICIT): Boolean? {
        if (metadata == null || key.isBlank()) return null

        val hasKey = try {
            metadata.containsKey(key)
        } catch (_: Exception) {
            return null
        }
        if (!hasKey) return null

        return try {
            // Primary path: numeric 0L / 1L flag written by YouTube Music / Morphe.
            metadata.getLong(key) != 0L
        } catch (_: ClassCastException) {
            // Fallback path: CharSequence / String representations.
            when (metadata.getText(key)?.toString()?.trim()?.lowercase()) {
                "1", "true", "yes", "explicit" -> true
                "0", "false", "no", "clean" -> false
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }
}