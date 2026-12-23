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

import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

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
 * Supported shapes:
 * - `/image`  -> `{"external_asset_path":"mp:external/..."}` or `external/...`
 * - `/upload` -> `{"id":"mp:attachments/<channel>/<attachment>/<file>?<signature>"}`
 */
suspend fun HttpResponse.toExternalAsset(): String? = try {
    if (status != HttpStatusCode.OK) null else toDiscordAssetKey(extractWorkerAssetValue())
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

/**
 * Single normalization entry point for every asset value that can reach a Rich
 * Presence payload (worker responses, saved overrides, resolved uploads).
 *
 * Discord renders only asset references (`mp:...`, `app-assets/...`). A raw
 * `http(s)://` URL produces the '?' placeholder, so this function NEVER returns
 * one — unsupported values return null and the caller simply omits the image.
 *
 * - `mp:attachments/...` -> kept intact; the CDN signature params (ex/is/hm) are
 *   required for Discord's media proxy to resolve the attachment.
 * - `mp:external/...`, `external/...` -> canonical `mp:external/<id>/<url-suffix>`;
 *   the embedded URL suffix is part of Discord's key and must be preserved.
 * - `attachments/...` -> `mp:attachments/...`
 * - bare asset id -> `mp:external/<id>`
 */
fun toDiscordAssetKey(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return null
    val collapsed = collapseAccidentalMpSlash(value)
    return when {
        collapsed.startsWith("app-assets/", ignoreCase = true) -> collapsed

        collapsed.startsWith("mp:attachments/", ignoreCase = true) ->
            collapsed.takeIf(::isValidAttachmentAssetKey)

        collapsed.startsWith("attachments/", ignoreCase = true) ->
            "mp:$collapsed".takeIf(::isValidAttachmentAssetKey)

        collapsed.startsWith("mp:external/", ignoreCase = true) ->
            normalizeDiscordExternalAssetKey(collapsed)

        collapsed.startsWith("external/", ignoreCase = true) ->
            normalizeDiscordExternalAssetKey("mp:$collapsed")

        isValidDiscordExternalAssetId(collapsed) -> "mp:external/$collapsed"

        else -> null
    }
}

/**
 * Collapses accidental `mp:/...` inputs into `mp:...` while leaving `mp:external/...`
 * and `mp:attachments/...` untouched.
 */
private fun collapseAccidentalMpSlash(raw: String): String {
    if (!raw.startsWith("mp:/", ignoreCase = true)) return raw
    return "mp:" + raw.substring(4).trimStart('/')
}

/**
 * Validates `mp:attachments/<channel-id>/<attachment-id>/<filename>` (ignoring signed query params).
 */
fun isValidAttachmentAssetKey(key: String?): Boolean {
    if (key == null || !key.startsWith("mp:attachments/", ignoreCase = true)) return false
    val path = key.substringAfter("mp:attachments/").substringBefore('?')
    val segments = path.split('/').filter { it.isNotEmpty() }
    if (segments.size < 3) return false
    // The upload endpoint legitimately names files Temp.png / Temp.jpg; only the
    // worker's placeholder test.png is invalid (see ExternalAssetResolver).
    if (segments.any { it.equals("test.png", ignoreCase = true) }) return false
    return segments[0].all { it.isLetterOrDigit() || it == '-' || it == '_' } &&
            segments[1].all { it.isLetterOrDigit() || it == '-' || it == '_' }
}

/**
 * Normalizes a Discord asset path into short `mp:external/<asset-id>` form when only the ID is needed.
 */
fun normalizeExternalAsset(path: String): String {
    val collapsed = collapseAccidentalMpSlash(path.trim())
    val withoutPrefix = collapsed.removePrefix("mp:").removePrefix("external/")
    val assetId = withoutPrefix.substringBefore("/")
    return if (assetId.isBlank()) path else "mp:external/$assetId"
}

/** Returns true if [key] is a valid short external asset key (`mp:external/<id>`). */
fun isValidDiscordAssetKey(key: String?): Boolean {
    val id = key?.removePrefix("mp:external/") ?: return false
    return isValidDiscordExternalAssetId(id)
}

private val invalidDiscordAssetIds = setOf(
    "attachments", "external", "null", "undefined", "error", "http", "https", "www",
)

private fun isValidDiscordExternalAssetId(id: String): Boolean =
    id.length >= 4 &&
            id.all { it.isLetterOrDigit() || it == '-' || it == '_' } &&
            id.lowercase() !in invalidDiscordAssetIds

/**
 * Returns true if [key] is a valid Discord external asset key (`mp:external/<id>` or
 * `mp:external/<id>/<url-suffix>`, `mp:attachments/<id>/...`, or `external/<id>`).
 */
fun isValidDiscordExternalAssetKey(key: String?): Boolean {
    if (key == null) return false
    val value = collapseAccidentalMpSlash(key.trim())
    val afterPrefix = when {
        value.startsWith("mp:external/", ignoreCase = true) -> value.substringAfter("external/")
        value.startsWith("mp:attachments/", ignoreCase = true) -> value.substringAfter("attachments/")
        value.startsWith("external/", ignoreCase = true) -> value.substringAfter("external/")
        else -> return false
    }
    return isValidDiscordExternalAssetId(afterPrefix.substringBefore("/").substringBefore("?"))
}

/**
 * Normalizes an external asset key into canonical `mp:external/<id>/<url-suffix>` form.
 *
 * The URL suffix is part of Discord's canonical key and is preserved verbatim; only a
 * trailing raw query string is dropped. Attachment keys are passed through unchanged —
 * their signed query params (ex/is/hm) are required by Discord's media proxy, and
 * stripping them renders the asset as '?'.
 */
fun normalizeDiscordExternalAssetKey(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return null
    val collapsed = collapseAccidentalMpSlash(value)
    val normalized = when {
        collapsed.startsWith("mp:external/", ignoreCase = true) -> {
            val suffix = collapsed.substring(12).substringBefore("?")
            if (suffix.isEmpty()) return null
            "mp:external/$suffix"
        }
        collapsed.startsWith("mp:attachments/", ignoreCase = true) -> {
            // Discord attachment keys require their signed query params (ex=, is=, hm=)
            // to resolve — keep the full key intact.
            collapsed
        }
        collapsed.startsWith("external/", ignoreCase = true) ->
            "mp:$collapsed"
        else -> return null
    }
    return normalized.takeIf(::isValidDiscordExternalAssetKey)
}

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
            val assetPath = runCatching {
                extJson.decodeFromString<ExternalAsset>(raw).externalAssetPath
            }.getOrNull()

            assetPath.takeIf { !it.isNullOrBlank() }
                ?: runCatching {
                    extJson.decodeFromString<ApiResponse>(raw).id
                }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: runCatching {
                    val element: JsonElement = extJson.parseToJsonElement(raw)
                    val obj: JsonObject = element.jsonObject
                    obj.values.firstNotNullOfOrNull { value ->
                        (value as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                    }
                }.getOrNull()
        }
    }?.trim()?.takeIf { it.isNotEmpty() }
}

