/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * RpcImage.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

private const val MAX_COVER_DIMENSION = 512
private const val MAX_ICON_DIMENSION = 256
private const val JPEG_QUALITY = 85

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

            return withContext(Dispatchers.IO) {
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

    /**
     * Resolves an in-memory [Bitmap] (such as media cover art) by scaling, writing to a
     * temporary JPEG file, and uploading via [kizzyRepository]. All disk I/O runs on [Dispatchers.IO].
     */
    @Serializable
    data class BitmapImage(
        @Transient
        val context: Context? = null,
        @Transient
        val bitmap: Bitmap? = null,
        val packageName: String = "",
        val title: String = "",
    ) : RpcImage() {

        override suspend fun resolveImage(
            kizzyRepository: KizzyRepository,
            context: Context?,
        ): String? {
            val sourceBitmap = bitmap ?: return null
            val targetContext = this.context ?: context ?: return null

            return withContext(Dispatchers.IO) {
                val scaledBitmap = try {
                    sourceBitmap.scaleToMaxDimension(MAX_COVER_DIMENSION)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } ?: return@withContext null

                val tempFile: File = try {
                    scaledBitmap.toFile(
                        context = targetContext,
                        outputPathFolder = "images/covers",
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