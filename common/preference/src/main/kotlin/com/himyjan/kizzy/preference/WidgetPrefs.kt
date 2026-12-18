package com.himyjan.kizzy.preference

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Encrypted storage for [WidgetConfig] bot tokens.
 *
 * ## Security Requirements
 *
 * - Bot tokens are **sensitive credentials**. They must be encrypted at rest using
 *   Tink AEAD (AES-256-GCM) backed by Android Keystore via [SecurePrefs].
 *   Never store bot tokens as plain text.
 * - Bot tokens must be kept strictly isolated from Kizzy's personal user token
 *   (used for WebSocket/RPC). Never mix them in the same preference key or HTTP header.
 * - Never log, print, or transmit bot tokens in logcat/debug output.
 *
 * ## Backup / Transfer Exclusion
 *
 * The widget config must be excluded from cloud backup and device transfer (see
 * `data_extraction_rules.xml`) so secrets never leave the device.
 *
 * Note: WidgetConfig itself lives in this same module (:common:preference) to avoid
 * a circular Gradle dependency between :common:preference and :data.
 */
object WidgetPrefs {

    private const val PREF_KEY = "widget_configs"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /**
     * Saves a list of [WidgetConfig] entries. Bot tokens are encrypted before
     * persistence via [SecurePrefs.encrypt].
     *
     * @param configs List of widget configurations to persist.
     * @throws IllegalStateException if encryption is unavailable (refuses to store
     *   bot tokens unencrypted).
     */
    fun saveWidgetConfigs(context: android.content.Context, configs: List<WidgetConfig>) {
        val serialized = json.encodeToString(configs)
        val encrypted = SecurePrefs.encrypt(context, serialized)
        if (encrypted == null) {
            // Encryption unavailable — do NOT fall back to plaintext for secrets.
            throw IllegalStateException(
                "Keystore/Tink encryption unavailable; refusing to store widget bot token unencrypted",
            )
        }
        Prefs[Prefs.WIDGET_CONFIGS] = encrypted
    }

    /**
     * Loads all stored [WidgetConfig] entries. Bot tokens are decrypted and returned
     * as plaintext strings in memory — callers should use them immediately and avoid
     * retaining them longer than necessary.
     */
    fun loadWidgetConfigs(context: android.content.Context): List<WidgetConfig> {
        val serialized = Prefs[Prefs.WIDGET_CONFIGS, ""]
        if (serialized.isBlank()) return emptyList()

        val decrypted = SecurePrefs.decrypt(context, serialized)
        if (decrypted.isBlank()) return emptyList()

        return try {
            json.decodeFromString<List<WidgetConfig>>(decrypted)
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Returns the widget config matching [trigger] (e.g., "media", "manual", "custom"),
     * or `null` if none is configured for that trigger.
     */
    fun getWidgetConfigForTrigger(
        context: android.content.Context,
        trigger: String,
    ): WidgetConfig? {
        return loadWidgetConfigs(context)
            .firstOrNull { it.trigger == trigger && it.enabled }
    }

    /** Clears all widget configs from storage (e.g., on logout). */
    suspend fun clearWidgetConfigs() {
        Prefs.remove(Prefs.WIDGET_CONFIGS)
    }
}
