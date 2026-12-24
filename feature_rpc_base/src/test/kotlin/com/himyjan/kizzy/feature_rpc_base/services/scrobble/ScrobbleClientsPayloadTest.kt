package com.himyjan.kizzy.feature_rpc_base.services.scrobble

import com.himyjan.kizzy.feature_rpc_base.services.koito.KoitoScrobbleClient
import com.himyjan.kizzy.feature_rpc_base.services.maloja.MalojaScrobbleClient
import com.himyjan.kizzy.feature_rpc_base.services.pleroma.PleromaScrobbleClient
import com.himyjan.kizzy.feature_rpc_base.services.rocksky.RockskyScrobbleClient
import com.himyjan.kizzy.feature_rpc_base.services.teal.SubmitTealResult
import com.himyjan.kizzy.feature_rpc_base.services.teal.TealScrobbleClient
import com.himyjan.kizzy.feature_rpc_base.services.teal.TealSession
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Offline payload/response tests for the five newer scrobbler backends. */
class ScrobbleClientsPayloadTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val did = "did:plc:testaccount"
    private val pds = "https://pds.example.com"
    private val session = TealSession(
        did = did,
        handle = "listener.bsky.social",
        pds = pds,
        accessJwt = "access-jwt",
        refreshJwt = "refresh-jwt",
    )
    // 2026-12-24T08:00:00Z in epoch milliseconds.
    private val timestampMs = 1_798_099_200_000L

    private fun fakeClient(
        code: Int = 200,
        body: String = """{"uri":"at://$did/app.rocksky.scrobble/abc"}""",
        header: Pair<String, String>? = null,
        onRequest: (String, String) -> Unit = { _, _ -> },
        bodyForRequest: (Int, String) -> String = { _, _ -> body },
        responses: List<Int> = emptyList(),
    ): OkHttpClient {
        val codes = listOf(code) + responses
        var index = 0
        return OkHttpClient.Builder()
            .addInterceptor { chain: Interceptor.Chain ->
                val request = chain.request()
                val requestBody = request.body?.let { okio.Buffer().also(it::writeTo).readUtf8() }.orEmpty()
                onRequest(request.url.toString(), requestBody)
                val status = codes[index.coerceAtMost(codes.lastIndex)]
                val responseBody = bodyForRequest(index, request.url.toString())
                index++
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(status)
                    .message(if (status in 200..299) "OK" else "Error")
                    .header("Content-Type", "application/json")
                    .apply { header?.let { (k, v) -> header(k, v) } }
                    .body(responseBody.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
    }

    private fun JsonObject.field(name: String): JsonObject = this[name]!!.jsonObject

    @Test
    fun `teal submits full AT Proto putRecord envelope with valid TID and playedTime`() = runBlocking {
        var capturedUrl = ""
        var capturedBody = ""
        val client = TealScrobbleClient(
            okHttpClient = fakeClient(
                body = """{"uri":"at://$did/fm.teal.alpha.feed.play/tid"}""",
                onRequest = { url, body -> capturedUrl = url; capturedBody = body },
            ),
            json = json,
        )
        val result = client.submitPlay(
            session = session,
            artist = "LUAMEL",
            track = "숲",
            album = "Forest",
            durationMs = 225_000L,
            timestampMs = timestampMs,
            appId = null,
        )
        assertTrue(result is SubmitTealResult.Success)
        assertEquals("$pds/xrpc/com.atproto.repo.putRecord", capturedUrl)
        val envelope = json.parseToJsonElement(capturedBody).jsonObject
        assertEquals(did, envelope["repo"]?.jsonPrimitive?.content)
        assertEquals("fm.teal.alpha.feed.play", envelope["collection"]?.jsonPrimitive?.content)
        val rkey = envelope["rkey"]?.jsonPrimitive?.content.orEmpty()
        assertTrue("rkey must be a valid 13-char base32 TID: $rkey", Regex("^[234567a-z]{13}$").matches(rkey))
        assertTrue(envelope.containsKey("swapRecord"))
        val record = envelope.field("record")
        assertEquals("숲", record["trackName"]?.jsonPrimitive?.content)
        assertEquals("2026-12-24T08:00:00Z", record["playedTime"]?.jsonPrimitive?.content)
        assertEquals(225L, record["duration"]?.jsonPrimitive?.longOrNull)
    }

    @Test
    fun `rocksky submits ASCII TID record key even for CJK titles`() = runBlocking {
        var capturedBody = ""
        val client = RockskyScrobbleClient(
            okHttpClient = fakeClient(onRequest = { _, body -> capturedBody = body }),
            tealScrobbleClient = TealScrobbleClient(fakeClient(), json),
            json = json,
        )
        val result = client.scrobble(
            session = session,
            artist = "甜約翰 Sweet John",
            track = "一幀",
            album = null,
            durationMs = 219_000L,
            timestampMs = timestampMs,
            appId = null,
        )
        assertTrue(result is com.himyjan.kizzy.feature_rpc_base.services.rocksky.SubmitRockskyResult.Success)
        val envelope = json.parseToJsonElement(capturedBody).jsonObject
        assertEquals("app.rocksky.scrobble", envelope["collection"]?.jsonPrimitive?.content)
        val rkey = envelope["rkey"]?.jsonPrimitive?.content.orEmpty()
        assertTrue("rkey must be a valid 13-char base32 TID: $rkey", Regex("^[234567a-z]{13}$").matches(rkey))
        val record = envelope.field("record")
        assertEquals("一幀", record["title"]?.jsonPrimitive?.content)
        assertEquals("2026-12-24T08:00:00Z", record["createdAt"]?.jsonPrimitive?.content)
        assertEquals(
            "甜約翰 Sweet John",
            record["artists"]!!.jsonArray.first().jsonObject["name"]?.jsonPrimitive?.content,
        )
    }

    @Test
    fun `AT Proto validation error does not log out the session`() = runBlocking {
        val client = TealScrobbleClient(
            okHttpClient = fakeClient(code = 400, body = """{"error":"InvalidRequest","message":"record invalid"}"""),
            json = json,
        )
        val result = client.submitPlay(
            session = session,
            artist = "LUAMEL",
            track = "숲",
            album = null,
            durationMs = null,
            timestampMs = timestampMs,
            appId = null,
        )
        assertTrue(result is SubmitTealResult.Error)
        assertFalse(result is SubmitTealResult.SessionExpired)
        assertEquals(400, (result as SubmitTealResult.Error).code)
    }

    @Test
    fun `AT Proto existing record is treated as idempotent success`() = runBlocking {
        val client = TealScrobbleClient(
            okHttpClient = fakeClient(
                code = 400,
                body = """{"error":"InvalidSwapRecord","message":"Failed to swap record: record already exists"}""",
            ),
            json = json,
        )
        val result = client.submitPlay(
            session = session,
            artist = "LUAMEL",
            track = "숲",
            album = null,
            durationMs = null,
            timestampMs = timestampMs,
            appId = null,
        )
        assertTrue(result is SubmitTealResult.Success)
    }

    @Test
    fun `AT Proto expired token refreshes session once and persists rotated tokens`() = runBlocking {
        var refreshed = false
        val client = fakeClient(
            code = 400,
            body = """{"error":"ExpiredToken","message":"Token has expired"}""",
            responses = listOf(200, 200),
            onRequest = { url, _ -> if (url.endsWith("refreshSession")) refreshed = true },
            bodyForRequest = { index, url ->
                when {
                    url.endsWith("refreshSession") ->
                        """{"did":"$did","handle":"listener.bsky.social","accessJwt":"rotated-access","refreshJwt":"rotated-refresh"}"""
                    index == 0 -> """{"error":"ExpiredToken","message":"Token has expired"}"""
                    else -> """{"uri":"at://$did/fm.teal.alpha.feed.play/tid"}"""
                }
            },
        )
        val tealClient = TealScrobbleClient(client, json)
        var rotated: TealSession? = null
        val result = tealClient.submitPlay(
            session = session,
            artist = "LUAMEL",
            track = "숲",
            album = null,
            durationMs = null,
            timestampMs = timestampMs,
            appId = null,
            onSessionRefreshed = { rotated = it },
        )
        assertTrue(result is SubmitTealResult.Success)
        assertTrue(refreshed)
        assertEquals("rotated-access", rotated?.accessJwt)
    }

    @Test
    fun `koito sends duration in milliseconds for both now playing and single`() = runBlocking {
        var nowPlayingBody = ""
        var scrobbleBody = ""
        val client = KoitoScrobbleClient(
            okHttpClient = fakeClient(onRequest = { _, body ->
                if (body.contains("playing_now")) nowPlayingBody = body else scrobbleBody = body
            }),
            json = json,
        )
        client.updateNowPlaying(
            baseUrl = "https://koito.example.com",
            apiKey = "key",
            artist = "LUAMEL",
            track = "숲",
            durationMs = 225_000L,
        )
        client.scrobbleSingle(
            baseUrl = "https://koito.example.com",
            apiKey = "key",
            artist = "LUAMEL",
            track = "숲",
            timestamp = timestampMs / 1000,
            durationMs = 225_000L,
        )
        assertEquals(225_000L, json.parseToJsonElement(nowPlayingBody).jsonObject
            .field("payload").field("track_metadata").field("additional_info")["duration_ms"]?.jsonPrimitive?.longOrNull)
        assertEquals(225_000L, json.parseToJsonElement(scrobbleBody).jsonObject
            .field("payload").field("track_metadata").field("additional_info")["duration_ms"]?.jsonPrimitive?.longOrNull)
    }

    @Test
    fun `maloja sends duration in seconds`() = runBlocking {
        var capturedBody = ""
        val client = MalojaScrobbleClient(
            okHttpClient = fakeClient(onRequest = { _, body -> capturedBody = body }),
            json = json,
        )
        val result = client.scrobble(
            baseUrl = "https://maloja.example.com",
            apiKey = "key",
            artist = "LUAMEL",
            track = "숲",
            timestamp = timestampMs / 1000,
            durationMs = 225_000L,
        )
        assertTrue(result is com.himyjan.kizzy.feature_rpc_base.services.maloja.SubmitMalojaResult.Success)
        val payload = json.parseToJsonElement(capturedBody).jsonObject
        assertEquals(timestampMs / 1000, payload["time"]?.jsonPrimitive?.longOrNull)
        assertEquals(225L, payload["duration"]?.jsonPrimitive?.longOrNull)
        assertFalse(payload.containsKey("length"))
    }

    @Test
    fun `pleroma forbidden instance is reported as unsupported`() = runBlocking {
        val client = PleromaScrobbleClient(fakeClient(code = 403, body = "forbidden"), json)
        val result = client.scrobble(
            baseUrl = "https://pleroma.example.com",
            oauthToken = "token",
            artist = "LUAMEL",
            track = "숲",
            timestamp = timestampMs / 1000,
        )
        assertTrue(result is com.himyjan.kizzy.feature_rpc_base.services.pleroma.SubmitPleromaResult.InstanceUnsupported)
    }
}
