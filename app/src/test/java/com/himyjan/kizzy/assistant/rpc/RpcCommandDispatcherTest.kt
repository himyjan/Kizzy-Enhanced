/*
 *
 * ******************************************************************
 * *  *  * RpcCommandDispatcherTest.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.rpc

import com.himyjan.kizzy.assistant.bridge.VoiceAssistantBridge
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure coroutine tests for [RpcCommandDispatcher] state transitions and rollback. */
class RpcCommandDispatcherTest {

    private var clock = 1_700_000_000L
    private val clockFn: () -> Long = { clock }

    @Test
    fun invalidJson_isRejectedWithoutTouchingBridge() = runTest {
        val bridge = mockk<VoiceAssistantBridge>(relaxed = true)
        val dispatcher = RpcCommandDispatcher(bridge, clockFn)

        val outcome = dispatcher.dispatchRawOutput(
            """{"type":"set_timer_mode","mode":"countdown_seconds","durationSeconds":0}"""
        )

        assertTrue(outcome is RpcDispatchOutcome.ValidationFailed)
        assertEquals(ActivePresenceState(), dispatcher.currentPresenceState())
        coVerify(exactly = 0) { bridge.publishPresenceState(any()) }
    }

    @Test
    fun setActivityThenClearActivity_publishesAndClears() = runTest {
        val bridge = mockk<VoiceAssistantBridge>(relaxed = true)
        coJustRun { bridge.publishPresenceState(any()) }
        coJustRun { bridge.clearPresence(any()) }
        val dispatcher = RpcCommandDispatcher(bridge, clockFn)

        val setResult = dispatcher.dispatchRawOutput(
            """
            {"type":"set_activity","patch":{"activityType":"playing","name":"Kizzy","details":"RPC"},"resetTimer":true}
            """.trimIndent()
        )
        assertTrue(setResult is RpcDispatchOutcome.Applied)
        val active = (setResult as RpcDispatchOutcome.Applied).presenceState
        assertEquals(RpcActivityType.PLAYING, active.activityType)
        assertEquals(1_700_000_000L, active.startTimestampEpochSec)
        assertNull(active.endTimestampEpochSec)
        assertEquals(TimerMode.ELAPSED_FROM_NOW, active.timerMode)

        clock = 1_700_000_300L
        val clearResult = dispatcher.dispatchRawOutput("""{"type":"clear_activity"}""")
        assertTrue(clearResult is RpcDispatchOutcome.Applied)
        assertEquals(ActivePresenceState(), dispatcher.currentPresenceState())
        coVerify(exactly = 1) { bridge.publishPresenceState(active) }
        coVerify(exactly = 1) { bridge.clearPresence(ClearReason.USER_REQUEST) }
    }

    @Test
    fun countdownTimer_computesEndTimestampFromClock() = runTest {
        val bridge = mockk<VoiceAssistantBridge>(relaxed = true)
        coJustRun { bridge.publishPresenceState(any()) }
        val dispatcher = RpcCommandDispatcher(bridge, clockFn)

        clock = 1_700_010_000L
        val outcome = dispatcher.dispatchCommand(
            RpcCommand.SetTimerMode(TimerMode.COUNTDOWN_SECONDS, 1_500L)
        )

        assertTrue(outcome is RpcDispatchOutcome.Applied)
        val state = (outcome as RpcDispatchOutcome.Applied).presenceState
        assertEquals(TimerMode.COUNTDOWN_SECONDS, state.timerMode)
        assertEquals(1_700_010_000L, state.startTimestampEpochSec)
        assertEquals(1_700_011_500L, state.endTimestampEpochSec)
    }

    @Test
    fun updateFields_preserveTimerFalse_resetsStartTimestamp() = runTest {
        val bridge = mockk<VoiceAssistantBridge>(relaxed = true)
        coJustRun { bridge.publishPresenceState(any()) }
        val dispatcher = RpcCommandDispatcher(bridge, clockFn)

        dispatcher.dispatchCommand(
            RpcCommand.SetActivity(
                PresencePatch(name = "Kizzy", details = "Initial"),
                resetTimer = true,
            )
        )
        val before = dispatcher.currentPresenceState()
        assertEquals(1_700_000_000L, before.startTimestampEpochSec)

        clock = 1_700_000_500L
        dispatcher.dispatchCommand(
            RpcCommand.UpdateFields(PresencePatch(state = "Updated"), preserveTimer = false)
        )

        val after = dispatcher.currentPresenceState()
        assertEquals("Updated", after.state)
        assertEquals(1_700_000_500L, after.startTimestampEpochSec)
        assertNull(after.endTimestampEpochSec)
    }

    @Test
    fun bridgeFailure_rollsBackStateAndReturnsBridgeFailed() = runTest {
        val bridge = mockk<VoiceAssistantBridge>(relaxed = true)
        coJustRun { bridge.publishPresenceState(any()) }
        val dispatcher = RpcCommandDispatcher(bridge, clockFn)

        dispatcher.dispatchCommand(
            RpcCommand.SetActivity(PresencePatch(name = "Kizzy", details = "Initial"), resetTimer = true)
        )
        val beforeFailure = dispatcher.currentPresenceState()

        coEvery { bridge.publishPresenceState(any()) } throws IllegalStateException("IPC closed")

        val failed = dispatcher.dispatchCommand(RpcCommand.UpdateFields(PresencePatch(state = "Nope")))

        assertTrue(failed is RpcDispatchOutcome.BridgeFailed)
        assertEquals("IPC closed", (failed as RpcDispatchOutcome.BridgeFailed).message)
        assertEquals(beforeFailure, dispatcher.currentPresenceState())
        assertFalse(dispatcher.currentPresenceState().state == "Nope")
    }

    @Test
    fun setPaused_thenClear_preservesPauseFlag() = runTest {
        val bridge = mockk<VoiceAssistantBridge>(relaxed = true)
        coJustRun { bridge.publishPresenceState(any()) }
        coJustRun { bridge.setPresencePaused(any(), any()) }
        coJustRun { bridge.clearPresence(any()) }
        val dispatcher = RpcCommandDispatcher(bridge, clockFn)

        dispatcher.dispatchCommand(RpcCommand.SetActivity(PresencePatch(name = "Kizzy"), resetTimer = true))
        dispatcher.dispatchCommand(RpcCommand.SetPaused(true))
        assertTrue(dispatcher.currentPresenceState().isPaused)

        dispatcher.dispatchCommand(RpcCommand.ClearActivity())
        assertTrue(dispatcher.currentPresenceState().isPaused)
        assertNull(dispatcher.currentPresenceState().name)
        coVerify(exactly = 1) { bridge.clearPresence(ClearReason.USER_REQUEST) }
    }
}
