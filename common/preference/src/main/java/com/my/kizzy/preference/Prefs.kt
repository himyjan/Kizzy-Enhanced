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

package com.my.kizzy.preference

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.my.kizzy.domain.model.release.Release
import com.my.kizzy.domain.model.user.User
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.hours

object Prefs {

    private var dataStore: DataStore<Preferences>? = null

    /**
     * Synchronous mirror of the stored preferences.
     *
     * DataStore is asynchronous, but the whole app reads preferences through the
     * `Prefs[Key]` operator on the main thread. The mirror keeps that API
     * working without blocking on disk IO: every write updates the mirror
     * first and is persisted to disk in the background.
     */
    @PublishedApi
    internal val _prefsState: MutableStateFlow<Map<String, Any?>> = MutableStateFlow(emptyMap())
    val prefsState: StateFlow<Map<String, Any?>> = _prefsState.asStateFlow()

    /**
     * Completes once the synchronous mirror has been primed from disk.
     *
     * On a cold start the mirror is empty until DataStore has been read. Every
     * reader that decides whether a feature was enabled (for example the RPC
     * auto-start) has to wait for this, otherwise it only sees the defaults
     * and treats an enabled feature as disabled.
     */
    private val _initialized = CompletableDeferred<Unit>()
    val initialized: Deferred<Unit> get() = _initialized

    /** Suspends until [prefsState] contains the values that are stored on disk. */
    suspend fun awaitInitialized() = _initialized.await()

    /**
     * The keys that hold secrets and are therefore written to disk encrypted.
     *
     * The Discord token is the master key of the user's account, so it must not
     * be readable from the preferences file. Everything else is plain text.
     */
    private val SENSITIVE_KEYS = setOf(
        TOKEN,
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
    )

    /**
     * Encrypts the value of a sensitive key before it is written to disk.
     * Returns the value unchanged when the key is not sensitive or when the
     * encryption is not available.
     */
    private fun encodeForStorage(key: String, value: String): String {
        if (key !in SENSITIVE_KEYS) return value
        return SecurePrefs.encrypt(value) ?: value
    }

    /**
     * Decrypts the value of a sensitive key that was read from disk.
     */
    private fun decodeFromStorage(key: String, value: String): String {
        if (key !in SENSITIVE_KEYS) return value
        return SecurePrefs.decrypt(value)
    }

    operator fun set(key: String, value: Any?) = when (value) {
        null -> {
            removeAsync(key)
        }
        is String -> {
            _prefsState.update { it + (key to value) }
            launchDataStoreEdit {
                this[stringPreferencesKey(key)] = encodeForStorage(key, value)
            }
            Unit
        }
        is Int -> {
            _prefsState.update { it + (key to value) }
            launchDataStoreEdit {
                this[intPreferencesKey(key)] = value
            }
            Unit
        }
        is Boolean -> {
            _prefsState.update { it + (key to value) }
            launchDataStoreEdit {
                this[booleanPreferencesKey(key)] = value
            }
            Unit
        }
        is Float -> {
            _prefsState.update { it + (key to value) }
            launchDataStoreEdit {
                this[floatPreferencesKey(key)] = value
            }
            Unit
        }
        is Long -> {
            _prefsState.update { it + (key to value) }
            launchDataStoreEdit {
                this[longPreferencesKey(key)] = value
            }
            Unit
        }
        else -> {
            val str = value.toString()
            _prefsState.update { it + (key to str) }
            launchDataStoreEdit {
                this[stringPreferencesKey(key)] = encodeForStorage(key, str)
            }
            Unit
        }
    }

    inline operator fun <reified T : Any> get(
        key: String,
        defaultValue: T? = null,
    ): T {
        val stored = _prefsState.value[key]
        val result = when (T::class) {
            String::class -> (stored as? String) ?: (defaultValue as? String ?: "")
            Int::class -> (stored as? Int) ?: (defaultValue as? Int ?: -1)
            Boolean::class -> (stored as? Boolean) ?: (defaultValue as? Boolean ?: false)
            Float::class -> (stored as? Float) ?: (defaultValue as? Float ?: -1f)
            Long::class -> (stored as? Long) ?: (defaultValue as? Long ?: -1L)
            else -> stored ?: (defaultValue ?: "")
        }
        return result as T
    }

    suspend fun remove(key: String) {
        _prefsState.update { it - key }
        // Wait for the DataStore write to complete so that a cold reboot
        // does not resurrect a deleted key (e.g. TOKEN after logout).
        launchDataStoreEdit {
            // The value could have been stored under any of the typed keys, so
            // every one of them is removed.
            this.remove(stringPreferencesKey(key))
            this.remove(intPreferencesKey(key))
            this.remove(booleanPreferencesKey(key))
            this.remove(floatPreferencesKey(key))
            this.remove(longPreferencesKey(key))
        }.await()
    }

