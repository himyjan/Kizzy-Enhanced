package com.himyjan.kizzy.data.rpc

import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.domain.interfaces.NoOpLogger
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure-JVM tests for [ExternalAssetResolver] using [MockEngine].
 *
 * A controllable [nowMs] clock makes the 429 cooldown, negative-cache TTL, and
 * expiry deterministic without wall-clock timing or Android dependencies.
 *
 * Note: the test client installs [ContentNegotiation] with kotlinx JSON so the resolver
 * can serialize the request body and deserialize `external_asset_path` responses, and
 * [HttpTimeout] so per-request `timeout { ... }` blocks are honored.
 */
class ExternalAssetResolverTest {

    private val jsonConfig = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun credential(
        applicationId: String = "app-1",
        authToken: String = "Bearer token-1",
    ) = DiscordAssetCredential(applicationId, authToken)

    private fun createTestClient(
        handler: suspend (url: String, method: String) -> Pair<HttpStatusCode, String>,
    ): HttpClient = HttpClient(MockEngine) {
        install(ContentNegotiation) {
            json(jsonConfig)
        }
        install(HttpTimeout) {
            requestTimeoutMillis = 5_000L
        }
        engine {
            addHandler { request ->
                val (status, body) = handler(request.url.toString(), request.method.value)
                respond(
                    content = body,
                    status = status,
                    headers = headersOf(
                        HttpHeaders.ContentType to listOf("application/json"),
                        // Discord sends Retry-After on 429; harmless on other responses.
                        HttpHeaders.RetryAfter to listOf("10"),
                    ),
                )
            }
        }
    }

    @Test
    fun `already resolved external key is returned without network calls`() = runTest {
        val discordCalls = AtomicInteger(0)
        val cloudflareCalls = AtomicInteger(0)

        val client = createTestClient { url, _ ->
            when {
                url.contains("discord.com/api/v10/applications/") -> {
                    discordCalls.incrementAndGet()
                    HttpStatusCode.OK to """[{"external_asset_path":"mp:external/unexpected"}]"""
                }
                url.startsWith("https://worker.example.com/image") -> {
                    cloudflareCalls.incrementAndGet()
                    HttpStatusCode.OK to """{"external_asset_path":"mp:external/unexpected"}"""
                }
                else -> HttpStatusCode.NotFound to ""
            }
        }

        val resolver = ExternalAssetResolver(
            httpClient = client,
            json = jsonConfig,
            cloudflareImageEndpoint = "https://worker.example.com/image",
            nowMs = { 100_000L },
            logger = NoOpLogger,
        )

        val key = resolver.resolve(
            imageUrl = "mp:external/already-resolved-id",
            credentials = listOf(credential()),
        )
        assertEquals("mp:external/already-resolved-id", key)
        assertEquals(0, discordCalls.get())
        assertEquals(0, cloudflareCalls.get())

        client.close()
    }

    @Test
    fun `Discord CDN URLs resolve to mp external keys via direct Discord or Cloudflare`() = runTest {
        val discordCalls = AtomicInteger(0)
        val cloudflareCalls = AtomicInteger(0)

        val client = createTestClient { url, _ ->
            when {
                url.contains("discord.com/api/v10/applications/") -> {
                    discordCalls.incrementAndGet()
                    HttpStatusCode.OK to """[{"external_asset_path":"mp:external/unexpected"}]"""
                }
                url.startsWith("https://worker.example.com/image") -> {
                    cloudflareCalls.incrementAndGet()
                    HttpStatusCode.OK to """{"external_asset_path":"mp:external/unexpected"}"""
                }
                else -> HttpStatusCode.NotFound to ""
            }
        }

        val resolver = ExternalAssetResolver(
            httpClient = client,
            json = jsonConfig,
            cloudflareImageEndpoint = "https://worker.example.com/image",
            nowMs = { 100_000L },
            logger = NoOpLogger,
        )

        // Discord CDN URLs carry signature query params (ex=...) that must be preserved so
        // Discord's CDN can serve the image. They are resolved to mp:external/ keys, not skipped.
        val cdnKey = resolver.resolve(
            imageUrl = "https://cdn.discordapp.com/attachments/123/456/file.png?ex=abc",
            credentials = listOf(credential()),
        )
        assertEquals("mp:external/unexpected", cdnKey)
        assertEquals(1, discordCalls.get()) // Discord resolved it directly
        assertEquals(0, cloudflareCalls.get()) // No Cloudflare fallback needed

        client.close()
    }

