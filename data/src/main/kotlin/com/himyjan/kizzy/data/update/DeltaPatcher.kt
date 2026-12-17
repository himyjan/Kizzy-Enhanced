/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * DeltaPatcher.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.data.update

import android.content.Context
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Applies binary `.hdiff` delta patches using the `hpatchz` executable.
 *
 * Packaged per-ABI `hpatchz` executables are extracted from assets at install
 * time and cached in the app's code cache directory. The patcher never attempts
 * to execute shared-object (`.so`) files — only the actual `hpatchz` binary.
 */
class DeltaPatcher @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    companion object {
        /** Asset root for packaged hpatchz binaries (one per supported ABI). */
        const val HPATCHZ_ASSET_ROOT = "hpatchz"

        /** Cache directory where extracted hpatchz binaries live. */
        const val HPATCHZ_CACHE_NAME = "hpatchz"
    }

    /**
     * Applies [patchFile] to [oldApkFile], writing the result to [outputApkFile].
     *
     * @throws IOException if the `hpatchz` binary is missing, exits non-zero, or
     *                     fails to produce a non-empty output APK.
     */
    fun applyPatch(oldApkFile: File, patchFile: File, outputApkFile: File) {
        require(oldApkFile.exists() && oldApkFile.canRead()) {
            "Installed APK is unreadable: ${oldApkFile.absolutePath}"
        }
        require(patchFile.exists() && patchFile.canRead()) {
            "Delta patch file is unreadable: ${patchFile.absolutePath}"
        }

        outputApkFile.parentFile?.mkdirs()
        outputApkFile.delete()

        val binary = resolveHpatchzBinary()
            ?: throw IOException("hpatchz binary not found for device ABI: ${Build.SUPPORTED_ABIS.joinToString()}")

        // hpatchz signature: hpatchz <oldPath> <diffFile> <outNewPath>
        val process = ProcessBuilder(
            binary.absolutePath,
            oldApkFile.absolutePath,
            patchFile.absolutePath,
            outputApkFile.absolutePath,
        )
            .redirectErrorStream(true)
            .start()

        val output = process.inputStream.bufferedReader().use { it.readText() }
        val exitCode = process.waitFor()

        if (exitCode != 0 || !outputApkFile.exists() || outputApkFile.length() <= 0L) {
            outputApkFile.delete()
            throw IOException("hpatchz failed (exitCode=$exitCode): ${output.trim()}")
        }
    }

    /**
     * Resolves an executable `hpatchz` binary for the device's primary ABI.
     *
     * Resolution order:
     *   1. Previously extracted binary in `codeCacheDir/hpatchz/hpatchz`.
     *   2. Extract `hpatchz/<abi>/hpatchz` from assets into the code cache directory.
     *
     * Returns `null` when no binary is available for any supported ABI — callers
     * should fall back to a full-APK download.
     */
    private fun resolveHpatchzBinary(): File? {
        val binDir = File(context.codeCacheDir, HPATCHZ_CACHE_NAME).apply { mkdirs() }
        val extracted = File(binDir, HPATCHZ_CACHE_NAME)
        if (extracted.exists() && extracted.canExecute()) {
            return extracted
        }

        val abis = Build.SUPPORTED_ABIS.orEmpty().toList()
        for (abi in abis) {
            val assetPath = "$HPATCHZ_ASSET_ROOT/$abi/$HPATCHZ_CACHE_NAME"
            val copied = runCatching {
                context.assets.open(assetPath).use { input ->
                    FileOutputStream(extracted).use { output ->
                        input.copyTo(output)
                    }
                }
                extracted.setExecutable(true, false)
            }.getOrDefault(false)

            if (copied && extracted.canExecute()) {
                return extracted
            }
        }

        return null
    }
}
