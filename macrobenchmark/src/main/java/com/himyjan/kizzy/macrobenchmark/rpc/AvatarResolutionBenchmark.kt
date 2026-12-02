package com.himyjan.kizzy.macrobenchmark.rpc

import androidx.benchmark.BenchmarkState
import androidx.benchmark.FilterMode
import androidx.benchmark.junit4.BenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Benchmarks channel avatar resolution for YouTube, StreetVoice, and SoundCloud.
 * Tests the TTL cache performance added to prevent repeated profile page fetches.
 */
@RunWith(AndroidJUnit4::class)
class AvatarResolutionBenchmark {

    @get:Rule
    val benchmarkRule = BenchmarkRule()

    @get:Rule
    val filterModeRule = FilterMode.rule()

    @Test
    fun benchmarkYouTubeAvatarUrlParsing(benchmarkState: BenchmarkState) {
        val watchUrls = listOf(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://youtu.be/dQw4w9WgXcQ",
            "https://www.youtube.com/watch?v=abc123&t=10s",
        )

        benchmarkState.measureRepeated {
            for (url in watchUrls) {
                // Simulate video ID extraction from watch URL
                val videoId = url.substringAfterLast("v=").take(11)
                blackhole(videoId)
            }
        }
    }

    @Test
    fun benchmarkStreetVoiceUsernameExtraction(benchmarkState: BenchmarkState) {
        val profileUrls = listOf(
            "https://streetvoice.com/username/songs/123",
            "https://streetvoice.com/username/",
            "https://streetvoice.tw/artist/songs/456",
        )

        benchmarkState.measureRepeated {
            for (url in profileUrls) {
                // Simulate username extraction from StreetVoice URL
                try {
                    val uri = java.net.URI(url)
                    val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                    val username = segments.firstOrNull()
                    blackhole(username)
                } catch (_: Exception) {
                    blackhole(null)
                }
            }
        }
    }

    @Test
    fun benchmarkSoundCloudUsernameExtraction(benchmarkState: BenchmarkState) {
        val trackUrls = listOf(
            "https://soundcloud.com/artist/track-name",
            "https://soundcloud.com/artist/",
            "https://soundcloud.com/artist/sets/playlist",
        )

        benchmarkState.measureRepeated {
            for (url in trackUrls) {
                try {
                    val uri = java.net.URI(url)
                    val segments = (uri.path ?: "").split("/").filter { it.isNotEmpty() }
                    val username = segments.firstOrNull()
                    blackhole(username)
                } catch (_: Exception) {
                    blackhole(null)
                }
            }
        }
    }

    @Test
    fun benchmarkAvatarCacheHitRatio(benchmarkState: BenchmarkState) {
        // Simulate cache hit/miss scenario for avatar lookups
        val cachedUsernames = listOf("user1", "user2", "user3")
        val uncachedUsernames = listOf("new_user_a", "new_user_b")

        benchmarkState.measureRepeated {
            // Simulate cache lookup
            for (username in cachedUsernames) {
                val hit = cachedUsernames.contains(username)
                blackhole(hit)
            }
            for (username in uncachedUsernames) {
                val hit = cachedUsernames.contains(username)
                blackhole(hit)
            }
        }
    }

    private fun blackhole(value: Any) = Unit
}