    @Test
    fun `429 triggers per-appId cooldown and falls back to Cloudflare until cooldown expires`() = runTest {
        val currentTimeMs = AtomicLong(100_000L)
        val discordCalls = AtomicInteger(0)
        val cloudflareCalls = AtomicInteger(0)
        var discordShouldRateLimit = true

        val client = createTestClient { url, _ ->
            when {
                url.contains("discord.com/api/v10/applications/") -> {
                    discordCalls.incrementAndGet()
                    if (discordShouldRateLimit) {
                        HttpStatusCode.TooManyRequests to """{"message":"You are being rate limited.","retry_after":10}"""
                    } else {
                        HttpStatusCode.OK to """[{"external_asset_path":"mp:external/from_discord_after_cooldown"}]"""
                    }
                }

                url.startsWith("https://worker.example.com/image") -> {
                    cloudflareCalls.incrementAndGet()
                    HttpStatusCode.OK to """{"external_asset_path":"mp:external/from_cloudflare"}"""
                }

                else -> HttpStatusCode.NotFound to ""
            }
        }

        val resolver = ExternalAssetResolver(
            httpClient = client,
            json = jsonConfig,
            cloudflareImageEndpoint = "https://worker.example.com/image",
            nowMs = { currentTimeMs.get() },
            logger = NoOpLogger,
        )
        val creds = listOf(credential("app-1", "Bearer token-1"))

        // 1. First URL: Discord returns 429 with Retry-After: 10s -> fallback to Cloudflare.
        val firstKey = resolver.resolve(
            imageUrl = "https://i.ytimg.com/vi/abc123/maxresdefault.jpg",
            credentials = creds,
        )
        assertEquals("mp:external/from_cloudflare", firstKey)
        assertEquals(1, discordCalls.get())
        assertEquals(1, cloudflareCalls.get())

        // 2. Advance 5s (still inside the 10s cooldown): skips Discord entirely, hits Cloudflare directly.
        currentTimeMs.addAndGet(5_000L)
        val secondKey = resolver.resolve(
            imageUrl = "https://i.ytimg.com/vi/def456/maxresdefault.jpg",
            credentials = creds,
        )
        assertEquals("mp:external/from_cloudflare", secondKey)
        assertEquals(1, discordCalls.get()) // Cooldown prevented another Discord call
        assertEquals(2, cloudflareCalls.get())

        // 3. Advance past the cooldown; Discord now succeeds, so no Cloudflare fallback is needed.
        currentTimeMs.addAndGet(6_000L)
        discordShouldRateLimit = false
        val thirdKey = resolver.resolve(
            imageUrl = "https://i.ytimg.com/vi/ghi789/maxresdefault.jpg",
            credentials = creds,
        )
        assertEquals("mp:external/from_discord_after_cooldown", thirdKey)
        assertEquals(2, discordCalls.get())
        assertEquals(2, cloudflareCalls.get())

        client.close()
    }

