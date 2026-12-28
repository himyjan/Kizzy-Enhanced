/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * Prefs.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.preference

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import kotlin.text.Charsets.UTF_8
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesFileSerializer
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.datastore.tink.AeadSerializer
import com.himyjan.kizzy.domain.model.release.Release
import com.himyjan.kizzy.domain.model.user.User
import kotlin.math.abs
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private typealias PrefsMap = Map<String, Any?>
private typealias ActivityTypeMap = Map<String, Int>

/**
 * Synchronous in-memory mirror backed by Jetpack DataStore and [SecurePrefs] for sensitive keys.
 *
 * Updates [_prefsState] immediately so synchronous UI and service reads stay non-blocking,
 * while persisting mutations asynchronously on [prefsScope]. Callers performing startup/auth
 * checks should await [awaitInitialized] so persisted credentials are loaded first.
 */
object Prefs {

    private const val TAG = "Prefs"

    /**
     * Explicit, inspectable record that credential encryption is degraded.
     *
     * Best practice: never silently downgrade secrets to plaintext. We keep the raw
     * account-token path usable (per product requirement) but surface the degradation
     * here and in logcat so UI/diagnostics can warn the user instead of assuming safety.
     */
    @Volatile
    var credentialsStoredUnencrypted: Boolean = false
        private set

    private val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val toggleLock = Any()

    @PublishedApi
    internal val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Volatile
    private var dataStore: DataStore<Preferences>? = null

    @Volatile
    private var appContext: Context? = null

    @PublishedApi
    internal val _prefsState = MutableStateFlow<PrefsMap>(emptyMap())

    /** Observable snapshot of all in-memory preferences. */
    val prefsState: StateFlow<PrefsMap> = _prefsState.asStateFlow()

    /** Reactive voice-to-RPC enabled flag; defaults to false until opted in. */
    val voiceRpcEnabledFlow: StateFlow<Boolean> =
        _prefsState.map { state ->
            state[VOICE_RPC_ENABLED] as? Boolean ?: false
        }.stateIn(
            scope = prefsScope,
            started = kotlinx.coroutines.flow.SharingStarted.Eagerly,
            initialValue = false,
        )

    private val _initialized = CompletableDeferred<Unit>()

    /** Completion signal for initial preference loading from DataStore. */
    val initialized: Deferred<Unit> get() = _initialized

    /** Suspends until the initial disk read has completed. */
    suspend fun awaitInitialized() = _initialized.await()

    // Sensitive credentials and OAuth configurations are encrypted at rest via SecurePrefs
    // (Tink AEAD with Android Keystore, using AeadConfig2026.get() for deterministic
    // primitive resolution).
    private val SENSITIVE_KEYS = setOf(
        TOKEN,
        GATEWAY_USER_TOKEN,
        DISCORD_OAUTH2_ACCESS_TOKEN,
        DISCORD_OAUTH2_ACCESS_TOKEN_2,
        DISCORD_OAUTH2_ACCESS_TOKEN_3,
        DISCORD_OAUTH2_REFRESH_TOKEN,
        OAUTH2_APPS,
        LASTFM_API_KEY,
        LASTFM_SECRET,
        LASTFM_USERNAME,
        LASTFM_PASSWORD,
        LASTFM_SESSION_KEY,
        LIBREFM_API_KEY,
        LIBREFM_SECRET,
        LIBREFM_USERNAME,
        LIBREFM_PASSWORD,
        LIBREFM_SESSION_KEY,
        LISTENBRAINZ_USER_TOKEN,
        TEALFM_HANDLE,
        TEALFM_DID,
        TEALFM_PDS_URL,
        TEALFM_SESSION_TOKEN,
        TEALFM_REFRESH_TOKEN,
        KOITO_BASE_URL,
        KOITO_API_KEY,
        ROCKSKY_HANDLE,
        ROCKSKY_DID,
        ROCKSKY_PDS_URL,
        ROCKSKY_SESSION_TOKEN,
        ROCKSKY_REFRESH_TOKEN,
        MALOJA_BASE_URL,
        MALOJA_API_KEY,
        PLEROMA_BASE_URL,
        PLEROMA_OAUTH_TOKEN,
        WIDGET_CONFIGS,
    )

    /**
     * Encrypts sensitive values before writing to DataStore; falls back to the raw value
     * if [SecurePrefs.encrypt] returns null so non-null DataStore writes still succeed.
     */
    private fun encodeForStorage(key: String, value: String): String {
        if (key !in SENSITIVE_KEYS) return value
        val ctx = appContext ?: return value
        val encrypted = SecurePrefs.encrypt(ctx, value)
        if (encrypted == null) {
            // Explicit failure reporting: record + log instead of silently treating a
            // plaintext secret as if it were protected.
            credentialsStoredUnencrypted = true
            Log.e(TAG, "Keystore/Tink encryption unavailable; sensitive key '$key' stored unencrypted")
        }
        return encrypted ?: value
    }

    /**
     * Decrypts sensitive values read from DataStore. If [value] is non-empty and
     * [SecurePrefs.decrypt] returns empty (e.g., Keystore/AEAD failure), logs a warning
     * so debug installs that lose/reset keys are clearly visible in logcat.
     */
    private fun decodeFromStorage(key: String, value: String): String {
        if (key !in SENSITIVE_KEYS) return value
        val ctx = appContext ?: return value
        val decrypted = SecurePrefs.decryptToSecretBytes(ctx, value)
        if (value.isNotEmpty() && decrypted == null) {
            Log.w(TAG, "Sensitive key '$key' could not be decrypted; check SecurePrefs/Keystore logs")
        }
        return decrypted?.use { String(it, UTF_8) } ?: ""
    }

    /**
     * Writes [value] into the in-memory state immediately and schedules a DataStore write.
     * Passing `null` removes the key.
     */
    operator fun set(key: String, value: Any?) {
        when (value) {
            null -> removeAsync(key)
            is String -> {
                _prefsState.update { it + (key to value) }
                launchDataStoreEdit {
                    this[stringPreferencesKey(key)] = encodeForStorage(key, value)
                }
            }
            is Int -> {
                _prefsState.update { it + (key to value) }
                launchDataStoreEdit {
                    this[intPreferencesKey(key)] = value
                }
            }
            is Boolean -> {
                _prefsState.update { it + (key to value) }
                launchDataStoreEdit {
                    this[booleanPreferencesKey(key)] = value
                }
            }
            is Float -> {
                _prefsState.update { it + (key to value) }
                launchDataStoreEdit {
                    this[floatPreferencesKey(key)] = value
                }
            }
            is Long -> {
                _prefsState.update { it + (key to value) }
                launchDataStoreEdit {
                    this[longPreferencesKey(key)] = value
                }
            }
            else -> {
                val serialized = value.toString()
                _prefsState.update { it + (key to serialized) }
                launchDataStoreEdit {
                    this[stringPreferencesKey(key)] = encodeForStorage(key, serialized)
                }
            }
        }
    }

    /**
     * Reads a typed preference value from the in-memory map, falling back to [defaultValue]
     * or a type-appropriate sentinel when absent.
     */
    @Suppress("UNCHECKED_CAST")
    inline operator fun <reified T : Any> get(
        key: String,
        defaultValue: T? = null,
    ): T {
        val stored = _prefsState.value[key]
        val result: Any = when (T::class) {
            String::class -> (stored as? String) ?: (defaultValue as? String ?: "")
            Int::class -> (stored as? Int) ?: (defaultValue as? Int ?: -1)
            Boolean::class -> (stored as? Boolean) ?: (defaultValue as? Boolean ?: false)
            Float::class -> (stored as? Float) ?: (defaultValue as? Float ?: -1f)
            Long::class -> (stored as? Long) ?: (defaultValue as? Long ?: -1L)
            else -> stored ?: (defaultValue ?: "")
        }
        return result as T
    }

    /** Removes [key] from memory and awaits DataStore deletion. */
    suspend fun remove(key: String) {
        _prefsState.update { it - key }
        launchDataStoreEdit {
            removeTypedKeys(key)
        }.await()
    }

    /** Removes [key] from memory and schedules DataStore deletion without suspending. */
    fun removeAsync(key: String) {
        _prefsState.update { it - key }
        launchDataStoreEdit {
            removeTypedKeys(key)
        }
    }

