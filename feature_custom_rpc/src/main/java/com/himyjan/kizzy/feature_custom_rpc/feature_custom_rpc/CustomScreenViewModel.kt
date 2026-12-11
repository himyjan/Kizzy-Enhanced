/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * CustomScreenViewModel.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.feature_custom_rpc
import androidx.compose.ui.graphics.vector.ImageVector
import com.himyjan.kizzy.resources.R
import androidx.compose.ui.res.vectorResource

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.himyjan.kizzy.data.rpc.ConsoleGameCatalog
import com.himyjan.kizzy.domain.model.Resource
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.domain.use_case.get_games.GetGamesUseCase
import com.himyjan.kizzy.domain.use_case.upload_galleryImage.UploadGalleryImageUseCase
import com.himyjan.kizzy.feature_custom_rpc.components.sheet.gamesToList
import com.himyjan.kizzy.feature_custom_rpc.components.sheet.json
import com.himyjan.kizzy.feature_custom_rpc.components.sheet.stringToData
import com.himyjan.kizzy.feature_rpc_base.Constants
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.RpcManager.RpcType
import com.himyjan.kizzy.feature_rpc_base.services.CustomRpcService
import com.himyjan.kizzy.preference.RPC_INSTANCE_CUSTOM
import com.himyjan.kizzy.preference.Prefs
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File

