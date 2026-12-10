package com.himyjan.kizzy.data.repository

import com.himyjan.kizzy.data.remote.ApiService
import com.himyjan.kizzy.data.remote.ImgurApiService
import com.himyjan.kizzy.data.rpc.ExternalAssetResolver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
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
 * - `HttpResponse.bodyAsText()` is a Ktor extension function that MockK cannot mock, so the
 *   `getGames` TTL test uses a real [HttpClient](MockEngine) instead of mocking [ApiService].
 */
class KizzyRepositoryImplTest {

    private val jsonConfig = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun `getImage returns null when external asset resolution fails`() = runTest {
        val api = mockk<ApiService>()
        val imgurApi = mockk<ImgurApiService>()
        val externalAssetResolver = mockk<ExternalAssetResolver>(relaxed = true)
        val nowMs = AtomicLong(1_000_000L)

        val repo = KizzyRepositoryImpl(
            api = api,
            imgurApi = imgurApi,
            json = jsonConfig,
            externalAssetResolver = externalAssetResolver,
            elapsedRealtimeMs = { nowMs.get() },
        )

        // Relaxed mock returns null for unresolved calls -> getImage returns null.
        val result = repo.getImage("https://i.ytimg.com/vi/dIbUTKRoWMY/maxresdefault.jpg")
        assertNull(result)
    }

    @Test
    fun `getGames respects 1-hour cache TTL and refreshes after expiration`() = runTest {
        val nowMs = AtomicLong(1_000_000L)
        val fetchCount = AtomicInteger(0)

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

        val initialGames = repo.getGames()
        assertEquals(1, initialGames.size)
        assertEquals("Game 1", initialGames.first().game_title)
        assertEquals(1, fetchCount.get())

        nowMs.addAndGet(59L * 60L * 1_000L)
        val withinTtlGames = repo.getGames()
        assertEquals("Game 1", withinTtlGames.first().game_title)
        assertEquals(1, fetchCount.get())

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
        val externalAssetResolver = mockk<ExternalAssetResolver>(relaxed = true)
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
