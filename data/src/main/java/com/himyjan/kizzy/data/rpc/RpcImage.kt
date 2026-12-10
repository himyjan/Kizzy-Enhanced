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

/** Returns remote URLs directly without uploading. */
private fun normalizeDirectRemoteUrl(raw: String): String = raw.trim()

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
            iterator.next()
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
        val result = uploader()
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
                // cover art so the small icon actually renders. If resolution fails,
                // fall through to uploading the locally rendered app icon instead.
                return kizzyRepository.getImage(playStoreUrl)
                    ?.takeIf { it.isNotBlank() }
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

                uploadBitmapTempFile(
                    context = targetContext,
                    bitmap = scaledBitmap,
                    folder = folder,
                    compressFormat = Bitmap.CompressFormat.JPEG,
                    kizzyRepository = kizzyRepository,
                )
            }

            recordUploadResult(stableKey, result)
            putBounded(stableUploadCache, stableKey, result)
            // Discord's local IPC expects mp:attachments/ image references, not raw
            // https://cdn.discordapp.com/ URLs. Convert the upload result so the
            // presence SET_ACTIVITY payload uses mp:attachments/ that Discord accepts.
            return result?.let { url ->
                when {
                    url.startsWith("https://cdn.discordapp.com/attachments/", ignoreCase = true) ->
                        "mp:attachments/${url.removePrefix("https://cdn.discordapp.com/attachments/").split("?").first()}"
                    url.startsWith("https://media.discordapp.net/", ignoreCase = true) ->
                        "mp:attachments/${url.removePrefix("https://media.discordapp.net/").split("?").first()}"
                    else -> url
                }
            }
        }
    }

    /**
     * Passes remote `http(s)://` URLs through directly without uploading.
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
                trimmed.isRemoteHttpUrl() -> normalizeDirectRemoteUrl(trimmed)

                trimmed.startsWith("mp:attachments/", ignoreCase = true) ||
                    trimmed.startsWith("attachments/", ignoreCase = true) ->
                    trimmed.toPublicAttachmentUrl() ?: trimmed

                trimmed.startsWith("mp:", ignoreCase = true) ||
                    trimmed.startsWith("external/", ignoreCase = true) ||
                    trimmed.startsWith("app-assets/", ignoreCase = true) -> trimmed

                trimmed.startsWith("mp:external/", ignoreCase = true) ->
                    normalizeExternalAsset(trimmed)

                else -> "mp:$trimmed"
            }
        }
    }

    /**
     * Resolves an external or manual override image:
     * - Remote `http(s)://` URLs: returned directly without uploading.
     * - Existing `mp:` / Discord CDN strings: returned directly without uploading.
     * - Local Android URIs (`content://`, `file://`, `android.resource://`): uploaded via repository.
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

            // Discord CDN URLs are converted to mp:attachments/ asset keys that
            // Discord's local IPC accepts. Raw https://cdn.discordapp.com/ URLs
            // are not valid asset keys for the local binder. Query parameters
            // (ex=..., is=..., hm=...) are stripped as Discord doesn't need them
            // in asset keys.
            if (trimmed.startsWith("https://cdn.discordapp.com/attachments/", ignoreCase = true)) {
                return "mp:attachments/${trimmed.removePrefix("https://cdn.discordapp.com/attachments/").split("?").first()}"
            }
            if (trimmed.startsWith("https://media.discordapp.net/", ignoreCase = true)) {
                return "mp:attachments/${trimmed.removePrefix("https://media.discordapp.net/").split("?").first()}"
            }

            // Remote http(s) URLs: resolve through the repository
            // (ExternalAssetResolver → Discord v9 external-assets / Cloudflare fallback)
            // into an mp:external/... asset key. If resolution fails (no auth, endpoint
            // unreachable, etc.), fall back to the raw URL so at least SOMETHING renders
            // in Discord instead of omitting the image entirely.
            if (trimmed.isRemoteHttpUrl()) {
                return kizzyRepository.getImage(trimmed) ?: trimmed
            }

            // Only local Android override URIs upload image bytes.
            if (!trimmed.isLocalAndroidUri()) {
                return null
            }

            return kizzyRepository.getImage(trimmed)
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