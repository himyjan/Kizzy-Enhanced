package com.my.kizzy.feature_rpc_base.services

import android.app.role.RoleManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import java.util.concurrent.ConcurrentHashMap

/**
 * Dynamically detects AI/LLM applications and games installed on the device.
 * Thread-safe for concurrent lookups across background detection coroutines.
 */
class DynamicActivityDetectionEngine @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val packageManager: PackageManager = context.packageManager
    private val labelCache = ConcurrentHashMap<String, String>()

    /**
     * Multi-character AI/LLM tokens matched cleanly against app labels.
     * Avoids bare 2-letter "ai" substring matches inside unrelated words like "mail" or "detail".
     */
    private val aiKeywords = listOf(
        "gpt", "chatgpt", "bot", "gemini", "claude", "llm", "copilot",
        "perplexity", "deepseek", "llama", "ollama", "assistant",
        "intelligence", "openai", "x.ai", "bard",
    )

    private val wordBoundaryRegex = Regex("""\b(ai|llm|gpt|bot)\b""")

    private fun getCachedLabel(packageName: String): String? {
        labelCache[packageName]?.let { return it }

        return try {
            val appInfo = packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
            val label = packageManager.getApplicationLabel(appInfo).toString()
            labelCache[packageName] = label
            label
        } catch (_: PackageManager.NameNotFoundException) {
            labelCache.remove(packageName)
            null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Identifies whether [packageName] corresponds to an AI/assistant app based on its label.
     */
    fun identifyAiApp(packageName: String): DetectedAiApp? {
        if (packageName.isBlank()) return null

        val label = getCachedLabel(packageName) ?: return null
        val lowerLabel = label.lowercase()

        val isKeywordMatch = aiKeywords.any { token -> lowerLabel.contains(token) } ||
                wordBoundaryRegex.containsMatchIn(lowerLabel)

        return if (isKeywordMatch) {
            DetectedAiApp(
                displayName = label,
                packageName = packageName,
                iconUrl = buildFaviconUrl(packageName),
            )
        } else {
            null
        }
    }

    /**
     * Returns the configured assistant package name if available on the device.
     */
    fun getActiveAssistantPackage(): String? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val roleManager = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager
                if (roleManager?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == false) {
                    return null
                }
            }
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ASSISTANT)
                ?.split("/")
                ?.firstOrNull()
                ?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    fun isAiAssistantActive(): Boolean {
        val assistantPkg = getActiveAssistantPackage() ?: return false
        return identifyAiApp(assistantPkg) != null
    }

    /**
     * Identifies whether [packageName] is declared as a game via [ApplicationInfo.category]
     * or legacy [ApplicationInfo.FLAG_IS_GAME].
     */
    fun identifyGame(packageName: String): DetectedGameApp? {
        if (packageName.isBlank()) return null

        return try {
            val appInfo = packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
            val label = getCachedLabel(packageName) ?: return null

            val isGameCategory = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    appInfo.category == ApplicationInfo.CATEGORY_GAME

            @Suppress("DEPRECATION")
            val isGameFlag = (appInfo.flags and ApplicationInfo.FLAG_IS_GAME) != 0

            if (isGameCategory || isGameFlag) {
                DetectedGameApp(
                    displayName = label,
                    packageName = packageName,
                    iconUrl = buildFaviconUrl(packageName),
                )
            } else {
                null
            }
        } catch (_: PackageManager.NameNotFoundException) {
            labelCache.remove(packageName)
            null
        } catch (_: Exception) {
            null
        }
    }

    fun isCurrentAppAGame(packageName: String): Boolean = identifyGame(packageName) != null

    private fun buildFaviconUrl(packageName: String): String =
        "https://faviconkit.com/$packageName/144"
}

data class DetectedAiApp(
    val displayName: String,
    val packageName: String,
    val iconUrl: String,
)

data class DetectedGameApp(
    val displayName: String,
    val packageName: String,
    val iconUrl: String,
)