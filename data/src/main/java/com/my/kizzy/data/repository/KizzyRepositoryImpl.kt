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

package com.my.kizzy.data.repository

import com.my.kizzy.data.remote.ApiService
import com.my.kizzy.data.remote.GamesResponse
import com.my.kizzy.data.remote.ImgurApiService
import com.my.kizzy.data.remote.toGame
import com.my.kizzy.data.rpc.Constants
import com.my.kizzy.data.utils.toAttachmentAsset
import com.my.kizzy.data.utils.toExternalAsset
import com.my.kizzy.data.utils.toImageURL
import com.my.kizzy.domain.model.Contributor
import com.my.kizzy.domain.model.Game
import com.my.kizzy.domain.model.release.Release
import com.my.kizzy.domain.model.user.User
import com.my.kizzy.domain.repository.KizzyRepository
import com.my.kizzy.preference.Prefs
import io.ktor.client.call.*
import io.ktor.client.statement.*
import io.ktor.http.*
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

private const val UPDATE_CHECK_COOLDOWN_MS: Long = 60 * 60 * 1000 // 60 minutes (1 hour)
private const val TAG = "KizzyRepository"
private val IMAGE_UPLOAD_TIMEOUT = 5.seconds
private const val MAX_CACHED_ASSETS = 128

/**
 * Default implementation of [KizzyRepository] backed by Ktor remote services,
 * shared preferences, and `kotlinx.serialization`.
 */
class KizzyRepositoryImpl @Inject constructor(
    private val api: ApiService,
    private val imgurApi: ImgurApiService,
    private val json: Json,
) : KizzyRepository {
    private val imageScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<String?>>()

    /** Bounded LRU of source URL -> Discord asset key, avoids repeat uploads. */
    private val assetCache = object : LinkedHashMap<String, String>(MAX_CACHED_ASSETS, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > MAX_CACHED_ASSETS
    }

    override suspend fun getImage(url: String): String? = withContext(Dispatchers.IO) {
        val source = url.trim()
        if (source.isEmpty()) return@withContext null

        synchronized(assetCache) { assetCache[source] }?.let { return@withContext it }

        val existing = synchronized(inFlight) { inFlight[source] }
        val pending: Deferred<String?> = existing ?: imageScope.async {
            // Primary path: worker upload yields a Discord-hosted mp:attachments key.
            val uploaded = runCatching {
                api.uploadImageUrl(source).getOrNull()?.toAttachmentAsset()
            }.getOrNull()
                ?.trim()
                ?.takeIf { it.startsWith("mp:attachments/", ignoreCase = true) }

            if (uploaded != null) {
                uploaded
            } else {
                // Fallback keeps presence moving if the worker is down or slow.
                Log.w(TAG, "Image upload failed for $source; using external fallback")
                runCatching {
                    api.getImage(source).getOrNull()?.toAttachmentAsset()
                }.getOrNull()
                    ?.trim()
                    ?.takeIf {
                        it.startsWith("mp:attachments/", ignoreCase = true) ||
                            it.startsWith("mp:external/", ignoreCase = true)
                    }
            }
        }.also { synchronized(inFlight) { inFlight[source] = it } }

        val resolved = try {
            withTimeout(IMAGE_UPLOAD_TIMEOUT) { pending.await() }
        } catch (_: Exception) {
            null
        }
        synchronized(inFlight) { inFlight.remove(source) }
        if (resolved != null) synchronized(assetCache) { assetCache[source] = resolved }
        resolved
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
                    ?.takeIf { it.isNotBlank() }
                    ?: return@withContext null
                getImage(uploadedUrl)
            } else {
                api.uploadImage(file).getOrNull()?.toAttachmentAsset()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun getGames(): List<Game> = withContext(Dispatchers.IO) {
        try {
            val response = api.getGames().getOrNull() ?: return@withContext emptyList()
            if (!response.status.isSuccess()) return@withContext emptyList()
            val body = response.bodyAsText()
            if (body.isBlank()) return@withContext emptyList()
            json.decodeFromString<List<GamesResponse>>(body).map { it.toGame() }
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
        val result: Release = if (!force) {
            val lastCheck = Prefs.getLastUpdateCheckMillis()
            val now = SystemClock.elapsedRealtime()
            if (lastCheck != 0L && (now - lastCheck) < UPDATE_CHECK_COOLDOWN_MS) {
                Prefs.getSavedLatestRelease() ?: Release()
            } else {
                fetchAndSaveUpdate()
            }
        } else {
            fetchAndSaveUpdate()
        }
        result
    }

    private suspend fun fetchAndSaveUpdate(): Release = withContext(Dispatchers.IO) {
        try {
            val release = api.checkForUpdate().getOrNull()?.releaseBody()
                ?: Prefs.getSavedLatestRelease()
                ?: Release()
            // Record successful check time.
            Prefs.saveLastUpdateCheckMillis(SystemClock.elapsedRealtime())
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