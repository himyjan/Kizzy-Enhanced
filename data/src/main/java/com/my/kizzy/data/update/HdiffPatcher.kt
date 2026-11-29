/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * HdiffPatcher.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.my.kizzy.data.update

import android.content.Context
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Executes `hpatchz` binary delta patching on Android.
 *
 * Supports either:
 * - An extracted/bundled `hpatchz` CLI binary in cache/native libs, or
 * - A JNI bridge if you compile `libhdiffpatch` via CMake/NDK.
 */
class HdiffPatcher @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    /**
     * Applies [patchFile] to [oldApkFile] to produce [outputApkFile].
     *
     * @throws IOException if `hpatchz` is unavailable, exits non-zero, or fails to produce [outputApkFile].
     */
    fun applyPatch(oldApkFile: File, patchFile: File, outputApkFile: File) {
        if (!oldApkFile.exists() || !oldApkFile.canRead()) {
            throw IOException("Installed APK is unreadable: ${oldApkFile.absolutePath}")
        }
        if (!patchFile.exists() || !patchFile.canRead()) {
            throw IOException("Delta patch file is unreadable: ${patchFile.absolutePath}")
        }

        outputApkFile.parentFile?.mkdirs()
        if (outputApkFile.exists()) {
            outputApkFile.delete()
        }

        val binary = resolveHpatchzBinary()
            ?: throw IOException("hpatchz binary not found for device ABI")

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
     * Looks for an ABI-specific `hpatchz` binary in `nativeLibraryDir` first, then extracts
     * `hpatchz/<abi>/hpatchz` from assets into `cacheDir/bin/hpatchz` if packaged as an asset.
     */
    private fun resolveHpatchzBinary(): File? {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        if (!nativeLibDir.isNullOrBlank()) {
            val libCandidate = File(nativeLibDir, "libhpatchz.so")
            if (libCandidate.exists() && libCandidate.canExecute()) {
                return libCandidate
            }
        }

        val binDir = File(context.cacheDir, "bin").apply { mkdirs() }
        val extracted = File(binDir, "hpatchz")
        if (extracted.exists() && extracted.canExecute()) {
            return extracted
        }

        val abis = Build.SUPPORTED_ABIS.orEmpty()
        for (abi in abis) {
            val assetPath = "hpatchz/$abi/hpatchz"
            val copied = runCatching {
                context.assets.open(assetPath).use { input ->
                    FileOutputStream(extracted).use { output ->
                        input.copyTo(output)
                    }
                }
                extracted.setExecutable(true, true)
            }.getOrDefault(false)

            if (copied && extracted.canExecute()) {
                return extracted
            }
        }

        return null
    }
}