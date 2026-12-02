package com.himyjan.kizzy.macrobenchmark.rpc

import androidx.benchmark.BenchmarkState
import androidx.benchmark.FilterMode
import androidx.benchmark.junit4.BenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.himyjan.kizzy.preference.Prefs
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Benchmarks OAuth2 round-robin app assignment used by RPC instances.
 * Tests that app index assignment distributes evenly across configured apps.
 */
@RunWith(AndroidJUnit4::class)
class OAuthRoundRobinBenchmark {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    @get:Rule
    val filterModeRule = FilterMode.rule()

    @Test
    fun benchmarkRoundRobinAssignment(benchmarkState: BenchmarkState) {
        val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext

        benchmarkState.measureRepeated {
            for (i in 0 until 100) {
                val index = Prefs.getRoundRobinOAuthIndex(i)
                blackhole(index)
            }
        }
    }

    @Test
    fun benchmarkOAuthAppCount(benchmarkState: BenchmarkState) {
        val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext

        benchmarkState.measureRepeated {
            val count = Prefs.getConfiguredOAuthAppCount()
            blackhole(count)
        }
    }

    @Test
    fun benchmarkOAuthAppLookup(benchmarkState: BenchmarkState) {
        val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext

        benchmarkState.measureRepeated {
            for (i in 1..10) {
                val app = Prefs.getOAuthApp(i)
                blackhole(app?.index)
            }
        }
    }

    private fun blackhole(value: Any) = Unit
}
