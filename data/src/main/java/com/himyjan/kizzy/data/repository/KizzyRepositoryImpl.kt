/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * KizzyRepositoryImpl.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.repository

import com.himyjan.kizzy.data.remote.ApiService
import com.himyjan.kizzy.data.remote.GamesResponse
import com.himyjan.kizzy.data.remote.ImgurApiService
import com.himyjan.kizzy.data.remote.toGame
import com.himyjan.kizzy.data.rpc.Constants
import com.himyjan.kizzy.data.rpc.DiscordAssetKeyResolver
import com.himyjan.kizzy.data.utils.toAttachmentAsset
import com.himyjan.kizzy.data.utils.toExternalAsset
import com.himyjan.kizzy.data.utils.toImageURL
import com.himyjan.kizzy.domain.model.Contributor
import com.himyjan.kizzy.domain.model.Game
import com.himyjan.kizzy.domain.model.release.Release
import com.himyjan.kizzy.domain.model.user.User
import com.himyjan.kizzy.domain.repository.KizzyRepository
import com.himyjan.kizzy.preference.Prefs
import io.ktor.client.call.body
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import jakarta.inject.Inject
import java.io.File
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

private val UPDATE_CHECK_COOLDOWN = 1.hours

/**
 * Default implementation of [KizzyRepository] backed by Ktor remote services,
 * shared preferences, and `kotlinx.serialization`.
 *
 * [elapsedRealtimeMs] is injectable so unit tests can provide a deterministic
 * clock instead of relying on Android framework classes that are unavailable
 * on plain JVM.
 */
class KizzyRepositoryImpl @Inject constructor(
    private val api: ApiService,
    private val imgurApi: ImgurApiService,
    private val json: Json,
    private val elapsedRealtimeMs: () -> Long = System::currentTimeMillis,
) : KizzyRepository {

    // Singleton-scoped resolver keeps the LRU cache and single-flight map alive
    // across presence ticks instead of recreating them per image request.
    private val assetKeyResolver = DiscordAssetKeyResolver(
        maxCacheEntries = 128,
        uploadTimeoutMs = 5_000L,
        uploadToWorker = { url -> resolveExternalAssetKey(url) },
        resolveExternalKey = { url -> resolveExternalAssetKey(url) },
    )

    // In-memory cache for the games list to prevent repeated games.json fetches.
    private val gamesCacheMutex = Mutex()

    @Volatile
    private var cachedGames: List<Game>? = null

    @Volatile
    private var gamesCacheExpiresAtMs: Long = 0L

    companion object {
        private const val GAMES_CACHE_TTL_MS = 3_600_000L // 1 hour
    }

    /**
     * Uploads an external image URL to the worker and extracts the Discord external
     * asset key (`mp:external/...`) via [toExternalAsset], rejecting blank or
     * non-asset responses so invalid values are not cached.
     */
    private suspend fun resolveExternalAssetKey(url: String): String? {
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) return null

        val response = api.uploadImageUrl(trimmedUrl).getOrNull() ?: return null
        if (!response.status.isSuccess()) return null

        val assetKey = response.toExternalAsset()?.trim() ?: return null
        return assetKey.takeIf {
            it.isNotEmpty() && !it.startsWith("{") && !it.startsWith("[") && !it.contains(' ')
                && !it.equals("mp:external/attachments", ignoreCase = true)
        }
    }

    override suspend fun getImage(url: String): String? = withContext(Dispatchers.IO) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return@withContext null
        try {
            assetKeyResolver.resolve(trimmed)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun uploadImage(file: File): String? = withContext(Dispatchers.IO) {
        if (!file.exists() || !file.isFile) return@withContext null
        try {
            if (Prefs[Prefs.USE_IMGUR, false]) {
                val clientId = Prefs[Prefs.IMGUR_CLIENT_ID, Constants.IMGUR_CLIENT_ID]
                    .trim()
                    .takeIf { it.isNotEmpty() }
                    ?: Constants.IMGUR_CLIENT_ID
                val uploadedUrl = imgurApi.uploadImage(file, clientId)
                    .getOrNull()
                    ?.toImageURL()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: return@withContext null
                assetKeyResolver.resolve(uploadedUrl)
            } else {
                // Direct file uploads return an attachment payload parsed by toAttachmentAsset().
                api.uploadImage(file).getOrNull()?.toAttachmentAsset()?.trim()?.takeIf { it.isNotEmpty() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun getGames(): List<Game> = withContext(Dispatchers.IO) {
        // Return cached games if still valid (1-hour TTL).
        val now = elapsedRealtimeMs()
        val cachedSnapshot = gamesCacheMutex.withLock { cachedGames }
        if (cachedSnapshot != null && now < gamesCacheExpiresAtMs) {
            return@withContext cachedSnapshot
        }

        try {
            val response = api.getGames().getOrNull() ?: return@withContext emptyList()
            if (!response.status.isSuccess()) return@withContext emptyList()
            val body = response.bodyAsText()
            if (body.isBlank()) return@withContext emptyList()
            val games = json.decodeFromString<List<GamesResponse>>(body).map { it.toGame() }
            val updatedNow = elapsedRealtimeMs()
            gamesCacheMutex.withLock {
                cachedGames = games
                gamesCacheExpiresAtMs = updatedNow + GAMES_CACHE_TTL_MS
            }
            games
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun getUser(userid: String): User = withContext(Dispatchers.IO) {
        if (userid.isBlank()) return@withContext User()
        try {
            val response = api.getUser(userid).getOrNull() ?: return@withContext User()
            if (!response.status.isSuccess()) return@withContext User()
            response.body<User>()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            User()
        }
    }

    override suspend fun getContributors(): List<Contributor> = withContext(Dispatchers.IO) {
        try {
            val response = api.getContributors().getOrNull() ?: return@withContext emptyList()
            if (!response.status.isSuccess()) return@withContext emptyList()
            response.body<List<Contributor>>()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    override suspend fun checkForUpdate(force: Boolean): Release = withContext(Dispatchers.IO) {
        // Cooldown guard: skip network fetch if checked recently (unless forced).
        if (!force) {
            val lastCheck = Prefs.getLastUpdateCheckMillis()
            val now = elapsedRealtimeMs()
            if (lastCheck != 0L && (now - lastCheck) < UPDATE_CHECK_COOLDOWN.inWholeMilliseconds) {
                return@withContext Prefs.getSavedLatestRelease() ?: Release()
            }
        }
        fetchAndSaveUpdate()
    }

    private suspend fun fetchAndSaveUpdate(): Release {
        return try {
            val release = api.checkForUpdate().getOrNull()?.releaseBody()
                ?: Prefs.getSavedLatestRelease()
                ?: Release()
            // Record successful check time.
            Prefs.saveLastUpdateCheckMillis(elapsedRealtimeMs())
            release
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Prefs.getSavedLatestRelease() ?: Release()
        }
    }
}

/**
 * Parses a GitHub release response on HTTP 200 and caches it in [Prefs],
 * falling back to the last saved release on non-200 or decode failure.
 */
suspend fun HttpResponse.releaseBody(): Release {
    return if (this.status.value == HttpStatusCode.OK.value) {
        try {
            val release = this.body<Release>()
            Prefs.saveLatestRelease(release)
            release
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Prefs.getSavedLatestRelease() ?: Release()
        }
    } else {
        Prefs.getSavedLatestRelease() ?: Release()
    }
}