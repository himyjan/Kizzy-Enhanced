/*
 *
 * ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * NotificationCoverArtStore.kt is part of Kizzy
 *  *  * and can not be copied and/or distributed without the express
 *  *  * permission of himyjan(Vaibhav)
 *  ******************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.rpc

import android.graphics.Bitmap
import androidx.core.graphics.scale
import java.util.concurrent.ConcurrentHashMap

/**
 * Holds the latest usable cover-art [Bitmap] extracted directly from active media
 * notifications (EXTRA_PICTURE / EXTRA_LARGE_ICON) so RPC payload builders can prefer
 * the exact local artwork over remote search, which often mismatches remixes, live
 * versions, singles, or regional releases.
 *
 * Entries are keyed by a normalized (package, title, artist) identity so:
 * - steady playback reuses the same bitmap without re-extraction,
 * - switching tracks never borrows the previous track's art,
 * - the store stays bounded and thread-safe for main-thread listener callbacks.
 */
object NotificationCoverArtStore {

    /** Minimum usable artwork dimension; anything smaller is a badge/app icon, not cover art. */
    const val MIN_COVER_ART_SIZE_PX = 128

    /** Upper bound on tracked tracks; oldest entries are evicted first. */
    private const val MAX_ENTRIES = 32

    /** Grid size used for the cheap color-diversity check that rejects placeholder icons. */
    private const val SAMPLE_SIZE = 16
    /** Real cover art has many colors; placeholder/"?" icons have very few. */
    private const val MIN_DISTINCT_COLORS = 24
    /** A single near-uniform color dominating the bitmap means it's a generic icon, not art. */
    private const val MAX_DOMINANT_FRACTION = 0.92f

    private data class Entry(val bitmap: Bitmap, val insertedAtMs: Long)

    private val bitmapsByTrack = ConcurrentHashMap<String, Entry>()

    /** Stable key for a track from its normalized identity. */
    fun keyFor(pkg: String?, title: String?, artist: String?): String = buildString {
        append(pkg?.trim()?.lowercase().orEmpty()).append('|')
        append(title?.trim()?.lowercase().orEmpty()).append('|')
        append(artist?.trim()?.lowercase().orEmpty())
    }

    /**
     * Stores [bitmap] for a track. Invalid, recycled, or too-small bitmaps clear any
     * previous entry for that track so stale art never lingers.
     */
    fun put(pkg: String?, title: String?, artist: String?, bitmap: Bitmap?) {
        val key = keyFor(pkg, title, artist)
        if (bitmap == null || !isUsableCoverArt(bitmap)) {
            bitmapsByTrack.remove(key)
            return
        }
        evictIfNeeded()
        bitmapsByTrack[key] = Entry(bitmap, System.currentTimeMillis())
    }

    /**
     * Returns true only when [bitmap] looks like genuine cover art rather than a generic
     * placeholder. Besides the minimum size, real album art has a wide range of colors;
     * a launcher icon or "?" no-art placeholder is dominated by one flat color with few
     * distinct shades. This prevents fallback badges from being uploaded to Discord.
     */
    fun isUsableCoverArt(bitmap: Bitmap?): Boolean {
        if (bitmap == null || bitmap.isRecycled ||
            bitmap.width < MIN_COVER_ART_SIZE_PX || bitmap.height < MIN_COVER_ART_SIZE_PX
        ) return false

        // Downscale to a tiny grid and count distinct 24-bit colors. Done on a copy so
        // the original artwork bitmap is never modified or recycled.
        val sample = runCatching {
            bitmap.scale(SAMPLE_SIZE, SAMPLE_SIZE)
        }.getOrNull() ?: return false
        return try {
            val pixels = IntArray(SAMPLE_SIZE * SAMPLE_SIZE)
            sample.getPixels(pixels, 0, SAMPLE_SIZE, 0, 0, SAMPLE_SIZE, SAMPLE_SIZE)
            val distinct = HashSet<Int>(pixels.size)
            val buckets = HashMap<Int, Int>()
            for (argb in pixels) {
                distinct.add(argb)
                // Quantize to 4 bits/channel so antialiasing doesn't inflate the count.
                val quantized = ((argb shr 20) and 0xF shl 8) or
                    ((argb shr 12) and 0xF shl 4) or
                    (argb shr 4 and 0xF)
                buckets[quantized] = (buckets[quantized] ?: 0) + 1
            }
            val dominantFraction = (buckets.values.maxOrNull() ?: 0).toFloat() / pixels.size
            distinct.size >= MIN_DISTINCT_COLORS && dominantFraction <= MAX_DOMINANT_FRACTION
        } catch (_: Exception) {
            false
        } finally {
            sample.recycle()
        }
    }

    /** Returns the usable bitmap for a track, or null when none is available. */
    fun get(pkg: String?, title: String?, artist: String?): Bitmap? {
        val entry = bitmapsByTrack[keyFor(pkg, title, artist)] ?: return null
        val bitmap = entry.bitmap
        return bitmap.takeIf { isUsableCoverArt(it) }
    }

    /** Clears all tracked artwork for a package (called when its notification is removed). */
    fun clearPackage(pkg: String?) {
        if (pkg.isNullOrBlank()) return
        val prefix = "${pkg.trim().lowercase()}|"
        bitmapsByTrack.keys.removeIf { it.startsWith(prefix) }
    }

    /** Clears everything (e.g. listener disconnect). */
    fun clear() {
        bitmapsByTrack.clear()
    }

    private fun evictIfNeeded() {
        if (bitmapsByTrack.size < MAX_ENTRIES) return
        val oldest = bitmapsByTrack.entries.minByOrNull { it.value.insertedAtMs }?.key ?: return
        bitmapsByTrack.remove(oldest)
    }
}
