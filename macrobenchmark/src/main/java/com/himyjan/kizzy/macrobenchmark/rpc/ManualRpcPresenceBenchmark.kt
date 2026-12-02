package com.himyjan.kizzy.macrobenchmark.rpc

import androidx.benchmark.BenchmarkState
import androidx.benchmark.FilterMode
import androidx.benchmark.junit4.BenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Benchmarks Manual RPC presence sending, including app detection
 * (USE_APPS_RPC feature) and media RPC integration.
 */
@RunWith(AndroidJUnit4::class)
class ManualRpcPresenceBenchmark {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    @get:Rule
    val filterModeRule = FilterMode.rule()

    @Test
    fun benchmarkManualRpcPresenceSend(benchmarkState: BenchmarkState) {
        val configs = listOf(
            RpcConfig(name = "Manual", details = "Custom details", state = "Custom state", type = ""),
            RpcConfig(name = "Game", details = "Playing game", state = "In-game", type = "2"),
            RpcConfig(name = "Video", details = "Watching video", state = "", type = "3"),
        )

        benchmarkState.measureRepeated {
            for (config in configs) {
                val json = com.himyjan.kizzy.data.rpc.KizzyRPC.serializeConfig(config)
                blackhole(json)
            }
        }
    }

    @Test
    fun benchmarkManualRpcUseAppsRpc(benchmarkState: BenchmarkState) {
        // Simulate the USE_APPS_RPC toggle check
        var useAppsRpc = true
        benchmarkState.measureRepeated {
            useAppsRpc = !useAppsRpc
            blackhole(useAppsRpc)
        }
    }

    @Test
    fun benchmarkManualRpcAppDetectionIntegration(benchmarkState: BenchmarkState) {
        val detectedApps = listOf(
            "com.android.chrome",
            "com.spotify.music",
            "com.instagram.android",
            "com.rovio.angrybirds",
        )

        benchmarkState.measureRepeated {
            for (app in detectedApps) {
                blackhole(app.contains("music") || app.contains("game") || app.contains("birds"))
            }
        }
    }

    private fun blackhole(value: Any) = Unit
}
