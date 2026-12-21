package com.himyjan.kizzy.preference

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import kotlin.text.Charsets.UTF_8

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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Reactive view of the encrypted widget configs. Emits a fresh decrypted snapshot
     * whenever [Prefs.WIDGET_CONFIGS] changes (writes update Prefs in-memory state first,
     * so this is immediate and survives process death via the DataStore read).
     *
     * Bot tokens live only inside the returned in-memory objects; they are never exposed
     * as plain Prefs values or logged.
     */
    fun observeConfigs(context: Context): StateFlow<List<WidgetConfig>> =
        Prefs.prefsState
            .map { state ->
                if (state.containsKey(Prefs.WIDGET_CONFIGS)) {
                    loadWidgetConfigs(context)
                } else {
                    emptyList()
                }
            }
            .stateIn(
                scope = scope,
                started = SharingStarted.Eagerly,
                initialValue = loadWidgetConfigs(context),
            )

    /** Global master switch for all bot/widget PATCH updates. */
    fun globalEnabledFlow(): StateFlow<Boolean> =
        Prefs.prefsState
            .map { state -> state[Prefs.ENABLE_PROFILE_WIDGETS] as? Boolean ?: false }
            .stateIn(
                scope = scope,
                started = SharingStarted.Eagerly,
                initialValue = Prefs[Prefs.ENABLE_PROFILE_WIDGETS, false],
            )

    fun isGlobalEnabled(): Boolean = Prefs[Prefs.ENABLE_PROFILE_WIDGETS, false]

    /** Turns every widget update on/off at once (short-circuits before any network call). */
    fun setGlobalEnabled(enabled: Boolean) {
        Prefs[Prefs.ENABLE_PROFILE_WIDGETS] = enabled
    }

    /** Stable alias used as the logical key for one widget's encrypted token entry. */
    fun tokenAlias(widgetId: String): String = "widget_bot_token_$widgetId"

    /**
     * Inserts or updates one widget config, keyed by [WidgetConfig.widgetId].
     *
     * A blank [plainToken] keeps the previously stored (encrypted) token, so editing a
     * config never has to round-trip the secret through the UI. New configs require a
     * non-blank token — we refuse to persist a widget that cannot authenticate.
     *
     * @return The saved config with [WidgetConfig.botToken] blanked for UI safety.
     */
    fun upsertConfig(
        context: Context,
        config: WidgetConfig,
        plainToken: String? = null,
    ): WidgetConfig {
        val all = loadWidgetConfigs(context)
        val resolvedId = config.widgetId.ifBlank { UUID.randomUUID().toString() }
        val existing = all.firstOrNull { it.widgetId == resolvedId }
        val resolvedToken = when {
            !plainToken.isNullOrBlank() -> plainToken.trim()
            existing != null -> existing.botToken
            else -> config.botToken
        }
        require(resolvedToken.isNotBlank()) { "A bot token is required for a new widget config" }

        val saved = config.copy(
            widgetId = resolvedId,
            botToken = resolvedToken,
            botTokenAlias = tokenAlias(resolvedId),
            createdAt = existing?.createdAt ?: config.createdAt.takeIf { it != 0L }
                ?: System.currentTimeMillis(),
            order = existing?.order ?: all.maxOfOrNull { it.order }?.plus(1) ?: 0,
        )

        val updated = all.filterNot { it.widgetId == saved.widgetId } + saved
        saveWidgetConfigs(context, updated)
        return saved.copy(botToken = "")
    }

    /** Updates non-secret metadata while preserving token, alias and createdAt. */
    fun updateConfig(context: Context, config: WidgetConfig) {
        val updated = loadWidgetConfigs(context).map { existing ->
            if (existing.widgetId == config.widgetId) {
                config.copy(
                    botToken = existing.botToken,
                    botTokenAlias = existing.botTokenAlias.ifBlank { tokenAlias(existing.widgetId) },
                    createdAt = existing.createdAt,
                )
            } else {
                existing
            }
        }
        saveWidgetConfigs(context, updated)
    }

    /** Overwrites only this widget's encrypted token; leaves sibling widgets untouched. */
    fun rotateToken(context: Context, widgetId: String, newPlainToken: String) {
        require(newPlainToken.isNotBlank()) { "Bot token cannot be blank" }
        val updated = loadWidgetConfigs(context).map { config ->
            if (config.widgetId == widgetId) {
                config.copy(
                    botToken = newPlainToken.trim(),
                    botTokenAlias = tokenAlias(widgetId),
                    autoPausedFor403 = false,
                )
            } else {
                config
            }
        }
        saveWidgetConfigs(context, updated)
    }

    /** Destroys this widget's Tink keyset and ciphertext before the config is removed. */
    fun deleteToken(context: Context, widgetId: String) {
        WidgetTokenStore.delete(context, widgetId)
        val updated = loadWidgetConfigs(context).map { config ->
            if (config.widgetId == widgetId) {
                config.copy(botToken = "", botTokenAlias = "")
            } else {
                config
            }
        }
        saveWidgetConfigs(context, updated)
    }

    /** Stores the provider-issued identity id (identity_id) obtained via OAuth2 linkage. */
    fun updateIdentity(context: Context, widgetId: String, providerIssuedUserId: String) {
        val updated = loadWidgetConfigs(context).map { config ->
            if (config.widgetId == widgetId) {
                config.copy(providerIssuedUserId = providerIssuedUserId, autoPausedFor403 = false)
            } else {
                config
            }
        }
        saveWidgetConfigs(context, updated)
    }

    /** Deletes one widget and re-compacts the sort order of the survivors. */
    fun deleteConfig(context: Context, widgetId: String) {
        deleteToken(context, widgetId)
        val survivors = loadWidgetConfigs(context)
            .filterNot { it.widgetId == widgetId }
            .sortedWith(compareBy({ it.order }, { it.name }))
            .mapIndexed { index, config -> config.copy(order = index) }
        saveWidgetConfigs(context, survivors)
    }

    /** Deletes every config for an application id (convenience used by the editor). */
    fun deleteConfigsForApp(context: Context, appId: String) {
        loadWidgetConfigs(context)
            .filter { it.appId == appId }
            .forEach { deleteConfig(context, it.widgetId) }
    }

    /** Enables/disables one widget by stable id. */
    fun setEnabled(context: Context, widgetId: String, enabled: Boolean) {
        val updated = loadWidgetConfigs(context).map { config ->
            if (config.widgetId == widgetId) {
                config.copy(enabled = enabled, autoPausedFor403 = false)
            } else {
                config
            }
        }
        saveWidgetConfigs(context, updated)
    }

    /**
     * Persists a new display order and normalizes [WidgetConfig.order] to 0..n-1.
     * No network call is made — reordering only changes local routing priority.
     */
    fun updateOrder(context: Context, orderedConfigs: List<WidgetConfig>) {
        val normalized = orderedConfigs.mapIndexed { index, config -> config.copy(order = index) }
        saveWidgetConfigs(context, normalized)
    }

    /**
     * Saves a list of [WidgetConfig] entries.
     *
     * Each bot token is encrypted into its **own** Android Keystore-backed Tink keyset
     * via [WidgetTokenStore]; the config blob itself never contains a token. The blob
     * is additionally AEAD-encrypted as defense in depth.
     *
     * @throws IllegalStateException if encryption is unavailable (refuses to store
     *   bot tokens unencrypted).
     */
    fun saveWidgetConfigs(context: android.content.Context, configs: List<WidgetConfig>) {
        configs.forEach { config ->
            if (config.botToken.isNotBlank()) {
                val id = config.widgetId.ifBlank { config.appId + ":" + config.userId }
                checkNotNull(WidgetTokenStore.put(context, id, config.botToken)) {
                    "Keystore/Tink encryption unavailable; refusing to store widget bot token unencrypted"
                }
            }
        }
        // Strip secrets before serializing: no plaintext token can ever reach Prefs.
        val serialized = json.encodeToString(configs.map { it.copy(botToken = "") })
        val encrypted = SecurePrefs.encrypt(context, serialized)
        if (encrypted == null) {
            throw IllegalStateException(
                "Keystore/Tink encryption unavailable; refusing to store widget config unencrypted",
            )
        }
        Prefs[Prefs.WIDGET_CONFIGS] = encrypted
    }

    /**
     * Loads all stored [WidgetConfig] entries with tokens rehydrated from their
     * per-widget keysets. Tokens exist only as plaintext in the returned in-memory
     * objects; callers must use them immediately and never log them.
     */
    fun loadWidgetConfigs(context: android.content.Context): List<WidgetConfig> {
        val serialized = Prefs[Prefs.WIDGET_CONFIGS, ""]
        if (serialized.isBlank()) return emptyList()

        val decrypted = SecurePrefs.decryptToSecretBytes(context, serialized)
        val decryptedStr = decrypted?.use { String(it, UTF_8) }
        if (decryptedStr.isNullOrBlank()) return emptyList()

        return try {
            json.decodeFromString<List<WidgetConfig>>(decryptedStr).map { config ->
                val id = config.widgetId.ifBlank { config.appId + ":" + config.userId }
                val storedToken = WidgetTokenStore.get(context, id)
                if (storedToken != null) {
                    config.copy(botToken = storedToken)
                } else {
                    // Legacy config with the token still inside the encrypted blob:
                    // migrate it into this widget's own keyset and blank the blob field.
                    if (config.botToken.isNotBlank()) {
                        WidgetTokenStore.put(context, id, config.botToken)
                    }
                    config
                }
            }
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

    /** Clears all widget configs and their per-widget keysets (e.g., on logout). */
    suspend fun clearWidgetConfigs(context: Context? = null) {
        if (context != null) {
            loadWidgetConfigs(context).forEach { WidgetTokenStore.delete(context, it.widgetId) }
            getAllWidgetConfigsOrdered(context).forEach { WidgetTokenStore.delete(context, it.widgetId) }
        }
        Prefs.remove(Prefs.WIDGET_CONFIGS)
    }
}