@HiltViewModel(assistedFactory = CustomScreenViewModel.Factory::class)
class CustomScreenViewModel @AssistedInject constructor(
    @ApplicationContext private val context: Context,
    private val uploadGalleryImageUseCase: UploadGalleryImageUseCase,
    private val getGamesUseCase: GetGamesUseCase,
    private val rpcManager: RpcManager,
    /** Null for the built-in Custom RPC; a clone passes its own instance id. */
    @Assisted private val instanceId: String?,
) : ViewModel() {
    private val configKey: String = Prefs.customRpcConfigKey(instanceId)

    @AssistedFactory
    interface Factory {
        fun create(instanceId: String?): CustomScreenViewModel
    }

    private val _uiState: MutableStateFlow<UiState> = MutableStateFlow(UiState(instanceId = instanceId))
    val uiState: StateFlow<UiState> = _uiState
    private val uiEventChannel = Channel<UiEvent>(capacity = Channel.UNLIMITED)

    init {
        // Always load the last saved custom RPC config so the screen remembers
        // what the user last modified, even if they haven't started the RPC yet.
        val lastConfig = Prefs[configKey, ""]
        if (lastConfig.isNotBlank()) {
            _uiState.update { state ->
                state.copy(rpcConfig = lastConfig.stringToData())
            }
        }

        // One-time migration: the custom app-ID override used to live in a shared plain
        // preference. Fold it into the per-instance config so the service can read it from
        // the same place as every other override (and clones stay isolated going forward).
        if (Prefs[Prefs.MANUAL_RPC_USE_CUSTOM_APP_ID, false]) {
            val legacyAppId = Prefs[Prefs.MANUAL_RPC_APPLICATION_ID, ""]
            if (legacyAppId.isNotBlank()) {
                val current = _uiState.value.rpcConfig
                if (!current.useCustomAppId || current.applicationId.isBlank()) {
                    val migrated = current.copy(
                        useCustomAppId = true,
                        applicationId = legacyAppId,
                    )
                    _uiState.update { it.copy(rpcConfig = migrated) }
                    Prefs[configKey] = Json.encodeToString(migrated)
                }
            }
        }

        // Restore the last selected Console RPC game so the checkmark survives
        // navigation away and process death.
        val selectedTitle = Prefs[Prefs.CONSOLE_RPC_SELECTED_GAME_TITLE, ""]
        _uiState.update { state ->
            state.copy(consoleSelectedGameTitle = selectedTitle)
        }

        // Persisted imported games (survive restarts) merged with the remote catalog.
        val importedGames = Prefs[Prefs.CONSOLE_RPC_GAMES_IMPORTED, ""].gamesToList()

        // Load console games so the game list shows in Custom RPC tab
        viewModelScope.launch {
            getGamesUseCase().collect { result ->
                if (result is Resource.Success) {
                    val freshGames = result.data.orEmpty()
                    // Merge remote catalog with persisted imported games, de-duplicated by title.
                    val merged = (freshGames + importedGames)
                        .distinctBy { it.game_title.lowercase() }
                    ConsoleGameCatalog.update(merged)
                    _uiState.update { state ->
                        state.copy(consoleGames = merged)
                    }
                }
            }
        }

        viewModelScope.launch {
            uiEventChannel.consumeAsFlow().collect { event ->
                processEvent(event)
            }
        }
    }

    private suspend fun uploadImage(file: File, result: (String) -> Unit) {
        uploadGalleryImageUseCase(file)?.let { uploadedUrl ->
            withContext(Dispatchers.Main) {
                result(uploadedUrl)
            }
        }
    }

    fun onEvent(event: UiEvent) {
        viewModelScope.launch {
            uiEventChannel.send(event)
        }
    }

    private suspend fun processEvent(event: UiEvent) {
        when (event) {
            is UiEvent.SetFieldsFromConfig -> {
                _uiState.update { state ->
                    state.copy(rpcConfig = event.config)
                }
                // Persist immediately so the RPC config survives navigation away
                // and re-open of the screen.
                Prefs[configKey] = Json.encodeToString(event.config)

                // Console RPC shares the built-in Custom RPC Discord session. If a
                // console preset was left running, its presence overwrites the text
                // the user just entered in the Custom RPC tab. Stop it before
                // re-applying the edited Custom RPC config.
                val isBuiltInCustom = instanceId == null || instanceId == RPC_INSTANCE_CUSTOM
                if (isBuiltInCustom && RpcType.ConsoleRpc in rpcManager.activeRpc.value) {
                    rpcManager.stopInstance("console_rpc", RpcType.ConsoleRpc)
                }

                // Restart running Custom RPC service so field changes apply live
                // without the user having to close and reopen the app.
                val intent = Intent(context, CustomRpcService::class.java).apply {
                    action = Constants.ACTION_RESTART_SERVICE
                    putExtra("RPC", Json.encodeToString(event.config))
                    putExtra(CustomRpcService.EXTRA_CONSOLE_RPC, false)
                    // Target ONLY this instance. Without this a clone's edit
                    // restarted the built-in Custom RPC with the clone's config.
                    instanceId?.let { putExtra(Constants.EXTRA_INSTANCE_ID, it) }
                    Log.d(
                        "CustomRPC",
                        "SetFieldsFromConfig: sending ACTION_RESTART_SERVICE for instanceId=$instanceId, config.name=${event.config.name}",
                    )
                }
                try {
                    context.startService(intent)
                } catch (e: Exception) {
                    Log.e("CustomRPC", "Failed to start service for instanceId=$instanceId: ${e.message}")
                    // Ignore background start restrictions if service is already running or restricted
                }
            }

            UiEvent.TriggerBottomSheet -> {
                _uiState.update { it.copy(showBottomSheet = !it.showBottomSheet) }
            }

            UiEvent.TriggerActivityTypeDropDownMenu -> {
                _uiState.update { it.copy(activityTypeIsExpanded = !it.activityTypeIsExpanded) }
            }

            UiEvent.TriggerStatusDropDownMenu -> {
                _uiState.update { it.copy(statusIsExpanded = !it.statusIsExpanded) }
            }

            UiEvent.TriggerPlatformDropDownMenu -> {
                _uiState.update { it.copy(platformIsExpanded = !it.platformIsExpanded) }
            }

            UiEvent.TriggerStartTimeStampsDialog -> {
                _uiState.update {
                    it.copy(showStartTimeStampsPickerDialog = !it.showStartTimeStampsPickerDialog)
                }
            }

            UiEvent.TriggerStopTimeStampsDialog -> {
                _uiState.update {
                    it.copy(showStopTimeStampsPickerDialog = !it.showStopTimeStampsPickerDialog)
                }
            }

            is UiEvent.UploadImage -> {
                uploadImage(event.file, event.callback)
            }

            is UiEvent.SetSelectedGameTitle -> {
                _uiState.update { state ->
                    state.copy(consoleSelectedGameTitle = event.title)
                }
                Prefs[Prefs.CONSOLE_RPC_SELECTED_GAME_TITLE] = event.title
            }

            is UiEvent.GamesImported -> {
                val current = _uiState.value.consoleGames
                val merged = (current + event.games)
                    .distinctBy { it.game_title.lowercase() }
                ConsoleGameCatalog.update(merged)
                _uiState.update { state ->
                    state.copy(consoleGames = merged)
                }
                Prefs[Prefs.CONSOLE_RPC_GAMES_IMPORTED] = json.encodeToString(merged)
            }

            // Sheet Events
            UiEvent.SheetEvent.TriggerDeleteDialog -> {
                _uiState.update {
                    it.copy(
                        showDeleteDialog = !it.showDeleteDialog,
                        showBottomSheet = false
                    )
                }
            }

            UiEvent.SheetEvent.TriggerLoadDialog -> {
                _uiState.update {
                    it.copy(
                        showLoadDialog = !it.showLoadDialog,
                        showBottomSheet = false
                    )
                }
            }

            UiEvent.SheetEvent.TriggerShareDialog -> {
                _uiState.update {
                    it.copy(
                        showShareDialog = !it.showShareDialog,
                        showBottomSheet = false
                    )
                }
            }

            UiEvent.SheetEvent.TriggerPreviewDialog -> {
                _uiState.update {
                    it.copy(
                        showPreviewDialog = !it.showPreviewDialog,
                        showBottomSheet = false
                    )
                }
            }

            UiEvent.SheetEvent.TriggerSaveDialog -> {
                _uiState.update {
                    it.copy(
                        showSaveDialog = !it.showSaveDialog,
                        showBottomSheet = false
                    )
                }
            }

            UiEvent.SheetEvent.ClearAllFields -> {
                _uiState.update {
                    it.copy(
                        rpcConfig = RpcConfig(),
                        showBottomSheet = false
                    )
                }
                // Persist the clearing so the next time the screen opens it starts empty
                Prefs[configKey] = ""
            }
        }
    }
}
