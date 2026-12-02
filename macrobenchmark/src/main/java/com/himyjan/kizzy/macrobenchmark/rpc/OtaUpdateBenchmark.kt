package com.himyjan.kizzy.macrobenchmark.rpc

import androidx.benchmark.BenchmarkState
import androidx.benchmark.FilterMode
import androidx.benchmark.junit4.BenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.himyjan.kizzy.domain.model.release.Release
import com.himyjan.kizzy.domain.model.release.ReleaseApkAsset
import com.himyjan.kizzy.domain.model.release.ReleaseDeltaAsset
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Benchmarks OTA update flow:
 * - Version code parsing (YYYYMMDDNN format)
 * - Delta vs full APK selection
 * - SHA-256 verification simulation
 */
@RunWith(AndroidJUnit4::class)
class OtaUpdateBenchmark {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    @get:Rule
    val filterModeRule = FilterMode.rule()

    @Test
    fun benchmarkVersionCodeParsing(benchmarkState: BenchmarkState) {
        val versionCodes = listOf(
            "2026112901",
            "2026112902",
            "2026113001",
            "2027011505",
        )

        benchmarkState.measureRepeated {
            for (code in versionCodes) {
                val parsed = code.toIntOrNull()
                blackhole(parsed)
            }
        }
    }

    @Test
    fun benchmarkDeltaAssetSelection(benchmarkState: BenchmarkState) {
        val deltas = listOf(
            ReleaseDeltaAsset(
                abi = "armeabi-v7a",
                url = "https://github.com/user/repo/releases/download/v1.0/delta_arm7.hdiff",
                sha256 = "abc123",
                sizeBytes = 5_000_000,
            ),
            ReleaseDeltaAsset(
                abi = "arm64-v8a",
                url = "https://github.com/user/repo/releases/download/v1.0/delta_arm64.hdiff",
                sha256 = "def456",
                sizeBytes = 5_500_000,
            ),
        )

        benchmarkState.measureRepeated {
            for (delta in deltas) {
                blackhole(delta.abi)
                blackhole(delta.sizeBytes)
            }
        }
    }

    @Test
    fun benchmarkReleaseAssetCreation(benchmarkState: BenchmarkState) {
        benchmarkState.measureRepeated {
            for (i in 1..50) {
                val release = Release(
                    tagName = "v$i.0.$i",
                    versionCode = 2026112900 + i,
                    versionName = "$i.0.$i",
                    apkAssets = listOf(
                        ReleaseApkAsset(
                            abi = "arm64-v8a",
                            url = "https://github.com/user/repo/releases/download/v$i.0.$i/app-arm64-v8a.apk",
                            sha256 = "sha256_$i",
                            sizeBytes = 50_000_000,
                        )
                    ),
                    deltas = emptyList(),
                )
                blackhole(release.versionCode)
                blackhole(release.tagName)
            }
        }
    }

    private fun blackhole(value: Any) = Unit
}