    @Test
    fun `429 rotates to next credential before falling back to Cloudflare`() = runTest {
        val currentTimeMs = AtomicLong(400_000L)
        val discordCalls = AtomicInteger(0)
        val cloudflareCalls = AtomicInteger(0)
        var app1ShouldRateLimit = true

        val client = createTestClient { url, _ ->
            when {
                url.contains("discord.com/api/v10/applications/") -> {
                    discordCalls.incrementAndGet()
                    // Only app-1 is rate limited; app-2 succeeds.
                    if (url.contains("/applications/app-1/") && app1ShouldRateLimit) {
                        HttpStatusCode.TooManyRequests to """{"message":"rate limited","retry_after":10}"""
                    } else {
                        HttpStatusCode.OK to """[{"external_asset_path":"mp:external/from_app2"}]"""
                    }
                }

                url.startsWith("https://worker.example.com/image") -> {
                    cloudflareCalls.incrementAndGet()
                    HttpStatusCode.OK to """{"external_asset_path":"mp:external/from_cloudflare"}"""
                }

                else -> HttpStatusCode.NotFound to ""
            }
        }

        val resolver = ExternalAssetResolver(
            httpClient = client,
            json = jsonConfig,
            cloudflareImageEndpoint = "https://worker.example.com/image",
            nowMs = { currentTimeMs.get() },
            logger = NoOpLogger,
        )
        // app-1 first (rate limited), app-2 second (succeeds) -> rotation avoids Cloudflare.
        val creds = listOf(
            credential("app-1", "Bearer token-1"),
            credential("app-2", "Bearer token-2"),
        )

        val key = resolver.resolve(
            imageUrl = "https://i.ytimg.com/vi/abc123/maxresdefault.jpg",
            credentials = creds,
        )
        assertEquals("mp:external/from_app2", key)
        assertEquals(2, discordCalls.get()) // app-1 (429) + app-2 (success)
        assertEquals(0, cloudflareCalls.get()) // No fallback needed

        client.close()
    }

    @Test
    fun `all credentials cooldown then Cloudflare fallback`() = runTest {
        val currentTimeMs = AtomicLong(500_000L)
        val discordCalls = AtomicInteger(0)
        val cloudflareCalls = AtomicInteger(0)

        val client = createTestClient { url, _ ->
            when {
                url.contains("discord.com/api/v10/applications/") -> {
                    discordCalls.incrementAndGet()
                    HttpStatusCode.TooManyRequests to """{"message":"rate limited","retry_after":10}"""
                }
                url.startsWith("https://worker.example.com/image") -> {
                    cloudflareCalls.incrementAndGet()
                    HttpStatusCode.OK to """{"external_asset_path":"mp:external/from_cloudflare"}"""
                }
                else -> HttpStatusCode.NotFound to ""
            }
        }

        val resolver = ExternalAssetResolver(
            httpClient = client,
            json = jsonConfig,
            cloudflareImageEndpoint = "https://worker.example.com/image",
            nowMs = { currentTimeMs.get() },
            logger = NoOpLogger,
        )
        val creds = listOf(
            credential("app-1", "Bearer token-1"),
            credential("app-2", "Bearer token-2"),
        )

        // Both credentials rate limited -> Cloudflare fallback.
        val key = resolver.resolve(
            imageUrl = "https://i.ytimg.com/vi/abc123/maxresdefault.jpg",
            credentials = creds,
        )
        assertEquals("mp:external/from_cloudflare", key)
        assertEquals(2, discordCalls.get())
        assertEquals(1, cloudflareCalls.get())

        client.close()
    }

    @Test
    fun `failed URL is negative cached and concurrent requests are coalesced`() = runTest {
        val currentTimeMs = AtomicLong(200_000L)
        val discordCalls = AtomicInteger(0)
        val cloudflareCalls = AtomicInteger(0)

        val client = createTestClient { url, _ ->
            when {
                url.contains("discord.com/api/v10/applications/") -> {
                    discordCalls.incrementAndGet()
                    HttpStatusCode.InternalServerError to ""
                }
                url.startsWith("https://worker.example.com/image") -> {
                    cloudflareCalls.incrementAndGet()
                    HttpStatusCode.BadGateway to ""
                }
                else -> HttpStatusCode.NotFound to ""
            }
        }

        val resolver = ExternalAssetResolver(
            httpClient = client,
            json = jsonConfig,
            cloudflareImageEndpoint = "https://worker.example.com/image",
            failureCacheTtlMs = 45_000L,
            nowMs = { currentTimeMs.get() },
            logger = NoOpLogger,
        )

        val badUrl = "https://example.com/broken.png"
        val creds = listOf(credential())

        // Start both coroutines concurrently so they overlap and share a single in-flight request.
        val callA = async { resolver.resolve(badUrl, creds) }
        val callB = async { resolver.resolve(badUrl, creds) }

        assertNull(callA.await())
        assertNull(callB.await())
        assertEquals(1, discordCalls.get())
        assertEquals(1, cloudflareCalls.get())

        // Within failureCacheTtlMs, the cached failure returns null without hitting the network.
        currentTimeMs.addAndGet(10_000L)
        assertNull(resolver.resolve(badUrl, creds))
        assertEquals(1, discordCalls.get())
        assertEquals(1, cloudflareCalls.get())

        // After the TTL expires, both endpoints are retried once more.
        currentTimeMs.addAndGet(40_000L)
        assertNull(resolver.resolve(badUrl, creds))
        assertEquals(2, discordCalls.get())
        assertEquals(2, cloudflareCalls.get())

        client.close()
    }

