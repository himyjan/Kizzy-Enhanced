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
        if (bitmap == null || !bitmap.isUsableCoverArt()) {
            bitmapsByTrack.remove(key)
            return
        }
        evictIfNeeded()
        bitmapsByTrack[key] = Entry(bitmap, System.currentTimeMillis())
    }

    /** Returns the usable bitmap for a track, or null when none is available. */
    fun get(pkg: String?, title: String?, artist: String?): Bitmap? {
        val entry = bitmapsByTrack[keyFor(pkg, title, artist)] ?: return null
        val bitmap = entry.bitmap
        return bitmap.takeIf { it.isUsableCoverArt() }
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

    private fun Bitmap.isUsableCoverArt(): Boolean =
        !isRecycled && width >= MIN_COVER_ART_SIZE_PX && height >= MIN_COVER_ART_SIZE_PX
}
