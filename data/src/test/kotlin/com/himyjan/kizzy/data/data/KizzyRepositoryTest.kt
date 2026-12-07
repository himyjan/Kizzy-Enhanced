/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * KizzyRespositoryTest.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.data

import com.himyjan.kizzy.data.remote.ApiService
import com.himyjan.kizzy.data.remote.Imgur
import com.himyjan.kizzy.data.remote.ImgurApiService
import com.himyjan.kizzy.data.repository.KizzyRepositoryImpl
import com.himyjan.kizzy.domain.repository.KizzyRepository
import com.himyjan.kizzy.preference.Prefs
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logger
import io.ktor.client.plugins.logging.Logging
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Before
import org.junit.Test
import java.io.File

class KizzyRepositoryTest {
    private lateinit var apiService: ApiService
    private lateinit var imgurService: ImgurApiService
    private lateinit var kizzyRepository: KizzyRepository
    @Before
    fun setup() {
        val client = setupClient()
        apiService = ApiService(
            client = client,
            baseUrl = BuildConfig.BASE_URL,
            githubBaseUrl = BuildConfig.GITHUB_API_BASE_URL,
            gamesApiUrl = BuildConfig.GAMES_API_URL
        )
        imgurService = ImgurApiService(
            client = client,
            discordBaseUrl = BuildConfig.DISCORD_API_BASE_URL,
            imgurBaseUrl = BuildConfig.IMGUR_API_BASE_URL,
        )
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        kizzyRepository = KizzyRepositoryImpl(apiService, imgurService, json)
    }

    private fun setupClient(): HttpClient = HttpClient(MockEngine) {
        engine {
            addHandler { request ->
                val url = request.url.toString()
                println("MOCK_DEBUG: request url=$url method=${request.method}")
                when {
                    url.contains("/upload") -> {
                        println("MOCK_DEBUG: returning upload response")
                        respond(
                            content = """{"external_asset_path": "https://cdn.example.com/uploaded/test"}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                    url.contains("games.json") -> {
                        respond(
                            content = """[{"label":"nintendo","title":"Nintendo","link":"https://example.com/nintendo"}]""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                    url.contains("/user/") -> {
                        respond(
                            content = """{"username":"yzzik","verified":true,"id":"888890990956511263"}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                    else -> {
                        respond(
                            content = """{"external_asset_path": "https://cdn.example.com/uploaded/test"}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                }
            }
        }
        install(ContentNegotiation) {
            json(Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            })
        }
        install(Logging) {
            logger = object: Logger {
                override fun log(message: String) {
                    println(message)
                }
            }
            level = LogLevel.ALL
            sanitizeHeader { header -> header == HttpHeaders.Authorization }
        }
    }

    @Test
    fun `Upload an Image Through Api`() = runBlocking {
        val file = kotlin.io.path.createTempFile(prefix = "test_upload_", suffix = ".jpg").toFile().apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
            deleteOnExit()
        }
        val response = kizzyRepository.uploadImage(file)
        println("UPLOAD_DEBUG: response='$response' useImgur=${Prefs[Prefs.USE_IMGUR, false]}")
        assert(!response.isNullOrEmpty())
    }

    @Test
    fun `Get an Image Through Api`() = runBlocking {
        val response = kizzyRepository.getImage("https://wsrv.nl/?url=example.com/test.svg&w=512&h=512&output=png")
        assert(!response.isNullOrEmpty())
    }

    @Test
    fun `Get Games Through Api`() = runBlocking {
        val games = kizzyRepository.getGames()
        assert(games.isNotEmpty())
    }

    @Test
    fun `Get a User Through Api`() = runBlocking {
        val user = kizzyRepository.getUser("888890990956511263")
        assert(user.username == "yzzik")
        assert(user.verified)
    }

    @Test
    fun `Get Contributors Through Api`() = runBlocking {
        val response = kizzyRepository.getContributors()
        println(response)
    }

    @Test
    fun `Check for Update`() = runBlocking {
        val response = kizzyRepository.checkForUpdate()
        println(response)
    }
}