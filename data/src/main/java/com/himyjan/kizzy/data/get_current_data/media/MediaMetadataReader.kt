package com.himyjan.kizzy.data.get_current_data.media

import android.media.MediaMetadata

/**
 * Defensive reader for [MediaMetadata] fields that playback apps may store in
 * inconsistent types (for example, `IS_EXPLICIT` stored as a `Long` instead of a `CharSequence`).
 *
 * Calling `MediaMetadata.getString()` or `MediaMetadata.getText()` on a `Long` entry
 * triggers `ClassCastException` inside `BaseBundle` and logs warnings on every lookup.
 * Centralizing metadata reads here keeps type-mismatch handling safe and consistent.
 */
object MediaMetadataReader {

    /** Explicit flag key used by YouTube Music / Morphe / similar clients across API levels. */
    internal const val KEY_IS_EXPLICIT = "android.media.IS_EXPLICIT"

    /** Keys known to hold non-string payloads (bitmaps, ratings, numeric counters/durations, flags). */
    private val NON_STRING_KEYS = setOf(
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
    )

    /**
     * Safely reads a trimmed, non-blank string metadata field from [metadata].
     *
     * Returns `null` when [metadata] is null, [key] is blank/missing/non-string,
     * the value is blank, or the underlying bundle value has an incompatible type.
     */
    fun safeText(metadata: MediaMetadata?, key: String): String? {
        if (metadata == null || key.isBlank() || key in NON_STRING_KEYS) return null

        val hasKey = try {
            metadata.containsKey(key)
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
     * Safely reads an explicit-content flag from [key] (defaults to [KEY_IS_EXPLICIT]).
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