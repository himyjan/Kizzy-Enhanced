/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * RpcImage.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  ******************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.rpc

import android.content.Context
import android.graphics.Bitmap
import com.himyjan.kizzy.data.utils.getAppInfo
import com.himyjan.kizzy.data.utils.normalizeExternalAsset
import com.himyjan.kizzy.data.utils.scaleToMaxDimension
import com.himyjan.kizzy.data.utils.toBitmap
import com.himyjan.kizzy.data.utils.toFile
import com.himyjan.kizzy.data.utils.toPublicAttachmentUrl
import com.himyjan.kizzy.domain.repository.KizzyRepository
import com.himyjan.kizzy.preference.Prefs
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

private const val MAX_COVER_DIMENSION = 512
private const val MAX_SMALL_IMAGE_DIMENSION = 256
private const val MAX_ICON_DIMENSION = 256
private const val JPEG_QUALITY = 85
private const val MAX_UPLOAD_CACHE_ENTRIES = 128

/**
 * In-memory cache of uploaded cover-art and icon upload results.
 *
 * Keyed by `category|packageName|title|bitmap.generationId` so repeated artwork across
 * tracks or rapid skips avoids redundant disk writes and HTTP POSTs within the process.
 * Only non-blank successful results are stored so transient failures can retry.
 */
private val uploadCache: ConcurrentHashMap<String, String> = ConcurrentHashMap()

/**
 * Tracks in-flight upload jobs by cache key so concurrent requests for the same artwork
 * coalesce into a single upload.
 */
private val inFlightUploads: ConcurrentHashMap<String, Deferred<String?>> = ConcurrentHashMap()

/**
 * Stable cache of uploaded artwork keyed by `category|packageName|title` (without
 * bitmap.generationId). This prevents re-uploading the same cover art when a media tick
 * decodes a fresh Bitmap object (new generationId) for the same track, which was causing
 * redundant HTTP POSTs and upload cancellations on rapid media updates / rotation.
 */
private val stableUploadCache: ConcurrentHashMap<String, String> = ConcurrentHashMap()

/**
 * Short-lived failure backoff for image uploads.
 *
 * Presence is rebuilt on every media tick (often once per second). Without a backoff,
 * a transient worker error (HTTP 404/rate limit) makes the same bitmap upload again on
 * every tick because only successful results are cached. Remembering failures briefly
 * keeps the app from hammering the worker while still retrying soon after.
 */
private const val UPLOAD_FAILURE_BACKOFF_MS = 15_000L
private val failedUploadCache: ConcurrentHashMap<String, Long> = ConcurrentHashMap()

private fun isUploadBackedOff(key: String): Boolean {
    val failedAt = failedUploadCache[key] ?: return false
    if (System.currentTimeMillis() - failedAt > UPLOAD_FAILURE_BACKOFF_MS) {
        failedUploadCache.remove(key, failedAt)
        return false
    }
    return true
}

private fun recordUploadResult(key: String, result: String?) {
    if (result.isNullOrBlank()) {
        failedUploadCache[key] = System.currentTimeMillis()
    } else {
        failedUploadCache.remove(key)
    }
}

private fun uploadCacheKey(category: String, packageName: String, title: String, bitmap: Bitmap?): String =
    "$category|$packageName|$title|${bitmap?.generationId ?: -1L}"

private fun stableUploadCacheKey(category: String, packageName: String, title: String): String =
    "$category|$packageName|$title"

private fun putUploadCache(key: String, result: String?) {
    if (result.isNullOrBlank()) return
    if (!uploadCache.containsKey(key) && uploadCache.size >= MAX_UPLOAD_CACHE_ENTRIES) {
        val iterator = uploadCache.keys.iterator()
        val targetEvict = (MAX_UPLOAD_CACHE_ENTRIES / 2).coerceAtLeast(1)
        var evicted = 0
        while (iterator.hasNext() && evicted < targetEvict) {
            iterator.next()
            iterator.remove()
            evicted++
        }
    }
    uploadCache[key] = result
}

private fun putStableUploadCache(key: String, result: String?) {
    if (result.isNullOrBlank()) return
    if (!stableUploadCache.containsKey(key) && stableUploadCache.size >= MAX_UPLOAD_CACHE_ENTRIES) {
        val iterator = stableUploadCache.keys.iterator()
        val targetEvict = (MAX_UPLOAD_CACHE_ENTRIES / 2).coerceAtLeast(1)
        var evicted = 0
        while (iterator.hasNext() && evicted < targetEvict) {
            iterator.next()
            iterator.remove()
            evicted++
        }
    }
    stableUploadCache[key] = result
}

