/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * PresenceSourceEvent.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.domain.model.rpc

/**
 * Events produced by detection sources (foreground app, media session,
 * manual/custom RPC).
 *
 * The Detection Layer emits these; the [Presence Engine][com.himyjan.kizzy.domain.rpc.PresenceEngine]
 * arbitrates them into a single [DesiredPresence]. Keeping signal producers
 * independent of OAuth transport and gateway reconnection is what lets each
 * RPC type (Media / Manual / Custom / App Detection) share one transport
 * without colliding.
 */
sealed interface PresenceSourceEvent {

    /**
     * Foreground application changed — produced by the App Detection producer
     * (UsageStatsManager.queryEvents over a bounded sliding window).
     *
     * @param packageName the foreground package, or null when nothing is foregrounded.
     * @param timestampMs when the transition was observed.
     */
    data class ForegroundAppChanged(
        val packageName: String?,
        val timestampMs: Long = System.currentTimeMillis(),
    ) : PresenceSourceEvent

    /**
     * Media session metadata / playback changed — produced by the Media Detector
     * (MediaSessionManager.ActiveSessionsChangedListener / MediaController.Callback).
     */
    data class MediaChanged(
        val title: String?,
        val artist: String?,
        val isPlaying: Boolean,
        val timestampMs: Long = System.currentTimeMillis(),
    ) : PresenceSourceEvent

    /**
     * Manual or Custom RPC entry updated by the user (drag-reordered priority,
     * custom timestamps, inline labels).
     */
    data class ManualRpcChanged(
        val label: String?,
        val details: String?,
        val startEpochMs: Long?,
        val timestampMs: Long = System.currentTimeMillis(),
    ) : PresenceSourceEvent
}