/** Extracts an attachment/external asset key from a worker response. */
suspend fun HttpResponse.toAttachmentAsset(): String? =
    toExternalAsset()

/**
 * Converts a [Bitmap] to a file under `filesDir/<outputPathFolder>`.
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

/** Scales the bitmap down so its largest side is at most [maxDimension]. */
fun Bitmap.scaleToMaxDimension(maxDimension: Int): Bitmap {
    if (maxDimension <= 0) return this
    val largest = maxOf(width, height)
    if (largest <= maxDimension || largest <= 0) {
        // Already within limits — still pad to square so Discord doesn't crop non-square art
        return padToSquare(this)
    }
    val scale = maxDimension.toFloat() / largest
    val newWidth = (width * scale).toInt().coerceAtLeast(1)
    val newHeight = (height * scale).toInt().coerceAtLeast(1)
    val scaled = scale(newWidth, newHeight)
    return padToSquare(scaled)
}

/** Pads [bitmap] to a square with transparent background, centered. Prevents Discord from
 * center-cropping non-square cover art when displaying as large_image. */
private fun Bitmap.padToSquare(bitmap: Bitmap): Bitmap {
    val size = maxOf(bitmap.width, bitmap.height)
    if (bitmap.width == size && bitmap.height == size) return bitmap
    val square = createBitmap(size, size, bitmap.config ?: Bitmap.Config.ARGB_8888)
    val canvas = Canvas(square)
    canvas.drawColor(Color.TRANSPARENT)
    val offsetX = (size - bitmap.width) / 2
    val offsetY = (size - bitmap.height) / 2
    canvas.drawBitmap(bitmap, offsetX.toFloat(), offsetY.toFloat(), null)
    return square
}

