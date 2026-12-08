package com.himyjan.kizzy.data.repository

import com.himyjan.kizzy.data.remote.ApiService
import com.himyjan.kizzy.data.remote.ImgurApiService
import com.himyjan.kizzy.data.rpc.DiscordAssetCredential
import com.himyjan.kizzy.data.rpc.ExternalAssetResolver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.mockk.any
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure-JVM tests for [KizzyRepositoryImpl] using MockK and a controllable clock.
 *
 * Notes:
 * - [Prefs] reads only touch the in-memory [_prefsState] map, which defaults to empty on
 *   the JVM without Robolectric, so `resolveCurrentCredentials()` returns an empty list and
 *   only Cloudflare (if configured) is attempted — the mocked [ExternalAssetResolver] is
 *   exercised instead.
 * - [assetKeyResolver] caching is asserted by verifying [ExternalAssetResolver.resolve]
 *   is invoked exactly once across repeated calls for the same URL.
 * - `HttpResponse.bodyAsText()` is a Ktor extension function that MockK cannot mock, so the
 *   `getGames` TTL test uses a real [HttpClient](MockEngine) instead of mocking [ApiService].
 */
class KizzyRepositoryImplTest {

    private val jsonConfig = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun `getImage caches resolved asset key via assetKeyResolver across repeated calls`() = runTest {
        val api = mockk<ApiService>()
        val imgurApi = mockk<ImgurApiService>()
        val externalAssetResolver = mockk<ExternalAssetResolver>()
        val nowMs = AtomicLong(1_000_000L)

        // On the JVM without Prefs initialized, credentials is an empty list.
        coEvery {
            externalAssetResolver.resolve(
                imageUrl = "https://i.ytimg.com/vi/dIbUTKRoWMY/hqdefault.jpg",
                credentials = any(),
            )
        } returns "mp:external/youtube_thumb_123"

        val repo = KizzyRepositoryImpl(
            api = api,
            imgurApi = imgurApi,
            json = jsonConfig,
            externalAssetResolver = externalAssetResolver,
            elapsedRealtimeMs = { nowMs.get() },
        )

        val url = "https://i.ytimg.com/vi/dIbUTKRoWMY/hqdefault.jpg"
        val first = repo.getImage(url)
        val second = repo.getImage(url)

        assertEquals("mp:external/youtube_thumb_123", first)
        assertEquals("mp:external/youtube_thumb_123", second)

        // assetKeyResolver caches the result after the first resolution: resolver invoked once.
        coVerify(exactly = 1) {
            externalAssetResolver.resolve(
                imageUrl = url,
                credentials = any(),
            )
        }
    }

    @Test
    fun `getImage propagates CancellationException`() = runTest {
        val api = mockk<ApiService>()
        val imgurApi = mockk<ImgurApiService>()
        val externalAssetResolver = mockk<ExternalAssetResolver>()
        val nowMs = AtomicLong(1_000_000L)

        coEvery {
            externalAssetResolver.resolve(
                imageUrl = "https://i.ytimg.com/vi/dIbUTKRoWMY/hqdefault.jpg",
                credentials = any(),
            )
        } answers {
            throw CancellationException()
        }

        val repo = KizzyRepositoryImpl(
            api = api,
            imgurApi = imgurApi,
            json = jsonConfig,
            externalAssetResolver = externalAssetResolver,
            elapsedRealtimeMs = { nowMs.get() },
        )

        // CancellationException must propagate, not be swallowed as null.
        assertFailsWith<CancellationException> {
            repo.getImage("https://i.ytimg.com/vi/dIbUTKRoWMY/hqdefault.jpg")
        }
    }

    @Test
    fun `getGames respects 1-hour cache TTL and refreshes after expiration`() = runTest {
        val nowMs = AtomicLong(1_000_000L)
        val fetchCount = AtomicInteger(0)

        // Real Ktor client with MockEngine so HttpResponse.bodyAsText() works on real responses.
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    val idx = fetchCount.incrementAndGet()
                    val payload = """[{"label":"nintendo","title":"Game $idx"}]"""
                    respond(
                        content = payload,
                        status = HttpStatusCode.OK,
                    )
                }
            }
        }

        val api = ApiService(
            client = client,
            baseUrl = "",
            githubBaseUrl = "",
            gamesApiUrl = "https://games.example.com/games.json",
        )
        val imgurApi = mockk<ImgurApiService>()
        val externalAssetResolver = mockk<ExternalAssetResolver>(relaxed = true)

        val repo = KizzyRepositoryImpl(
            api = api,
            imgurApi = imgurApi,
            json = jsonConfig,
            externalAssetResolver = externalAssetResolver,
            elapsedRealtimeMs = { nowMs.get() },
        )

        // 1. Initial fetch at t = 1,000,000 ms; cache expires at t + 3,600,000 ms.
        val initialGames = repo.getGames()
        assertEquals(1, initialGames.size)
        assertEquals("Game 1", initialGames.first().game_title)
        assertEquals(1, fetchCount.get())

        // 2. Advance 59 minutes -> still within the 1-hour TTL; returns cached "Game 1".
        nowMs.addAndGet(59L * 60L * 1_000L)
        val withinTtlGames = repo.getGames()
        assertEquals("Game 1", withinTtlGames.first().game_title)
        assertEquals(1, fetchCount.get())

        // 3. Advance past 1 hour -> cache expired; fetches fresh "Game 2".
        nowMs.addAndGet(2L * 60L * 1_000L)
        val refreshedGames = repo.getGames()
        assertEquals("Game 2", refreshedGames.first().game_title)
        assertEquals(2, fetchCount.get())

        client.close()
    }

    @Test
    fun `getGames propagates CancellationException`() = runTest {
        val api = mockk<ApiService>()
        val imgurApi = mockk<ImgurApiService>()
        val externalAssetResolver = mockk<ExternalAssetResolver>()
        val nowMs = AtomicLong(1_000_000L)

        coEvery { api.getGames() } answers {
            throw CancellationException()
        }

        val repo = KizzyRepositoryImpl(
            api = api,
            imgurApi = imgurApi,
            json = jsonConfig,
            externalAssetResolver = externalAssetResolver,
            elapsedRealtimeMs = { nowMs.get() },
        )

        assertFailsWith<CancellationException> {
            repo.getGames()
        }
    }
}