    @Test
    fun `empty credentials skips direct Discord and uses Cloudflare`() = runTest {
        val currentTimeMs = AtomicLong(600_000L)
        val discordCalls = AtomicInteger(0)
        val cloudflareCalls = AtomicInteger(0)

        val client = createTestClient { url, _ ->
            when {
                url.contains("discord.com/api/v10/applications/") -> {
                    discordCalls.incrementAndGet()
                    // Should never be reached when credentials are empty.
                    HttpStatusCode.OK to """[{"external_asset_path":"mp:external/unexpected"}]"""
                }
                url.startsWith("https://worker.example.com/image") -> {
                    cloudflareCalls.incrementAndGet()
                    HttpStatusCode.OK to "mp:external/from_cloudflare_no_auth"
                }
                else -> HttpStatusCode.NotFound to ""
            }
        }

        val resolver = ExternalAssetResolver(
            httpClient = client,
            json = jsonConfig,
            cloudflareImageEndpoint = "https://worker.example.com/image",
            nowMs = { currentTimeMs.get() },
            logger = NoOpLogger,
        )

        val key = resolver.resolve(
            imageUrl = "https://i.ytimg.com/vi/abc123/maxresdefault.jpg",
            credentials = emptyList(),
        )
        assertEquals("mp:external/from_cloudflare_no_auth", key)
        assertEquals(0, discordCalls.get())
        assertEquals(1, cloudflareCalls.get())

        client.close()
    }

    @Test
    fun `canonical worker response with embedded source url is preserved`() = runTest {
        // This is the actual response shape from https://kizzy-api.cjjdxhdjd.workers.dev/image:
        // {"id":"mp:external/<id>/https/i.ytimg.com/vi/<id>/maxresdefault.jpg"}
        // Discord's media proxy needs the URL suffix, so it must not be rejected.
        val sourceUrl = "https://i.ytimg.com/vi/dhEXZGQqsaI/maxresdefault.jpg"
        val canonicalKey = "mp:external/xqfgHmNN5U7nEr2yUIgC_VZtOVFiTZOx7STYn4zRihw/https/i.ytimg.com/vi/dhEXZGQqsaI/maxresdefault.jpg"
        val cloudflareCalls = AtomicInteger(0)

        val client = createTestClient { url, _ ->
            when {
                url.contains("discord.com/api/v10/applications/") ->
                    HttpStatusCode.Unauthorized to """{"message":"401 Unauthorized"}"""
                url.startsWith("https://worker.example.com/image") -> {
                    cloudflareCalls.incrementAndGet()
                    HttpStatusCode.OK to """{"id":"$canonicalKey"}"""
                }
                else -> HttpStatusCode.NotFound to ""
            }
        }

        val resolver = ExternalAssetResolver(
            httpClient = client,
            json = jsonConfig,
            cloudflareImageEndpoint = "https://worker.example.com/image",
            logger = NoOpLogger,
        )

        val key = resolver.resolve(sourceUrl, listOf(credential()))
        assertEquals(canonicalKey, key)
        assertEquals(1, cloudflareCalls.get())

        client.close()
    }

