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
 * In-memory cache of uploaded cover-art upload results.
 *
 * Keyed by `category|packageName + title + bitmap.generationId` so that the same song/cover
 * combo is not re-uploaded to Discord within the same process lifetime. This avoids
 * redundant disk writes (temp file), deletions, and HTTP POSTs when the user rapidly
 * switches between tracks that share the same artwork (e.g. playlist repeat, fast skip).
 *
 * Only successfully uploaded results are cached; transient failures are not stored so
 * the next playback cycle can retry.
 */
private val uploadCache: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()

/**
 * Tracks in-flight upload jobs by cache key so concurrent requests for the same artwork
 * coalesce into a single upload rather than duplicating disk I/O and network calls.
 */
private val inFlightUploads: MutableMap<String, Deferred<String?>> = java.util.concurrent.ConcurrentHashMap()

private fun uploadCacheKey(category: String, packageName: String, title: String, bitmap: Bitmap?): String {
    return "$category|${packageName}|${title}|${bitmap?.generationId ?: -1L}"
}

/**
 * Stores [result] into [uploadCache] only when it is a non-blank, successfully uploaded
 * Discord application ID. Evicts about half of the oldest entries when the cache is full
 * so memory usage stays bounded during long-running playback sessions.
 */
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

/**
 * Resolves [uploader] with in-flight deduplication and result caching.
 *
 * If [key] is already cached with a non-blank result, it is returned immediately.
 * Otherwise, concurrent callers for the same [key] share a single [Deferred]: the first
 * caller performs the upload, and all others await its completion. Failed uploads
 * (null/blank result) are not cached so subsequent attempts can retry.
 */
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
    } catch (e: Exception) {
        deferred.complete(null)
        null
    } finally {
        inFlightUploads.remove(key, deferred)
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
     * Resolves a package's installed application icon by scaling, writing to a temporary file,
     * and uploading via [kizzyRepository]. All disk I/O runs on [Dispatchers.IO].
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
            val targetContext = this.context ?: context ?: return null
            val useLowResIcon = Prefs[Prefs.RPC_USE_LOW_RES_ICON, false]
            val cacheKey = uploadCacheKey("icon", packageName, useLowResIcon.toString(), null)

            return resolveWithDedupAndCache(cacheKey) {
                withContext(Dispatchers.IO) {
                    val bitmap = try {
                        targetContext.getAppInfo(packageName)
                            .toBitmap(targetContext)
                            ?.scaleToMaxDimension(MAX_ICON_DIMENSION)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    } ?: return@withContext null

                    val compressFormat = if (useLowResIcon) {
                        Bitmap.CompressFormat.JPEG
                    } else {
                        Bitmap.CompressFormat.PNG
                    }

                    val tempFile: File = try {
                        bitmap.toFile(
                            context = targetContext,
                            outputPathFolder = "images/icons",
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
            }
        }
    }

    /**
     * Resolves an in-memory [Bitmap] (such as media cover art, channel icon, or app icon bitmap)
     * by scaling, writing to a temporary JPEG file, and uploading via [kizzyRepository].
     * Results are cached in memory by `packageName + title + bitmap.generationId` within the
     * process lifetime.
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

            return resolveWithDedupAndCache(cacheKey) {
                withContext(Dispatchers.IO) {
                    val scaledBitmap = try {
                        sourceBitmap.scaleToMaxDimension(maxDimension)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    } ?: return@withContext null

                    val tempFile: File = try {
                        scaledBitmap.toFile(
                            context = targetContext,
                            outputPathFolder = folder,
                            compressFormat = Bitmap.CompressFormat.JPEG,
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
            }
        }
    }

    /**
     * Resolves a pre-existing Discord asset path, `mp:` reference, or external image URL.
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
                trimmed.startsWith("mp:") ||
                        trimmed.startsWith("attachments/") ||
                        trimmed.startsWith("external/") ||
                        trimmed.startsWith("app-assets/") -> trimmed

                trimmed.startsWith("http://", ignoreCase = true) ||
                        trimmed.startsWith("https://", ignoreCase = true) ->
                    withContext(Dispatchers.IO) {
                        kizzyRepository.getImage(trimmed)
                    }

                else -> if (trimmed.startsWith("mp:external/") || trimmed.startsWith("external/")) {
                    normalizeExternalAsset(
                        if (trimmed.startsWith("mp:")) trimmed else "mp:$trimmed"
                    )
                } else {
                    "mp:$trimmed"
                }
            }
        }
    }

    /**
     * Resolves an external image URL into a Discord-usable image reference via [kizzyRepository].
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