/**
 * Normalizes an external image URL into a clean, maximum-resolution link:
 * 1. Trims whitespace and fixes missing colons in `https/`.
 * 2. URL-decodes percent-encoded characters (e.g., `%3Ds48` -> `=s48`).
 * 3. Strips resize query parameters (`?x-oss-process=...`) while preserving signed
 *    Discord CDN URLs (`ex=...&is=...&hm=...`).
 * 4. Upgrades Google/YouTube CDN avatars (`=s0`) and video thumbnails (`maxresdefault.jpg`).
 *
 * This is the single source of truth for external image URL normalization across
 * GetCurrentlyPlayingMedia and MetadataResolver HTML harvesting.
 */
fun String.toMaxResolutionUrl(): String {
    // Trim at the beginning only — fixes malformed "https/" prefixes while leaving
    // valid "https://" schemes untouched.
    val fixedScheme = trim().replace(Regex("^https/(?!/)"), "https://")

    // Decode percent-encoded tokens safely without converting literal '+' signs into spaces.
    val decoded = runCatching {
        URLDecoder.decode(fixedScheme.replace("+", "%2B"), StandardCharsets.UTF_8.name())
    }.getOrDefault(fixedScheme)

    val host = runCatching { URI(decoded).host?.lowercase().orEmpty() }.getOrDefault("")

    // Image proxies (wsrv.nl, weserv.nl) carry the real image in their `url=` query param.
    // Passing the proxy URL through produces a malformed mp: key with an encoded query
    // segment, which Discord renders as '?'. Resolve the direct image instead so the worker
    // returns a clean, renderable key.
    if (listOf("wsrv.nl", "weserv.nl", "images.weserv.nl", "wsrv.dev").any { host.endsWith(it) }) {
        val direct = decoded.substringAfter("?", "").split("&")
            .firstOrNull { it.startsWith("url=", ignoreCase = true) }
            ?.substringAfter("=")
        if (!direct.isNullOrBlank()) return direct.toMaxResolutionUrl()
    }

    val isSvg = decoded.substringBefore("?").substringBefore("#").endsWith(".svg", ignoreCase = true)
    if (isSvg) {
        return "https://wsrv.nl/?url=$decoded&w=512&h=512&output=png"
    }

    // Preserve signed query tokens (ex, is, hm) on Discord CDN attachments;
    // strip resize queries elsewhere.
    val cleanedUrl = if (host.endsWith("discordapp.com") || host.endsWith("discordapp.net")) {
        decoded
    } else {
        decoded.substringBefore("?")
    }

    // Upgrade YouTube video thumbnails to the full-resolution frame. ExternalAssetResolver
    // walks maxres -> hq -> sd -> mq -> default fallbacks, so a missing maxres upload still
    // resolves while typical videos get the uncropped full-resolution image.
    if (host.endsWith("ytimg.com")) {
        return cleanedUrl.replace(Regex("/(default|mqdefault|hqdefault|sddefault)\\.(jpg|webp)$"), "/maxresdefault.$2")
    }

    // Handle Google/YouTube CDN avatars and channel banners.
    val isGoogleCdn = listOf("ggpht.com", "googleusercontent.com").any { suffix -> host.endsWith(suffix) }
    if (isGoogleCdn) {
        // Discord's media proxy resolves the yt3.ggpht.com alias reliably; the
        // yt3.googleusercontent.com form produced '?' placeholders for channel avatars.
        val canonical = cleanedUrl.replace("yt3.googleusercontent.com/", "yt3.ggpht.com/")
        return when {
            Regex("=s\\d+.*").containsMatchIn(canonical) ->
                canonical.replace(Regex("=s\\d+.*"), "=s0")
            !canonical.substringAfterLast("/").contains("=") ->
                "$canonical=s0"
            else -> canonical
        }
    }

    return cleanedUrl
}