    @Test
    fun `worker placeholder asset path is transient and not negative cached`() = runTest {
        // Regression: the worker can return a placeholder key when its upstream fetch is
        // rate-limited. That must not be negative-cached for the failure TTL, otherwise
        // the channel icon stays missing for ~1 minute even though a retry succeeds.
        val cloudflareCalls = AtomicInteger(0)
        val goodKey =
            "mp:external/xqfgHmNN5U7nEr2yUIgC_VZtOVFiTZOx7STYn4zRihw/https/yt3.ggpht.com/avatar%3Ds0"
        val client = createTestClient { url, _ ->
            when {
                url.contains("discord.com/api/v10/applications/") ->
                    HttpStatusCode.Unauthorized to """{"message":"401 Unauthorized"}"""
                url.startsWith("https://worker.example.com/image") -> {
                    cloudflareCalls.incrementAndGet()
                    if (cloudflareCalls.get() == 1) {
                        HttpStatusCode.OK to """{"id":"mp:attachments/9292992/299292/test.png"}"""
                    } else {
                        HttpStatusCode.OK to """{"id":"$goodKey"}"""
                    }
                }
                else -> HttpStatusCode.NotFound to ""
            }
        }

        val resolver = ExternalAssetResolver(
            httpClient = client,
            json = jsonConfig,
            cloudflareImageEndpoint = "https://worker.example.com/image",
            failureCacheTtlMs = 45_000L,
            logger = NoOpLogger,
        )

        val url = "https://yt3.ggpht.com/avatar=s0"
        val creds = listOf(credential())
        assertNull(resolver.resolve(url, creds))
        // No negative cache entry: the next call retries immediately and succeeds.
        assertEquals(goodKey, resolver.resolve(url, creds))
        assertEquals(2, cloudflareCalls.get())
        client.close()
    }

    @Test
    fun `discord external asset path is normalized to canonical mp key`() = runTest {
        val sourceUrl = "https://i.ytimg.com/vi/dhEXZGQqsaI/maxresdefault.jpg"
        val canonicalKey = "mp:external/xqfgHmNN5U7nEr2yUIgC_VZtOVFiTZOx7STYn4zRihw/https/i.ytimg.com/vi/dhEXZGQqsaI/maxresdefault.jpg"

        val client = createTestClient { url, _ ->
            when {
                url.contains("discord.com/api/v10/applications/") ->
                    // Discord omits the `mp:` prefix in external_asset_path.
                    HttpStatusCode.OK to """[{"external_asset_path":"${canonicalKey.removePrefix("mp:")}"}]"""
                else -> HttpStatusCode.NotFound to ""
            }
        }

        val resolver = ExternalAssetResolver(
            httpClient = client,
            json = jsonConfig,
            cloudflareImageEndpoint = "https://worker.example.com/image",
            logger = NoOpLogger,
        )

        assertEquals(canonicalKey, resolver.resolve(sourceUrl, listOf(credential())))

        client.close()
    }

    @Test
    fun `URL-encoded Google size token is decoded and normalized to s0`() = runTest {
        val cloudflareCalls = AtomicInteger(0)
        var cloudflareSourceUrl: String? = null

        val client = createTestClient { url, _ ->
            when {
                url.startsWith("https://worker.example.com/image") -> {
                    cloudflareCalls.incrementAndGet()
                    cloudflareSourceUrl = urlQueryParameter(url, "url")
                    HttpStatusCode.OK to """{"external_asset_path":"mp:external/google-key"}"""
                }
                else -> HttpStatusCode.NotFound to ""
            }
        }

        val resolver = ExternalAssetResolver(
            httpClient = client,
            json = jsonConfig,
            cloudflareImageEndpoint = "https://worker.example.com/image",
            nowMs = { 100_000L },
            logger = NoOpLogger,
        )

        // %3D is a URL-encoded '=': Google's CDN does not decode it, so it serves a 48x48
        // thumbnail instead of the original. Decode %3D -> = then normalize =s48 -> =s0,
        // dropping the remaining size/flags suffix for the uncropped original.
        val key = resolver.resolve(
            imageUrl = "https://yt3.ggpht.com/abc/channel/photo%3Ds48-c-k-c0x00ffffff-no-rj",
            credentials = listOf(credential("app-1", "Bearer token-1")),
        )
        assertEquals("mp:external/google-key", key)
        assertEquals(1, cloudflareCalls.get())
        assertEquals("https://yt3.ggpht.com/abc/channel/photo=s0", cloudflareSourceUrl)

        client.close()
    }