    /**
     * Fire-and-forget removal for non-coroutine contexts (e.g. UI click handlers).
     * Updates the in-memory state immediately and launches the DataStore write
     * without waiting for it to complete.
     */
    fun removeAsync(key: String) {
        _prefsState.update { it - key }
        launchDataStoreEdit {
            this.remove(stringPreferencesKey(key))
            this.remove(intPreferencesKey(key))
            this.remove(booleanPreferencesKey(key))
            this.remove(floatPreferencesKey(key))
            this.remove(longPreferencesKey(key))
        }
    }

    fun containsKey(key: String): Boolean {
        return _prefsState.value.containsKey(key)
    }

    /**
     * Runs [block] against the mutable preferences on a background thread.
     *
     * `edit` hands out a `MutablePreferences` receiver, so the block can both
     * write values and remove keys. Returns a deferred that completes when
     * write has been persisted to disk.
     */
    private fun launchDataStoreEdit(block: suspend MutablePreferences.() -> Unit): Deferred<Unit> {
        return CoroutineScope(Dispatchers.IO).async {
            dataStore?.edit(transform = block)
            return@async Unit
        }
    }

    internal fun initDataStore(context: Context) {
        if (dataStore != null) {
            // A second call must not leave a waiter hanging.
            _initialized.complete(Unit)
            return
        }
        try {
            // Prepare the encryption before the values are read, otherwise a
            // stored token would stay encrypted in the in-memory mirror.
            SecurePrefs.init(context)
            dataStore = context.appPreferencesDataStore
            // Prime the synchronous mirror with the values that are already
            // stored on disk, so the first reads do not return the defaults.
            CoroutineScope(Dispatchers.IO).launch {
                // Prime the synchronous mirror with values already on disk;
                // ignore failures so the UI never waits forever on defaults.
                if (runCatching {
                        dataStore?.data?.first()?.asMap()?.forEach { (key, value) ->
                            val name = key.name
                            val plain = if (value is String) decodeFromStorage(name, value) else value
                            _prefsState.update { it + (name to plain) }
                        }
                    }.isFailure) {
                }
                // Signal even when the read failed, so the UI never waits
                // forever on the default (pre-priming) values.
                _initialized.complete(Unit)
            }
        } catch (e: Exception) {
            // Storage could not be opened: keep the defaults, but never leave
            // the waiters (RPC restore, UI) hanging on a deferred that will
            // not complete.
            _initialized.complete(Unit)
        }
    }

    /**
     * The DataStore delegate. `preferencesDataStore` returns a property
     * delegate that creates (and caches) the DataStore for the given context.
     */
    private val Context.appPreferencesDataStore: DataStore<Preferences> by
    preferencesDataStore(name = "app_preferences")

    fun isAppEnabled(packageName: String?): Boolean {
        val apps = get(ENABLED_APPS, "[]")
        val enabledPackages: ArrayList<String> = Json.decodeFromString(apps)
        return enabledPackages.contains(packageName)
    }

    fun saveToPrefs(pkg: String) {
        val apps = get(ENABLED_APPS, "[]")
        val enabledPackages: ArrayList<String> = Json.decodeFromString(apps)
        if (enabledPackages.contains(pkg))
            enabledPackages.remove(pkg)
        else
            enabledPackages.add(pkg)
        set(ENABLED_APPS, Json.encodeToString(enabledPackages))
    }

    fun isMediaAppEnabled(packageName: String?, instanceId: String? = null): Boolean {
        if (packageName == null) return false
        val key = scopedKey(ENABLED_MEDIA_APPS, instanceId)
        if (!containsKey(key)) {
            if (!containsKey(ENABLED_MEDIA_APPS)) return true
            val baseApps = get(ENABLED_MEDIA_APPS, Json.encodeToString(predefinedMediaApps))
            return runCatching { Json.decodeFromString<List<String>>(baseApps) }.getOrDefault(emptyList()).contains(packageName)
        }
        val apps = get(key, Json.encodeToString(predefinedMediaApps))
        val enabledPackages: ArrayList<String> = try { Json.decodeFromString(apps) } catch (_: Exception) { arrayListOf() }
        return enabledPackages.contains(packageName)
    }

    fun saveMediaAppToPrefs(pkg: String, instanceId: String? = null) {
        val key = scopedKey(ENABLED_MEDIA_APPS, instanceId)
        val defaultApps = if (containsKey(ENABLED_MEDIA_APPS)) get(ENABLED_MEDIA_APPS, Json.encodeToString(predefinedMediaApps)) else Json.encodeToString(predefinedMediaApps)
        val apps = get(key, defaultApps)
        val enabledPackages: ArrayList<String> = try { Json.decodeFromString(apps) } catch (_: Exception) { arrayListOf() }
        if (enabledPackages.contains(pkg))
            enabledPackages.remove(pkg)
        else
            enabledPackages.add(pkg)
        set(key, Json.encodeToString(enabledPackages))
    }

