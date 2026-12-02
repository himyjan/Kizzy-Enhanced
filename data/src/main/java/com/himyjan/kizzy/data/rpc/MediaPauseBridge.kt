package com.himyjan.kizzy.enhanced.rpc.pause

import android.content.Context
import android.media.session.PlaybackState
import com.himyjan.kizzy.preference.RpcPauseSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MediaPauseBridge(
    context: Context,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
) {
    private val coordinator = PauseRpcCoordinator.get(context)

    fun onPlaybackStateChanged(playbackState: PlaybackState?) {
        val isPausedOrStopped = when (playbackState?.state) {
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
            PlaybackState.STATE_ERROR,
            null -> true

            else -> false
        }

        scope.launch {
            coordinator.onMediaPlaybackChanged(
                isPausedOrStopped = isPausedOrStopped,
                source = RpcPauseSource.MEDIA_RPC,
            )
        }
    }

    fun onSessionDestroyed() {
        scope.launch {
            coordinator.onMediaSessionReleased()
        }
    }
}