    @Test
    fun `CDN processing query parameters are stripped before resolution`() = runTest {
        val discordCalls = AtomicInteger(0)
        val cloudflareCalls = AtomicInteger(0)
        var cloudflareSourceUrl: String? = null

        val client = createTestClient { url, _ ->
            when {
                url.contains("discord.com/api/v10/applications/") -> {
                    discordCalls.incrementAndGet()
                    // Direct Discord fails so the request falls back to Cloudflare and we
                    // can assert the URL Cloudflare receives is already stripped.
                    HttpStatusCode.Unauthorized to """{"message":"401 Unauthorized"}"""
                }
                url.startsWith("https://worker.example.com/image") -> {
                    cloudflareCalls.incrementAndGet()
                    cloudflareSourceUrl = urlQueryParameter(url, "url")
                    HttpStatusCode.OK to """{"external_asset_path":"mp:external/cloudflare-key"}"""
                }
                else -> HttpStatusCode.NotFound to ""
            }
        }

        val resolver = ExternalAssetResolver(
            httpClient = client,
            json = jsonConfig,
            cloudflareImageEndpoint = "https://worker.example.com/image",
            nowMs = { 100_000L },
            logger = NoOpLogger,
        )

        val ossUrl = "https://akstatic.streetvoice.com/profile_images/sh/uc/shuchan_chiu/photo.jpeg?x-oss-process=image/resize,m_fill,h_80,w_80,limit_0/interlace,1/quality,q_95/format,jpg"
        val key = resolver.resolve(
            imageUrl = ossUrl,
            credentials = listOf(credential()),
        )
        assertEquals("mp:external/cloudflare-key", key)
        assertEquals(1, discordCalls.get())
        assertEquals(1, cloudflareCalls.get())
        // Discord signature / OSS processing parameters must not be forwarded.
        assertEquals("https://akstatic.streetvoice.com/profile_images/sh/uc/shuchan_chiu/photo.jpeg", cloudflareSourceUrl)
        assertFalse(cloudflareSourceUrl?.contains("?") ?: false)
        assertFalse(cloudflareSourceUrl?.contains("x-oss-process") ?: false)

        client.close()
    }

    @Test
    fun `mp-attachments key with query string is returned clean without network calls`() = runTest {
        val discordCalls = AtomicInteger(0)
        val cloudflareCalls = AtomicInteger(0)

        val client = createTestClient { url, _ ->
            when {
                url.contains("discord.com/api/v10/applications/") -> {
                    discordCalls.incrementAndGet()
                    HttpStatusCode.OK to """[{"external_asset_path":"mp:external/unexpected"}]"""
                }
                url.startsWith("https://worker.example.com/image") -> {
                    cloudflareCalls.incrementAndGet()
                    HttpStatusCode.OK to """{"external_asset_path":"mp:external/unexpected"}"""
                }
                else -> HttpStatusCode.NotFound to ""
            }
        }

        val resolver = ExternalAssetResolver(
            httpClient = client,
            json = jsonConfig,
            cloudflareImageEndpoint = "https://worker.example.com/image",
            nowMs = { 100_000L },
            logger = NoOpLogger,
        )

        // Mirror of the Discord CDN attachment URL from the bug report:
        // .../Temp.jpg?ex=...&is=...&hm=...&
        val key = resolver.resolve(
            imageUrl = "mp:attachments/1481319811756593192/1580577201802313809/Temp.jpg?ex=6b1bfaba&is=6b1aa93a&hm=51deb8f6116342421108d1fa11204d63ad0d3765d78ba4321290fca923494367&",
            credentials = listOf(credential()),
        )
        assertEquals(
            "mp:attachments/1481319811756593192/1580577201802313809/Temp.jpg",
            key,
        )
        assertEquals(0, discordCalls.get())
        assertEquals(0, cloudflareCalls.get())

        client.close()
    }

    /**
     * Returns the decoded value of query parameter [name] from [fullUrl], or null.
     */
    private fun urlQueryParameter(fullUrl: String, name: String): String? {
        val query = java.net.URI(fullUrl).query ?: return null
        return query.split("&").map { part ->
            part.split("=", limit = 2)
        }.firstOrNull { pair -> pair.first() == name }?.let { pair ->
            if (pair.size > 1) java.net.URLDecoder.decode(pair[1], "UTF-8") else pair.first()
        }
    }
}