private suspend fun resolveWithDedupAndCache(
    key: String,
    uploader: suspend () -> String?,
): String? {
    uploadCache[key]?.let { cached ->
        if (cached.isNotBlank()) return cached
    }

    val existing = inFlightUploads[key]
    if (existing != null) return existing.await()

    val deferred = CompletableDeferred<String?>()
    val raced = inFlightUploads.putIfAbsent(key, deferred)
    if (raced != null) return raced.await()

    return try {
        val result = uploader()
        putUploadCache(key, result)
        deferred.complete(result)
        result
    } catch (e: CancellationException) {
        deferred.cancel(e)
        throw e
    } catch (_: Exception) {
        deferred.complete(null)
        null
    } finally {
        inFlightUploads.remove(key, deferred)
    }
}

private suspend fun uploadBitmapTempFile(
    context: Context,
    bitmap: Bitmap,
    folder: String,
    compressFormat: Bitmap.CompressFormat,
    kizzyRepository: KizzyRepository,
): String? = withContext(Dispatchers.IO) {
    val tempFile: File = try {
        bitmap.toFile(
            context = context,
            outputPathFolder = folder,
            compressFormat = compressFormat,
            quality = JPEG_QUALITY,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    } ?: return@withContext null

    try {
        if (!tempFile.exists() || tempFile.length() <= 0L) {
            return@withContext null
        }
        kizzyRepository.uploadImage(tempFile)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    } finally {
        deleteQuietly(tempFile)
    }
}

/**
 * Represents an image source used in Discord Rich Presence payloads and local UI previews.
 */
@Serializable
sealed class RpcImage {

    /**
     * Resolves this image source into a Discord-compatible asset key or external URL.
     */
    abstract suspend fun resolveImage(
        kizzyRepository: KizzyRepository,
        context: Context? = null,
    ): String?

    /**
     * Resolves a package's icon.
     *
     * Best practice for App Detection RPC on Android 18:
     *   1. Google Play icon first — its official `og:image` is a public https URL that
     *      Discord fetches itself (pass-through via [ExternalImage], no upload).
     *   2. If the app is not on Google Play or the icon is not found, render the
     *      installed launcher icon to a Bitmap and upload the bytes via
     *      [kizzyRepository.uploadImage] (which uses `api.uploadImage(file)`, reading
     *      the local file directly — NOT `api.uploadImageUrl`, which cannot fetch a
     *      local file:// URI over HTTP).
     *
     * All disk I/O runs on [Dispatchers.IO].
     */
    @Serializable
    data class ApplicationIcon(
        val packageName: String,
        @Transient
        val context: Context? = null,
    ) : RpcImage() {

        override suspend fun resolveImage(
            kizzyRepository: KizzyRepository,
            context: Context?,
        ): String? {
            if (packageName.isBlank()) return null

            // 1. Google Play icon first (public https URL, pass-through via ExternalImage, no upload).
            val playStoreUrl = PlayStoreIconResolver.Default.resolve(packageName)
            if (!playStoreUrl.isNullOrBlank()) {
                return ExternalImage(playStoreUrl).resolveImage(kizzyRepository, context)
            }

            // 2. Not a Google Play app / icon not found: render the installed launcher
            //    icon to a Bitmap and upload the local file bytes.
            val targetContext = this.context ?: context ?: return null
            val useLowResIcon = Prefs[Prefs.RPC_USE_LOW_RES_ICON, false]
            val cacheKey = uploadCacheKey("icon", packageName, useLowResIcon.toString(), null)

            return resolveWithDedupAndCache(cacheKey) {
                val bitmap = withContext(Dispatchers.IO) {
                    try {
                        targetContext.getAppInfo(packageName)
                            .toBitmap(targetContext)
                            ?.scaleToMaxDimension(MAX_ICON_DIMENSION)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                } ?: return@resolveWithDedupAndCache null

                val compressFormat = if (useLowResIcon) {
                    Bitmap.CompressFormat.JPEG
                } else {
                    Bitmap.CompressFormat.PNG
                }

                uploadBitmapTempFile(
                    context = targetContext,
                    bitmap = bitmap,
                    folder = "images/icons",
                    compressFormat = compressFormat,
                    kizzyRepository = kizzyRepository,
                )
            }
        }
    }

    /**
     * Resolves an in-memory [Bitmap] (such as media cover art, channel icon, or app icon bitmap)
     * by scaling, writing to a temporary JPEG file, and uploading via [kizzyRepository].
     */
    @Serializable
    data class BitmapImage(
        @Transient
        val context: Context? = null,
        @Transient
        val bitmap: Bitmap? = null,
        val packageName: String = "",
        val title: String = "",
        val isSmallImage: Boolean = false,
    ) : RpcImage() {

        override suspend fun resolveImage(
            kizzyRepository: KizzyRepository,
            context: Context?,
        ): String? {
            val sourceBitmap = bitmap ?: return null
            val targetContext = this.context ?: context ?: return null
            val maxDimension = if (isSmallImage) MAX_SMALL_IMAGE_DIMENSION else MAX_COVER_DIMENSION
            val folder = if (isSmallImage) "images/small" else "images/covers"
            val cacheKey = uploadCacheKey("bitmap", packageName, title, sourceBitmap)
            val stableKey = stableUploadCacheKey("bitmap", packageName, title)

            // Stable cache hit: same artwork (package+title) already resolved. Return it
            // without re-uploading, even if a new Bitmap (new generationId) was decoded.
            stableUploadCache[stableKey]?.let { return it }

            // A recent upload for this exact artwork failed; skip retrying on every
            // presence tick and let the backoff window expire first.
            if (isUploadBackedOff(stableKey)) return null

            val result = resolveWithDedupAndCache(cacheKey) {
                val scaledBitmap = withContext(Dispatchers.IO) {
                    try {
                        sourceBitmap.scaleToMaxDimension(maxDimension)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                } ?: return@resolveWithDedupAndCache null

                uploadBitmapTempFile(
                    context = targetContext,
                    bitmap = scaledBitmap,
                    folder = folder,
                    compressFormat = Bitmap.CompressFormat.JPEG,
                    kizzyRepository = kizzyRepository,
                )
            }

            recordUploadResult(stableKey, result)
            putStableUploadCache(stableKey, result)
            return result
        }
    }

    /**
     * Resolves a pre-existing Discord asset key (`mp:` / `app-assets/`), a remote
     * `http(s)://` image URL, or a bare asset id.
     */
    @Serializable
    data class DiscordImage(
        val image: String,
    ) : RpcImage() {

        override suspend fun resolveImage(
            kizzyRepository: KizzyRepository,
            context: Context?,
        ): String? {
            val trimmed = image.trim()
            if (trimmed.isEmpty()) return null
            return when {
                // Legacy manual/gallery uploads were stored as mp:attachments keys.
                // Convert them to the public CDN URL Discord can fetch for an asset.
                trimmed.startsWith("mp:attachments/") ||
                    trimmed.startsWith("attachments/") ->
                    trimmed.toPublicAttachmentUrl() ?: trimmed

                trimmed.startsWith("mp:") ||
                    trimmed.startsWith("external/") ||
                    trimmed.startsWith("app-assets/") -> trimmed

                // Remote thumbnail URLs are already public: hand them straight to
                // Discord's activity assets instead of re-uploading via Cloudflare.
                // Strip query parameters (e.g. image processing params like
                // ?x-oss-process=...) that Discord's fetcher may not handle.
                trimmed.startsWith("http://", ignoreCase = true) ||
                    trimmed.startsWith("https://", ignoreCase = true) -> {
                    trimmed.substringBefore('?')
                }

                else -> if (trimmed.startsWith("mp:external/") || trimmed.startsWith("external/")) {
                    normalizeExternalAsset(
                        if (trimmed.startsWith("mp:")) trimmed else "mp:$trimmed",
                    )
                } else {
                    "mp:$trimmed"
                }
            }
        }
    }

    /**
     * Resolves an image URL into a Discord-usable asset reference.
     *
     * Best practice (same as Metrolist): remote `http(s)://` cover URLs are already
     * publicly fetchable, so they are forwarded to Discord's activity assets VERBATIM
     * — no Cloudflare re-upload. Uploading them wastes a network round-trip and can
     * degrade or drop the cover art.
     *
     * Only sources that Discord cannot fetch itself are uploaded: local `content://`,
     * `file://`, and `android.resource://` URIs (the user's manual/gallery override),
     * which have no public URL. Upload goes through [kizzyRepository.getImage], which
     * calls `ApiService.uploadImageUrl()` and returns an `mp:attachments/...` key.
     */
    @Serializable
    data class ExternalImage(
        val image: String,
    ) : RpcImage() {

        override suspend fun resolveImage(
            kizzyRepository: KizzyRepository,
            context: Context?,
        ): String? {
            val trimmed = image.trim()
            if (trimmed.isEmpty()) return null

            // Already a Discord asset key or CDN URL — return as-is.
            if (trimmed.startsWith("mp:", ignoreCase = true) ||
                trimmed.startsWith("https://cdn.discordapp.com/", ignoreCase = true) ||
                trimmed.startsWith("https://media.discordapp.net/", ignoreCase = true)
            ) {
                return trimmed
            }

            // Remote cover URLs (https://i.ytimg.com, yt3.ggpht.com, og:image, etc.)
            // are public — hand them straight to Discord's activity assets, exactly
            // like Metrolist does. No upload.
            // Strip query parameters (e.g. ?x-oss-process=...) that Discord's
            // fetcher may not handle.
            if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                val uri = java.net.URI(trimmed)
                uri.scheme + "://" + uri.host + uri.path
            }

            // Local/manual override sources (content://, file://, android.resource://)
            // have no public URL — upload once via the Cloudflare /upload endpoint.
            return withContext(Dispatchers.IO) {
                kizzyRepository.getImage(trimmed)
            }
        }
    }
}

private fun deleteQuietly(file: File) {
    try {
        if (file.exists()) {
            file.delete()
        }
    } catch (_: Exception) {
        // Ignore cleanup failures on temporary files.
    }
}