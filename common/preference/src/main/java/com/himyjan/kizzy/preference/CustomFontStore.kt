package com.himyjan.kizzy.preference

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.Typeface as ComposeTypeface
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Imports, validates and loads user-picked `.ttf`/`.otf` fonts.
 *
 * OpenDocument / GetContent URIs are temporary, so the bytes are copied into
 * `filesDir/fonts` on IO and only the durable path is persisted. Every typeface
 * creation is guarded so a corrupt or unsupported font can never crash startup.
 */
object CustomFontStore {

    private const val FONTS_DIR_NAME = "fonts"
    private const val MAX_FONT_BYTES = 25L * 1024L * 1024L

    /** Copies, validates and returns the durable path, or null for an invalid font. */
    suspend fun importFont(context: Context, sourceUri: Uri): String? = withContext(Dispatchers.IO) {
        var tempFile: File? = null
        try {
            val fontsDir = File(context.filesDir, FONTS_DIR_NAME)
            if (!fontsDir.exists() && !fontsDir.mkdirs()) return@withContext null

            val extension = resolveFontExtension(context, sourceUri) ?: return@withContext null
            val candidate = File(fontsDir, "custom_font_${System.currentTimeMillis()}.$extension")
            tempFile = candidate

            context.contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(candidate).use { output -> input.copyTo(output) }
            } ?: return@withContext null

            if (!candidate.exists() || candidate.length() <= 0L || candidate.length() > MAX_FONT_BYTES) {
                candidate.delete()
                tempFile = null
                return@withContext null
            }

            // Parse before accepting — a truncated font must not be persisted.
            if (createPlatformTypeface(candidate) == null) {
                candidate.delete()
                tempFile = null
                return@withContext null
            }

            // Keep only the active custom font file.
            fontsDir.listFiles()?.forEach { existing ->
                if (existing.absolutePath != candidate.absolutePath && isOwnedByFontDir(fontsDir, existing)) {
                    runCatching { existing.delete() }.getOrDefault(false)
                }
            }
            tempFile = null
            candidate.absolutePath
        } catch (_: Exception) {
            tempFile?.let { runCatching { it.delete() }.getOrDefault(false) }
            null
        }
    }

    /** Deletes a font file only if it lives under our own fonts directory. */
    suspend fun deleteFont(context: Context, path: String?) = withContext(Dispatchers.IO) {
        if (path.isNullOrBlank()) return@withContext
        val fontsDir = File(context.filesDir, FONTS_DIR_NAME)
        val file = File(path)
        if (isOwnedByFontDir(fontsDir, file)) {
            runCatching { file.delete() }.getOrDefault(false)
        }
    }

    /**
     * Builds a Compose FontFamily from a local path. Must be called off the main
     * thread: it touches the file system and asks the platform to parse the font.
     */
    fun loadComposeFontFamily(path: String?): FontFamily? {
        if (path.isNullOrBlank()) return null
        val file = File(path)
        if (!file.exists() || !file.isFile || file.length() <= 0L) return null
        return runCatching {
            val typeface = createPlatformTypeface(file) ?: return@runCatching null
            // Compose 1.14 wraps a platform Typeface as a Normal/Normal Font; other
            // weights/styles are synthesized from it by the text system.
            FontFamily(ComposeTypeface(typeface))
        }.getOrNull()
    }

    private fun createPlatformTypeface(file: File): Typeface? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Typeface.Builder(file).build()
        } else {
            @Suppress("DEPRECATION")
            Typeface.createFromFile(file)
        }
    }.getOrNull()

    private fun resolveFontExtension(context: Context, uri: Uri): String? {
        val mime = context.contentResolver.getType(uri).orEmpty().lowercase(Locale.ROOT)
        val name = uri.lastPathSegment.orEmpty().lowercase(Locale.ROOT)
        return when {
            name.endsWith(".otf") || mime.contains("opentype") || mime.contains("otf") -> "otf"
            name.endsWith(".ttf") || mime.contains("truetype") || mime.contains("ttf") ||
                mime.contains("font") || mime.contains("octet-stream") -> "ttf"
            else -> null
        }
    }

    private fun isOwnedByFontDir(fontsDir: File, file: File): Boolean = runCatching {
        file.canonicalPath.startsWith(fontsDir.canonicalPath + File.separator)
    }.getOrDefault(false)
}
