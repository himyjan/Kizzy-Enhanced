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
import androidx.core.net.toUri
import android.util.Log
import com.himyjan.kizzy.data.utils.getAppInfo
import com.himyjan.kizzy.data.utils.scaleToMaxDimension
import com.himyjan.kizzy.data.utils.uriToFile
import com.himyjan.kizzy.data.utils.toBitmap
import com.himyjan.kizzy.data.utils.toDiscordAssetKey
import com.himyjan.kizzy.data.utils.toFile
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

// Upload the largest practical square so cover art keeps maximum detail; bitmaps are
// padded to 1:1 (transparent letterbox) rather than cropped by Discord's square container.
private const val MAX_COVER_DIMENSION = 1024
private const val MAX_SMALL_IMAGE_DIMENSION = 512
private const val MAX_ICON_DIMENSION = 256
private const val JPEG_QUALITY = 85
private const val MAX_UPLOAD_CACHE_ENTRIES = 128
private const val UPLOAD_FAILURE_BACKOFF_MS = 15_000L

/** Cache for uploaded local bitmaps/icons keyed by category, package, title, and bitmap generation. */
private val uploadCache: ConcurrentHashMap<String, String> = ConcurrentHashMap()

/** Coalesces concurrent uploads for the same key into a single request. */
private val inFlightUploads: ConcurrentHashMap<String, Deferred<String?>> = ConcurrentHashMap()

/** Stable cache keyed by category, package, and title across bitmap re-decodes. */
private val stableUploadCache: ConcurrentHashMap<String, String> = ConcurrentHashMap()

/** Backoff timestamps for failed local uploads to avoid tight retry loops. */
private val failedUploadCache: ConcurrentHashMap<String, Long> = ConcurrentHashMap()

private fun String.isRemoteHttpUrl(): Boolean =
    startsWith("https://", ignoreCase = true) || startsWith("http://", ignoreCase = true)

private fun String.isLocalAndroidUri(): Boolean =
    startsWith("content://", ignoreCase = true) ||
        startsWith("file://", ignoreCase = true) ||
        startsWith("android.resource://", ignoreCase = true)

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

private fun putBounded(map: ConcurrentHashMap<String, String>, key: String, value: String?) {
    if (value.isNullOrBlank()) return
    if (!map.containsKey(key) && map.size >= MAX_UPLOAD_CACHE_ENTRIES) {
        val iterator = map.keys.iterator()
        val targetEvict = (MAX_UPLOAD_CACHE_ENTRIES / 2).coerceAtLeast(1)
        var evicted = 0
        while (iterator.hasNext() && evicted < targetEvict) {
            @Suppress("UNUSED_VARIABLE") val skipped = iterator.next()
            iterator.remove()
            evicted++
        }
    }
    map[key] = value
}

private suspend fun resolveWithDedupAndCache(
    key: String,
    uploader: suspend () -> String?,
): String? {
    uploadCache[key]?.takeIf { it.isNotBlank() }?.let { return it }

    inFlightUploads[key]?.let { return it.await() }

    val deferred = CompletableDeferred<String?>()
    val raced = inFlightUploads.putIfAbsent(key, deferred)
    if (raced != null) return raced.await()

    return try {
        // Best practice: normalize at the cache boundary. Every caller then gets a
        // canonical Discord asset key (never a raw https URL, which renders as '?'),
        // and the normalization lives in exactly one place (Ext.toDiscordAssetKey).
        val result = uploader()?.let(::toDiscordAssetKey)
        putBounded(uploadCache, key, result)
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
    } catch (e: Exception) {
        // Non-Play-Store icons have no public URL and rely entirely on this local
        // bitmap upload; log why an icon silently vanished instead of swallowing it.
        Log.w("RpcImage", "Icon bitmap encode failed: ${e.message}")
        null
    } ?: return@withContext null

    try {
        if (!tempFile.exists() || tempFile.length() <= 0L) {
            Log.w("RpcImage", "Icon temp file missing/empty: ${tempFile.absolutePath}")
            return@withContext null
        }
        kizzyRepository.uploadImage(tempFile)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("RpcImage", "Icon upload failed: ${e.message}")
        null
    } finally {
        deleteQuietly(tempFile)
    }
}

/**
 * Image reference model for Rich Presence payloads and previews.
 *
 * - Remote `http(s)://` URLs pass straight through without uploading.
 * - Only local/manual override images (local Android URIs or local Bitmaps) upload image bytes.
 */
@Serializable
sealed class RpcImage {

    abstract suspend fun resolveImage(
        kizzyRepository: KizzyRepository,
        context: Context? = null,
    ): String?

