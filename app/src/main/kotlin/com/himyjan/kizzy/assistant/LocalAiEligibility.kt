/*
 *
 * ******************************************************************
 * *  *  * LocalAiEligibility.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.himyjan.kizzy.assistant.storage.ModelStoragePaths
import java.io.File
import java.text.DecimalFormat

/**
 * Result of a local-AI capability check for Kizzy Enhanced's optional Gemma 4 E2B voice agent.
 *
 * @param isSupported whether the device meets all minimum requirements to run the local model
 * @param supportsGpuHint whether an OpenCL-capable GPU appears present (hint only; init may still fall back to CPU)
 * @param supportsAppFunctions whether the OS level supports Android AppFunctions (Android 16 / API 36+)
 * @param disableReason human-readable reason why local AI is disabled, or null when supported
 */
data class LocalAiEligibility(
    val isSupported: Boolean,
    val supportsGpuHint: Boolean,
    val supportsAppFunctions: Boolean,
    val disableReason: String? = null,
)

/**
 * Checks device hardware and OS capabilities at runtime before offering the ~2.58 GB
 * Gemma 4 E2B model download or activating local/system AI features.
 *
 * Call this from Kizzy Enhanced's settings screen to decide whether to show
 * "Enable Gemma 4 E2B Voice Agent", show a "Low RAM / Storage" warning, or fall back
 * to standard Android SpeechRecognizer.
 *
 * @param context Android [Context] for memory, storage, and package queries
 */
fun checkLocalAiEligibility(context: Context): LocalAiEligibility {
    val is64Bit = Build.SUPPORTED_64_BIT_ABIS.any { it == "arm64-v8a" }
    if (!is64Bit) {
        return LocalAiEligibility(
            isSupported = false,
            supportsGpuHint = false,
            supportsAppFunctions = Build.VERSION.SDK_INT >= 36,
            disableReason = "Requires a 64-bit (arm64-v8a) device.",
        )
    }

    val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    val memInfo = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
    // Android reports ~5.3–5.8 GB usable totalMem on 6 GB physical RAM phones
    val hasEnoughTotalRam = memInfo.totalMem >= 5_000_000_000L
    if (!hasEnoughTotalRam || memInfo.lowMemory) {
        return LocalAiEligibility(
            isSupported = false,
            supportsGpuHint = false,
            supportsAppFunctions = Build.VERSION.SDK_INT >= 36,
            disableReason = "Requires at least 6 GB of device RAM.",
        )
    }

    val targetDir = ModelStoragePaths.modelsDirectory(context) // Match actual E2B/E4B/24B storage.
    val statFs = android.os.StatFs(targetDir.absolutePath)
    // Look inside litertlm_models/ (not filesDir root) and recognize either E2B or E4B.
    val modelFileExists = ModelStoragePaths.hasAnyInstalledModel(context)
    val requiredBytes = if (modelFileExists) 500_000_000L else 3_500_000_000L
    if (statFs.availableBytes < requiredBytes) {
        return LocalAiEligibility(
            isSupported = false,
            supportsGpuHint = false,
            supportsAppFunctions = Build.VERSION.SDK_INT >= 36,
            disableReason = if (modelFileExists) {
                "Requires at least 500 MB of free storage for the installed model."
            } else {
                "Requires at least 3.5 GB of free storage to download a model."
            },
        )
    }

    val hasOpenCl = listOf(
        "/system/vendor/lib64/libOpenCL.so",
        "/vendor/lib64/libOpenCL.so",
        "/system/lib64/libOpenCL.so",
    ).any { File(it).exists() }

    return LocalAiEligibility(
        isSupported = true,
        supportsGpuHint = hasOpenCl,
        supportsAppFunctions = Build.VERSION.SDK_INT >= 36,
    )
}

/**
 * Formats a byte count into a human-readable string (e.g. "3.5 GB").
 */
fun formatBytes(bytes: Long): String {
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var size = bytes.toDouble()
    var unitIndex = 0
    while (size >= 1024.0 && unitIndex < units.size - 1) {
        size /= 1024.0
        unitIndex++
    }
    val fmt = DecimalFormat("#.##")
    return "${fmt.format(size)} ${units[unitIndex]}"
}
