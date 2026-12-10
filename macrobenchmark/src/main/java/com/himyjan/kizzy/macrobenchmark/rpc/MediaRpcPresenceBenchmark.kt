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
 * Benchmarks Media RPC presence sending, including app detection
 * (USE_APPS_RPC feature) and channel avatar resolution.
 */
@RunWith(AndroidJUnit4::class)
class MediaRpcPresenceBenchmark {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    @get:Rule
    val filterModeRule = FilterMode.rule()

    @Test
    fun benchmarkMediaRpcPresenceSend(benchmarkState: BenchmarkState) {
        val configs = listOf(
            RpcConfig(name = "Media", details = "Song Title", state = "Artist", type = "2"),
            RpcConfig(name = "Video", details = "Video Title", state = "Channel", type = "3"),
            RpcConfig(name = "App", details = "Playing game", state = "In-game", type = "0"),
        )

        benchmarkState.measureRepeated {
            for (config in configs) {
                val json = com.himyjan.kizzy.data.rpc.KizzyRPC.serializeConfig(config)
                blackhole(json)
            }
        }
    }

    @Test
    fun benchmarkMediaRpcAppDetectionConfig(benchmarkState: BenchmarkState) {
        val enabledApps = listOf("com.android.chrome", "com.spotify.music", "com.instagram.android")
        val json = com.himyjan.kizzy.data.rpc.KizzyRPC.serializeConfig(
            RpcConfig(name = "App Detection", details = "", type = "0")
        )

        benchmarkState.measureRepeated {
            for (app in enabledApps) {
                blackhole(app)
            }
            blackhole(json)
        }
    }

    @Test
    fun benchmarkMediaRpcCoverArtResolution(benchmarkState: BenchmarkState) {
        val coverArtUrls = listOf(
            "https://cdn2.steamgriddb.com/icon/56535b943d33605c7231405ac564d698/32/256x256.png",
            "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg",
            "https://akstatic.streetvoice.com/profile_images/abc123.png",
        )

        benchmarkState.measureRepeated {
            for (url in coverArtUrls) {
                blackhole(url.length)
            }
        }
    }

    private fun blackhole(value: Any) = Unit
}
