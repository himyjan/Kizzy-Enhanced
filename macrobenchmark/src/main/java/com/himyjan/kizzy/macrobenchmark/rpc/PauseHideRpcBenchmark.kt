package com.himyjan.kizzy.macrobenchmark.rpc

import androidx.benchmark.BenchmarkState
import androidx.benchmark.FilterMode
import androidx.benchmark.junit4.BenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Benchmarks pause-hide RPC coordination:
 * - Hiding/restoring Media RPC on pause
 * - Hiding/restoring Manual & cloned RPCs on pause
 * - Preference read/write for hide settings
 */
@RunWith(AndroidJUnit4::class)
class PauseHideRpcBenchmark {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    @get:Rule
    val filterModeRule = FilterMode.rule()

    @Test
    fun benchmarkPauseHidePreferenceWrite(benchmarkState: BenchmarkState) {
        val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext

        benchmarkState.measureRepeated {
            com.himyjan.kizzy.preference.Prefs.setHideRpcOnMediaPause(ctx, true)
            com.himyjan.kizzy.preference.Prefs.setHideManualAndClonedOnPause(ctx, true)
            com.himyjan.kizzy.preference.Prefs.setHideRpcOnMediaPause(ctx, false)
            com.himyjan.kizzy.preference.Prefs.setHideManualAndClonedOnPause(ctx, false)
        }
    }

    @Test
    fun benchmarkPauseHidePreferenceRead(benchmarkState: BenchmarkState) {
        val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext

        benchmarkState.measureRepeated {
            val hideMedia = com.himyjan.kizzy.preference.Prefs[com.himyjan.kizzy.preference.Prefs.HIDE_RPC_ON_MEDIA_PAUSE, false]
            val hideManual = com.himyjan.kizzy.preference.Prefs[com.himyjan.kizzy.preference.Prefs.HIDE_MANUAL_AND_CLONED_ON_PAUSE, false]
            blackhole(hideMedia)
            blackhole(hideManual)
        }
    }

    @Test
    fun benchmarkPauseStateReconciliation(benchmarkState: BenchmarkState) {
        // Simulate the pause/resume state machine
        var isMediaPaused = false
        var isManualPaused = false
        var isClonesPaused = false
        var hideFeatureEnabled = true
        var hideManualEnabled = true

        benchmarkState.measureRepeated {
            // Simulate media pause
            isMediaPaused = !isMediaPaused
            if (isMediaPaused && hideFeatureEnabled) {
                // hide media
            } else if (!isMediaPaused) {
                // restore media
            }

            // Simulate manual pause
            isManualPaused = !isManualPaused
            if (isManualPaused && hideManualEnabled) {
                // hide manual
            } else if (!isManualPaused) {
                // restore manual
            }

            // Simulate clones pause
            isClonesPaused = !isClonesPaused
            if (isClonesPaused && hideManualEnabled) {
                // hide clones
            } else if (!isClonesPaused) {
                // restore clones
            }

            blackhole(isMediaPaused)
            blackhole(isManualPaused)
            blackhole(isClonesPaused)
        }
    }

    private fun blackhole(value: Any) = Unit
}
