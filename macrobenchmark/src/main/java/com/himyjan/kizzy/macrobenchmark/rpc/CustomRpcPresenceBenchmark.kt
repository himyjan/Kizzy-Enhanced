package com.himyjan.kizzy.macrobenchmark.rpc

import androidx.benchmark.BenchmarkState
import androidx.benchmark.FilterMode
import androidx.benchmark.junit4.BenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.RpcInstance
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * Benchmarks Custom RPC presence sending performance, including the
 * type=4 (Custom Status) fallback that was fixed to resolve Discord
 * not showing Custom RPC presence.
 */
@RunWith(AndroidJUnit4::class)
class CustomRpcPresenceBenchmark {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    @get:Rule
    val filterModeRule = FilterMode.rule()

    @Test
    fun benchmarkCustomRpcPresenceSend(benchmarkState: BenchmarkState) {
        val rpcManager = RpcManager.getInstance(
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        )

        // Measure presence send latency with various config sizes
        val configs = listOf(
            RpcConfig(name = "Test", details = "Test details", type = ""),
            RpcConfig(name = "A very long activity name that tests serialization overhead",
                details = "Details with lots of text to test JSON serialization performance",
                type = ""),
            RpcConfig(name = "Game", details = "Playing game", type = "2"),
            RpcConfig(name = "Video", details = "Watching video", type = "3"),
        )

        benchmarkState.measureRepeated {
            for (config in configs) {
                val json = com.himyjan.kizzy.data.rpc.KizzyRPC.serializeConfig(config)
                // Simulate the type resolution logic from CustomRpcService
                val resolvedType = when {
                    config.type.isNotBlank() -> config.type.toIntOrNull()
                    else -> 4 // Custom Status fallback
                }
                blackhole(resolvedType)
                blackhole(json)
            }
        }
    }

    @Test
    fun benchmarkCustomRpcConfigParsing(benchmarkState: BenchmarkState) {
        val jsonConfigs = listOf(
            """{"name":"Test","details":"details","type":"","largeImg":"","smallImg":""}""",
            """{"name":"Long name with special chars 🎮","details":"Details with emoji 🎮 and unicode","type":"2","largeImg":"attachments/123/456.png","smallImg":"attachments/789/012.png"}""",
            """{"name":"","details":"","type":"","largeImg":"","smallImg":"","button1":"","button1link":"","button2":"","button2link":""}""",
        )

        benchmarkState.measureRepeated {
            for (json in jsonConfigs) {
                val config = com.himyjan.kizzy.feature_custom_rpc.components.sheet.stringToData(json)
                blackhole(config.name)
                blackhole(config.type)
            }
        }
    }

    @Test
    fun benchmarkCustomRpcSwitchInstance(benchmarkState: BenchmarkState) {
        val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val rpcManager = RpcManager.getInstance(ctx)

        // Pre-create an instance
        val instanceId = "benchmark_custom_instance"
        Prefs.addHomeRpcInstance(
            RpcInstance(
                id = instanceId,
                type = "custom_rpc",
                label = "Benchmark Custom",
                oauthIndex = 1,
            )
        )

        benchmarkState.measureRepeated {
            rpcManager.switchToInstance(
                instanceId = instanceId,
                rpcType = com.himyjan.kizzy.feature_rpc_base.RpcManager.RpcType.CustomRpc,
                oauthIndex = 1,
                config = """{"name":"Benchmark","details":"Benchmark details","type":""}""",
            )
        }

        // Cleanup
        Prefs.deleteHomeRpcInstance(instanceId)
    }

    private fun blackhole(value: Any) = Unit
}
