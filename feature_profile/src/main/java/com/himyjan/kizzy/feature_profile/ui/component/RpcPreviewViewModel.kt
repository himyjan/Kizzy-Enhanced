package com.himyjan.kizzy.feature_profile.ui.component

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.himyjan.kizzy.data.rpc.LastPresence
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.security.KizzyStateRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlin.time.Duration.Companion.milliseconds

@OptIn(FlowPreview::class)
@HiltViewModel(assistedFactory = RpcPreviewViewModel.Factory::class)
class RpcPreviewViewModel @AssistedInject constructor(
    stateRepository: KizzyStateRepository,
    rpcManager: RpcManager,
    @Assisted instanceId: String? = null,
) : ViewModel() {
    @AssistedFactory
    interface Factory {
        fun create(instanceId: String? = null): RpcPreviewViewModel
    }

    // Live config from presenceConfigs so changes to the RPC instance are reflected immediately.
    // When instanceId is null (no specific RPC selected), show the first active RPC config.
    private val liveConfig: Flow<RpcConfig?> =
        combine(rpcManager.presenceConfigs, rpcManager.activeInstances) { configs, activeIds ->
            instanceId?.let { configs[it] }
                ?: configs.entries.firstOrNull { (id, _) -> activeIds.isEmpty() || id in activeIds }?.value
                ?: configs.values.firstOrNull()
        }

    private val mediaState: Flow<MediaState> = combine(
        stateRepository.currentTrackTitle,
        stateRepository.currentArtist,
        stateRepository.isPaused,
        stateRepository.currentTimestampStart,
        stateRepository.currentTimestampStop,
    ) { title, artist, isPaused, tsStart, tsStop ->
        MediaState(title, artist, isPaused, tsStart, tsStop)
    }

    private val mediaImages: Flow<MediaImages> = combine(
        stateRepository.currentLargeImageUrl,
        stateRepository.currentSmallImageUrl,
        stateRepository.pausedPositionMs,
    ) { large, small, pausedPosition ->
        MediaImages(large, small, pausedPosition)
    }

    val rpcConfig: StateFlow<RpcConfig?> =
        combine(liveConfig, rpcManager.presenceConfigs, mediaState, mediaImages) { liveCfg, configs, mediaData, imagesData ->
            val base = liveCfg
                ?: LastPresence.media()
                ?: LastPresence.experimental()

            if (base == null) return@combine null

            // Only overlay media metadata when MediaRpc is actually active.
            val isMediaActive = configs.entries.any { it.key == "media_rpc" }
                || rpcManager.activeRpc.value.contains(RpcManager.RpcType.MediaRpc)

            base.copy(
                details = if (isMediaActive) base.details.copyIfNotEmpty(mediaData.title) else base.details,
                state = if (isMediaActive) base.state.copyIfNotEmpty(mediaData.artist) else base.state,
                timestampsStart =
                    if (isMediaActive) mediaData.tsStart?.toString() ?: base.timestampsStart
                    else base.timestampsStart,
                timestampsStop =
                    if (isMediaActive) mediaData.tsStop?.toString() ?: base.timestampsStop
                    else base.timestampsStop,
                largeImage = if (isMediaActive) imagesData.large ?: base.largeImage else base.largeImage,
                smallImage = if (isMediaActive) imagesData.small ?: base.smallImage else base.smallImage,
                paused = if (isMediaActive) mediaData.isPaused else base.paused,
                pausedPositionMs =
                    if (isMediaActive) imagesData.pausedPosition else base.pausedPositionMs,
            )
        }
            .distinctUntilChanged()
            .debounce(100.milliseconds)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private data class MediaState(
        val title: String?,
        val artist: String?,
        val isPaused: Boolean,
        val tsStart: Long?,
        val tsStop: Long?,
    )

    private data class MediaImages(
        val large: String?,
        val small: String?,
        val pausedPosition: Long?,
    )

    private fun String?.copyIfNotEmpty(newValue: String?): String {
        if (newValue?.isNotBlank() == true) return newValue
        return this ?: ""
    }
}
