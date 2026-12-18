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
     * Returns **all** enabled [WidgetConfig] entries matching [trigger] (e.g., "media", "manual", "custom").
     *
     * A single Discord account can link multiple widget apps (one per Developer Portal application).
     * Returning a list lets Kizzy-Enhanced update every configured widget when a trigger fires
     * (e.g., a track change updates the Music widget AND the Custom Stats widget simultaneously).
     *
     * Each widget config has its own Bot Token and App ID, so each gets its own independent
     * Discord REST rate-limit bucket via [WidgetUpdater].
     *
     * Results are ordered by [WidgetConfig.order] (drag-and-drop position), then by name.
     *
     * @return List of enabled widget configs matching [trigger], possibly empty.
     */
    fun getWidgetConfigsForTrigger(
        context: android.content.Context,
        trigger: String,
    ): List<WidgetConfig> {
        return loadWidgetConfigs(context)
            .filter { it.trigger == trigger && it.enabled && !it.autoPausedFor403 }
            .sortedWith(compareBy({ it.order }, { it.name }))
    }

    /**
     * Returns the first enabled [WidgetConfig] matching [trigger], or `null` if none.
     *
     * Kept for backward compatibility with single-widget setups. Prefer
     * [getWidgetConfigsForTrigger] when you want to update multiple widgets at once.
     *
     * @deprecated Use [getWidgetConfigsForTrigger] instead.
     */
    @Deprecated(
        message = "Use getWidgetConfigsForTrigger for multi-bot fan-out.",
        replaceWith = ReplaceWith("getWidgetConfigsForTrigger(context, trigger).firstOrNull()"),
    )
    fun getWidgetConfigForTrigger(
        context: android.content.Context,
        trigger: String,
    ): WidgetConfig? {
        return getWidgetConfigsForTrigger(context, trigger).firstOrNull()
    }

    /**
     * Enables or disables a specific widget config identified by ([appId], [providerIssuedUserId]).
     *
     * Used by [WidgetUpdater] to auto-pause a widget after repeated 403 failures, preventing a
     * single bad token from burning Discord's IP-wide invalid-request budget.
     *
     * Keying the match by (appId, providerIssuedUserId) — not appId alone — prevents two linked
     * identities under the same app from accidentally toggling together.
     *
     * @param context Android Context.
     * @param appId Discord Application ID.
     * @param providerIssuedUserId The provider-issued user ID / identity_id.
     * @param enabled Whether this widget config is active for automatic updates.
     * @throws IllegalStateException if encryption is unavailable (refuses to store secrets unencrypted).
     */
    fun setWidgetEnabled(
        context: android.content.Context,
        appId: String,
        providerIssuedUserId: String,
        enabled: Boolean,
    ) {
        val updated = loadWidgetConfigs(context).map { config ->
            if (config.appId == appId && config.providerIssuedUserId == providerIssuedUserId) {
                config.copy(enabled = enabled)
            } else {
                config
            }
        }
        saveWidgetConfigs(context, updated)
    }

    /**
     * Reorders widget configs by their new positions for drag-and-drop reordering.
     *
     * Assigns sequential [WidgetConfig.order] values (0, 1, 2, …) based on the order of
     * [configs] in the list, so the UI can drag items and persist the new sequence.
     *
     * @param contexts Android Context.
     * @param orderedConfigs Widget configs in their new display order.
     * @throws IllegalStateException if encryption is unavailable.
     */
    fun reorderWidgetConfigs(
        context: android.content.Context,
        orderedConfigs: List<WidgetConfig>,
    ) {
        val reordered = orderedConfigs.withIndex().map { (index, config) ->
            config.copy(order = index)
        }
        saveWidgetConfigs(context, reordered)
    }

    /**
     * Returns all stored widget configs ordered by [WidgetConfig.order] (drag-and-drop position),
     * regardless of whether they are enabled or disabled.
     *
     * Use this to populate a reorderable settings list where disabled items remain visible
     * but are not updated automatically.
     */
    fun getAllWidgetConfigsOrdered(
        context: android.content.Context,
    ): List<WidgetConfig> {
        return loadWidgetConfigs(context)
            .sortedWith(compareBy({ it.order }, { it.name }))
    }

    /**
     * Sets the auto-paused-for-403 flag on a specific widget config.
     *
     * When [autoPaused] is true, also sets [enabled] = false so the widget stops
     * receiving updates. When [autoPaused] is false (manual re-enable), clears the
     * auto-pause flag and sets [enabled] = true.
     *
     * Keying by (appId, providerIssuedUserId) prevents toggling two linked identities
     * under the same app together.
     *
     * @param context Android Context.
     * @param appId Discord Application ID.
     * @param providerIssuedUserId The provider-issued user ID / identity_id.
     * @param autoPaused Whether to auto-pause (true) or manually re-enable (false).
     * @throws IllegalStateException if encryption is unavailable.
     */
    fun setWidgetAutoPausedFor403(
        context: android.content.Context,
        appId: String,
        providerIssuedUserId: String,
        autoPaused: Boolean,
    ) {
        val updated = loadWidgetConfigs(context).map { config ->
            if (config.appId == appId && config.providerIssuedUserId == providerIssuedUserId) {
                config.copy(
                    enabled = if (autoPaused) false else true,
                    autoPausedFor403 = autoPaused,
                )
            } else {
                config
            }
        }
        saveWidgetConfigs(context, updated)
    }

    /** Clears all widget configs from storage (e.g., on logout). */
    suspend fun clearWidgetConfigs() {
        Prefs.remove(Prefs.WIDGET_CONFIGS)
    }
}
