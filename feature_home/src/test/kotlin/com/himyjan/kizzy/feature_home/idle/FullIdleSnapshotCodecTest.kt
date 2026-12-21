package com.himyjan.kizzy.feature_home.idle

import com.himyjan.kizzy.domain.idle.FullIdleSnapshot
import com.himyjan.kizzy.domain.idle.FullIdleWorkNames
import org.junit.Assert.assertEquals
import org.junit.Test

/** Offline tests for the Full Idle snapshot bitmask used to restore background work. */
class FullIdleSnapshotCodecTest {

    @Test
    fun `active work names survive encode decode round trip`() {
        val snapshot = FullIdleSnapshot(
            manualRpcRunning = true,
            widgetSyncWasActive = true,
            activeWorkNames = setOf(FullIdleWorkNames.LOG_CLEANUP),
        )

        assertEquals(snapshot, FullIdleSnapshotCodec.decode(FullIdleSnapshotCodec.encode(snapshot)))
    }

    @Test
    fun `multiple work names round trip without collision`() {
        val snapshot = FullIdleSnapshot(
            appDetectionRunning = true,
            activeWorkNames = FullIdleWorkNames.managed.toSet(),
        )

        val decoded = FullIdleSnapshotCodec.decode(FullIdleSnapshotCodec.encode(snapshot))
        assertEquals(FullIdleWorkNames.managed.toSet(), decoded.activeWorkNames)
        assertEquals(true, decoded.appDetectionRunning)
    }

    @Test
    fun `legacy snapshot with only coarse work flag restores all managed jobs`() {
        // Older persisted snapshots stored BIT_WIDGET_SYNC but no per-job bits. They must
        // still restore the recurring jobs so the status count returns to its real value.
        val legacy = 1 shl 3 // BIT_WIDGET_SYNC

        val decoded = FullIdleSnapshotCodec.decode(legacy)
        assertEquals(FullIdleWorkNames.managed.toSet(), decoded.activeWorkNames)
        assertEquals(true, decoded.widgetSyncWasActive)
    }

    @Test
    fun `snapshot with no work active restores nothing`() {
        val decoded = FullIdleSnapshotCodec.decode(0)
        assertEquals(emptySet<String>(), decoded.activeWorkNames)
    }
}