    fun setMediaAppsEnabled(enabledPackages: Collection<String>, instanceId: String? = null) {
        val key = scopedKey(ENABLED_MEDIA_APPS, instanceId)
        set(key, Json.encodeToString(ArrayList(enabledPackages)))
    }

    fun getUser(): User? {
        val userJson = get(USER_DATA, "")
        return when {
            userJson.isNotEmpty() -> Json.decodeFromString(userJson)
            else -> null
        }
    }

    fun getSavedLatestRelease(): Release? {
        val json = get(LATEST_RELEASE, "")
        return when {
            json.isNotEmpty() -> Json.decodeFromString(json)
            else -> null
        }
    }

    fun saveLatestRelease(release: Release) {
        set(LATEST_RELEASE, Json.encodeToString(release))
    }

    fun getLastUpdateCheckMillis(): Long = get(LAST_UPDATE_CHECK_MILLIS, 0L)
    fun saveLastUpdateCheckMillis(millis: Long) {
        set(LAST_UPDATE_CHECK_MILLIS, millis)
    }

    fun checkAndAutoDeleteSavedImages() {
        val lastDeleted = get(
            key = LAST_DELETED,
            defaultValue = System.currentTimeMillis() - 24.hours.inWholeMilliseconds
        )
        val currentTime = System.currentTimeMillis()
        if (currentTime - lastDeleted > 24.hours.inWholeMilliseconds) {
            _prefsState.update { it - SAVED_IMAGES - SAVED_ARTWORK }
            launchDataStoreEdit {
                this.remove(stringPreferencesKey(SAVED_IMAGES))
                this.remove(stringPreferencesKey(SAVED_ARTWORK))
            }
            set(LAST_DELETED, currentTime)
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

    /** ID of the Console RPC preset that is currently selected. */
    const val CONSOLE_RPC_PRESET = "console_rpc_preset"

    /** JSON array with the presets the user created in the Console RPC tab. */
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
    const val MEDIA_RPC_SHOW_APP_NAME_IN_DETAILS = "media_rpc_show_app_name_in_details"
    const val MEDIA_RPC_MEDIA_BUTTON = "media_rpc_media_button"
    const val MEDIA_RPC_ARTIST_LINK = "media_rpc_artist_link"
    const val MEDIA_RPC_USE_APPS_RPC = "media_rpc_use_apps"
    const val MEDIA_RPC_ENABLED = "media_rpc_enabled"
    const val LAST_RUN_MEDIA_RPC = "last_run_media_rpc"
    const val LAST_RUN_MANUAL_RPC = "last_run_manual_rpc"

    /**
     * The RPC type the user last enabled, stored as the name of
     * `RpcManager.RpcType`. Restored after a cold start so the UI and the
     * service come back in the same state instead of all being off.
     */
    const val ACTIVE_RPC_TYPE = "active_rpc_type"

    /**
     * All RPC types the user currently has enabled, as a comma-separated list of
     * `RpcManager.RpcType` names. Multiple RPCs run in parallel, so a single
     * [ACTIVE_RPC_TYPE] cannot represent the real state. This is the source of
     * truth for restoring state and for the on/off switches.
     */
    const val ACTIVE_RPC_TYPES = "active_rpc_types"

    /**
     * User-created RPC instances on the home screen, stored as a JSON array of
     * RpcInstance objects. The 3 built-in instances (Media RPC, Manual RPC,
     * Custom RPC) are always present and are not stored here - only clones
     * the user creates.
     */
    const val HOME_RPC_INSTANCES = "home_rpc_instances"

    /**
     * IDs of the RPC instances that are currently enabled, as a comma-separated
     * list. Kept separate from [ACTIVE_RPC_TYPES] so two instances of the same
     * type can be on independently, each with its own gateway connection.
     */
    const val ACTIVE_RPC_INSTANCES = "active_rpc_instances"

    /** Fallback application IDs used when a user has not configured one. */
    const val DEFAULT_OAUTH_APP_ID_1 = "1571063796418744412"
    const val DEFAULT_OAUTH_APP_ID_2 = "1573725984845201438"
    const val DEFAULT_OAUTH_APP_ID_3 = "1573728208854065293"

    /**
     * All saved Discord OAuth2 applications, serialized as one JSON string.
     * Listed in SENSITIVE_KEYS so Tink encrypts the whole blob at rest.
     */
    const val OAUTH2_APPS = "oauth2_apps"
    const val OAUTH2_APPS_MIGRATED = "oauth2_apps_migrated"

    /** Whether the running CustomRpcService is in Console RPC mode. */
    const val CUSTOM_RPC_CONSOLE_MODE = "custom_rpc_console_mode"

    // Discord RPC connection method: "gateway" (default) or "oauth"
    const val RPC_CONNECTION_METHOD = "rpc_connection_method"
    const val RPC_CONNECTION_METHOD_GATEWAY = "gateway"
    const val RPC_CONNECTION_METHOD_OAUTH2 = "oauth"

    const val DISCORD_OAUTH2_APPLICATION_CLIENT_ID = "discord_oauth2_client_id"

    // Discord OAuth2 token storage (encrypted via SecurePrefs)
    const val DISCORD_OAUTH2_ACCESS_TOKEN = "discord_oauth_access_token"
    const val DISCORD_OAUTH2_REFRESH_TOKEN = "discord_oauth_refresh_token"
    const val DISCORD_OAUTH2_EXPIRES_AT = "discord_oauth_expires_at"
    const val DISCORD_OAUTH2_USER_ID = "discord_oauth_user_id"
    const val DISCORD_OAUTH2_USERNAME = "discord_oauth_username"

    // --- Multi-session RPC: up to 3 independent Discord application connections ---
    // Each session has its own application ID + OAuth2 token and its own gateway
    // WebSocket connection, so all enabled sessions send presence simultaneously
    // (Discord shows one activity per application ID).
    const val DISCORD_OAUTH2_ACCESS_TOKEN_2 = "discord_oauth_access_token_2"
    const val DISCORD_OAUTH2_ACCESS_TOKEN_3 = "discord_oauth_access_token_3"
    const val DISCORD_OAUTH2_APPLICATION_CLIENT_ID_2 = "discord_oauth2_client_id_2"
    const val DISCORD_OAUTH2_APPLICATION_CLIENT_ID_3 = "discord_oauth2_client_id_3"
    const val RPC_SESSION_2_ENABLED = "rpc_session_2_enabled"
    const val RPC_SESSION_3_ENABLED = "rpc_session_3_enabled"

    // Last.fm scrobbling settings
    const val LASTFM_API_KEY = "lastfm_api_key"
    const val LASTFM_SECRET = "lastfm_secret"
    const val LASTFM_USERNAME = "lastfm_username"
    const val LASTFM_PASSWORD = "lastfm_password"
    const val LASTFM_SESSION_KEY = "lastfm_session_key"
    const val LASTFM_ENABLED = "lastfm_enabled"
    const val LASTFM_ENABLE_TIMESTAMPS = "lastfm_enable_timestamps"
    const val LASTFM_SHOW_COVER_ART = "lastfm_show_cover_art"
    const val LASTFM_SHOW_PARTY_CURRENT = "lastfm_show_party_current"
    const val LASTFM_SHOW_PARTY_MAX = "lastfm_show_party_max"

    // Libre.fm scrobbling settings
    const val LIBREFM_API_KEY = "librefm_api_key"
    const val LIBREFM_SECRET = "librefm_secret"
    const val LIBREFM_USERNAME = "librefm_username"
    const val LIBREFM_PASSWORD = "librefm_password"
    const val LIBREFM_SESSION_KEY = "librefm_session_key"
    const val LIBREFM_ENABLED = "librefm_enabled"

    // ListenBrainz scrobbling settings
    const val LISTENBRAINZ_USER_TOKEN = "listenbrainz_user_token"
    const val LISTENBRAINZ_ENABLED = "listenbrainz_enabled"
    const val LISTENBRAINZ_ENABLE_TIMESTAMPS = "listenbrainz_enable_timestamps"
    const val LISTENBRAINZ_SHOW_COVER_ART = "listenbrainz_show_cover_art"
    const val LISTENBRAINZ_SHOW_PARTY_CURRENT = "listenbrainz_show_party_current"
    const val LISTENBRAINZ_SHOW_PARTY_MAX = "listenbrainz_show_party_max"

    const val USE_RPC_BUTTONS = "use_saved_rpc_buttons"
    const val RPC_BUTTONS_DATA = "saved_rpc_buttons_data"
    const val RPC_USE_LOW_RES_ICON = "use_low_res_app_icons"
    const val CONFIGS_DIRECTORY = "configs_directory"
    const val USE_IMGUR = "use_imgur"
    const val IMGUR_CLIENT_ID = "imgur_client_id"
    const val SAVED_IMAGES = "saved_images"
    const val SAVED_ARTWORK = "saved_artwork"

    // Timestamp (elapsedRealtime) of the last update check, used for cooldown.
    const val LAST_UPDATE_CHECK_MILLIS = "last_update_check_millis"

    // When enabled, Kizzy automatically checks for app updates on startup.
    // When disabled, updates are only checked when the user taps "Check for Update".
    const val AUTO_CHECK_UPDATE = "auto_check_update"

    // Default cover art for all RPC types when notification has no cover art
    const val RPC_DEFAULT_COVER_ART_LARGE = "rpc_default_cover_art_large"
    const val RPC_DEFAULT_COVER_ART_SMALL = "rpc_default_cover_art_small"

    // Global switch to hide cover art images across all RPC types (show text only)
    const val RPC_HIDE_COVER_ART = "rpc_hide_cover_art"

    // Discord Server Leaderboard settings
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
    const val THEME_COLOR = "theme_color"
    // Theme style: 0 = Kizzy (Monet seed/palette), 1 = Discord dark, 2 = Discord light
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
        "com.netflix.mediaclient",
        "com.kick.mobile",
        "tv.twitch.android.app",
        "com.mxtech.videoplayer.ad",
        "com.mxtech.videoplayer.pro",
        "com.google.android.apps.mediashell",
        "com.google.android.videos",
        "org.videolan.vlc"
    )

    const val MANUAL_RPC_USE_APPS_RPC = "manual_rpc_use_apps"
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
    const val MANUAL_RPC_TIMESTAMP_MODE = "manual_rpc_timestamp_mode"
    const val MANUAL_RPC_TIMESTAMP_CURRENT_START = "manual_rpc_timestamp_current_start"
    const val MANUAL_RPC_TIMESTAMP_CUSTOM_START = "manual_rpc_timestamp_custom_start"
    const val MANUAL_RPC_TIMESTAMP_CUSTOM_END = "manual_rpc_timestamp_custom_end"
    const val MANUAL_RPC_SHOW_SONG_AS_TITLE = "manual_rpc_show_song_as_title"
    const val MANUAL_RPC_SHOW_APP_NAME_IN_DETAILS = "manual_rpc_show_app_name_in_details"
    const val MANUAL_RPC_TITLE_SOURCE = "manual_rpc_title_source"

    // Advanced settings (matching Custom RPC / RpcConfig fields)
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

    // RPC link fields (details_url, state_url, large_url, small_url)
    const val MANUAL_RPC_DETAILS_URL = "manual_rpc_details_url"
    const val MANUAL_RPC_STATE_URL = "manual_rpc_state_url"
    const val MANUAL_RPC_LARGE_URL = "manual_rpc_large_url"
    const val MANUAL_RPC_SMALL_URL = "manual_rpc_small_url"

    fun saveAppActivityType(packageName: String, activityType: Int, instanceId: String? = null) {
        val key = scopedKey(APP_ACTIVITY_TYPES, instanceId)
        val map = getAppActivityTypes(instanceId).toMutableMap()
        map[packageName] = activityType
        set(key, Json.encodeToString(map))
    }

    fun clearAppActivityType(packageName: String, instanceId: String? = null) {
        val key = scopedKey(APP_ACTIVITY_TYPES, instanceId)
        val map = getAppActivityTypes(instanceId).toMutableMap()
        if (map.remove(packageName) != null) {
            set(key, Json.encodeToString(map))
        }
    }

    fun getAppActivityTypes(instanceId: String? = null): Map<String, Int> {
        val key = scopedKey(APP_ACTIVITY_TYPES, instanceId)
        val json = get(key, "")
        if (json.isNotBlank()) return decodeAppActivityTypes(json)

        if (key != APP_ACTIVITY_TYPES) {
            val baseJson = get(APP_ACTIVITY_TYPES, "")
            if (baseJson.isNotBlank()) return decodeAppActivityTypes(baseJson)
        }

        val legacy = decodeAppActivityTypes(get(MANUAL_RPC_APP_ACTIVITY_TYPES, "{}"))
        if (legacy.isNotEmpty()) {
            set(APP_ACTIVITY_TYPES, Json.encodeToString(legacy))
        }
        return legacy
    }

    private fun decodeAppActivityTypes(jsonString: String): Map<String, Int> = try {
        Json.decodeFromString<Map<String, Int>>(jsonString)
    } catch (_: Exception) {
        emptyMap()
    }

    /**
     * All RPC instances shown on the home screen: the 3 built-ins (always present,
     * not deletable) plus user-created clones (persisted here).
     */
    fun getHomeRpcInstances(): List<RpcInstance> {
        val json = get(HOME_RPC_INSTANCES, "")
        val clones = if (json.isNotBlank()) {
            try {
                Json.decodeFromString<List<RpcInstance>>(json)
            } catch (_: Exception) {
                emptyList()
            }
        } else emptyList()
        // Built-ins always come first and are never removed from the stored list.
        val builtInIds = BUILT_IN_INSTANCES.map { it.id }.toSet()
        val storedClones = clones.filter { it.id !in builtInIds }
        return BUILT_IN_INSTANCES + storedClones
    }

    /**
     * Persists only the user-created clones (built-ins are implicit and always
     * prepended on read). Called after add/delete/reorder of clones.
     */
    fun saveHomeRpcInstances(instances: List<RpcInstance>) {
        val builtInIds = BUILT_IN_INSTANCES.map { it.id }.toSet()
        val clones = instances.filter { it.id !in builtInIds }
        set(HOME_RPC_INSTANCES, Json.encodeToString(clones))
    }

    /**
     * Adds a clone of an existing instance type with a new label and id.
     * Clones settings from the base/built-in instance to ensure the new instance
     * has independent settings initialized with a working configuration.
     */
    fun addHomeRpcInstance(instance: RpcInstance) {
        val current = getHomeRpcInstances()
        saveHomeRpcInstances(current + instance)
        cloneInstanceSettings(sourceId = null, targetId = instance.id, type = instance.type)
    }

    /**
     * Deletes a user-created clone by id and removes all its scoped preferences.
     * Built-ins are never deleted.
     */
    fun deleteHomeRpcInstance(instanceId: String) {
        val builtInIds = BUILT_IN_INSTANCES.map { it.id }.toSet()
        if (instanceId in builtInIds) return
        val current = getHomeRpcInstances()
        saveHomeRpcInstances(current.filter { it.id != instanceId })
        val active = getActiveRpcInstanceIds()
        if (instanceId in active) {
            setActiveRpcInstanceIds(active - instanceId)
        }
        deleteScopedKeysForInstance(instanceId)
    }

    fun deleteScopedKeysForInstance(instanceId: String) {
        val suffix = "__instance_$instanceId"
        val customConfigKey = "custom_rpc_instance_config_$instanceId"
        val keysToRemove = _prefsState.value.keys.filter { it.endsWith(suffix) || it == customConfigKey }
        for (k in keysToRemove) {
            removeAsync(k)
        }
    }

    /**
     * Reorders the instances (built-ins stay first, clones keep relative order).
     */
    fun reorderHomeRpcInstances(instances: List<RpcInstance>) {
        saveHomeRpcInstances(instances)
    }

    /**
     * All saved Discord applications. Existing users' legacy slot-1/2/3
     * credentials are migrated into this list on first access.
     */
    fun getOAuthApps(): List<OAuthApp> {
        val json = get(OAUTH2_APPS, "")
        val existing = if (json.isNotBlank()) {
            try {
                Json.decodeFromString<List<OAuthApp>>(json)
            } catch (_: Exception) {
                emptyList()
            }
        } else emptyList()
        if (existing.isNotEmpty()) {
            // Ensure all 3 default app IDs are present even if an older
            // migration only saved slot 1.
            val existingIndices = existing.map { it.index }.toSet()
            val toAdd = mutableListOf<OAuthApp>()
            if (1 !in existingIndices) {
                toAdd += OAuthApp(
                    id = OAuthApp.newId(), label = "RPC App 1",
                    clientId = get(DISCORD_OAUTH2_APPLICATION_CLIENT_ID, "").ifBlank { DEFAULT_OAUTH_APP_ID_1 },
                    token = get(TOKEN, "").takeIf { it.isNotBlank() }
                        ?: get(DISCORD_OAUTH2_ACCESS_TOKEN, ""),
                    index = 1,
                )
            }
            if (2 !in existingIndices) {
                toAdd += OAuthApp(
                    id = OAuthApp.newId(), label = "RPC App 2",
                    clientId = get(DISCORD_OAUTH2_APPLICATION_CLIENT_ID_2, "").ifBlank { DEFAULT_OAUTH_APP_ID_2 },
                    token = get(DISCORD_OAUTH2_ACCESS_TOKEN_2, "")
                        .takeIf { it.isNotBlank() }
                        ?: get(TOKEN, "").takeIf { it.isNotBlank() }
                        ?: get(DISCORD_OAUTH2_ACCESS_TOKEN, ""),
                    index = 2,
                )
            }
            if (3 !in existingIndices) {
                toAdd += OAuthApp(
                    id = OAuthApp.newId(), label = "RPC App 3",
                    clientId = get(DISCORD_OAUTH2_APPLICATION_CLIENT_ID_3, "").ifBlank { DEFAULT_OAUTH_APP_ID_3 },
                    token = get(DISCORD_OAUTH2_ACCESS_TOKEN_3, "")
                        .takeIf { it.isNotBlank() }
                        ?: get(TOKEN, "").takeIf { it.isNotBlank() }
                        ?: get(DISCORD_OAUTH2_ACCESS_TOKEN, ""),
                    index = 3,
                )
            }
            if (toAdd.isNotEmpty()) {
                saveOAuthApps(existing + toAdd)
            }
            return existing + toAdd
        }
        if (get(OAUTH2_APPS_MIGRATED, false)) return emptyList()

        val legacy = mutableListOf<OAuthApp>()
        // Always register all 3 default Discord app IDs so parallel RPC
        // instances can be spread across them even when only slot 1 has an
        // OAuth token. Slots 2/3 fall back to the main token when no separate
        // OAuth token is configured.
        legacy += OAuthApp(
            id = OAuthApp.newId(),
            label = "RPC App 1",
            clientId = get(DISCORD_OAUTH2_APPLICATION_CLIENT_ID, "").ifBlank { DEFAULT_OAUTH_APP_ID_1 },
            token = get(TOKEN, "").takeIf { it.isNotBlank() }
                ?: get(DISCORD_OAUTH2_ACCESS_TOKEN, ""),
            refreshToken = get(DISCORD_OAUTH2_REFRESH_TOKEN, ""),
            expiresAt = get(DISCORD_OAUTH2_EXPIRES_AT, 0L),
            index = 1,
        )
        legacy += OAuthApp(
            id = OAuthApp.newId(),
            label = "RPC App 2",
            clientId = get(DISCORD_OAUTH2_APPLICATION_CLIENT_ID_2, "").ifBlank { DEFAULT_OAUTH_APP_ID_2 },
            token = get(DISCORD_OAUTH2_ACCESS_TOKEN_2, "")
                .takeIf { it.isNotBlank() }
                ?: get(TOKEN, "").takeIf { it.isNotBlank() }
                ?: get(DISCORD_OAUTH2_ACCESS_TOKEN, ""),
            index = 2,
        )
        legacy += OAuthApp(
            id = OAuthApp.newId(),
            label = "RPC App 3",
            clientId = get(DISCORD_OAUTH2_APPLICATION_CLIENT_ID_3, "").ifBlank { DEFAULT_OAUTH_APP_ID_3 },
            token = get(DISCORD_OAUTH2_ACCESS_TOKEN_3, "")
                .takeIf { it.isNotBlank() }
                ?: get(TOKEN, "").takeIf { it.isNotBlank() }
                ?: get(DISCORD_OAUTH2_ACCESS_TOKEN, ""),
            index = 3,
        )
        saveOAuthApps(legacy)
        set(OAUTH2_APPS_MIGRATED, true)
        return legacy
    }

    fun saveOAuthApps(apps: List<OAuthApp>) {
        set(OAUTH2_APPS, Json.encodeToString(apps))
    }

    fun addOAuthApp(app: OAuthApp) {
        val apps = getOAuthApps().toMutableList()
        val nextIndex = (apps.maxOfOrNull { it.index } ?: 0) + 1
        apps += if (app.index <= 0) app.copy(index = nextIndex) else app
        saveOAuthApps(apps)
    }

    fun updateOAuthApp(app: OAuthApp) {
        saveOAuthApps(getOAuthApps().map { if (it.id == app.id) app else it })
    }

    fun deleteOAuthApp(appId: String) {
        saveOAuthApps(getOAuthApps().filter { it.id != appId })
    }

    /**
     * Every authenticated OAuth2 application, used to spread parallel RPC
     * instances evenly across available token/application-ID pairs.
     */
    fun getConfiguredOAuthApps(): List<OAuthAppCredential> =
        getOAuthApps()
            .filter { it.token.isNotBlank() && it.clientId.isNotBlank() }
            .map { OAuthAppCredential(it.index, it.token, it.clientId) }

    /** Returns the configured app for [index], or null when that slot has none. */
    fun getOAuthApp(index: Int): OAuthAppCredential? =
        getConfiguredOAuthApps().firstOrNull { it.index == index }

    fun getConfiguredOAuthAppCount(): Int = getConfiguredOAuthApps().size

    /**
     * Formats a saved token exactly like KizzyRPC.refreshFromPrefs() does:
     * social-sdk OAuth2 tokens go out as "Bearer <token>", gateway account
     * tokens are sent raw. Needed by every independent socket because the
     * broadcast socket cannot refresh its IDENTIFY properties later.
     */
    /**
     * Checks if the given [instanceId] corresponds to a built-in instance (null, blank, or one of the 3 built-in IDs).
     */
    fun isBuiltInInstance(instanceId: String?): Boolean =
        instanceId.isNullOrBlank() ||
                instanceId == RPC_INSTANCE_MEDIA ||
                instanceId == RPC_INSTANCE_MANUAL ||
                instanceId == RPC_INSTANCE_CUSTOM ||
                instanceId == RPC_INSTANCE_APP_DETECTION

    /**
     * Instance-scoped preference key. Clones keep their own copy of a setting;
     * built-ins keep the original key for backwards compatibility.
     */
    fun scopedKey(key: String, instanceId: String?): String =
        if (isBuiltInInstance(instanceId)) key else "${key}__instance_${instanceId}"

    /** Custom RPC config key for one home instance (null / built-in uses LAST_RUN_CUSTOM_RPC). */
    fun customRpcConfigKey(instanceId: String?): String =
        if (isBuiltInInstance(instanceId)) LAST_RUN_CUSTOM_RPC else "custom_rpc_instance_config_$instanceId"

    fun getCustomRpcConfig(instanceId: String?): String =
        get(customRpcConfigKey(instanceId), "")

    fun saveCustomRpcConfig(instanceId: String?, configJson: String) {
        set(customRpcConfigKey(instanceId), configJson)
    }

    /**
     * Clones all settings from [sourceId] (defaulting to built-in) to a newly created clone [targetId].
     * Ensures new instances have functional defaults while keeping their data completely independent.
     */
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
                // Clones starting from built-in (sourceId == null) begin with empty
                // config and use their own scoped key custom_rpc_instance_config_<id>.
                // Do not copy LAST_RUN_CUSTOM_RPC into clones.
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
                for (k in keysToCopy) {
                    val srcKey = scopedKey(k, sourceId)
                    val valToCopy = _prefsState.value[srcKey] ?: _prefsState.value[k]
                    if (valToCopy != null) {
                        set(scopedKey(k, targetId), valToCopy)
                    }
                }
            }
            "manual_rpc" -> {
                val keysToCopy = listOf(
                    MANUAL_RPC_USE_APPS_RPC,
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
                    AUTO_ACTIVITY_TYPE,
                    ENABLED_EXPERIMENTAL_APPS,
                    APP_ACTIVITY_TYPES,
                )
                for (k in keysToCopy) {
                    val srcKey = scopedKey(k, sourceId)
                    val valToCopy = _prefsState.value[srcKey] ?: _prefsState.value[k]
                    if (valToCopy != null) {
                        set(scopedKey(k, targetId), valToCopy)
                    }
                }
            }
        }
    }

    /**
     * Formats a token for Gateway IDENTIFY:
     *   - OAuth2 method -> Bearer <token>
     *   - Gateway method  -> raw account token (id.timestamp.hmac) or bot token
     * Account tokens (2+ dots or mfa. prefix) are sent raw; OAuth2 bearer tokens
     * are wrapped as "Bearer <token>" so Discord accepts them at IDENTIFY.
     */
    fun formatIdentifyToken(token: String): String {
        val trimmed = token.trim()
        if (trimmed.isBlank() || trimmed.startsWith("Bearer ")) return trimmed
        val isAccountToken = trimmed.count { it == '.' } >= 2 || trimmed.startsWith("mfa.")
        if (isAccountToken) return trimmed
        val method = get(RPC_CONNECTION_METHOD, RPC_CONNECTION_METHOD_OAUTH2)
        return if (method == RPC_CONNECTION_METHOD_OAUTH2) "Bearer $trimmed" else trimmed
    }

    /** Picks an app index for the [ordinal]-th instance, cycling through all apps. */
    fun getRoundRobinOAuthIndex(ordinal: Int): Int {
        val apps = getConfiguredOAuthApps()
        if (apps.isEmpty()) return 1
        return apps[ kotlin.math.abs(ordinal) % apps.size ].index
    }

    fun getActiveRpcInstanceIds(): Set<String> =
        get(ACTIVE_RPC_INSTANCES, "").split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    fun setActiveRpcInstanceIds(ids: Set<String>) {
        set(ACTIVE_RPC_INSTANCES, ids.joinToString(","))
    }

    fun isExperimentalAppEnabled(packageName: String?, instanceId: String? = null): Boolean {
        if (packageName == null) return false
        val key = scopedKey(ENABLED_EXPERIMENTAL_APPS, instanceId)
        val apps = if (containsKey(key)) get(key, "[]") else get(ENABLED_EXPERIMENTAL_APPS, "[]")
        val enabledPackages: ArrayList<String> = try { Json.decodeFromString(apps) } catch (_: Exception) { arrayListOf() }
        return enabledPackages.contains(packageName)
    }

    fun saveExperimentalAppToPrefs(pkg: String, instanceId: String? = null) {
        val key = scopedKey(ENABLED_EXPERIMENTAL_APPS, instanceId)
        val defaultApps = get(ENABLED_EXPERIMENTAL_APPS, "[]")
        val apps = if (containsKey(key)) get(key, "[]") else defaultApps
        val enabledPackages: ArrayList<String> = try { Json.decodeFromString(apps) } catch (_: Exception) { arrayListOf() }
        if (enabledPackages.contains(pkg))
            enabledPackages.remove(pkg)
        else
            enabledPackages.add(pkg)
        set(key, Json.encodeToString(enabledPackages))
    }

    fun setExperimentalAppsEnabled(packages: List<String>, instanceId: String? = null) {
        val key = scopedKey(ENABLED_EXPERIMENTAL_APPS, instanceId)
        set(key, Json.encodeToString(packages.toMutableList()))
    }
}