/** Queries [ApplicationInfo] with metadata flags for [packageName]. */
fun Context.getAppInfo(packageName: String): ApplicationInfo {
    return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
        this.packageManager.getApplicationInfo(
            packageName,
            PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong()),
        )
    } else {
        @Suppress("DEPRECATION")
        this.packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
    }
}

/** Renders an [ApplicationInfo] icon into a non-null [Bitmap] when available. */
fun ApplicationInfo.toBitmap(context: Context): Bitmap? {
    // Prefer high-density icon from the app's own resources, but fall back to the
    // system launcher icon when resource lookup fails (common with adaptive icons /
    // resource aliases). This ensures apps like TOS still get an icon instead of a
    // null bitmap that silently drops the presence large image.
    val icon = if (Prefs[Prefs.RPC_USE_LOW_RES_ICON, false]) {
        runCatching { context.packageManager.getApplicationIcon(this.packageName) }.getOrNull()
    } else {
        runCatching {
            val res = context.packageManager.getResourcesForApplication(this)
            @Suppress("DEPRECATION")
            res.getDrawableForDensity(this.icon, DisplayMetrics.DENSITY_XXXHIGH)
        }.getOrNull() ?: runCatching {
            context.packageManager.getApplicationIcon(this.packageName)
        }.getOrNull()
    } ?: return null

    return runCatching {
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
        trimmed.startsWith("attachments", ignoreCase = true) ||
                trimmed.startsWith("external", ignoreCase = true) ||
                trimmed.startsWith("mp:", ignoreCase = true) ||
                trimmed.startsWith("app-assets/", ignoreCase = true) -> RpcImage.DiscordImage(trimmed)
        else -> RpcImage.ExternalImage(trimmed)
    }
}

/**
 * Normalizes a manual override asset input into a Discord `mp:` asset key at RPC
 * payload build time. The raw input (e.g. a readable `https://` link) is kept in the
 * text field / preferences; only the payload is normalized.
 *
 * - `mp:...`                 -> kept as-is
 * - `https://` / `http://`   -> scheme stripped, `mp:` prefixed
 * - `attachments/...` / `external/...` -> `mp:` prefixed
 * - blank or anything else   -> null, so no broken asset key is sent
 */
private const val WSRV_IMAGE_PROXY = "https://wsrv.nl"

fun String.toWsrvPngUrl(size: Int = 512): String {
    val encoded = java.net.URLEncoder.encode(trim(), Charsets.UTF_8.name())
    return "$WSRV_IMAGE_PROXY/?url=$encoded&w=$size&h=$size&output=png"
}

