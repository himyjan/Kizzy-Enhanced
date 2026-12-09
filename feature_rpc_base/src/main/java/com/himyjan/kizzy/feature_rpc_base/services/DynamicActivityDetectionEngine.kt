package com.himyjan.kizzy.feature_rpc_base.services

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
 * Dynamically identifies AI/LLM applications and games from installed package metadata
 * without maintaining hardcoded package lists. Thread-safe across background polling threads.
 */
class DynamicActivityDetectionEngine @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    private val packageManager: PackageManager = context.packageManager

    // ConcurrentHashMap prevents ConcurrentModificationException when background detection
    // coroutines read/evict app labels concurrently.
    private val labelCache = ConcurrentHashMap<String, String>()

    private val aiSemanticKeywords = listOf(
        "ai", "gpt", "chat", "bot", "gemini", "claude", "llm", "copilot",
        "perplexity", "deepseek", "llama", "ollama", "assistant", "intelligence",
        "openai", "x.ai", "bard",
    )

    private fun getCachedLabel(packageName: String, appInfo: ApplicationInfo): String {
        return labelCache[packageName] ?: run {
            val label = packageManager.getApplicationLabel(appInfo).toString()
            labelCache[packageName] = label
            label
        }
    }

    fun identifyAiApp(packageName: String): DetectedAiApp? {
        if (packageName.isBlank()) return null
        return try {
            val appInfo = packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
            val appLabel = getCachedLabel(packageName, appInfo)
            val isSemanticMatch = aiSemanticKeywords.any { keyword ->
                appLabel.contains(keyword, ignoreCase = true)
            }

            if (isSemanticMatch) {
                DetectedAiApp(
                    displayName = appLabel,
                    packageName = packageName,
                    iconUrl = "https://faviconkit.com/$packageName/144",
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

    fun getActiveAssistantPackage(): String? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val roleManager = context.getSystemService(Context.ROLE_SERVICE) as? RoleManager
                if (roleManager?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true) {
                    Settings.Secure.getString(context.contentResolver, "assistant")
                        ?.split("/")
                        ?.firstOrNull()
                        ?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            } else {
                @Suppress("DEPRECATION")
                Settings.Secure.getString(context.contentResolver, "assistant")
                    ?.split("/")
                    ?.firstOrNull()
                    ?.takeIf { it.isNotBlank() }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun isAiAssistantActive(): Boolean {
        val assistantPkg = getActiveAssistantPackage() ?: return false
        return identifyAiApp(assistantPkg) != null
    }

    fun identifyGame(packageName: String): DetectedGameApp? {
        if (packageName.isBlank()) return null
        return try {
            val appInfo = packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
            val appLabel = getCachedLabel(packageName, appInfo)

            val isGameCategory = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appInfo.category == ApplicationInfo.CATEGORY_GAME
            } else {
                false
            }

            @Suppress("DEPRECATION")
            val isGameFlag = (appInfo.flags and ApplicationInfo.FLAG_IS_GAME) != 0

            if (isGameCategory || isGameFlag) {
                DetectedGameApp(
                    displayName = appLabel,
                    packageName = packageName,
                    iconUrl = "https://faviconkit.com/$packageName/144",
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