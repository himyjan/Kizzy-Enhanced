package com.himyjan.kizzy.feature_home.idle

import com.himyjan.kizzy.domain.idle.FullIdleSnapshot
import com.himyjan.kizzy.domain.idle.FullIdleWorkNames

/**
 * Forward-compatible bitmask codec for [FullIdleSnapshot].
 *
 * Kept separate from the DataStore so the exact set of paused recurring jobs can be
 * verified offline. New bits are appended; old snapshots with no work bits but the legacy
 * coarse "work was active" flag are treated as all managed jobs being paused.
 */
internal object FullIdleSnapshotCodec {
    fun encode(snapshot: FullIdleSnapshot): Int {
        var mask = 0
        if (snapshot.appDetectionRunning) mask = mask or BIT_APP_DETECTION
        if (snapshot.manualRpcRunning) mask = mask or BIT_MANUAL_RPC
        if (snapshot.mediaRpcRunning) mask = mask or BIT_MEDIA_RPC
        if (snapshot.widgetSyncWasActive) mask = mask or BIT_WIDGET_SYNC
        WORK_NAME_BITS.forEach { (name, bit) ->
            if (name in snapshot.activeWorkNames) mask = mask or bit
        }
        return mask
    }

    fun decode(mask: Int): FullIdleSnapshot {
        val workNames = WORK_NAME_BITS.filter { (_, bit) -> mask and bit != 0 }
            .map { (name, _) -> name }.toSet()
        val effectiveWorkNames = if (workNames.isEmpty() && mask and BIT_WIDGET_SYNC != 0) {
            FullIdleWorkNames.managed.toSet()
        } else {
            workNames
        }
        return FullIdleSnapshot(
            appDetectionRunning = mask and BIT_APP_DETECTION != 0,
            manualRpcRunning = mask and BIT_MANUAL_RPC != 0,
            mediaRpcRunning = mask and BIT_MEDIA_RPC != 0,
            widgetSyncWasActive = mask and BIT_WIDGET_SYNC != 0,
            activeWorkNames = effectiveWorkNames,
        )
    }

    private const val BIT_APP_DETECTION = 1 shl 0
    private const val BIT_MANUAL_RPC = 1 shl 1
    private const val BIT_MEDIA_RPC = 1 shl 2
    private const val BIT_WIDGET_SYNC = 1 shl 3
    private const val BIT_WORK_RPC_SYNC = 1 shl 4
    private const val BIT_WORK_LOG_CLEANUP = 1 shl 5
    private const val BIT_WORK_APP_DETECTION = 1 shl 6

    private val WORK_NAME_BITS: Map<String, Int> = mapOf(
        FullIdleWorkNames.RPC_SYNC to BIT_WORK_RPC_SYNC,
        FullIdleWorkNames.LOG_CLEANUP to BIT_WORK_LOG_CLEANUP,
        FullIdleWorkNames.APP_DETECTION to BIT_WORK_APP_DETECTION,
    )
}
