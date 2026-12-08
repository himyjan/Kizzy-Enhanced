/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * Ext.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.utils

import androidx.core.graphics.scale

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.util.DisplayMetrics
import androidx.core.app.ShareCompat
import androidx.core.content.FileProvider
import com.himyjan.kizzy.data.remote.ApiResponse
import com.himyjan.kizzy.data.remote.ExternalAsset
import com.himyjan.kizzy.data.remote.ExternalAssetsResponse
import com.himyjan.kizzy.data.remote.ImgurResponse
import com.himyjan.kizzy.data.rpc.RpcImage
import com.himyjan.kizzy.preference.Prefs
import io.ktor.client.call.body
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

private val MIME_TO_EXTENSION = mapOf(
    "image/jpeg" to "jpg",
    "image/jpg" to "jpg",
    "image/png" to "png",
    "image/webp" to "webp",
    "image/gif" to "gif",
    "image/heic" to "heic",
    "image/heif" to "heif",
    "image/bmp" to "bmp",
    "text/plain" to "txt",
    "application/json" to "json",
    "application/pdf" to "pdf",
    "application/zip" to "zip",
)

private val extJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/** Extracts the uploaded image link from a successful Imgur response. */
suspend fun HttpResponse.toImageURL(): String? {
    return try {
        if (this.status == HttpStatusCode.OK) {
            this.body<ImgurResponse>().data.link.takeIf { it.isNotBlank() }
        } else {
            null
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

/**
 * Extracts a Discord-usable asset key from a successful Kizzy worker response.
 *
 * The worker has two relevant response shapes:
 *  - `/image`   -> `{"external_asset_path":"<id>"}` (an `mp:external/...` key)
 *  - `/upload`  -> `{"id":"mp:attachments/<channel>/<attachment>/<file>?<signature>"}`
 *
 * Both are valid Discord activity asset references, so the response is parsed once
 * and then normalized by [toDiscordAssetKey]. Previously this function collapsed an
 * `mp:attachments/...` key into `mp:external/attachments` and discarded it as
 * invalid, which made every cover-art upload look like a failure. That caused the
 * bitmap to be re-uploaded on every presence tick and left Discord falling back to
 * a wrong/placeholder image.
 */
suspend fun HttpResponse.toExternalAsset(): String? = try {
    if (status != HttpStatusCode.OK) null else toDiscordAssetKey(extractWorkerAssetValue())
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

/**
 * Converts a raw asset value returned by the Kizzy worker into a valid Discord
 * activity asset key.
 *
 * Supported inputs:
 *  - `mp:attachments/<channel>/<attachment>/<file>?<signature>` — converted to the
 *    equivalent public `https://cdn.discordapp.com/attachments/...` URL. An `mp:`
 *    attachment reference is for messages and is not reliably rendered in a
 *    presence activity; a direct https URL always is. The signed query string is
 *    preserved because it authenticates the CDN object.
 *  - `mp:external/<id>` / `external/<id>` — reduced to the asset id.
 *  - A bare asset id — wrapped as `mp:external/<id>`.
 *  - Raw URLs are rejected because Discord only accepts `mp:` keys or a direct
 *    `https://` URL, and the presence layer validates those separately.
 */
fun toDiscordAssetKey(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return null
    return when {
        value.startsWith("mp:attachments/", ignoreCase = true) ->
            value.toPublicAttachmentUrl()

        value.startsWith("mp:external/", ignoreCase = true) ->
            normalizeExternalAsset(value).takeIf(::isValidDiscordAssetKey)

        value.startsWith("attachments/", ignoreCase = true) ->
            "mp:$value".toPublicAttachmentUrl()

        value.startsWith("external/", ignoreCase = true) ->
            normalizeExternalAsset("mp:$value").takeIf(::isValidDiscordAssetKey)

        isValidDiscordAssetKey("mp:external/$value") -> "mp:external/$value"

        else -> null
    }
}

/**
 * Converts an `mp:attachments/<channel>/<attachment>/<file>?<signature>` key into
 * the public https CDN URL that Discord fetches for an activity asset.
 *
 * Manual/gallery image uploads and locally decoded Bitmaps both end up here.
 * Keeping the signed query parameters is required — they authorize the CDN object.
 */
fun String.toPublicAttachmentUrl(): String? {
    if (!startsWith("mp:attachments/", ignoreCase = true)) return null
    if (!isValidAttachmentAssetKey(this)) return null
    val path = substringAfter("mp:attachments/")
    return "https://cdn.discordapp.com/attachments/$path"
}

/**
 * Discord attachment assets use the form
 * `mp:attachments/<channel-id>/<attachment-id>/<filename>` optionally followed by
 * signed CDN query parameters (`?ex=...&is=...&hm=...`). Only the path portion is
 * validated so the signature survives normalization.
 */
fun isValidAttachmentAssetKey(key: String?): Boolean {
    if (key == null || !key.startsWith("mp:attachments/", ignoreCase = true)) return false
    val path = key.substringAfter("mp:attachments/").substringBefore('?')
    val segments = path.split('/').filter { it.isNotEmpty() }
    if (segments.size < 3) return false
    return segments[0].all { it.isLetterOrDigit() || it == '-' || it == '_' } &&
        segments[1].all { it.isLetterOrDigit() || it == '-' || it == '_' }
}

/**
 * Discord accepts `mp:external/<asset-id>` for external assets. Some upstream
 * responses append the original URL to that path (e.g. `external/<id>/https/...`),
 * which makes Discord reject the whole activity payload. Keep just the asset ID.
 */
fun normalizeExternalAsset(path: String): String {
    val withoutPrefix = path.removePrefix("mp:").removePrefix("external/")
    val assetId = withoutPrefix.substringBefore("/")
    return if (assetId.isBlank()) path else "mp:external/$assetId"
}

/** Returns true if [key] looks like a valid Discord external asset key (`mp:external/<id>`). */
fun isValidDiscordAssetKey(key: String?): Boolean {
    val id = key?.removePrefix("mp:external/") ?: return false
    return isValidDiscordExternalAssetId(id)
}

/**
 * Reserved words that are never real Discord asset IDs. The worker/Discord append the
 * source URL after the ID (`mp:external/<id>/https/...`), so an ID of `https` means the
 * response was malformed rather than a resolved asset.
 */
private val invalidDiscordAssetIds = setOf(
    "attachments", "external", "null", "undefined", "error", "http", "https", "www",
)

private fun isValidDiscordExternalAssetId(id: String): Boolean =
    id.length >= 4 &&
        id.all { it.isLetterOrDigit() || it == '-' || it == '_' } &&
        id.lowercase() !in invalidDiscordAssetIds

/**
 * Returns true if [key] is a Discord external activity asset key.
 *
 * Discord's `POST /applications/{id}/external-assets` response and the Kizzy `/image`
 * worker both return the canonical form `mp:external/<asset-id>/<source-url>`, e.g.
 * `mp:external/xqfgHmNN5U7nEr2yUIgC_VZtOVFiTZOx7STYn4zRihw/https/i.ytimg.com/vi/.../hqdefault.jpg`.
 * The URL suffix is part of the key — Discord's media proxy needs it to fetch the
 * image — so it must be preserved rather than treated as malformed. The short form
 * `mp:external/<id>` and the `external/<id>` response variant are also accepted.
 */
fun isValidDiscordExternalAssetKey(key: String?): Boolean {
    if (key == null) return false
    val value = key.trim()
    val afterPrefix = when {
        value.startsWith("mp:external/", ignoreCase = true) -> value.substringAfter("external/")
        value.startsWith("external/", ignoreCase = true) -> value.substringAfter("external/")
        else -> return false
    }
    return isValidDiscordExternalAssetId(afterPrefix.substringBefore("/"))
}

/**
 * Normalizes a Discord external asset key from either upstream shape into the canonical
 * `mp:external/<id>/<url>` form Discord accepts. Returns null for raw URLs, attachment
 * keys, or malformed values so callers never push an invalid key to Discord.
 */
fun normalizeDiscordExternalAssetKey(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return null
    val normalized = when {
        value.startsWith("mp:external/", ignoreCase = true) -> value
        value.startsWith("external/", ignoreCase = true) -> "mp:$value"
        else -> return null
    }
    return normalized.takeIf(::isValidDiscordExternalAssetKey)
}

/**
 * Parses the JSON/text body returned by the Kizzy worker into the raw asset value.
 *
 * All parser branches are attempted defensively because the worker has used several
 * shapes over time (`external_asset_path`, `data[]`, `id`, or a bare id). Returning
 * the first non-blank value keeps backward compatibility.
 */
private suspend fun HttpResponse.extractWorkerAssetValue(): String? {
    val raw = bodyAsText().trim()
    if (raw.isEmpty()) return null

    return when {
        raw.startsWith("[") ->
            extJson.decodeFromString<List<ExternalAsset>>(raw)
                .firstOrNull()?.externalAssetPath

        raw.contains("\"data\"") ->
            extJson.decodeFromString<ExternalAssetsResponse>(raw)
                .data.firstOrNull()?.externalAssetPath

        else -> {
            // Try ExternalAsset format first (externalAssetPath field).
            val assetPath = extJson.decodeFromString<ExternalAsset>(raw).externalAssetPath
            assetPath.takeIf { it.isNotBlank() }
                // Fall back to the legacy/current ApiResponse { id: "..." } format.
                ?: extJson.decodeFromString<ApiResponse>(raw).id
                    .takeIf { it.isNotBlank() }
                // Try common alternative field names the worker might return.
                ?: runCatching {
                    extJson.decodeFromString<Map<String, Any>>(raw)
                        .values
                        .firstOrNull { it is String && it.isNotBlank() } as? String
                }.getOrNull()
        }
    }?.trim()?.takeIf { it.isNotEmpty() }
}

/**
 * Extracts the uploaded attachment key from a successful Kizzy `/upload` response.
 *
 * The worker returns `{"id":"mp:attachments/..."}`; see [toDiscordAssetKey] for why
 * that key must be preserved instead of being reshaped into `mp:external/...`.
 */
suspend fun HttpResponse.toAttachmentAsset(): String? =
    toExternalAsset()

/**
 * Converts a [Bitmap] to a file under `filesDir/<outputPathFolder>`.
 *
 * Returns `null` if the bitmap is `null` or compression fails.
 */
fun Bitmap?.toFile(
    context: Context,
    outputPathFolder: String,
    compressFormat: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG,
    quality: Int = 100,
): File? {
    val bmp = this ?: return null
    val dir = File(context.filesDir, outputPathFolder)
    if (!dir.exists() && !dir.mkdirs()) return null
    val extension = if (compressFormat == Bitmap.CompressFormat.JPEG) "jpg" else "png"
    val image = File(dir, "Temp.$extension")
    val ok = runCatching {
        FileOutputStream(image).use { out ->
            bmp.compress(compressFormat, quality.coerceIn(0, 100), out)
        }
    }.getOrDefault(false)
    return if (ok) image else {
        image.delete()
        null
    }
}

/**
 * Scales the bitmap down so its largest side is at most [maxDimension].
 */
fun Bitmap.scaleToMaxDimension(maxDimension: Int): Bitmap {
    if (maxDimension <= 0) return this
    val largest = maxOf(width, height)
    if (largest <= maxDimension || largest <= 0) return this
    val scale = maxDimension.toFloat() / largest
    val newWidth = (width * scale).toInt().coerceAtLeast(1)
    val newHeight = (height * scale).toInt().coerceAtLeast(1)
    return scale(newWidth, newHeight)
}

/** Queries [ApplicationInfo] with metadata flags for [packageName]. */
fun Context.getAppInfo(packageName: String): ApplicationInfo {
    return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
        this.packageManager.getApplicationInfo(
            packageName,
            PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong())
        )
    } else {
        @Suppress("DEPRECATION")
        this.packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
    }
}

/** Renders an [ApplicationInfo] icon into a non-null [Bitmap] when available. */
fun ApplicationInfo.toBitmap(context: Context): Bitmap? {
    return runCatching {
        val res = context.packageManager.getResourcesForApplication(this)
        val icon = if (Prefs[Prefs.RPC_USE_LOW_RES_ICON, false]) {
            context.packageManager.getApplicationIcon(this.packageName)
        } else {
            @Suppress("DEPRECATION")
            res.getDrawableForDensity(this.icon, DisplayMetrics.DENSITY_XXXHIGH)
        } ?: return@runCatching null

        val width = icon.intrinsicWidth.coerceAtLeast(1)
        val height = icon.intrinsicHeight.coerceAtLeast(1)
        val bitmap = androidx.core.graphics.createBitmap(width, height)
        val canvas = Canvas(bitmap)
        icon.setBounds(0, 0, canvas.width, canvas.height)
        icon.draw(canvas)
        bitmap
    }.getOrNull()
}

/** Converts a raw asset path or URL string into an [RpcImage]. */
fun String.toRpcImage(): RpcImage? {
    val trimmed = this.trim()
    return when {
        trimmed.isEmpty() -> null
        trimmed.startsWith("attachments") ||
                trimmed.startsWith("external") ||
                trimmed.startsWith("mp:") ||
                trimmed.startsWith("app-assets/") -> RpcImage.DiscordImage(trimmed)
        else -> RpcImage.ExternalImage(trimmed)
    }
}

/**
 * Extracts the URL/identifier string from an [RpcImage] without resolving or uploading it.
 */
fun RpcImage.toUrlString(): String? = when (this) {
    is RpcImage.DiscordImage -> image
    is RpcImage.ExternalImage -> image
    is RpcImage.ApplicationIcon -> null
    is RpcImage.BitmapImage -> null
}

/** Builds a temporary filename using the resolved extension for [uri]. */
fun Context.getFileName(uri: Uri): String {
    val ext = getFileExtension(this, uri)
    return if (ext.isNullOrBlank()) "temp_file.png" else "temp_file.$ext"
}

private fun getFileExtension(context: Context, uri: Uri): String? {
    if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
        val normalizedMime = Intent.normalizeMimeType(context.contentResolver.getType(uri))
        if (normalizedMime != null) {
            MIME_TO_EXTENSION[normalizedMime]?.let { return it }
            val subtype = normalizedMime.substringAfter('/', "").substringBefore('+')
            if (subtype.isNotBlank()) return subtype
        }
    }
    val path = uri.path ?: return null
    val dotIndex = path.lastIndexOf('.')
    if (dotIndex < 0 || dotIndex == path.lastIndex) return null
    return path.substring(dotIndex + 1).lowercase()
}

/** Copies content from [uri] into a temporary file inside [Context.getCacheDir]. */
fun Context.uriToFile(uri: Uri): File? {
    // Clean up stale temp images from previous process deaths so cacheDir doesn't grow
    // unbounded. PhotoPicker URI permissions are temporary — bytes must be copied now,
    // not held onto the raw content:// URI for later background uploads.
    cleanupStaleTempImageFiles()
    val file = File(cacheDir, getFileName(uri))
    return runCatching {
        val inputStream = contentResolver.openInputStream(uri) ?: return@runCatching null
        inputStream.use { input ->
            FileOutputStream(file).use { out ->
                input.copyTo(out)
            }
        }
        file
    }.getOrElse {
        file.delete()
        null
    }
}

/**
 * Removes leftover `temp_file.*` images from [Context.cacheDir] that survived process death.
 *
 * PhotoPicker grant permissions expire when the process dies. If the app is killed after
 * `uriToFile()` copied bytes but before the upload completed and `deleteQuietly()` ran,
 * the temp file stays in cacheDir forever. This sweeps files older than [MAX_TEMP_FILE_AGE_MS].
 */
private fun Context.cleanupStaleTempImageFiles() {
    val maxAgeMs = System.currentTimeMillis() - MAX_TEMP_FILE_AGE_MS
    cacheDir.listFiles()?.forEach { file ->
        if (file.name.startsWith("temp_file") && file.lastModified() < maxAgeMs) {
            file.delete()
        }
    }
}

/** Max age for temp image files before they're considered stale and deletable (24 hours). */
private const val MAX_TEMP_FILE_AGE_MS = 24L * 60 * 60 * 1000

/** Writes [content] to a temporary file and launches a share sheet for it. */
fun Context.shareAsFile(content: String?, fileName: String) {
    val safeName = File(fileName).name.ifBlank { "shared.txt" }
    val tempFile = File(filesDir, safeName)
    if (tempFile.exists()) {
        tempFile.delete()
    }
    tempFile.writeText(content ?: "")
    shareFile(tempFile)
}

/** Launches a chooser share intent for [file] via [FileProvider]. */
/**
 * Shares a file via ACTION_SEND through FileProvider.
 *
 * Android 18 (API 38): the system no longer auto-grants URI read permission on
 * ACTION_SEND / ACTION_SEND_MULTIPLE / ACTION_IMAGE_CAPTURE. We explicitly add
 * [Intent.FLAG_GRANT_READ_URI_PERMISSION] so the receiving app can open the content:// URI.
 */
fun Context.shareFile(file: File?) {
    if (file == null || !file.exists()) return
    val _ = runCatching {
        val uri = FileProvider.getUriForFile(this, "$packageName.provider", file)
        val intent = ShareCompat.IntentBuilder(this)
            .setType("text/plain")
            .setStream(uri)
            .intent
            .setAction(Intent.ACTION_SEND)
            .setDataAndType(uri, "text/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        this.startActivity(Intent.createChooser(intent, "Share File With"))
    }
}