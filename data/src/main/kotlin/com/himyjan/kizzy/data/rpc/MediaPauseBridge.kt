package com.himyjan.kizzy.enhanced.rpc.pause

import android.content.Context
import android.media.session.PlaybackState
import com.himyjan.kizzy.preference.RpcPauseSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Bridges Android media session lifecycle events ([PlaybackState] transitions and session
 * teardown) into [PauseRpcCoordinator] for Media RPC pause/resume coordination.
 */
class MediaPauseBridge(
    context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {
    private val coordinator = PauseRpcCoordinator.get(context)

    /**
     * Notifies [PauseRpcCoordinator] when the observed media session's [PlaybackState] changes.
     * Transient playback states (playing, buffering, seeking, skipping, connecting) are treated
     * as active playback rather than paused.
     */
    fun onPlaybackStateChanged(playbackState: PlaybackState?) {
        // Handle a missing session outside the IntDef switch: `null` is not a valid
        // PlaybackState state constant and trips SwitchIntDef when used as a branch.
        val state = playbackState?.state
        val isPausedOrStopped = if (state == null) {
            true
        } else when (state) {
            PlaybackState.STATE_PLAYING,
            PlaybackState.STATE_BUFFERING,
            PlaybackState.STATE_FAST_FORWARDING,
            PlaybackState.STATE_REWINDING,
            PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
            PlaybackState.STATE_SKIPPING_TO_NEXT,
            PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM,
            PlaybackState.STATE_CONNECTING -> false

            PlaybackState.STATE_PAUSED,
            PlaybackState.STATE_STOPPED,
            PlaybackState.STATE_NONE,
            PlaybackState.STATE_ERROR -> true

            else -> false
        }

        scope.launch {
            coordinator.onMediaPlaybackChanged(
                isPausedOrStopped = isPausedOrStopped,
                source = RpcPauseSource.MEDIA_RPC,
            )
        }
    }

    /**
     * Notifies [PauseRpcCoordinator] when the tracked media session is destroyed/released.
     */
    fun onSessionDestroyed() {
        scope.launch {
            coordinator.onMediaSessionReleased()
        }
    }
}