    /**
     * Resolves an installed package icon:
     * 1. Direct Play Store icon URL (no upload).
     * 2. Local installed app icon rendered to a Bitmap and uploaded as local file bytes.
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

            val playStoreUrl = PlayStoreIconResolver.Default.resolve(packageName)
            if (!playStoreUrl.isNullOrBlank() && playStoreUrl.isRemoteHttpUrl()) {
                // Discord only accepts mp: asset keys, not raw https URLs. Resolve the
                // public Play Store URL through the same Discord/Cloudflare pipeline as
                // cover art so the icon actually renders. CRITICAL: if resolution fails
                // (no auth, Cloudflare timeout, negative cache hit, or a raw URL that
                // isn't an mp: key), DO NOT return null here — fall through to uploading
                // the locally rendered app icon below. Returning early was why apps like
                // TOS showed no icon at all.
                kizzyRepository.getImage(playStoreUrl)
                    ?.trim()
                    ?.takeIf { it.startsWith("mp:", ignoreCase = true) }
                    ?.let { return it }
            }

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
                    } catch (e: Exception) {
                        Log.w("RpcImage", "Could not load launcher icon for $packageName: ${e.message}")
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
     * Scales and uploads a local [Bitmap] (manual/local override).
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

            stableUploadCache[stableKey]?.let { return it }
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

                // Lossless PNG keeps full artwork detail; the bitmap was already padded
                // to a square by scaleToMaxDimension() so Discord cannot crop it.
                uploadBitmapTempFile(
                    context = targetContext,
                    bitmap = scaledBitmap,
                    folder = folder,
                    compressFormat = Bitmap.CompressFormat.PNG,
                    kizzyRepository = kizzyRepository,
                )
            }

            // resolveWithDedupAndCache() already normalized the upload result into a
            // canonical mp: key. Cache that value verbatim so every cache hit returns
            // the same Discord-usable reference — the old bug was caching a raw URL
            // before converting it, so later hits sent a '?' image to Discord.
            recordUploadResult(stableKey, result)
            putBounded(stableUploadCache, stableKey, result)
            return result
        }
    }

    /**
     * An already-resolved Discord asset reference (or a bare asset id).
     *
     * No bytes are uploaded and no network call is made. Raw `http(s)://` URLs are
     * rejected on purpose — Discord renders them as '?' in presence assets. Use
     * [ExternalImage] for URLs so they are resolved into an `mp:` key first.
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
                // Raw URLs are not presence assets — omit the image rather than
                // sending a reference Discord will render as '?'.
                trimmed.isRemoteHttpUrl() -> null

                trimmed.startsWith("app-assets/", ignoreCase = true) -> trimmed
                trimmed.startsWith("mp:", ignoreCase = true) -> trimmed

                // Single canonical normalizer for attachments, external keys and
                // bare asset ids (signed attachment params are preserved).
                else -> toDiscordAssetKey(trimmed)
            }
        }
    }

    /**
     * Resolves an external or manual override image into a canonical Discord asset key:
     * - Existing `mp:` keys: passed through (already resolved).
     * - Remote `http(s)://` URLs: resolved via the repository into `mp:external/...`;
     *   if resolution fails the image is omitted instead of sending a raw URL ('?').
     * - Local Android URIs (`content://`, `file://`, `android.resource://`): uploaded
     *   via the repository and normalized to an `mp:` key.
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

            // Already-resolved Discord asset keys pass through directly.
            if (trimmed.startsWith("mp:", ignoreCase = true)) {
                return trimmed
            }

            // Remote http(s) URLs: resolve through the repository (Discord
            // external-assets / Cloudflare fallback) into an mp:external/... key.
            // Normalize the result through the same canonical gate as every other
            // path; on failure return null so a raw URL can never reach Discord,
            // where it would render as the '?' placeholder.
            if (trimmed.isRemoteHttpUrl()) {
                return kizzyRepository.getImage(trimmed)?.let(::toDiscordAssetKey)
            }

            // Local Android URIs (content://, file://, android.resource://) must be
            // copied to a file and uploaded directly. Passing a content:// URI to
            // getImage()/ExternalAssetResolver treats it as a remote URL and fails.
            if (!trimmed.isLocalAndroidUri()) {
                return null
            }
            // With a Context, copy the URI to a file and upload the real bytes (the
            // reliable path — getImage() cannot upload a content:// URI). Without one,
            // fall back to the repository so callers/tests that only have a repository
            // still resolve through their own local-upload implementation.
            val targetContext = context
            if (targetContext == null) {
                return kizzyRepository.getImage(trimmed)?.let(::toDiscordAssetKey)
            }
            val uri = try {
                trimmed.toUri()
            } catch (_: Exception) {
                return null
            }
            val file = targetContext.uriToFile(uri) ?: return null
            return try {
                kizzyRepository.uploadImage(file)?.let(::toDiscordAssetKey)
            } finally {
                file.delete()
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
        // Best-effort temp file cleanup.
    }
}