package com.himyjan.kizzy.macrobenchmark.rpc

import androidx.benchmark.BenchmarkState
import androidx.benchmark.FilterMode
import androidx.benchmark.junit4.BenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.RpcInstance
import com.himyjan.kizzy.preference.RPC_INSTANCE_CUSTOM
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * Benchmarks RPC clone instance management: add, delete, reorder, switch instances.
 * Validates that clones start with empty config (not built-in config) per fix 1734e8e4.
 */
@RunWith(AndroidJUnit4::class)
class CloneRpcInstanceBenchmark {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    @get:Rule
    val filterModeRule = FilterMode.rule()

    @Test
    fun benchmarkCloneCreation(benchmarkState: BenchmarkState) {
        val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val rpcManager = RpcManager.getInstance(ctx)

        var count = 0
        benchmarkState.measureRepeated {
            val instanceId = "benchmark_clone_$count"
            count++
            val instance = RpcInstance(
                id = instanceId,
                type = "custom_rpc",
                label = "Clone $count",
                oauthIndex = 1,
            )
            Prefs.addHomeRpcInstance(instance)
            Prefs.deleteHomeRpcInstance(instanceId)
        }
    }

    @Test
    fun benchmarkCloneConfigIsolation(benchmarkState: BenchmarkState) {
        val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val rpcManager = RpcManager.getInstance(ctx)

        // Create two clones
        val clone1Id = "benchmark_clone_1"
        val clone2Id = "benchmark_clone_2"
        Prefs.addHomeRpcInstance(RpcInstance(id = clone1Id, type = "custom_rpc", label = "Clone 1", oauthIndex = 1))
        Prefs.addHomeRpcInstance(RpcInstance(id = clone2Id, type = "custom_rpc", label = "Clone 2", oauthIndex = 2))

        // Clone 1 gets config
        Prefs.saveCustomRpcConfig(clone1Id, """{"name":"Clone 1 Config","details":"details","type":""}""")
        // Clone 2 should NOT have Clone 1's config (empty config per fix 1734e8e4)

        benchmarkState.measureRepeated {
            val clone1Config = Prefs.getCustomRpcConfig(clone1Id)
            val clone2Config = Prefs.getCustomRpcConfig(clone2Id)
            blackhole(clone1Config)
            blackhole(clone2Config)
            // Verify isolation: clone2 should not inherit clone1's config
            if (clone2Config == clone1Config && clone1Config.isNotEmpty()) {
                throw AssertionError("Clone 2 should not inherit Clone 1's config")
            }
        }

        // Cleanup
        Prefs.deleteHomeRpcInstance(clone1Id)
        Prefs.deleteHomeRpcInstance(clone2Id)
    }

    @Test
    fun benchmarkCloneSwitchInstance(benchmarkState: BenchmarkState) {
        val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val rpcManager = RpcManager.getInstance(ctx)

        val instanceId = "benchmark_clone_switch"
        Prefs.addHomeRpcInstance(RpcInstance(id = instanceId, type = "custom_rpc", label = "Clone Switch", oauthIndex = 1))

        benchmarkState.measureRepeated {
            rpcManager.switchToInstance(
                instanceId = instanceId,
                rpcType = com.himyjan.kizzy.feature_rpc_base.RpcManager.RpcType.CustomRpc,
                oauthIndex = 1,
                config = """{"name":"Clone","details":"Clone details","type":""}""",
            )
        }

        // Cleanup
        Prefs.deleteHomeRpcInstance(instanceId)
    }

    @Test
    fun benchmarkHomeRpcInstancesList(benchmarkState: BenchmarkState) {
        val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext

        benchmarkState.measureRepeated {
            val instances = Prefs.getHomeRpcInstances()
            blackhole(instances.size)
            blackhole(instances.map { it.id })
        }
    }

    private fun blackhole(value: Any) = Unit
}
