package com.himyjan.kizzy.feature_settings.rpc_settings

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.ActivityResultLauncher
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.himyjan.kizzy.data.rpc.CustomRpcBoardItem
import com.himyjan.kizzy.data.rpc.widget.WidgetAssetUploader
import com.himyjan.kizzy.data.rpc.widget.WidgetAssetUploadResult
import com.himyjan.kizzy.data.rpc.widget.WidgetUpdateResult
import com.himyjan.kizzy.data.rpc.widget.WidgetUpdater
import com.himyjan.kizzy.data.rpc.widget.toWidgetPatchRequest
import com.himyjan.kizzy.feature_rpc_base.CustomRpcBoardManager
import com.himyjan.kizzy.preference.WidgetConfig
import com.himyjan.kizzy.preference.WidgetPrefs
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject

/** Latest observed outcome for one widget, used by the status badge on its card. */
data class WidgetStatusUi(
    val appId: String = "",
    val result: WidgetUpdateResult? = null,
    val cooldownMs: Long = 0L,
    val atMs: Long = 0L,
)

data class ProfileWidgetBoardUiState(
    val boards: List<CustomRpcBoardItem> = emptyList(),
    val selectedBoardId: String? = null,
    val configs: List<WidgetConfig> = emptyList(),
    val masterEnabled: Boolean = false,
    val statuses: Map<String, WidgetStatusUi> = emptyMap(),
    /** True while a drag gesture is active; suppresses prefs-driven list replacement. */
    val isReordering: Boolean = false,
)

/**
 * State holder for the Profile Widget Board. Owns no user-token RPC code: every push
 * goes through [WidgetUpdater] with `Authorization: Bot <token>` only.
 */
