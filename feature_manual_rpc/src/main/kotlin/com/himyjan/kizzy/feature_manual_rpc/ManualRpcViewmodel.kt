package com.himyjan.kizzy.feature_manual_rpc

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.himyjan.kizzy.data.get_current_data.media.GetCurrentPlayingMediaAll
import com.himyjan.kizzy.data.rpc.ActivityTypeResolver
import com.himyjan.kizzy.data.rpc.ConsoleGameCatalog
import com.himyjan.kizzy.data.rpc.RpcImage
import com.himyjan.kizzy.data.utils.getInstalledApps
import com.himyjan.kizzy.domain.model.Game
import com.himyjan.kizzy.domain.model.Resource
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.domain.use_case.get_games.GetGamesUseCase
import com.himyjan.kizzy.domain.use_case.upload_galleryImage.UploadGalleryImageUseCase
import com.himyjan.kizzy.feature_rpc_base.AppUtils
import com.himyjan.kizzy.feature_rpc_base.Constants
import com.himyjan.kizzy.feature_rpc_base.services.ManualRpcService
import com.himyjan.kizzy.preference.Prefs
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ManualRpcViewmodel.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ManualRpcViewmodel.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ManualRpcViewmodel.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */



@HiltViewModel(assistedFactory = ManualRpcViewmodel.Factory::class)
class ManualRpcViewmodel @AssistedInject constructor(
    @ApplicationContext private val context: Context,
    private val uploadGalleryImageUseCase: UploadGalleryImageUseCase,
    private val getCurrentPlayingMediaAll: GetCurrentPlayingMediaAll,
    private val getGamesUseCase: GetGamesUseCase,
    @Assisted private val instanceId: String?,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(instanceId: String?): ManualRpcViewmodel
    }

    private fun key(prefKey: String) = Prefs.scopedKey(prefKey, instanceId)

    private val _uiState = MutableStateFlow(
        UiState(
            instanceId = instanceId,
            isAppsLoading = true,
            isMediaRpcPartEnabled = Prefs[key(Prefs.MANUAL_RPC_USE_MEDIA_RPC), true],
            templateName = Prefs[key(Prefs.MANUAL_RPC_TEMPLATE_NAME), ""],
            templateDetails = Prefs[key(Prefs.MANUAL_RPC_TEMPLATE_DETAILS), ""],
            templateState = Prefs[key(Prefs.MANUAL_RPC_TEMPLATE_STATE), ""],
            showCoverArt = Prefs[key(Prefs.MANUAL_RPC_SHOW_COVER_ART), false],
            showAppIcon = Prefs[key(Prefs.MANUAL_RPC_SHOW_APP_ICON), false],
            showArtistName = Prefs[key(Prefs.MANUAL_RPC_SHOW_ARTIST_NAME), true],
            showAlbumName = Prefs[key(Prefs.MANUAL_RPC_SHOW_ALBUM_NAME), true],
            showPlaybackState = Prefs[key(Prefs.MANUAL_RPC_SHOW_PLAYBACK_STATE), false],
            enableTimestamps = Prefs[key(Prefs.MANUAL_RPC_ENABLE_TIMESTAMPS), false],
            hideOnPause = Prefs[key(Prefs.MANUAL_RPC_HIDE_ON_PAUSE), false],
            platform = Prefs[key(Prefs.MANUAL_RPC_PLATFORM), ""],
            buttonsEnabled = Prefs[key(Prefs.MANUAL_RPC_USE_BUTTONS), false],
            button1Text = Prefs[key(Prefs.MANUAL_RPC_BUTTON1_TEXT), ""],
            button1Url = Prefs[key(Prefs.MANUAL_RPC_BUTTON1_URL), ""],
            button2Text = Prefs[key(Prefs.MANUAL_RPC_BUTTON2_TEXT), ""],
            button2Url = Prefs[key(Prefs.MANUAL_RPC_BUTTON2_URL), ""],
            useCustomAppId = Prefs[key(Prefs.MANUAL_RPC_USE_CUSTOM_APP_ID), false],
            applicationId = Prefs[key(Prefs.MANUAL_RPC_APPLICATION_ID), ""],
            timestampMode = Prefs[key(Prefs.MANUAL_RPC_TIMESTAMP_MODE), "default"],
            customTimestampStart = Prefs[key(Prefs.MANUAL_RPC_TIMESTAMP_CUSTOM_START), ""],
            customTimestampEnd = Prefs[key(Prefs.MANUAL_RPC_TIMESTAMP_CUSTOM_END), ""],
            showSongAsTitle = Prefs[key(Prefs.MANUAL_RPC_SHOW_SONG_AS_TITLE), false],
            showAppNameInDetails = Prefs[key(Prefs.MANUAL_RPC_SHOW_APP_NAME_IN_DETAILS), false],
            showChannelIcon = Prefs[key(Prefs.MANUAL_RPC_SHOW_CHANNEL_ICON), false],
            showLyrics = Prefs[key(Prefs.MANUAL_RPC_SHOW_LYRICS), false],
            titleSource = Prefs[key(Prefs.MANUAL_RPC_TITLE_SOURCE), "title"],

            // Advanced settings
            activityType = Prefs[key(Prefs.MANUAL_RPC_ACTIVITY_TYPE), ""],
            status = Prefs[key(Prefs.MANUAL_RPC_STATUS), "online"],
            largeImage = Prefs[key(Prefs.MANUAL_RPC_LARGE_IMAGE), ""],
            smallImage = Prefs[key(Prefs.MANUAL_RPC_SMALL_IMAGE), ""],
            albumName = Prefs[key(Prefs.MANUAL_RPC_ALBUM_NAME), ""],
            playbackStatusText = Prefs[key(Prefs.MANUAL_RPC_PLAYBACK_STATUS_TEXT), ""],
            streamUrl = Prefs[key(Prefs.MANUAL_RPC_STREAM_URL), ""],
            partyCurrentSize = Prefs[key(Prefs.MANUAL_RPC_PARTY_CURRENT_SIZE), ""],
            partyMaxSize = Prefs[key(Prefs.MANUAL_RPC_PARTY_MAX_SIZE), ""],
            detailsUrl = Prefs[key(Prefs.MANUAL_RPC_DETAILS_URL), ""],
            stateUrl = Prefs[key(Prefs.MANUAL_RPC_STATE_URL), ""],
            largeUrl = Prefs[key(Prefs.MANUAL_RPC_LARGE_URL), ""],
            smallUrl = Prefs[key(Prefs.MANUAL_RPC_SMALL_URL), ""],
        )
    )
    val uiState = _uiState.asStateFlow()

    init {
        // Earlier builds switched cover art off when Show App Icon was enabled, which
        // made the large image show the app logo instead of the track thumbnail. Repair
        // that saved state: cover art is the primary large image, the icon is a fallback.
        if (_uiState.value.showAppIcon && !_uiState.value.showCoverArt) {
            Prefs[key(Prefs.MANUAL_RPC_SHOW_COVER_ART)] = true
            _uiState.update { it.copy(showCoverArt = true) }
        }
        loadInstalledApps()
        loadGamePresets()
        startPreviewMediaPolling()
    }

    /**
     * Periodically refreshes a live media snapshot so the editor preview's {{media_*}}
     * tokens and artwork track the song actually playing. Uses the same Notification
     * Listener component as the RPC services so active sessions are visible.
     */
    private fun startPreviewMediaPolling() {
        viewModelScope.launch(Dispatchers.IO) {
            while (true) {
                try {
                    if (!kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!.isActive) break
                    val snapshot = readLivePreviewMedia()
                    _uiState.update {
                        it.copy(
                            previewMediaTitle = snapshot.title,
                            previewMediaArtist = snapshot.artist,
                            previewMediaAlbum = snapshot.album,
                            previewAppName = snapshot.appName,
                            previewCoverArtUrl = snapshot.coverArtUrl,
                            previewSmallImageUrl = snapshot.smallImageUrl,
                        )
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Media access can be revoked; keep the last snapshot rather than crash.
                }
                delay(1000)
            }
        }
    }

    private data class PreviewMediaSnapshot(
        val title: String = "",
        val artist: String = "",
        val album: String = "",
        val appName: String = "",
        val coverArtUrl: String? = null,
        val smallImageUrl: String? = null,
    )

    private suspend fun readLivePreviewMedia(): PreviewMediaSnapshot {
        val rich = getCurrentPlayingMediaAll.invoke()
        val rawMetadata = readActiveSessionMetadata()
        return PreviewMediaSnapshot(
            title = rich.title.orEmpty().ifBlank {
                rawMetadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
            },
            artist = rich.artist.orEmpty().ifBlank {
                rawMetadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
            },
            album = rich.album.orEmpty().ifBlank {
                rawMetadata?.getString(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
            },
            appName = rich.appName.orEmpty(),
            coverArtUrl = rawMetadata?.getString(MediaMetadata.METADATA_KEY_ART_URI)
                ?.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
                ?: rich.coverArt?.let { imageUrl(it) },
            smallImageUrl = rich.smallImage?.let { imageUrl(it) },
        )
    }

    private fun imageUrl(image: RpcImage): String? = when (image) {
        is RpcImage.ExternalImage -> image.image
        is RpcImage.DiscordImage -> image.image
        else -> null
    }

    private fun readActiveSessionMetadata(): MediaMetadata? = try {
        val manager = context.getSystemService(MediaSessionManager::class.java)
        val component = ComponentName(context, com.himyjan.kizzy.feature_rpc_base.services.NotificationListener::class.java)
        manager?.getActiveSessions(component)
            ?.firstOrNull { it.metadata != null }
            ?.metadata
    } catch (_: Exception) {
        null
    }

    private fun loadInstalledApps() {
        viewModelScope.launch(Dispatchers.Default) {
            val appList = getInstalledApps(
                context = context,
                isEnabled = { pkg -> Prefs.isExperimentalAppEnabled(pkg, instanceId) }
            )
            val enabledApps = appList.associate { it.pkg to it.isChecked }
            val savedActivityTypes = Prefs.getAppActivityTypes(instanceId)
            val appActivityTypes = appList
                .mapNotNull { app -> savedActivityTypes[app.pkg]?.let { app.pkg to it } }
                .toMap()
            _uiState.update {
                it.copy(
                    installedApps = appList,
                    enabledApps = enabledApps,
                    appActivityTypes = appActivityTypes,
                    isAppsLoading = false,
                    isAutoActivityTypeEnabled = Prefs[key(Prefs.AUTO_ACTIVITY_TYPE), true]
                )
            }
        }
    }

    private fun restartServiceIfRunning() {
        if (!AppUtils.manualRpcRunning()) return
        val targetId = instanceId ?: com.himyjan.kizzy.preference.RPC_INSTANCE_MANUAL
        val intent = Intent(context, ManualRpcService::class.java).apply {
            action = Constants.ACTION_RESTART_SERVICE
            putExtra(Constants.EXTRA_INSTANCE_ID, targetId)
        }
        try {
            context.startService(intent)
        } catch (_: Exception) {
        }
    }

    /** Loads the console/PC game catalog for the self-instance preset picker. */
    private fun loadGamePresets() {
        viewModelScope.launch {
            getGamesUseCase().collect { result ->
                when (result) {
                    is Resource.Loading -> _uiState.update { it.copy(gamePresetsLoading = true) }
                    is Resource.Success -> _uiState.update {
                        it.copy(gamePresets = result.data.orEmpty(), gamePresetsLoading = false)
                    }
                    is Resource.Error -> _uiState.update { it.copy(gamePresetsLoading = false) }
                }
            }
        }
    }

    /**
     * Applies a full [RpcConfig] into this instance's override fields. Every write goes
     * through [key], so a sibling clone's scoped preferences are never touched.
     */
    private fun applyOverridesFromConfig(config: RpcConfig) {
        val mode = if (config.timestampsStart.isNotBlank() || config.timestampsStop.isNotBlank()) {
            "custom"
        } else {
            "default"
        }
        Prefs[key(Prefs.MANUAL_RPC_TEMPLATE_NAME)] = config.name
        Prefs[key(Prefs.MANUAL_RPC_TEMPLATE_DETAILS)] = config.details
        Prefs[key(Prefs.MANUAL_RPC_TEMPLATE_STATE)] = config.state
        Prefs[key(Prefs.MANUAL_RPC_ACTIVITY_TYPE)] = config.type
        Prefs[key(Prefs.MANUAL_RPC_STATUS)] = config.status?.takeIf { it.isNotBlank() } ?: "online"
        Prefs[key(Prefs.MANUAL_RPC_LARGE_IMAGE)] = config.largeImage
        Prefs[key(Prefs.MANUAL_RPC_SMALL_IMAGE)] = config.smallImage
        Prefs[key(Prefs.MANUAL_RPC_ALBUM_NAME)] = config.largeText
        Prefs[key(Prefs.MANUAL_RPC_PLAYBACK_STATUS_TEXT)] = config.smallText
        Prefs[key(Prefs.MANUAL_RPC_STREAM_URL)] = config.url
        Prefs[key(Prefs.MANUAL_RPC_DETAILS_URL)] = config.detailsUrl
        Prefs[key(Prefs.MANUAL_RPC_STATE_URL)] = config.stateUrl
        Prefs[key(Prefs.MANUAL_RPC_LARGE_URL)] = config.largeUrl
        Prefs[key(Prefs.MANUAL_RPC_SMALL_URL)] = config.smallUrl
        Prefs[key(Prefs.MANUAL_RPC_PARTY_CURRENT_SIZE)] = config.partyCurrentSize
        Prefs[key(Prefs.MANUAL_RPC_PARTY_MAX_SIZE)] = config.partyMaxSize
        Prefs[key(Prefs.MANUAL_RPC_USE_BUTTONS)] =
            config.button1.isNotBlank() || config.button2.isNotBlank()
        Prefs[key(Prefs.MANUAL_RPC_BUTTON1_TEXT)] = config.button1
        Prefs[key(Prefs.MANUAL_RPC_BUTTON1_URL)] = config.button1link
        Prefs[key(Prefs.MANUAL_RPC_BUTTON2_TEXT)] = config.button2
        Prefs[key(Prefs.MANUAL_RPC_BUTTON2_URL)] = config.button2link
        Prefs[key(Prefs.MANUAL_RPC_PLATFORM)] = config.platform
        Prefs[key(Prefs.MANUAL_RPC_USE_CUSTOM_APP_ID)] = config.useCustomAppId
        Prefs[key(Prefs.MANUAL_RPC_APPLICATION_ID)] = config.applicationId
        Prefs[key(Prefs.MANUAL_RPC_ENABLE_TIMESTAMPS)] = config.enableTimestamps
        Prefs[key(Prefs.MANUAL_RPC_TIMESTAMP_MODE)] = mode
        Prefs[key(Prefs.MANUAL_RPC_TIMESTAMP_CUSTOM_START)] = config.timestampsStart
        Prefs[key(Prefs.MANUAL_RPC_TIMESTAMP_CUSTOM_END)] = config.timestampsStop

        _uiState.update { state ->
            state.copy(
                templateName = config.name,
                templateDetails = config.details,
                templateState = config.state,
                activityType = config.type,
                status = config.status?.takeIf { it.isNotBlank() } ?: "online",
                largeImage = config.largeImage,
                smallImage = config.smallImage,
                albumName = config.largeText,
                playbackStatusText = config.smallText,
                streamUrl = config.url,
                detailsUrl = config.detailsUrl,
                stateUrl = config.stateUrl,
                largeUrl = config.largeUrl,
                smallUrl = config.smallUrl,
                partyCurrentSize = config.partyCurrentSize,
                partyMaxSize = config.partyMaxSize,
                buttonsEnabled = config.button1.isNotBlank() || config.button2.isNotBlank(),
                button1Text = config.button1,
                button1Url = config.button1link,
                button2Text = config.button2,
                button2Url = config.button2link,
                platform = config.platform,
                useCustomAppId = config.useCustomAppId,
                applicationId = config.applicationId,
                enableTimestamps = config.enableTimestamps,
                timestampMode = mode,
                customTimestampStart = config.timestampsStart,
                customTimestampEnd = config.timestampsStop,
            )
        }
        restartServiceIfRunning()
    }

    /** Clears every override belonging to THIS instance and resets its UI fields. */
    private fun clearAllOverrides() {
        val stringKeys = listOf(
            Prefs.MANUAL_RPC_TEMPLATE_NAME,
            Prefs.MANUAL_RPC_TEMPLATE_DETAILS,
            Prefs.MANUAL_RPC_TEMPLATE_STATE,
            Prefs.MANUAL_RPC_ACTIVITY_TYPE,
            Prefs.MANUAL_RPC_LARGE_IMAGE,
            Prefs.MANUAL_RPC_SMALL_IMAGE,
            Prefs.MANUAL_RPC_ALBUM_NAME,
            Prefs.MANUAL_RPC_PLAYBACK_STATUS_TEXT,
            Prefs.MANUAL_RPC_STREAM_URL,
            Prefs.MANUAL_RPC_DETAILS_URL,
            Prefs.MANUAL_RPC_STATE_URL,
            Prefs.MANUAL_RPC_LARGE_URL,
            Prefs.MANUAL_RPC_SMALL_URL,
            Prefs.MANUAL_RPC_PARTY_CURRENT_SIZE,
            Prefs.MANUAL_RPC_PARTY_MAX_SIZE,
            Prefs.MANUAL_RPC_BUTTON1_TEXT,
            Prefs.MANUAL_RPC_BUTTON1_URL,
            Prefs.MANUAL_RPC_BUTTON2_TEXT,
            Prefs.MANUAL_RPC_BUTTON2_URL,
            Prefs.MANUAL_RPC_PLATFORM,
            Prefs.MANUAL_RPC_APPLICATION_ID,
            Prefs.MANUAL_RPC_TIMESTAMP_CUSTOM_START,
            Prefs.MANUAL_RPC_TIMESTAMP_CUSTOM_END,
            Prefs.MANUAL_RPC_PARTY_ID,
            Prefs.MANUAL_RPC_SECRETS_JOIN,
            Prefs.MANUAL_RPC_SECRETS_SPECTATE,
            Prefs.MANUAL_RPC_SECRETS_MATCH,
            Prefs.MANUAL_RPC_FLAGS,
            Prefs.MANUAL_RPC_PARENT_APP_ID,
        )
        stringKeys.forEach { Prefs[key(it)] = "" }
        listOf(
            Prefs.MANUAL_RPC_USE_BUTTONS,
            Prefs.MANUAL_RPC_USE_CUSTOM_APP_ID,
            Prefs.MANUAL_RPC_HIDE_ON_PAUSE,
            Prefs.MANUAL_RPC_SHOW_SONG_AS_TITLE,
            Prefs.MANUAL_RPC_SHOW_APP_NAME_IN_DETAILS,
            Prefs.MANUAL_RPC_SHOW_CHANNEL_ICON,
        ).forEach { Prefs[key(it)] = false }
        Prefs[key(Prefs.MANUAL_RPC_STATUS)] = "online"
        Prefs[key(Prefs.MANUAL_RPC_TIMESTAMP_MODE)] = "default"

        _uiState.update { state ->
            state.copy(
                templateName = "",
                templateDetails = "",
                templateState = "",
                activityType = "",
                status = "online",
                largeImage = "",
                smallImage = "",
                albumName = "",
                playbackStatusText = "",
                streamUrl = "",
                detailsUrl = "",
                stateUrl = "",
                largeUrl = "",
                smallUrl = "",
                partyCurrentSize = "",
                partyMaxSize = "",
                buttonsEnabled = false,
                button1Text = "",
                button1Url = "",
                button2Text = "",
                button2Url = "",
                platform = "",
                useCustomAppId = false,
                applicationId = "",
                timestampMode = "default",
                customTimestampStart = "",
                customTimestampEnd = "",
                hideOnPause = false,
                showSongAsTitle = false,
                showAppNameInDetails = false,
                showChannelIcon = false,
            )
        }
        restartServiceIfRunning()
    }

    fun onEvent(event: UiEvent) {
        when (event) {

            is UiEvent.ToggleAutoActivityType -> {
                Prefs[key(Prefs.AUTO_ACTIVITY_TYPE)] = event.enabled
                _uiState.update { it.copy(isAutoActivityTypeEnabled = event.enabled) }
                restartServiceIfRunning()
            }

            is UiEvent.ToggleMediaRpcPart -> {
                Prefs[key(Prefs.MANUAL_RPC_USE_MEDIA_RPC)] = event.enabled
                _uiState.update { it.copy(isMediaRpcPartEnabled = event.enabled) }
                restartServiceIfRunning()
            }

            is UiEvent.SetTemplateName -> {
                Prefs[key(Prefs.MANUAL_RPC_TEMPLATE_NAME)] = event.value
                _uiState.update { it.copy(templateName = event.value) }
                restartServiceIfRunning()
            }

            is UiEvent.SetTemplateDetails -> {
                Prefs[key(Prefs.MANUAL_RPC_TEMPLATE_DETAILS)] = event.value
                _uiState.update { it.copy(templateDetails = event.value) }
                restartServiceIfRunning()
            }

            is UiEvent.SetTemplateState -> {
                Prefs[key(Prefs.MANUAL_RPC_TEMPLATE_STATE)] = event.value
                _uiState.update { it.copy(templateState = event.value) }
                restartServiceIfRunning()
            }

            is UiEvent.ToggleAppEnabled -> {
                val current = _uiState.value.enabledApps[event.packageName] ?: false
                Prefs.saveExperimentalAppToPrefs(event.packageName, instanceId)
                _uiState.update { state ->
                    state.copy(
                        enabledApps = state.enabledApps.toMutableMap().apply {
                            this[event.packageName] = !current
                        }
                    )
                }
                restartServiceIfRunning()
            }

            is UiEvent.SelectAllApps -> {
                val currentEnabled = _uiState.value.enabledApps.toMutableMap()
                event.packageNames.forEach { pkg -> currentEnabled[pkg] = true }
                Prefs.setExperimentalAppsEnabled(currentEnabled.filterValues { it }.keys.toList(), instanceId)
                _uiState.update { it.copy(enabledApps = currentEnabled) }
                restartServiceIfRunning()
            }

            is UiEvent.DeselectAllApps -> {
                val currentEnabled = _uiState.value.enabledApps.toMutableMap()
                event.packageNames.forEach { pkg -> currentEnabled[pkg] = false }
                Prefs.setExperimentalAppsEnabled(currentEnabled.filterValues { it }.keys.toList(), instanceId)
                _uiState.update { it.copy(enabledApps = currentEnabled) }
                restartServiceIfRunning()
            }

            is UiEvent.SetAppActivityType -> {
                val typeInt = event.activityType
                if (typeInt == null) {
                    Prefs.clearAppActivityType(event.packageName, instanceId)
                } else {
                    Prefs.saveAppActivityType(event.packageName, typeInt, instanceId)
                }
                ActivityTypeResolver.invalidateCache()
                _uiState.update { state ->
                    state.copy(
                        appActivityTypes = state.appActivityTypes.toMutableMap().apply {
                            if (typeInt == null) remove(event.packageName) else this[event.packageName] = typeInt
                        }
                    )
                }
                restartServiceIfRunning()
            }

            is UiEvent.ToggleShowCoverArt -> {
                Prefs[key(Prefs.MANUAL_RPC_SHOW_COVER_ART)] = event.enabled
                // Only one image source can own a slot: enabling cover art turns the
                // app icon off, otherwise the icon never reaches the presence.
                if (event.enabled) Prefs[key(Prefs.MANUAL_RPC_SHOW_APP_ICON)] = false
                _uiState.update {
                    it.copy(showCoverArt = event.enabled, showAppIcon = if (event.enabled) false else it.showAppIcon)
                }
                restartServiceIfRunning()
            }

            is UiEvent.ToggleShowAppIcon -> {
                Prefs[key(Prefs.MANUAL_RPC_SHOW_APP_ICON)] = event.enabled
                // Cover art stays on: it is the large image. The app icon is only a
                // fallback there (or the small thumbnail), so it must not disable it.
                if (event.enabled) {
                    Prefs[key(Prefs.MANUAL_RPC_SHOW_PLAYBACK_STATE)] = false
                    Prefs[key(Prefs.MANUAL_RPC_SHOW_CHANNEL_ICON)] = false
                }
                _uiState.update {
                    it.copy(
                        showAppIcon = event.enabled,
                        showPlaybackState = if (event.enabled) false else it.showPlaybackState,
                        showChannelIcon = if (event.enabled) false else it.showChannelIcon,
                    )
                }
                restartServiceIfRunning()
            }

            is UiEvent.ToggleShowArtistName -> {
                Prefs[key(Prefs.MANUAL_RPC_SHOW_ARTIST_NAME)] = event.enabled
                _uiState.update { it.copy(showArtistName = event.enabled) }
                restartServiceIfRunning()
            }

            is UiEvent.ToggleShowAlbumName -> {
                Prefs[key(Prefs.MANUAL_RPC_SHOW_ALBUM_NAME)] = event.enabled
                _uiState.update { it.copy(showAlbumName = event.enabled) }
                restartServiceIfRunning()
            }

            is UiEvent.ToggleShowPlaybackState -> {
                Prefs[key(Prefs.MANUAL_RPC_SHOW_PLAYBACK_STATE)] = event.enabled
                if (event.enabled) {
                    Prefs[key(Prefs.MANUAL_RPC_SHOW_APP_ICON)] = false
                    Prefs[key(Prefs.MANUAL_RPC_SHOW_CHANNEL_ICON)] = false
                }
                _uiState.update {
                    it.copy(
                        showPlaybackState = event.enabled,
                        showAppIcon = if (event.enabled) false else it.showAppIcon,
                        showChannelIcon = if (event.enabled) false else it.showChannelIcon,
                    )
                }
                restartServiceIfRunning()
            }

            is UiEvent.ToggleEnableTimestamps -> {
                Prefs[key(Prefs.MANUAL_RPC_ENABLE_TIMESTAMPS)] = event.enabled
                _uiState.update { it.copy(enableTimestamps = event.enabled) }
                restartServiceIfRunning()
            }

            is UiEvent.ToggleHideOnPause -> {
                Prefs[key(Prefs.MANUAL_RPC_HIDE_ON_PAUSE)] = event.enabled
                _uiState.update { it.copy(hideOnPause = event.enabled) }
                restartServiceIfRunning()
            }

            is UiEvent.SetPlatform -> {
                Prefs[key(Prefs.MANUAL_RPC_PLATFORM)] = event.value
                _uiState.update { it.copy(platform = event.value, platformIsExpanded = false) }
                restartServiceIfRunning()
            }

            UiEvent.TriggerPlatformDropDownMenu -> {
                _uiState.update { it.copy(platformIsExpanded = !it.platformIsExpanded) }
            }

            is UiEvent.ToggleButtons -> {
                Prefs[key(Prefs.MANUAL_RPC_USE_BUTTONS)] = event.enabled
                _uiState.update { it.copy(buttonsEnabled = event.enabled) }
                restartServiceIfRunning()
            }

            is UiEvent.SetButton1Text -> {
                Prefs[key(Prefs.MANUAL_RPC_BUTTON1_TEXT)] = event.value
                _uiState.update { it.copy(button1Text = event.value) }
            }

            is UiEvent.SetButton1Url -> {
                Prefs[key(Prefs.MANUAL_RPC_BUTTON1_URL)] = event.value
                _uiState.update { it.copy(button1Url = event.value) }
            }

            is UiEvent.SetButton2Text -> {
                Prefs[key(Prefs.MANUAL_RPC_BUTTON2_TEXT)] = event.value
                _uiState.update { it.copy(button2Text = event.value) }
            }

            is UiEvent.SetButton2Url -> {
                Prefs[key(Prefs.MANUAL_RPC_BUTTON2_URL)] = event.value
                _uiState.update { it.copy(button2Url = event.value) }
            }

            is UiEvent.ToggleUseCustomAppId -> {
                Prefs[key(Prefs.MANUAL_RPC_USE_CUSTOM_APP_ID)] = event.enabled
                _uiState.update { it.copy(useCustomAppId = event.enabled) }
                restartServiceIfRunning()
            }

            is UiEvent.SetApplicationId -> {
                Prefs[key(Prefs.MANUAL_RPC_APPLICATION_ID)] = event.value
                _uiState.update { it.copy(applicationId = event.value) }
                restartServiceIfRunning()
            }

            is UiEvent.SetTimestampMode -> {
                Prefs[key(Prefs.MANUAL_RPC_TIMESTAMP_MODE)] = event.value
                _uiState.update { it.copy(timestampMode = event.value, timestampModeExpanded = false) }
                restartServiceIfRunning()
            }

            UiEvent.TriggerTimestampModeDropDownMenu -> {
                _uiState.update { it.copy(timestampModeExpanded = !it.timestampModeExpanded) }
            }

            is UiEvent.SetCustomTimestampStart -> {
                Prefs[key(Prefs.MANUAL_RPC_TIMESTAMP_CUSTOM_START)] = event.value
                _uiState.update { it.copy(customTimestampStart = event.value) }
                restartServiceIfRunning()
            }

            is UiEvent.SetCustomTimestampEnd -> {
                Prefs[key(Prefs.MANUAL_RPC_TIMESTAMP_CUSTOM_END)] = event.value
                _uiState.update { it.copy(customTimestampEnd = event.value) }
                restartServiceIfRunning()
            }

            UiEvent.TriggerStartDateTimePickerDialog -> {
                _uiState.update { it.copy(showStartDateTimePickerDialog = !it.showStartDateTimePickerDialog) }
            }

            UiEvent.TriggerStopDateTimePickerDialog -> {
                _uiState.update { it.copy(showStopDateTimePickerDialog = !it.showStopDateTimePickerDialog) }
            }

            is UiEvent.ToggleShowSongAsTitle -> {
                Prefs[key(Prefs.MANUAL_RPC_SHOW_SONG_AS_TITLE)] = event.enabled
                _uiState.update { it.copy(showSongAsTitle = event.enabled) }
                restartServiceIfRunning()
            }

            is UiEvent.ToggleShowAppNameInDetails -> {
                Prefs[key(Prefs.MANUAL_RPC_SHOW_APP_NAME_IN_DETAILS)] = event.enabled
                _uiState.update { it.copy(showAppNameInDetails = event.enabled) }
                restartServiceIfRunning()
            }

            is UiEvent.ToggleShowChannelIcon -> {
                Prefs[key(Prefs.MANUAL_RPC_SHOW_CHANNEL_ICON)] = event.enabled
                // The small-image slot is mutually exclusive: a still-enabled app/playback
                // icon would win the service's priority and the channel icon would never show.
                if (event.enabled) {
                    Prefs[key(Prefs.MANUAL_RPC_SHOW_APP_ICON)] = false
                    Prefs[key(Prefs.MANUAL_RPC_SHOW_PLAYBACK_STATE)] = false
                }
                _uiState.update {
                    it.copy(
                        showChannelIcon = event.enabled,
                        showAppIcon = if (event.enabled) false else it.showAppIcon,
                        showPlaybackState = if (event.enabled) false else it.showPlaybackState,
                    )
                }
                restartServiceIfRunning()
            }

            is UiEvent.ToggleShowLyrics -> {
                Prefs[key(Prefs.MANUAL_RPC_SHOW_LYRICS)] = event.enabled
                _uiState.update { it.copy(showLyrics = event.enabled) }
                restartServiceIfRunning()
            }

            is UiEvent.SetTitleSource -> {
                Prefs[key(Prefs.MANUAL_RPC_TITLE_SOURCE)] = event.value
                _uiState.update { it.copy(titleSource = event.value, titleSourceExpanded = false) }
                restartServiceIfRunning()
            }

            UiEvent.TriggerTitleSourceDropDown -> {
                _uiState.update { it.copy(titleSourceExpanded = !it.titleSourceExpanded) }
            }

            is UiEvent.SetActivityType -> {
                Prefs[key(Prefs.MANUAL_RPC_ACTIVITY_TYPE)] = event.value
                _uiState.update { it.copy(activityType = event.value, activityTypeIsExpanded = false) }
                restartServiceIfRunning()
            }

            UiEvent.TriggerActivityTypeDropDownMenu -> {
                _uiState.update { it.copy(activityTypeIsExpanded = !it.activityTypeIsExpanded) }
            }

            is UiEvent.SetStatus -> {
                Prefs[key(Prefs.MANUAL_RPC_STATUS)] = event.value
                _uiState.update { it.copy(status = event.value, statusIsExpanded = false) }
                restartServiceIfRunning()
            }

            UiEvent.TriggerStatusDropDownMenu -> {
                _uiState.update { it.copy(statusIsExpanded = !it.statusIsExpanded) }
            }

            is UiEvent.SetLargeImage -> {
                Prefs[key(Prefs.MANUAL_RPC_LARGE_IMAGE)] = event.value
                _uiState.update { it.copy(largeImage = event.value) }
                restartServiceIfRunning()
            }

            is UiEvent.SetSmallImage -> {
                Prefs[key(Prefs.MANUAL_RPC_SMALL_IMAGE)] = event.value
                _uiState.update { it.copy(smallImage = event.value) }
                restartServiceIfRunning()
            }

            is UiEvent.UploadImage -> {
                viewModelScope.launch {
                    val result = uploadGalleryImageUseCase(event.file)
                    event.callback(result)
                }
            }

            is UiEvent.SetAlbumName -> {
                Prefs[key(Prefs.MANUAL_RPC_ALBUM_NAME)] = event.value
                _uiState.update { it.copy(albumName = event.value) }
                restartServiceIfRunning()
            }

            is UiEvent.SetPlaybackStatusText -> {
                Prefs[key(Prefs.MANUAL_RPC_PLAYBACK_STATUS_TEXT)] = event.value
                _uiState.update { it.copy(playbackStatusText = event.value) }
                restartServiceIfRunning()
            }

            is UiEvent.SetStreamUrl -> {
                Prefs[key(Prefs.MANUAL_RPC_STREAM_URL)] = event.value
                _uiState.update { it.copy(streamUrl = event.value) }
                restartServiceIfRunning()
            }

            is UiEvent.SetPartyCurrentSize -> {
                Prefs[key(Prefs.MANUAL_RPC_PARTY_CURRENT_SIZE)] = event.value
                _uiState.update { it.copy(partyCurrentSize = event.value) }
                restartServiceIfRunning()
            }

            is UiEvent.SetPartyMaxSize -> {
                Prefs[key(Prefs.MANUAL_RPC_PARTY_MAX_SIZE)] = event.value
                _uiState.update { it.copy(partyMaxSize = event.value) }
                restartServiceIfRunning()
            }

            is UiEvent.SetDetailsUrl -> {
                Prefs[key(Prefs.MANUAL_RPC_DETAILS_URL)] = event.value
                _uiState.update { it.copy(detailsUrl = event.value) }
                restartServiceIfRunning()
            }

            is UiEvent.SetStateUrl -> {
                Prefs[key(Prefs.MANUAL_RPC_STATE_URL)] = event.value
                _uiState.update { it.copy(stateUrl = event.value) }
                restartServiceIfRunning()
            }

            is UiEvent.SetLargeUrl -> {
                Prefs[key(Prefs.MANUAL_RPC_LARGE_URL)] = event.value
                _uiState.update { it.copy(largeUrl = event.value) }
                restartServiceIfRunning()
            }

            is UiEvent.SetSmallUrl -> {
                Prefs[key(Prefs.MANUAL_RPC_SMALL_URL)] = event.value
                _uiState.update { it.copy(smallUrl = event.value) }
                restartServiceIfRunning()
            }

            is UiEvent.TriggerGamePresetDialog -> {
                _uiState.update { it.copy(showGamePresetDialog = !it.showGamePresetDialog) }
            }

            is UiEvent.GamesLoaded -> {
                _uiState.update {
                    it.copy(gamePresets = event.games, gamePresetsLoading = event.loading)
                }
            }

            is UiEvent.GamesImported -> {
                ConsoleGameCatalog.update(event.games)
                _uiState.update { it.copy(gamePresets = event.games) }
            }

            is UiEvent.ApplyGamePreset -> {
                // Preset writes ONLY this instance's scoped keys.
                applyOverridesFromConfig(
                    RpcConfig(
                        // Game name must appear in both the title and the main description.
                        // Previously only name was filled, leaving Details empty in Discord.
                        name = event.game.game_title,
                        details = event.game.game_title,
                        largeImage = event.game.large_image.orEmpty(),
                        smallImage = event.game.small_image,
                        platform = event.game.platform,
                    )
                )
                _uiState.update { it.copy(showGamePresetDialog = false) }
            }

            is UiEvent.ApplyCurrentPresenceToOverrides -> {
                applyOverridesFromConfig(event.config)
            }

            UiEvent.ClearAllOverrides -> clearAllOverrides()
        }
    }
}