fun String?.toDiscordRpcAsset(svgSize: Int = 512): String? {
    val raw = this?.trim().orEmpty()
    if (raw.isEmpty()) return null

    if (raw.startsWith("mp:", ignoreCase = true)) {
        return "mp:" + raw.substringAfter(":")
    }

    val isSvg = (raw.startsWith("https://", ignoreCase = true) || raw.startsWith("http://", ignoreCase = true)) &&
        raw.substringBefore("?").substringBefore("#").endsWith(".svg", ignoreCase = true)

    val effectiveRaw = if (isSvg && !raw.contains("wsrv.nl", ignoreCase = true) && !raw.contains("weserv.nl", ignoreCase = true)) {
        raw.toWsrvPngUrl(size = svgSize)
    } else {
        raw
    }

    return when {
        effectiveRaw.startsWith("https://", ignoreCase = true) ->
            "mp:" + effectiveRaw.removePrefix("https://").removePrefix("HTTPS://")
        effectiveRaw.startsWith("http://", ignoreCase = true) ->
            "mp:" + effectiveRaw.removePrefix("http://").removePrefix("HTTP://")
        effectiveRaw.startsWith("attachments/") || effectiveRaw.startsWith("external/") ->
            "mp:$effectiveRaw"
        effectiveRaw.startsWith("app-assets/", ignoreCase = true) -> effectiveRaw
        else -> null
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

/**
 * Copies [uri] into the cache and, for images, pre-processes it for upload:
 * downscales to at most 1024px, pads to a 1:1 square (transparent letterbox — never crops),
 * and re-encodes losslessly as PNG. This keeps every bitmap upload path (Manual RPC,
 * App Detection RPC, Custom RPC, profile/widget images) full-picture and Discord-square safe,
 * and avoids uploads failing on oversized/odd-extension originals.
 */
fun Context.uriToFile(uri: Uri): File? {
    cleanupStaleTempImageFiles()
    val isImage = runCatching {
        contentResolver.getType(uri)?.startsWith("image/", ignoreCase = true) == true
    }.getOrDefault(false)
    val file = File(cacheDir, if (isImage) "temp_file.png" else getFileName(uri))
    return runCatching {
        val inputStream = contentResolver.openInputStream(uri) ?: return@runCatching null
        inputStream.use { input ->
            FileOutputStream(file).use { out ->
                input.copyTo(out)
            }
        }
        if (isImage) preprocessImageForUpload(file) ?: file else file
    }.getOrElse {
        file.delete()
        null
    }
}

/** Pads/scales [file] to a lossless 1024px square PNG, returning the new file. */
private fun Context.preprocessImageForUpload(file: File): File? {
    val bitmap = runCatching { file.inputStream().use { BitmapFactory.decodeStream(it) } }.getOrNull()
        ?: return null
    val square = bitmap.scaleToMaxDimension(IMAGE_UPLOAD_MAX_DIMENSION)
    val processed = File(cacheDir, "temp_file.png")
    val ok = runCatching {
        FileOutputStream(processed).use { out ->
            square.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }.getOrDefault(false)
    if (bitmap !== square) square.recycle()
    if (!ok) {
        processed.delete()
        return null
    }
    if (processed.canonicalPath != file.canonicalPath) file.delete()
    return processed
}

private const val IMAGE_UPLOAD_MAX_DIMENSION = 1024

private fun Context.cleanupStaleTempImageFiles() {
    val maxAgeMs = System.currentTimeMillis() - MAX_TEMP_FILE_AGE_MS
    cacheDir.listFiles()?.forEach { file ->
        if (file.name.startsWith("temp_file") && file.lastModified() < maxAgeMs) {
            file.delete()
        }
    }
}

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

/** Shares a file via ACTION_SEND through FileProvider. */
fun Context.shareFile(file: File?) {
    if (file == null || !file.exists()) return
    try {
        val uri = FileProvider.getUriForFile(this, "$packageName.provider", file)
        val intent = ShareCompat.IntentBuilder(this)
            .setType("text/plain")
            .setStream(uri)
            .intent
            .setAction(Intent.ACTION_SEND)
            .setDataAndType(uri, "text/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        this.startActivity(Intent.createChooser(intent, "Share File With"))
    } catch (_: Exception) {}
}