    private fun MutablePreferences.removeTypedKeys(key: String) {
        remove(stringPreferencesKey(key))
        remove(intPreferencesKey(key))
        remove(booleanPreferencesKey(key))
        remove(floatPreferencesKey(key))
        remove(longPreferencesKey(key))
    }

    /** Returns `true` if [key] currently exists in the in-memory preference map. */
    fun containsKey(key: String): Boolean = _prefsState.value.containsKey(key)

    private fun launchDataStoreEdit(block: suspend MutablePreferences.() -> Unit): Deferred<Unit> {
        return prefsScope.async {
            dataStore?.edit(transform = block)
        }
    }

    /**
     * Initializes [SecurePrefs] and loads persisted DataStore entries into [_prefsState].
     * Always completes [_initialized] even if initialization or disk reads fail.
     */
    /**
     * Initializes [SecurePrefs] and loads persisted DataStore entries into [_prefsState].
     * Always completes [_initialized] even if initialization or disk reads fail.
     */
    fun initDataStore(context: Context) {
        if (dataStore != null) {
            _initialized.complete(Unit)
            return
        }
        try {
            val appContext = context.applicationContext
            this.appContext = appContext
            // Initialize SecurePrefs (Android Keystore / Tink Aead) before creating
            // the DataStore so AeadSerializer has an Aead primitive available.
            SecurePrefs.init(appContext)
            // Single-process singleton: only one DataStore is ever built per file.
            val store = buildEncryptedDataStore(appContext)
            dataStore = store

            prefsScope.launch {
                try {
                    // One-time migration from the legacy plaintext DataStore file.
                    migrateLegacyPreferences(appContext, store)
                    val snapshot = store.data.first().asMap()
                    val decoded = buildMap<String, Any?>(snapshot.size) {
                        for ((key, value) in snapshot) {
                            put(
                                key.name,
                                if (value is String) decodeFromStorage(key.name, value) else value,
                            )
                        }
                    }
                    // Preserve any in-memory writes made prior to initial load completion,
                    // while hydrating persisted disk entries.
                    _prefsState.update { current -> decoded + current }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to load initial DataStore snapshot", e)
                } finally {
                    _initialized.complete(Unit)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to initialize DataStore", e)
            _initialized.complete(Unit)
        }
    }

    // Encrypted DataStore file name. Associated data binds ciphertext to this file so
    // encrypted bytes cannot be swapped between different DataStore files.
    private const val ENCRYPTED_PREFS_FILE = "app_preferences.pb"

    /**
     * One-time migration of the legacy plaintext DataStore ("app_preferences.preferences_pb")
     * into the new Tink-encrypted store. Sensitive values were previously encrypted per-key
     * by [SecurePrefs] (the "enc:" prefix), so they are copied as-is. After a successful
     * migration the legacy file is deleted to prevent repeated migration.
     */
    private suspend fun migrateLegacyPreferences(appContext: Context, store: DataStore<Preferences>) {
        val legacyFile = appContext.filesDir.resolve("datastore/app_preferences.preferences_pb")
        if (!legacyFile.exists()) return
        try {
            @Suppress("BlockingMethodInNonBlockingContext")
            val legacy = PreferencesFileSerializer.readFrom(legacyFile.inputStream())
            val legacyMap = legacy.asMap()
            if (legacyMap.isEmpty()) {
                legacyFile.delete()
                return
            }
            store.edit { target ->
                for ((key, value) in legacyMap) {
                    @Suppress("UNCHECKED_CAST")
                    when (value) {
                        is String -> target[key as Preferences.Key<String>] = value
                        is Int -> target[key as Preferences.Key<Int>] = value
                        is Boolean -> target[key as Preferences.Key<Boolean>] = value
                        is Float -> target[key as Preferences.Key<Float>] = value
                        is Long -> target[key as Preferences.Key<Long>] = value
                        is Set<*> -> target[key as Preferences.Key<Set<String>>] = value as Set<String>
                    }
                }
            }
            legacyFile.delete()
            Log.d(TAG, "Migrated ${legacyMap.size} preferences to the encrypted DataStore")
        } catch (e: Exception) {
            // Leave the legacy file in place so migration can be retried on next launch.
            Log.w(TAG, "Failed to migrate legacy preferences; will retry next launch", e)
        }
    }

    /**
     * Builds the Tink-encrypted Preferences DataStore (Jetpack DataStore 1.3.0 AeadSerializer).
     *
     * - Wraps [PreferencesFileSerializer] with [AeadSerializer] so the entire file is
     *   AEAD-encrypted/integrity-checked at rest using Android Keystore-backed Tink.
     * - Passes the filename as associated data to prevent ciphertext swapping.
     * - Uses an application-scoped [SupervisorJob] + [Dispatchers.IO] context.
     * - [ReplaceFileCorruptionHandler] resets to empty preferences on decryption failure
     *   (e.g., Keystore key invalidation) so startup never crashes.
     */
    private fun buildEncryptedDataStore(appContext: Context): DataStore<Preferences> {
        val serializer = if (SecurePrefs.isEncryptionAvailable()) {
            AeadSerializer(
                SecurePrefs.getAead(appContext),
                PreferencesFileSerializer,
                ENCRYPTED_PREFS_FILE.encodeToByteArray(),
            )
        } else {
            // Encryption unavailable (restricted device / Keystore reset): use plain
            // serializer so preferences remain usable rather than crashing.
            PreferencesFileSerializer
        }
        return DataStoreFactory.create(
            serializer = serializer,
            corruptionHandler = ReplaceFileCorruptionHandler { ex ->
                Log.w(TAG, "Corrupted encrypted app_preferences DataStore; resetting to empty", ex)
                emptyPreferences()
            },
            scope = prefsScope,
            produceFile = { appContext.filesDir.resolve("datastore/$ENCRYPTED_PREFS_FILE") },
        )
    }

    private fun decodeStringList(rawJson: String): MutableList<String> = try {
        json.decodeFromString<List<String>>(rawJson).toMutableList()
    } catch (_: Exception) {
        mutableListOf()
    }

    /** Returns `true` if [packageName] is enabled in the App Detection list. */
    fun isAppEnabled(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName in decodeStringList(get(ENABLED_APPS, "[]"))
    }

    /** Toggles [packageName] inside the persisted App Detection list. */
    fun saveToPrefs(pkg: String) = synchronized(toggleLock) {
        if (pkg.isBlank()) return@synchronized
        val enabledPackages = decodeStringList(get(ENABLED_APPS, "[]"))
        if (!enabledPackages.remove(pkg)) {
            enabledPackages.add(pkg)
        }
        set(ENABLED_APPS, json.encodeToString(enabledPackages))
    }

    /**
     * Returns `true` if [packageName] is enabled for Media RPC in the given [instanceId].
     * Falls back to [predefinedMediaApps] when no custom/base list has been configured yet.
     */
    fun isMediaAppEnabled(packageName: String?, instanceId: String? = null): Boolean {
        if (packageName.isNullOrBlank()) return false
        val key = scopedKey(ENABLED_MEDIA_APPS, instanceId)
        if (!containsKey(key)) {
            if (!containsKey(ENABLED_MEDIA_APPS)) return true
            val baseApps = get(ENABLED_MEDIA_APPS, json.encodeToString(predefinedMediaApps))
            return packageName in decodeStringList(baseApps)
        }
        val apps = get(key, json.encodeToString(predefinedMediaApps))
        return packageName in decodeStringList(apps)
    }

    /** Toggles [pkg] inside the Media RPC enabled list for [instanceId]. */
    fun saveMediaAppToPrefs(pkg: String, instanceId: String? = null) = synchronized(toggleLock) {
        if (pkg.isBlank()) return@synchronized
        val key = scopedKey(ENABLED_MEDIA_APPS, instanceId)
        val defaultApps = if (containsKey(ENABLED_MEDIA_APPS)) {
            get(ENABLED_MEDIA_APPS, json.encodeToString(predefinedMediaApps))
        } else {
            json.encodeToString(predefinedMediaApps)
        }
        val enabledPackages = decodeStringList(get(key, defaultApps))
        if (!enabledPackages.remove(pkg)) {
            enabledPackages.add(pkg)
        }
        set(key, json.encodeToString(enabledPackages))
    }

    /** Replaces the Media RPC enabled package list for [instanceId]. */
    fun setMediaAppsEnabled(enabledPackages: Collection<String>, instanceId: String? = null) {
        val key = scopedKey(ENABLED_MEDIA_APPS, instanceId)
        set(key, json.encodeToString(enabledPackages.distinct()))
    }

    /** Replaces the App Detection enabled package list. */
    fun setAppsEnabled(enabledPackages: Collection<String>) = synchronized(toggleLock) {
        set(ENABLED_APPS, json.encodeToString(enabledPackages.distinct()))
    }

    /** Returns the cached Discord [User] profile, or `null` if none is stored or decoding fails. */
    fun getUser(): User? {
        val userJson = get(USER_DATA, "")
        return if (userJson.isNotEmpty()) {
            runCatching { json.decodeFromString<User>(userJson) }.getOrNull()
        } else {
            null
        }
    }

    /** Returns the persisted latest [Release] metadata, or `null` if unavailable. */
    fun getSavedLatestRelease(): Release? {
        val releaseJson = get(LATEST_RELEASE, "")
        return if (releaseJson.isNotEmpty()) {
            runCatching { json.decodeFromString<Release>(releaseJson) }.getOrNull()
        } else {
            null
        }
    }

    /** Persists the latest [Release] metadata as JSON. */
    fun saveLatestRelease(release: Release) {
        set(LATEST_RELEASE, json.encodeToString(release))
    }

    /** Returns the epoch timestamp (ms) of the last update check. */
    fun getLastUpdateCheckMillis(): Long = get(LAST_UPDATE_CHECK_MILLIS, 0L)

    /** Persists the epoch timestamp (ms) of the last update check. */
    fun saveLastUpdateCheckMillis(millis: Long) {
        set(LAST_UPDATE_CHECK_MILLIS, millis)
    }

    /** Deletes cached saved image and artwork entries once every 24 hours. */
    fun checkAndAutoDeleteSavedImages() {
        val oneDayMs = 24.hours.inWholeMilliseconds
        val lastDeleted = get(LAST_DELETED, System.currentTimeMillis() - oneDayMs)
        val now = System.currentTimeMillis()
        if (now - lastDeleted > oneDayMs) {
            _prefsState.update { it - SAVED_IMAGES - SAVED_ARTWORK }
            launchDataStoreEdit {
                removeTypedKeys(SAVED_IMAGES)
                removeTypedKeys(SAVED_ARTWORK)
            }
            set(LAST_DELETED, now)
        }
    }

    const val USER_DATA = "user"
    const val USER_PROFILE_SYNCED_AT = "user-profile-synced-at"
    const val TOKEN = "token"
    const val USER_ID = "user-id"
    const val USER_BIO = "user-bio"
    const val USER_NITRO = "user-nitro"
    const val LAST_RUN_CONSOLE_RPC = "last_run_console_rpc"
    const val LAST_RUN_CUSTOM_RPC = "last_run_custom_rpc"
    const val CONSOLE_RPC_AUTO_DETECT = "console_rpc_auto_detect"
    const val CONSOLE_RPC_INCLUDE_SPOOFED = "console_rpc_include_spoofed"
    const val CONSOLE_RPC_PLATFORM = "console_rpc_platform"
    const val CONSOLE_RPC_ACTIVITY_TYPE = "console_rpc_activity_type"
    const val CONSOLE_RPC_STATUS = "console_rpc_status"
    const val CONSOLE_RPC_ENABLE_TIMESTAMPS = "console_rpc_enable_timestamps"
    const val CONSOLE_RPC_SHOW_COVER_ART = "console_rpc_show_cover_art"
    const val CONSOLE_RPC_BUTTON1_TEXT = "console_rpc_button1_text"
    const val CONSOLE_RPC_BUTTON1_URL = "console_rpc_button1_url"
    const val CONSOLE_RPC_BUTTON2_TEXT = "console_rpc_button2_text"
    const val CONSOLE_RPC_BUTTON2_URL = "console_rpc_button2_url"
    const val CONSOLE_RPC_PRESET = "console_rpc_preset"
    const val CONSOLE_RPC_PRESETS = "console_rpc_presets"
    const val LANGUAGE = "language"
    const val ENABLED_APPS = "enabled_apps"
    const val ENABLED_MEDIA_APPS = "enabled_media_apps"
    const val ENABLED_EXPERIMENTAL_APPS = "enabled_experimental_apps"
    const val MEDIA_RPC_ARTIST_NAME = "media_rpc_artist_name"
    const val MEDIA_RPC_ALBUM_NAME = "media_rpc_album_name"
    const val MEDIA_RPC_APP_ICON = "media_rpc_app_icon"
    const val MEDIA_RPC_SHOW_CHANNEL_ICON = "media_rpc_show_channel_icon"
    const val MEDIA_RPC_SHOW_COVER_ART = "media_rpc_show_cover_art"
    const val MEDIA_RPC_ENABLE_TIMESTAMPS = "enable_timestamps"
    const val MEDIA_RPC_HIDE_ON_PAUSE = "hide_on_pause"
    const val MEDIA_RPC_SHOW_PLAYBACK_STATE = "show_playback_state"
    const val MEDIA_RPC_SHOW_SONG_AS_TITLE = "show_song_as_title"
    const val MEDIA_RPC_SHOW_APP_NAME_IN_DETAILS = "show_app_name_in_details"
    const val MEDIA_RPC_MEDIA_BUTTON = "media_rpc_media_button"
    const val MEDIA_RPC_ARTIST_LINK = "media_rpc_artist_link"
    const val MEDIA_RPC_USE_APPS_RPC = "media_rpc_use_apps"
    const val MEDIA_RPC_ENABLED = "media_rpc_enabled"
    /** Persisted on/off toggle for the local-AI voice-to-RPC Home card. */
    const val VOICE_RPC_ENABLED = "voice_rpc_enabled"
    const val LAST_RUN_MEDIA_RPC = "last_run_media_rpc"
    const val LAST_RUN_MANUAL_RPC = "last_run_manual_rpc"
    const val ACTIVE_RPC_TYPE = "active_rpc_type"
    const val ACTIVE_RPC_TYPES = "active_rpc_types"
    const val HOME_RPC_INSTANCES = "home_rpc_instances"
    const val ACTIVE_RPC_INSTANCES = "active_rpc_instances"
    const val DEFAULT_OAUTH_APP_ID_1 = "1571063796418744412"
    const val DEFAULT_OAUTH_APP_ID_2 = "1573725984845201438"
    const val DEFAULT_OAUTH_APP_ID_3 = "1573728208854065293"
    const val OAUTH2_APPS = "oauth2_apps"
    const val OAUTH2_APPS_MIGRATED = "oauth2_apps_migrated"
    const val CUSTOM_RPC_CONSOLE_MODE = "custom_rpc_console_mode"
    const val RPC_CONNECTION_METHOD = "rpc_connection_method"
    const val RPC_CONNECTION_METHOD_GATEWAY = "gateway"
    const val RPC_CONNECTION_METHOD_OAUTH2 = "oauth"
    /** Raw account token obtained from the Discord WebView Gateway login (not an OAuth2 token). */
    const val GATEWAY_USER_TOKEN = "gateway_user_token"
    // Pure-Kotlin local transport: binder IPC to the installed Discord app, no token required.
    const val RPC_CONNECTION_METHOD_LOCAL = "local"
    /** True after a successful local Discord IPC login; keeps the UI logged in without a token. */
    const val LOCAL_DISCORD_LOGGED_IN = "local_discord_logged_in"
    /**
     * Set during logout until RPC services have fully torn down. RPC services schedule
     * recovery in onDestroy/onTaskRemoved; without this guard that recovery rebuilds the
     * token-less local session and makes logout appear to auto re-login.
     */
    const val RPC_LOGOUT_SUPPRESSED = "rpc_logout_suppressed"

    /**
     * Durable guard set when the user (or RpcManager) explicitly stops all RPC instances.
     *
     * RPC services tear down asynchronously via onDestroy/onTaskRemoved and would otherwise
     * schedule RpcRecoveryHiltWorker, rebuilding a presence the user intentionally turned off
     * (the "ghost Custom RPC" bug). Unlike a Service's in-memory `explicitStop` flag, this
     * preference survives service teardown and process death. Cleared whenever an RPC is
     * started again so normal recovery works on subsequent sessions.
     */
    const val RPC_MANUAL_STOP_SUPPRESSED = "rpc_manual_stop_suppressed"
    /**
     * Active RPC instance IDs captured at logout. Logout clears [ACTIVE_RPC_INSTANCES]
     * and [ACTIVE_RPC_TYPES]; this snapshot lets the next login (OAuth2, Gateway or
     * local Discord IPC) resume the same Media/Manual/Custom/App Detection RPCs.
     */
    const val RPC_RESTORE_AFTER_LOGIN = "rpc_restore_after_login"
    const val DISCORD_OAUTH2_APPLICATION_CLIENT_ID = "discord_oauth2_client_id"
    const val LAST_OTA_CHECK_MILLIS = "last_ota_check_millis"
        const val RPC_DEFAULT_BUTTON1_LABEL = "rpc_default_button1_label"
        const val RPC_DEFAULT_BUTTON2_LABEL = "rpc_default_button2_label"
        const val RPC_DEFAULT_BUTTON1_URL = "rpc_default_button1_url"
        const val RPC_DEFAULT_BUTTON2_URL = "rpc_default_button2_url"
        const val MEDIA_RPC_SHOW_LYRICS = "media_rpc_show_lyrics"
        const val MANUAL_RPC_SHOW_LYRICS = "manual_rpc_show_lyrics"
    const val USE_CUSTOM_THREE_COLORS = "use_custom_three_colors"
    const val CUSTOM_PRIMARY_COLOR = "custom_primary_color"
    const val CUSTOM_SECONDARY_COLOR = "custom_secondary_color"
    const val CUSTOM_TERTIARY_COLOR = "custom_tertiary_color"
    const val CUSTOM_PRIMARY_WIDE = "custom_primary_wide"
    const val CUSTOM_SECONDARY_WIDE = "custom_secondary_wide"
    const val CUSTOM_TERTIARY_WIDE = "custom_tertiary_wide"
    const val CUSTOM_FONT_PATH = "custom_font_path"
    const val THEME_BACKGROUND_IMAGE_PATH = "theme_background_image_path"
    const val THEME_BACKGROUND_ALPHA = "theme_background_alpha"
    const val DISCORD_OAUTH2_ACCESS_TOKEN = "discord_oauth_access_token"
    const val DISCORD_OAUTH2_REFRESH_TOKEN = "discord_oauth_refresh_token"
    const val DISCORD_OAUTH2_EXPIRES_AT = "discord_oauth_expires_at"
    const val DISCORD_OAUTH2_USER_ID = "discord_oauth_user_id"
    const val DISCORD_OAUTH2_USERNAME = "discord_oauth_username"
    const val DISCORD_OAUTH2_ACCESS_TOKEN_2 = "discord_oauth_access_token_2"
    const val DISCORD_OAUTH2_ACCESS_TOKEN_3 = "discord_oauth_access_token_3"
    // Best practice: refresh/expiry metadata must be persisted for every slot, not just slot 1,
    // otherwise slot 2/3 sessions silently expire and can never be refreshed.
    const val DISCORD_OAUTH2_REFRESH_TOKEN_2 = "discord_oauth_refresh_token_2"
    const val DISCORD_OAUTH2_REFRESH_TOKEN_3 = "discord_oauth_refresh_token_3"
    const val DISCORD_OAUTH2_EXPIRES_AT_2 = "discord_oauth_expires_at_2"
    const val DISCORD_OAUTH2_EXPIRES_AT_3 = "discord_oauth_expires_at_3"
    const val DISCORD_OAUTH2_APPLICATION_CLIENT_ID_2 = "discord_oauth2_client_id_2"
    const val DISCORD_OAUTH2_APPLICATION_CLIENT_ID_3 = "discord_oauth2_client_id_3"
    const val RPC_SESSION_2_ENABLED = "rpc_session_2_enabled"
    const val RPC_SESSION_3_ENABLED = "rpc_session_3_enabled"
    const val LASTFM_API_KEY = "lastfm_api_key"
    const val LASTFM_SECRET = "lastfm_secret"
    const val LASTFM_USERNAME = "lastfm_username"
    const val LASTFM_PASSWORD = "lastfm_password"
    const val LASTFM_SESSION_KEY = "lastfm_session_key"
    const val LASTFM_ENABLED = "lastfm_enabled"
    const val LIBREFM_API_KEY = "librefm_api_key"
    const val LIBREFM_SECRET = "librefm_secret"
    const val LIBREFM_USERNAME = "librefm_username"
    const val LIBREFM_PASSWORD = "librefm_password"
    const val LIBREFM_SESSION_KEY = "librefm_session_key"
    const val LIBREFM_ENABLED = "librefm_enabled"
    const val LISTENBRAINZ_USER_TOKEN = "listenbrainz_user_token"
    const val LISTENBRAINZ_ENABLED = "listenbrainz_enabled"

    /** teal.fm (AT Protocol) credentials. Stored encrypted at rest via SecurePrefs. */
    const val TEALFM_HANDLE = "tealfm_handle"
    const val TEALFM_DID = "tealfm_did"
    const val TEALFM_PDS_URL = "tealfm_pds_url"
    const val TEALFM_SESSION_TOKEN = "tealfm_session_token"
    const val TEALFM_REFRESH_TOKEN = "tealfm_refresh_token"
    const val TEALFM_ENABLED = "tealfm_enabled"

    /** Koito (ListenBrainz-compatible self-hosted) */
    const val KOITO_BASE_URL = "koito_base_url"
    const val KOITO_API_KEY = "koito_api_key"
    const val KOITO_ENABLED = "koito_enabled"

    /** Rocksky (AT Protocol / Lexicon) */
    const val ROCKSKY_HANDLE = "rocksky_handle"
    const val ROCKSKY_DID = "rocksky_did"
    const val ROCKSKY_PDS_URL = "rocksky_pds_url"
    const val ROCKSKY_SESSION_TOKEN = "rocksky_session_token"
    const val ROCKSKY_REFRESH_TOKEN = "rocksky_refresh_token"
    const val ROCKSKY_ENABLED = "rocksky_enabled"

    /** Maloja (self-hosted, native / ListenBrainz compatible) */
    const val MALOJA_BASE_URL = "maloja_base_url"
    const val MALOJA_API_KEY = "maloja_api_key"
    const val MALOJA_ENABLED = "maloja_enabled"

    /** Pleroma (federated, experimental/deprecated) */
    const val PLEROMA_BASE_URL = "pleroma_base_url"
    const val PLEROMA_OAUTH_TOKEN = "pleroma_oauth_token"
    const val PLEROMA_ENABLED = "pleroma_enabled"
    /** Durable guard set when the user taps the scrobbler notification "Exit" action. */
    const val SCROBBLER_MANUAL_STOP_SUPPRESSED = "scrobbler_manual_stop_suppressed"

    /** Widget bot token configurations — encrypted at rest via SecurePrefs. */
    const val WIDGET_CONFIGS = "widget_configs"

    /** Enable Custom Profile Widget updates (Bot Token PATCH to Discord). Default off for rollout safety. */
    const val ENABLE_PROFILE_WIDGETS = "enable_profile_widgets"
    const val USE_RPC_BUTTONS = "use_saved_rpc_buttons"
    const val RPC_BUTTONS_DATA = "saved_rpc_buttons_data"
    const val RPC_USE_LOW_RES_ICON = "use_low_res_app_icons"
    const val CONFIGS_DIRECTORY = "configs_directory"
    const val USE_IMGUR = "use_imgur"
    const val IMGUR_CLIENT_ID = "imgur_client_id"
    const val SAVED_IMAGES = "saved_images"
    const val SAVED_ARTWORK = "saved_artwork"
    const val LAST_UPDATE_CHECK_MILLIS = "last_update_check_millis"
    const val AUTO_CHECK_UPDATE = "auto_check_update"
    const val RPC_DEFAULT_COVER_ART_LARGE = "rpc_default_cover_art_large"
    const val RPC_DEFAULT_COVER_ART_SMALL = "rpc_default_cover_art_small"
    const val RPC_HIDE_COVER_ART = "rpc_hide_cover_art"
    const val DISCORD_LEADERBOARD_ENABLED = "discord_leaderboard_enabled"
    const val DISCORD_LEADERBOARD_BOT_TOKEN = "discord_leaderboard_bot_token"
    const val DISCORD_LEADERBOARD_CHANNEL_ID = "discord_leaderboard_channel_id"
    const val DISCORD_LEADERBOARD_UPDATE_INTERVAL_MIN = "discord_leaderboard_update_interval_min"
    const val DISCORD_LEADERBOARD_MAX_ENTRIES = "discord_leaderboard_max_entries"
    const val DISCORD_LEADERBOARD_TITLE = "discord_leaderboard_title"
    const val DISCORD_LEADERBOARD_DESCRIPTION = "discord_leaderboard_description"
    const val DARK_THEME = "dark_theme_value"
    const val HIGH_CONTRAST = "high_contrast"
    const val DYNAMIC_COLOR = "dynamic_color"
    const val FROSTED_GLASS = "frosted_glass"
    const val FROSTED_GLASS_ALPHA = "frosted_glass_alpha"
    const val THEME_COLOR = "theme_color"
    const val THEME_STYLE = "theme_style"
    const val CUSTOM_THEME_COLOR = "custom_theme_color"
    const val IS_FIRST_LAUNCHED = "is_first_launched"
    const val CUSTOM_ACTIVITY_TYPE = "custom_activity_type"
    const val SHOW_LOGS_IN_COMPACT_MODE = "logs_compact_mode"
    const val LOGS_AUTO_SCROLL = "logs_auto_scroll"
    const val LOGS_DEVELOPER_MODE = "logs_developer_mode"
    const val PALETTE_STYLE = "palette_style"
    const val APPLY_FIELDS_FROM_LAST_RUN_RPC = "enable_setting_from_last_config"
    const val CUSTOM_ACTIVITY_STATUS = "custom_activity_status"
    const val LATEST_RELEASE = "latest_release"
    const val LAST_DELETED = "last_deleted"
    const val CUSTOM_ACTIVITY_APPLICATION_ID = "custom_activity_application_id_"

    /** Optional Cloudflare Worker image endpoint used as fallback for external-asset resolution. */
    const val CUSTOM_IMAGE_WORKER_URL = "custom_image_worker_url"

    val predefinedMediaApps: List<String> = listOf(
        "com.google.android.apps.youtube.music",
        "com.spotify.music",
        "com.google.android.music",
        "com.amazon.mp3",
        "com.apple.android.music",
        "com.soundcloud.android",
        "deezer.android.app",
        "com.jrtstudio.AnotherMusicPlayer",
        "com.pandora.android",
        "com.rhapsody",
        "com.sonyericsson.music",
        "com.aspiro.tidal",
        "com.sec.android.app.music",
        "com.tbig.playerpro",
        "com.google.android.apps.youtube.kids",
        "com.google.android.apps.youtube.unplugged",
        "com.google.android.apps.youtube.googletv",
        "com.google.android.apps.youtube.tv",
        "com.google.android.youtube",
        "app.morphe.android.youtube",
        "app.morphe.android.apps.youtube.music",
        "anddea.youtube",
        "anddea.youtube.music",
        "com.foobar2000.foobar2000",
        "app.symfonik.music.player",
        "com.netflix.mediaclient",
        "com.kick.mobile",
        "tv.twitch.android.app",
        "com.mxtech.videoplayer.ad",
        "com.mxtech.videoplayer.pro",
        "com.google.android.apps.mediashell",
        "com.google.android.videos",
        "org.videolan.vlc",
    )

    // App Detection RPC override settings (parallel to Manual RPC override solution).
    // Templates use {{app_name}} etc. via TemplateProcessor with detectedAppInfo context.
    const val APP_DETECTION_TEMPLATE_NAME = "app_detection_template_name"
    const val APP_DETECTION_TEMPLATE_DETAILS = "app_detection_template_details"
    const val APP_DETECTION_TEMPLATE_STATE = "app_detection_template_state"
    const val APP_DETECTION_ENABLE_TIMESTAMPS = "app_detection_enable_timestamps"
    const val APP_DETECTION_SHOW_APP_ICON = "app_detection_show_app_icon"
    const val APP_DETECTION_USE_BUTTONS = "app_detection_use_buttons"
    const val APP_DETECTION_BUTTON1_TEXT = "app_detection_button1_text"
    const val APP_DETECTION_BUTTON1_URL = "app_detection_button1_url"
    const val APP_DETECTION_BUTTON2_TEXT = "app_detection_button2_text"
    const val APP_DETECTION_BUTTON2_URL = "app_detection_button2_url"
    const val APP_DETECTION_CUSTOM_APP_ID = "app_detection_custom_app_id"
    const val APP_DETECTION_USE_CUSTOM_APP_ID = "app_detection_use_custom_app_id"
    const val APP_DETECTION_STATUS = "app_detection_status"
    const val APP_DETECTION_LARGE_IMAGE = "app_detection_large_image"
    const val APP_DETECTION_SMALL_IMAGE = "app_detection_small_image"
    const val APP_DETECTION_LARGE_TEXT = "app_detection_large_text"
    const val APP_DETECTION_SMALL_TEXT = "app_detection_small_text"
    const val APP_DETECTION_DETAILS_URL = "app_detection_details_url"
    const val APP_DETECTION_STATE_URL = "app_detection_state_url"
    const val APP_DETECTION_LARGE_URL = "app_detection_large_url"
    const val APP_DETECTION_SMALL_URL = "app_detection_small_url"
    const val APP_DETECTION_STREAM_URL = "app_detection_stream_url"
    const val APP_DETECTION_TIMESTAMP_CUSTOM_START = "app_detection_timestamp_custom_start"
    const val APP_DETECTION_TIMESTAMP_CUSTOM_END = "app_detection_timestamp_custom_end"
    const val APP_DETECTION_PARTY_ID = "app_detection_party_id"
    const val APP_DETECTION_PARTY_CURRENT_SIZE = "app_detection_party_current_size"
    const val APP_DETECTION_PARTY_MAX_SIZE = "app_detection_party_max_size"
    const val APP_DETECTION_SECRETS_JOIN = "app_detection_secrets_join"
    const val APP_DETECTION_SECRETS_SPECTATE = "app_detection_secrets_spectate"
    const val APP_DETECTION_SECRETS_MATCH = "app_detection_secrets_match"
    const val APP_DETECTION_FLAGS = "app_detection_flags"
    const val APP_DETECTION_ACTIVITY_TYPE = "app_detection_activity_type"
    const val APP_DETECTION_PLATFORM = "app_detection_platform"

    const val MANUAL_RPC_USE_MEDIA_RPC = "manual_rpc_use_media"
    const val MANUAL_RPC_TEMPLATE_NAME = "manual_rpc_template_name"
    const val MANUAL_RPC_TEMPLATE_DETAILS = "manual_rpc_template_details"
    const val MANUAL_RPC_TEMPLATE_STATE = "manual_rpc_template_state"
    const val MANUAL_RPC_APP_ACTIVITY_TYPES = "manual_rpc_app_activity_types"
    const val APP_ACTIVITY_TYPES = "app_activity_types"
    const val MEDIA_RPC_ACTIVITY_TYPE = "media_rpc_activity_type"
    const val ACTIVITY_TYPE_AUTO = -1
    const val AUTO_ACTIVITY_TYPE = "auto_activity_type"
    const val MANUAL_RPC_SHOW_COVER_ART = "manual_rpc_show_cover_art"
    const val MANUAL_RPC_SHOW_APP_ICON = "manual_rpc_show_app_icon"
    const val MANUAL_RPC_SHOW_CHANNEL_ICON = "manual_rpc_show_channel_icon"
    const val MANUAL_RPC_SHOW_PLAYBACK_STATE = "manual_rpc_show_playback_state"
    const val MANUAL_RPC_SHOW_ARTIST_NAME = "manual_rpc_show_artist_name"
    const val MANUAL_RPC_SHOW_ALBUM_NAME = "manual_rpc_show_album_name"
    const val MANUAL_RPC_ENABLE_TIMESTAMPS = "manual_rpc_enable_timestamps"
    const val MANUAL_RPC_HIDE_ON_PAUSE = "manual_rpc_hide_on_pause"
    const val MANUAL_RPC_PLATFORM = "manual_rpc_platform"
    const val MANUAL_RPC_USE_BUTTONS = "manual_rpc_use_buttons"
    const val MANUAL_RPC_BUTTON1_TEXT = "manual_rpc_button1_text"
    const val MANUAL_RPC_BUTTON1_URL = "manual_rpc_button1_url"
    const val MANUAL_RPC_BUTTON2_TEXT = "manual_rpc_button2_text"
    const val MANUAL_RPC_BUTTON2_URL = "manual_rpc_button2_url"
    const val MANUAL_RPC_USE_CUSTOM_APP_ID = "manual_rpc_use_custom_app_id"
    const val MANUAL_RPC_APPLICATION_ID = "manual_rpc_application_id"
    const val MANUAL_RPC_LAST_CHANNEL_TRACK_KEY = "manual_rpc_last_channel_track_key"
    const val MANUAL_RPC_LAST_CHANNEL_AVATAR = "manual_rpc_last_channel_avatar"
    const val MANUAL_RPC_LAST_CHANNEL_URL = "manual_rpc_last_channel_url"
    const val MANUAL_RPC_TIMESTAMP_MODE = "manual_rpc_timestamp_mode"
    const val MANUAL_RPC_TIMESTAMP_CURRENT_START = "manual_rpc_timestamp_current_start"
    const val MANUAL_RPC_TIMESTAMP_CUSTOM_START = "manual_rpc_timestamp_custom_start"
    const val MANUAL_RPC_TIMESTAMP_CUSTOM_END = "manual_rpc_timestamp_custom_end"
    const val MANUAL_RPC_SHOW_SONG_AS_TITLE = "manual_rpc_show_song_as_title"
    const val MANUAL_RPC_SHOW_APP_NAME_IN_DETAILS = "manual_rpc_show_app_name_in_details"
    const val MANUAL_RPC_TITLE_SOURCE = "manual_rpc_title_source"
    const val MANUAL_RPC_ACTIVITY_TYPE = "manual_rpc_activity_type"
    const val MANUAL_RPC_STATUS = "manual_rpc_status"
    const val MANUAL_RPC_LARGE_IMAGE = "manual_rpc_large_image"
    const val MANUAL_RPC_SMALL_IMAGE = "manual_rpc_small_image"
    const val MANUAL_RPC_ALBUM_NAME = "manual_rpc_album_name"
    const val MANUAL_RPC_PLAYBACK_STATUS_TEXT = "manual_rpc_playback_status_text"
    const val MANUAL_RPC_LARGE_TEXT = "manual_rpc_large_text"
    const val MANUAL_RPC_SMALL_TEXT = "manual_rpc_small_text"
    const val MANUAL_RPC_STREAM_URL = "manual_rpc_stream_url"
    const val MANUAL_RPC_PARTY_CURRENT_SIZE = "manual_rpc_party_current_size"
    const val MANUAL_RPC_PARTY_MAX_SIZE = "manual_rpc_party_max_size"
    const val MANUAL_RPC_DETAILS_URL = "manual_rpc_details_url"
    const val MANUAL_RPC_STATE_URL = "manual_rpc_state_url"
    const val MANUAL_RPC_LARGE_URL = "manual_rpc_large_url"
    const val MANUAL_RPC_SMALL_URL = "manual_rpc_small_url"
    // Canonical capability fields (matching Custom RPC RpcConfig) — secrets, party id, flags.
    const val MANUAL_RPC_PARTY_ID = "manual_rpc_party_id"
    const val MANUAL_RPC_SECRETS_JOIN = "manual_rpc_secrets_join"
    const val MANUAL_RPC_SECRETS_SPECTATE = "manual_rpc_secrets_spectate"
    const val MANUAL_RPC_SECRETS_MATCH = "manual_rpc_secrets_match"
    const val MANUAL_RPC_FLAGS = "manual_rpc_flags"
    const val MANUAL_RPC_PARENT_APP_ID = "manual_rpc_parent_app_id"

    /** Saves a per-package activity type override for [instanceId]. */
    fun saveAppActivityType(packageName: String, activityType: Int, instanceId: String? = null) =
        synchronized(toggleLock) {
            val key = scopedKey(APP_ACTIVITY_TYPES, instanceId)
            val map = getAppActivityTypes(instanceId).toMutableMap()
            map[packageName] = activityType
            set(key, json.encodeToString(map))
        }

    /** Removes a per-package activity type override for [instanceId] if present. */
    fun clearAppActivityType(packageName: String, instanceId: String? = null) =
        synchronized(toggleLock) {
            val key = scopedKey(APP_ACTIVITY_TYPES, instanceId)
            val map = getAppActivityTypes(instanceId).toMutableMap()
            if (map.remove(packageName) != null) {
                set(key, json.encodeToString(map))
            }
        }

    /**
     * Returns the package-to-activity-type map for [instanceId], falling back to base
     * or migrated legacy preferences when no scoped map exists.
     */
    fun getAppActivityTypes(instanceId: String? = null): Map<String, Int> {
        val key = scopedKey(APP_ACTIVITY_TYPES, instanceId)
        val raw = get(key, "")
        if (raw.isNotBlank()) return decodeAppActivityTypes(raw)

        if (key != APP_ACTIVITY_TYPES) {
            val baseRaw = get(APP_ACTIVITY_TYPES, "")
            if (baseRaw.isNotBlank()) return decodeAppActivityTypes(baseRaw)
        }

        val legacy = decodeAppActivityTypes(get(MANUAL_RPC_APP_ACTIVITY_TYPES, "{}"))
        if (legacy.isNotEmpty()) {
            set(APP_ACTIVITY_TYPES, json.encodeToString(legacy))
        }
        return legacy
    }

    private fun decodeAppActivityTypes(jsonString: String): Map<String, Int> = try {
        json.decodeFromString<ActivityTypeMap>(jsonString)
    } catch (_: Exception) {
        emptyMap()
    }

    /** Returns all Home RPC instances with built-in instances first and clones appended. */
    fun getHomeRpcInstances(): List<RpcInstance> {
        val raw = get(HOME_RPC_INSTANCES, "")
        val clones = if (raw.isNotBlank()) {
            runCatching { json.decodeFromString<List<RpcInstance>>(raw) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val builtInIds = BUILT_IN_INSTANCES.map { it.id }.toSet()
        return BUILT_IN_INSTANCES + clones.filter { it.id !in builtInIds }
    }

    /** Persists non-built-in Home RPC instances. */
    fun saveHomeRpcInstances(instances: List<RpcInstance>) {
        val builtInIds = BUILT_IN_INSTANCES.map { it.id }.toSet()
        val clones = instances.filter { it.id !in builtInIds }
        set(HOME_RPC_INSTANCES, json.encodeToString(clones))
    }

    /** Adds a new Home RPC instance and clones settings from the base instance. */
    fun addHomeRpcInstance(instance: RpcInstance) = synchronized(toggleLock) {
        val current = getHomeRpcInstances()
        saveHomeRpcInstances(current + instance)
        cloneInstanceSettings(sourceId = null, targetId = instance.id, type = instance.type)
    }

    /** Deletes a cloned Home RPC instance, deactivates it if active, and cleans scoped keys. */
    fun deleteHomeRpcInstance(instanceId: String) = synchronized(toggleLock) {
        val builtInIds = BUILT_IN_INSTANCES.map { it.id }.toSet()
        if (instanceId in builtInIds) return@synchronized
        val current = getHomeRpcInstances()
        saveHomeRpcInstances(current.filter { it.id != instanceId })
        val active = getActiveRpcInstanceIds()
        if (instanceId in active) {
            setActiveRpcInstanceIds(active - instanceId)
        }
        deleteScopedKeysForInstance(instanceId)
    }

    /** Removes all preference keys scoped to [instanceId]. */
    fun deleteScopedKeysForInstance(instanceId: String) {
        val suffix = "__instance_$instanceId"
        val customConfigKey = "custom_rpc_instance_config_$instanceId"
        val keysToRemove = _prefsState.value.keys.filter { it.endsWith(suffix) || it == customConfigKey }
        for (k in keysToRemove) {
            removeAsync(k)
        }
    }

    /** Persists reordered Home RPC instances. */
    fun reorderHomeRpcInstances(instances: List<RpcInstance>) {
        saveHomeRpcInstances(instances)
    }

    /**
     * Returns configured [OAuthApp] entries, backfilling missing default slots (1..3)
     * or migrating legacy token preferences on first access.
     */
    fun getOAuthApps(): List<OAuthApp> {
        val raw = get(OAUTH2_APPS, "")
        val existing = if (raw.isNotBlank()) {
            runCatching { json.decodeFromString<List<OAuthApp>>(raw) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val fallbackToken = get(TOKEN, "").takeIf { it.isNotBlank() }
            ?: get(DISCORD_OAUTH2_ACCESS_TOKEN, "")

        if (existing.isNotEmpty()) {
            val existingIndices = existing.map { it.index }.toSet()
            val missing = buildList {
                if (1 !in existingIndices) {
                    add(
                        OAuthApp(
                            id = OAuthApp.newId(),
                            label = "RPC App 1",
                            clientId = get(DISCORD_OAUTH2_APPLICATION_CLIENT_ID, "").ifBlank { DEFAULT_OAUTH_APP_ID_1 },
                            token = fallbackToken,
                            index = 1,
                        ),
                    )
                }
                if (2 !in existingIndices) {
                    add(
                        OAuthApp(
                            id = OAuthApp.newId(),
                            label = "RPC App 2",
                            clientId = get(DISCORD_OAUTH2_APPLICATION_CLIENT_ID_2, "").ifBlank { DEFAULT_OAUTH_APP_ID_2 },
                            token = get(DISCORD_OAUTH2_ACCESS_TOKEN_2, "").ifBlank { fallbackToken },
                            index = 2,
                        ),
                    )
                }
                if (3 !in existingIndices) {
                    add(
                        OAuthApp(
                            id = OAuthApp.newId(),
                            label = "RPC App 3",
                            clientId = get(DISCORD_OAUTH2_APPLICATION_CLIENT_ID_3, "").ifBlank { DEFAULT_OAUTH_APP_ID_3 },
                            token = get(DISCORD_OAUTH2_ACCESS_TOKEN_3, "").ifBlank { fallbackToken },
                            index = 3,
                        ),
                    )
                }
            }
            if (missing.isNotEmpty()) {
                saveOAuthApps(existing + missing)
            }
            return existing + missing
        }

        if (get(OAUTH2_APPS_MIGRATED, false)) return emptyList()

        val migrated = listOf(
            OAuthApp(
                id = OAuthApp.newId(),
                label = "RPC App 1",
                clientId = get(DISCORD_OAUTH2_APPLICATION_CLIENT_ID, "").ifBlank { DEFAULT_OAUTH_APP_ID_1 },
                token = fallbackToken,
                refreshToken = get(DISCORD_OAUTH2_REFRESH_TOKEN, ""),
                expiresAt = get(DISCORD_OAUTH2_EXPIRES_AT, 0L),
                index = 1,
            ),
            OAuthApp(
                id = OAuthApp.newId(),
                label = "RPC App 2",
                clientId = get(DISCORD_OAUTH2_APPLICATION_CLIENT_ID_2, "").ifBlank { DEFAULT_OAUTH_APP_ID_2 },
                token = get(DISCORD_OAUTH2_ACCESS_TOKEN_2, "").ifBlank { fallbackToken },
                index = 2,
            ),
            OAuthApp(
                id = OAuthApp.newId(),
                label = "RPC App 3",
                clientId = get(DISCORD_OAUTH2_APPLICATION_CLIENT_ID_3, "").ifBlank { DEFAULT_OAUTH_APP_ID_3 },
                token = get(DISCORD_OAUTH2_ACCESS_TOKEN_3, "").ifBlank { fallbackToken },
                index = 3,
            ),
        )
        saveOAuthApps(migrated)
        set(OAUTH2_APPS_MIGRATED, true)
        return migrated
    }

    /** Persists the full list of [OAuthApp] configurations. */
    fun saveOAuthApps(apps: List<OAuthApp>) {
        set(OAUTH2_APPS, json.encodeToString(apps))
    }

    /** Appends a new [OAuthApp], assigning the next sequential index if needed. */
    fun addOAuthApp(app: OAuthApp) = synchronized(toggleLock) {
        val apps = getOAuthApps().toMutableList()
        val nextIndex = (apps.maxOfOrNull { it.index } ?: 0) + 1
        apps += if (app.index <= 0) app.copy(index = nextIndex) else app
        saveOAuthApps(apps)
    }

    /** Updates an existing [OAuthApp] matching [OAuthApp.id]. */
    fun updateOAuthApp(app: OAuthApp) = synchronized(toggleLock) {
        saveOAuthApps(getOAuthApps().map { if (it.id == app.id) app else it })
    }

    /** Removes an [OAuthApp] matching [appId]. */
    fun deleteOAuthApp(appId: String) = synchronized(toggleLock) {
        saveOAuthApps(getOAuthApps().filter { it.id != appId })
    }

    /** Returns all OAuth apps that have both a non-blank token and client ID. */
    fun getConfiguredOAuthApps(): List<OAuthAppCredential> =
        getOAuthApps()
            .filter { it.token.isNotBlank() && it.clientId.isNotBlank() }
            .map { OAuthAppCredential(it.index, it.token, it.clientId) }

    /** Returns the configured OAuth app for [index], or `null` if not configured. */
    fun getOAuthApp(index: Int): OAuthAppCredential? =
        getConfiguredOAuthApps().firstOrNull { it.index == index }

    /** Returns the number of configured OAuth apps. */
    fun getConfiguredOAuthAppCount(): Int = getConfiguredOAuthApps().size

    /** Returns `true` when [instanceId] refers to a built-in RPC slot. */
    fun isBuiltInInstance(instanceId: String?): Boolean =
        instanceId.isNullOrBlank() ||
                instanceId == RPC_INSTANCE_MEDIA ||
                instanceId == RPC_INSTANCE_MANUAL ||
                instanceId == RPC_INSTANCE_CUSTOM ||
                instanceId == "app_detection_rpc"

    /** Scopes [key] to [instanceId] when [instanceId] is a non-built-in clone ID. */
    fun scopedKey(key: String, instanceId: String?): String =
        if (isBuiltInInstance(instanceId)) key else "${key}__instance_$instanceId"

    /** Returns the Custom RPC JSON preference key for [instanceId]. */
    fun customRpcConfigKey(instanceId: String?): String =
        if (isBuiltInInstance(instanceId)) LAST_RUN_CUSTOM_RPC else "custom_rpc_instance_config_$instanceId"

    /** Returns the saved Custom RPC JSON configuration for [instanceId]. */
    fun getCustomRpcConfig(instanceId: String?): String =
        get(customRpcConfigKey(instanceId), "")

    /** Persists the Custom RPC JSON configuration for [instanceId]. */
    fun saveCustomRpcConfig(instanceId: String?, configJson: String) {
        set(customRpcConfigKey(instanceId), configJson)
    }

    /** Copies RPC type-specific settings from [sourceId] (or base prefs) to [targetId]. */
    fun cloneInstanceSettings(sourceId: String?, targetId: String, type: String) {
        when (type) {
            "custom_rpc" -> {
                if (sourceId != null) {
                    val sourceConfig = getCustomRpcConfig(sourceId).ifBlank {
                        get(LAST_RUN_CUSTOM_RPC, "")
                    }
                    if (sourceConfig.isNotBlank()) {
                        saveCustomRpcConfig(targetId, sourceConfig)
                    }
                }
            }
            "media_rpc" -> {
                val keysToCopy = listOf(
                    MEDIA_RPC_ARTIST_NAME,
                    MEDIA_RPC_ALBUM_NAME,
                    MEDIA_RPC_SHOW_COVER_ART,
                    MEDIA_RPC_APP_ICON,
                    MEDIA_RPC_SHOW_CHANNEL_ICON,
                    MEDIA_RPC_USE_APPS_RPC,
                    MEDIA_RPC_ENABLE_TIMESTAMPS,
                    MEDIA_RPC_HIDE_ON_PAUSE,
                    MEDIA_RPC_SHOW_PLAYBACK_STATE,
                    MEDIA_RPC_SHOW_SONG_AS_TITLE,
                    MEDIA_RPC_SHOW_APP_NAME_IN_DETAILS,
                    AUTO_ACTIVITY_TYPE,
                    MEDIA_RPC_ACTIVITY_TYPE,
                    ENABLED_MEDIA_APPS,
                    APP_ACTIVITY_TYPES,
                )
                copyScopedKeys(keysToCopy, sourceId, targetId)
            }
            "app_detection_rpc" -> {
                val keysToCopy = listOf(
                    APP_DETECTION_TEMPLATE_NAME,
                    APP_DETECTION_TEMPLATE_DETAILS,
                    APP_DETECTION_TEMPLATE_STATE,
                    APP_DETECTION_ENABLE_TIMESTAMPS,
                    APP_DETECTION_SHOW_APP_ICON,
                    APP_DETECTION_USE_BUTTONS,
                    APP_DETECTION_BUTTON1_TEXT,
                    APP_DETECTION_BUTTON1_URL,
                    APP_DETECTION_BUTTON2_TEXT,
                    APP_DETECTION_BUTTON2_URL,
                    APP_DETECTION_CUSTOM_APP_ID,
                    APP_DETECTION_USE_CUSTOM_APP_ID,
                    APP_DETECTION_STATUS,
                    APP_DETECTION_LARGE_IMAGE,
                    APP_DETECTION_SMALL_IMAGE,
                    APP_DETECTION_LARGE_TEXT,
                    APP_DETECTION_SMALL_TEXT,
                    APP_DETECTION_DETAILS_URL,
                    APP_DETECTION_STATE_URL,
                    APP_DETECTION_LARGE_URL,
                    APP_DETECTION_SMALL_URL,
                    APP_DETECTION_STREAM_URL,
                    APP_DETECTION_TIMESTAMP_CUSTOM_START,
                    APP_DETECTION_TIMESTAMP_CUSTOM_END,
                    APP_DETECTION_PARTY_ID,
                    APP_DETECTION_PARTY_CURRENT_SIZE,
                    APP_DETECTION_PARTY_MAX_SIZE,
                    APP_DETECTION_SECRETS_JOIN,
                    APP_DETECTION_SECRETS_SPECTATE,
                    APP_DETECTION_SECRETS_MATCH,
                    APP_DETECTION_FLAGS,
                    APP_DETECTION_ACTIVITY_TYPE,
                    APP_DETECTION_PLATFORM,
                    AUTO_ACTIVITY_TYPE,
                    APP_ACTIVITY_TYPES,
                )
                copyScopedKeys(keysToCopy, sourceId, targetId)
            }
            "manual_rpc" -> {
                val keysToCopy = listOf(
                    MANUAL_RPC_USE_MEDIA_RPC,
                    MANUAL_RPC_TEMPLATE_NAME,
                    MANUAL_RPC_TEMPLATE_DETAILS,
                    MANUAL_RPC_TEMPLATE_STATE,
                    MANUAL_RPC_SHOW_COVER_ART,
                    MANUAL_RPC_SHOW_APP_ICON,
                    MANUAL_RPC_SHOW_ARTIST_NAME,
                    MANUAL_RPC_SHOW_ALBUM_NAME,
                    MANUAL_RPC_SHOW_PLAYBACK_STATE,
                    MANUAL_RPC_ENABLE_TIMESTAMPS,
                    MANUAL_RPC_HIDE_ON_PAUSE,
                    MANUAL_RPC_PLATFORM,
                    MANUAL_RPC_USE_BUTTONS,
                    MANUAL_RPC_BUTTON1_TEXT,
                    MANUAL_RPC_BUTTON1_URL,
                    MANUAL_RPC_BUTTON2_TEXT,
                    MANUAL_RPC_BUTTON2_URL,
                    MANUAL_RPC_USE_CUSTOM_APP_ID,
                    MANUAL_RPC_APPLICATION_ID,
                    MANUAL_RPC_TIMESTAMP_MODE,
                    MANUAL_RPC_TIMESTAMP_CUSTOM_START,
                    MANUAL_RPC_TIMESTAMP_CUSTOM_END,
                    MANUAL_RPC_SHOW_SONG_AS_TITLE,
                    MANUAL_RPC_SHOW_APP_NAME_IN_DETAILS,
                    MANUAL_RPC_SHOW_CHANNEL_ICON,
                    MANUAL_RPC_TITLE_SOURCE,
                    MANUAL_RPC_ACTIVITY_TYPE,
                    MANUAL_RPC_STATUS,
                    MANUAL_RPC_LARGE_IMAGE,
                    MANUAL_RPC_SMALL_IMAGE,
                    MANUAL_RPC_ALBUM_NAME,
                    MANUAL_RPC_PLAYBACK_STATUS_TEXT,
                    MANUAL_RPC_LARGE_TEXT,
                    MANUAL_RPC_SMALL_TEXT,
                    MANUAL_RPC_STREAM_URL,
                    MANUAL_RPC_PARTY_CURRENT_SIZE,
                    MANUAL_RPC_PARTY_MAX_SIZE,
                    MANUAL_RPC_DETAILS_URL,
                    MANUAL_RPC_STATE_URL,
                    MANUAL_RPC_LARGE_URL,
                    MANUAL_RPC_SMALL_URL,
                    MANUAL_RPC_PARTY_ID,
                    MANUAL_RPC_SECRETS_JOIN,
                    MANUAL_RPC_SECRETS_SPECTATE,
                    MANUAL_RPC_SECRETS_MATCH,
                    MANUAL_RPC_FLAGS,
                    MANUAL_RPC_PARENT_APP_ID,
                    AUTO_ACTIVITY_TYPE,
                    ENABLED_EXPERIMENTAL_APPS,
                    APP_ACTIVITY_TYPES,
                )
                copyScopedKeys(keysToCopy, sourceId, targetId)
            }
        }
    }

    private fun copyScopedKeys(keys: List<String>, sourceId: String?, targetId: String) {
        for (key in keys) {
            val srcKey = scopedKey(key, sourceId)
            val value = _prefsState.value[srcKey] ?: _prefsState.value[key]
            if (value != null) {
                set(scopedKey(key, targetId), value)
            }
        }
    }

    /** Formats [token] for Discord authorization based on token format and connection method. */
    fun formatIdentifyToken(token: String): String {
        val trimmed = token.trim()
        if (trimmed.isBlank() || trimmed.startsWith("Bearer ")) return trimmed
        val isAccountToken = trimmed.count { it == '.' } >= 2 || trimmed.startsWith("mfa.")
        if (isAccountToken) return trimmed
        val method = get(RPC_CONNECTION_METHOD, RPC_CONNECTION_METHOD_OAUTH2)
        return if (method == RPC_CONNECTION_METHOD_OAUTH2) "Bearer $trimmed" else trimmed
    }

    /** Selects a configured OAuth app index by rotating through available apps using [ordinal]. */
    fun getRoundRobinOAuthIndex(ordinal: Int): Int {
        val apps = getConfiguredOAuthApps()
        if (apps.isEmpty()) return 1
        return apps[abs(ordinal) % apps.size].index
    }

    /** Returns the ordered set of currently active RPC instance IDs. */
    fun getActiveRpcInstanceIds(): Set<String> =
        get(ACTIVE_RPC_INSTANCES, "")
            .split(',')
            .map { it.trim() }
            .filterTo(LinkedHashSet()) { it.isNotEmpty() }

    /** Persists the set of active RPC instance IDs. */
    fun setActiveRpcInstanceIds(ids: Set<String>) {
        set(ACTIVE_RPC_INSTANCES, ids.joinToString(","))
    }

    /** Returns `true` if [packageName] is enabled in the Experimental/Manual RPC app list. */
    fun isExperimentalAppEnabled(packageName: String?, instanceId: String? = null): Boolean {
        if (packageName.isNullOrBlank()) return false
        val key = scopedKey(ENABLED_EXPERIMENTAL_APPS, instanceId)
        val raw = if (containsKey(key)) get(key, "[]") else get(ENABLED_EXPERIMENTAL_APPS, "[]")
        return packageName in decodeStringList(raw)
    }

    /** Toggles [pkg] inside the Experimental/Manual RPC app list for [instanceId]. */
    fun saveExperimentalAppToPrefs(pkg: String, instanceId: String? = null) =
        synchronized(toggleLock) {
            if (pkg.isBlank()) return@synchronized
            val key = scopedKey(ENABLED_EXPERIMENTAL_APPS, instanceId)
            val defaultApps = get(ENABLED_EXPERIMENTAL_APPS, "[]")
            val raw = if (containsKey(key)) get(key, "[]") else defaultApps
            val enabledPackages = decodeStringList(raw)
            if (!enabledPackages.remove(pkg)) {
                enabledPackages.add(pkg)
            }
            set(key, json.encodeToString(enabledPackages))
        }

    /** Replaces the Experimental/Manual RPC app list for [instanceId]. */
    fun setExperimentalAppsEnabled(packages: Collection<String>, instanceId: String? = null) {
        val key = scopedKey(ENABLED_EXPERIMENTAL_APPS, instanceId)
        set(key, json.encodeToString(packages.distinct()))
    }

    fun getLastOtaCheckMillis(): Long = get(LAST_OTA_CHECK_MILLIS, 0L)

    fun saveLastOtaCheckMillis(value: Long) { set(LAST_OTA_CHECK_MILLIS, value) }
}
