package com.himyjan.kizzy.enhanced.updater
import kotlinx.coroutines.CancellationException

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

@Serializable data class MaxArchiveAsset(val file: String, val url: String, val size: Long, val sha256: String)
@Serializable data class ApkAsset(val file: String, val url: String, val size: Long, val sha256: String, val maxArchive: MaxArchiveAsset? = null)

interface ArchiveExtractor {
    suspend fun extractApk(archiveFile: File, outputDir: File): File
}

class FullUpdateInstaller(private val context: Context, private val archiveExtractor: ArchiveExtractor? = null) {
    suspend fun downloadAndInstallFullUpdate(asset: ApkAsset): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val targetApkFile = File(updatesDir, asset.file)
            val maxArchive = asset.maxArchive
            val usedMaxArchive = if (maxArchive != null && archiveExtractor != null) {
                try {
                    val archiveFile = File(updatesDir, maxArchive.file)
                    downloadFile(maxArchive.url, archiveFile)
                    verifySha256(archiveFile, maxArchive.sha256)
                    val extractDir = File(updatesDir, "extracted_${System.currentTimeMillis()}").apply { mkdirs() }
                    val extractedApk = archiveExtractor.extractApk(archiveFile, extractDir)
                    verifySha256(extractedApk, asset.sha256)
                    extractedApk.copyTo(targetApkFile, overwrite = true)
                    archiveFile.delete()
                    extractDir.deleteRecursively()
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { false }
            } else false
            if (!usedMaxArchive) {
                downloadFile(asset.url, targetApkFile)
                verifySha256(targetApkFile, asset.sha256)
            }
            launchInstallIntent(targetApkFile)
            targetApkFile
        }
    }
    private fun downloadFile(urlString: String, destination: File) {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply { connectTimeout = 15_000; readTimeout = 30_000; requestMethod = "GET"; connect() }
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode} for $urlString")
            conn.inputStream.use { input -> FileOutputStream(destination).use { out -> input.copyTo(out, bufferSize = 64 * 1024) } }
        } finally { conn.disconnect() }
    }
    private fun verifySha256(file: File, expectedHex: String) {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buf = ByteArray(64 * 1024); while (true) { val r = input.read(buf); if (r <= 0) break; digest.update(buf, 0, r) } }
        val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
        require(actualHex.equals(expectedHex, ignoreCase = true)) { "SHA-256 mismatch for ${file.name}" }
    }
    private fun launchInstallIntent(apkFile: File) {
        val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        val intent = Intent(Intent.ACTION_VIEW).apply { setDataAndType(uri, "application/vnd.android.package-archive"); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK) }
        context.startActivity(intent)
    }
}