@HiltViewModel
class ProfileWidgetBoardViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val boardManager: CustomRpcBoardManager,
    private val httpClient: HttpClient,
) : ViewModel() {

    private val widgetUpdater = WidgetUpdater(httpClient, viewModelScope)
    private val assetUploader = WidgetAssetUploader(httpClient)

    private val _uiState = MutableStateFlow(ProfileWidgetBoardUiState())
    val uiState: StateFlow<ProfileWidgetBoardUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            combine(
                boardManager.boardsFlow,
                WidgetPrefs.observeConfigs(context),
                WidgetPrefs.globalEnabledFlow(),
            ) { boards, configs, masterEnabled ->
                Triple(boards, configs, masterEnabled)
            }.collect { (boards, configs, masterEnabled) ->
                _uiState.update { state ->
                    state.copy(
                        boards = sortedBoards(boards),
                        configs = if (state.isReordering) state.configs else sortedConfigs(configs),
                        selectedBoardId = state.selectedBoardId?.takeIf { id ->
                            boards.any { it.id == id }
                        } ?: boards.firstOrNull()?.id,
                        masterEnabled = masterEnabled,
                    )
                }
            }
        }
    }

    private fun sortedBoards(boards: List<CustomRpcBoardItem>): List<CustomRpcBoardItem> =
        boards.sortedWith(
            compareByDescending<CustomRpcBoardItem> { it.isPinned }
                .thenBy { it.sortOrder }
                .thenBy { it.label },
        )

    private fun sortedConfigs(configs: List<WidgetConfig>): List<WidgetConfig> =
        configs.sortedWith(
            compareByDescending<WidgetConfig> { it.isPinned }
                .thenBy { it.order }
                .thenBy { it.name },
        )

    /** Creates a draft with a stable id; the token is supplied separately and never prefilled. */
    fun newDraftConfig(): WidgetConfig = WidgetConfig(
        widgetId = UUID.randomUUID().toString(),
        enabled = true,
        trigger = "custom",
        createdAt = System.currentTimeMillis(),
    )

    fun selectBoard(boardId: String) {
        _uiState.update { it.copy(selectedBoardId = boardId) }
    }

    fun setMasterEnabled(enabled: Boolean) {
        WidgetPrefs.setGlobalEnabled(enabled)
    }

    fun setWidgetEnabled(widgetId: String, enabled: Boolean) {
        WidgetPrefs.setEnabled(context, widgetId, enabled)
    }

    /** Saves a new or edited config. Blank [plainToken] preserves the encrypted token. */
    fun saveWidget(config: WidgetConfig, plainToken: String?) {
        WidgetPrefs.upsertConfig(context, config, plainToken)
        _uiState.update { state ->
            state.copy(statuses = state.statuses - config.widgetId)
        }
    }

    /** Metadata edit that preserves token, alias, and createdAt. */
    fun updateConfig(config: WidgetConfig) {
        WidgetPrefs.updateConfig(context, config)
    }

    /** Rotates only this widget's encrypted token and clears a stale Forbidden badge. */
    fun rotateToken(widgetId: String, plainToken: String) {
        WidgetPrefs.rotateToken(context, widgetId, plainToken)
        _uiState.update { state ->
            val current = state.statuses[widgetId]
            state.copy(
                statuses = if (current?.result is WidgetUpdateResult.Forbidden) {
                    state.statuses - widgetId
                } else {
                    state.statuses
                },
            )
        }
    }

    /** Persists the provider-issued user id returned by the OAuth2 link flow. */
    fun updateIdentity(widgetId: String, providerIssuedUserId: String) {
        WidgetPrefs.updateIdentity(context, widgetId, providerIssuedUserId)
    }

    /**
     * Builds an OAuth launcher using this ViewModel's isolated HTTP client and the
     * Activity-result launcher owned by MainActivity. The transient access token used
     * inside the launcher is never stored in this ViewModel.
     */
    fun createOAuthLauncher(
        activity: Activity,
        launcher: ActivityResultLauncher<Intent>?,
    ): WidgetOAuthLauncher = WidgetOAuthLauncher(activity, httpClient, launcher)

    /**
     * Deletes a widget: cancels its in-flight/backoff work first, clears its status,
     * then removes the config. Sibling widgets and their tokens are untouched.
     */
    fun deleteWidget(config: WidgetConfig) {
        widgetUpdater.cancelWidgetWork(config)
        assetUploader.cancelForWidget(config)
        _uiState.update { state -> state.copy(statuses = state.statuses - config.widgetId) }
        WidgetPrefs.deleteConfig(context, config.widgetId)
    }

    /** Marks the beginning of a drag gesture so external prefs updates cannot swap items. */
    fun beginReorder() {
        _uiState.update { it.copy(isReordering = true) }
    }

    /**
     * Moves one widget from [from] to [to], re-indexes order 0..n-1, and persists it.
     * Deliberately performs no PATCH or upload work — reordering only changes priority.
     */
    fun reorderWidgets(from: Int, to: Int, persist: Boolean = true) {
        val current = _uiState.value.configs
        if (from !in current.indices || to !in current.indices || from == to) return
        val reordered = current.toMutableList().apply { add(to, removeAt(from)) }
            .mapIndexed { index, config -> config.copy(order = index) }
        _uiState.update { it.copy(configs = reordered) }
        if (persist) WidgetPrefs.updateOrder(context, reordered)
    }

    /** Commits the optimistic order on drop, then re-reads it from storage. */
    fun endReorder() {
        val committed = _uiState.value.configs.mapIndexed { index, config ->
            config.copy(order = index)
        }
        WidgetPrefs.updateOrder(context, committed)
        _uiState.update { state ->
            state.copy(
                isReordering = false,
                configs = sortedConfigs(WidgetPrefs.getAllWidgetConfigsOrdered(context)),
            )
        }
    }

    /** Pushes the selected (or config-linked) preset now, bypassing the debounce window. */
    fun pushNow(config: WidgetConfig) {
        val state = _uiState.value
        val boardId = config.boardId.ifBlank { state.selectedBoardId }
        val board = state.boards.firstOrNull { it.id == boardId }
        if (board == null) {
            recordStatus(config, WidgetUpdateResult.BadRequest)
            return
        }

        val request = try {
            board.toWidgetPatchRequest()
        } catch (e: IllegalArgumentException) {
            recordStatus(config, WidgetUpdateResult.BadRequest)
            return
        }

        viewModelScope.launch {
            try {
                val result = widgetUpdater.updateWidget(
                    config = config,
                    request = request,
                    forceRefresh = true,
                    onAutoPaused = { paused ->
                        WidgetPrefs.setWidgetAutoPausedFor403(
                            context = context,
                            appId = paused.appId,
                            providerIssuedUserId = paused.providerIssuedUserId,
                            autoPaused = true,
                        )
                        recordStatus(paused, WidgetUpdateResult.Forbidden)
                    },
                )
                recordStatus(
                    config,
                    result,
                    cooldownMs = widgetUpdater.retryAfterMsFor(config.appId),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                recordStatus(config, WidgetUpdateResult.Error)
            }
        }
    }

    /**
     * Uploads artwork with this widget's Bot token (independent 429 bucket) and stores the
     * resulting `mp:` asset key on the linked preset. No user-token RPC code is involved.
     */
    fun uploadWidgetImage(config: WidgetConfig, slot: String, uri: Uri) {
        viewModelScope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                }
                if (bytes == null) {
                    recordStatus(config, WidgetUpdateResult.Error)
                    return@launch
                }

                when (val result = assetUploader.upload(config, bytes, "widget_${slot}.png")) {
                    is WidgetAssetUploadResult.Success -> {
                        val state = _uiState.value
                        val boardId = config.boardId.ifBlank { state.selectedBoardId }
                        state.boards.firstOrNull { it.id == boardId }?.let { board ->
                            boardManager.updateBoard(
                                if (slot == "smallImage") {
                                    board.copy(smallImage = result.assetKey)
                                } else {
                                    board.copy(largeImage = result.assetKey)
                                },
                            )
                        }
                        recordStatus(config, WidgetUpdateResult.Success(200))
                    }

                    is WidgetAssetUploadResult.RateLimited -> recordStatus(
                        config,
                        WidgetUpdateResult.RateLimited(result.retryAfterMs / 1000L),
                    )

                    WidgetAssetUploadResult.Forbidden ->
                        recordStatus(config, WidgetUpdateResult.Forbidden)

                    WidgetAssetUploadResult.Error ->
                        recordStatus(config, WidgetUpdateResult.Error)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                recordStatus(config, WidgetUpdateResult.Error)
            }
        }
    }

    private fun recordStatus(
        config: WidgetConfig,
        result: WidgetUpdateResult,
        cooldownMs: Long = 0L,
    ) {
        _uiState.update { state ->
            state.copy(
                statuses = state.statuses + (
                    config.widgetId to WidgetStatusUi(
                        appId = config.appId,
                        result = result,
                        cooldownMs = cooldownMs,
                        atMs = System.currentTimeMillis(),
                    )
                    ),
            )
        }
    }

    /** Refreshes live 429 cooldown remaining time for visible badges (no network call). */
    fun refreshCooldowns() {
        _uiState.update { state ->
            val updated = state.statuses.mapValues { (_, status) ->
                if (status.result is WidgetUpdateResult.RateLimited) {
                    status.copy(cooldownMs = widgetUpdater.retryAfterMsFor(status.appId))
                } else {
                    status
                }
            }
            state.copy(statuses = updated)
        }
    }
}
