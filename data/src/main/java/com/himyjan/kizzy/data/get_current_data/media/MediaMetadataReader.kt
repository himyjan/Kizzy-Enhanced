package com.himyjan.kizzy.data.get_current_data.media

import android.media.MediaMetadata

/**
 * Defensive reader for [MediaMetadata] fields that playback apps may store in
 * inconsistent types (e.g. `IS_EXPLICIT` as `Long` instead of `CharSequence`).
 *
 * Reading a `Long` value via `MediaMetadata.getString()` / `getText()` triggers
 * `ClassCastException` inside `BaseBundle` and logs a noisy W-level warning on
 * every access. This reader catches the mismatch, falls back to `getLong()`
 * where semantically appropriate, and never throws.
 *
 * Best practice: all MediaMetadata string/flag reads go through this single
 * object so the type-mismatch handling is centralized, not scattered across
 * formatters, image resolvers, and presence builders.
 */
object MediaMetadataReader {

    /** `IS_EXPLICIT` is not a standard `MediaMetadata` constant on all API levels,
     *  so we pin the string key used by YouTube Music / Morphe / etc. */
    internal const val KEY_IS_EXPLICIT = "android.media.IS_EXPLICIT"

    /** Keys whose values are known non-String types (Bitmap, Rating, Long duration, etc.). */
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
     * Safely reads a string metadata field.
     *
     * Returns `null` when the key is absent, the value is blank, or the stored
     * value is not a `CharSequence` (e.g. a `Long` written by YouTube Music).
     * Never throws `ClassCastException`.
     */
    fun safeText(metadata: MediaMetadata?, key: String): String? {
        if (metadata == null || !metadata.containsKey(key)) return null
        if (key in NON_STRING_KEYS) return null
        return try {
            // Try getString() first — most string fields are stored this way.
            val str = metadata?.getString(key)
            if (str != null) {
                val trimmed = str.trim()
                if (trimmed.isNotEmpty()) return trimmed
            }
            // Fall back to getText() for fields stored as CharSequence.
            val text = metadata?.getText(key)?.toString()
            if (text != null) {
                val trimmed = text.trim()
                if (trimmed.isNotEmpty()) return trimmed
            }
            null
        } catch (_: ClassCastException) {
            // Stored as Long / Rating / etc. — not a string field.
            null
        }
    }

    /**
     * Safely reads an explicit-content flag from `IS_EXPLICIT`.
     *
     * Handles both `Long` (0L / 1L, common in YouTube Music / Morphe) and
     * `CharSequence` ("1" / "0" / "true" / "false") representations.
     *
     * Returns `null` when the key is absent or the value cannot be interpreted.
     */
    fun safeExplicit(metadata: MediaMetadata?, key: String = KEY_IS_EXPLICIT): Boolean? {
        if (metadata == null || !metadata.containsKey(key)) return null
        return try {
            // Most common case: Long 0L / 1L.
            metadata.getLong(key) != 0L
        } catch (_: ClassCastException) {
            // Fallback: CharSequence "1" / "true" / etc.
            when (metadata.getText(key)?.toString()?.trim()?.lowercase()) {
                "1", "true", "yes", "explicit" -> true
                "0", "false", "no", "clean" -> false
                else -> null
            }
        }
    }
}
