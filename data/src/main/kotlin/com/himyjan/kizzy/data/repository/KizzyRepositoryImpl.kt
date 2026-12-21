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
import com.himyjan.kizzy.data.rpc.DiscordAssetCredential
import com.himyjan.kizzy.data.rpc.DiscordAssetKeyResolver
import com.himyjan.kizzy.data.rpc.ExternalAssetResolver
import com.himyjan.kizzy.data.utils.toAttachmentAsset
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

private val UPDATE_CHECK_COOLDOWN = 1.hours

/**
 * Repository implementation backed by Ktor remote endpoints, preferences, and `kotlinx.serialization`.
 *
 * External image URLs are resolved through [ExternalAssetResolver] (which attempts direct Discord
 * `POST /api/v10/applications/{app_id}/external-assets` across valid credentials first and falls back
 * to Cloudflare only when needed), wrapped by [DiscordAssetKeyResolver] for caching and deduplication.
 */
class KizzyRepositoryImpl @Inject constructor(
    private val api: ApiService,
    private val imgurApi: ImgurApiService,
    private val json: Json,
    private val externalAssetResolver: ExternalAssetResolver,
    private val elapsedRealtimeMs: () -> Long = System::currentTimeMillis,
) : KizzyRepository {

    private val assetKeyResolver = DiscordAssetKeyResolver(
        maxCacheEntries = 128,
        uploadTimeoutMs = 5_000L,
        uploadToWorker = { url -> resolveExternalAssetKey(url) },
        resolveExternalKey = { url -> resolvePresenceAssetKey(url) },
    )

    /**
     * Resolves a remote image URL into an asset key Discord will actually render.
     *
     * Local Discord IPC accepts the signed `mp:external/...` key returned by the
     * `/image` worker, but the OAuth2/Gateway client renders that synthetic key as
     * '?' (both large and small images). All 40 supported hosts expose artwork as
     * remote URLs, so for gateway sessions hand the URL to `/upload`: the worker
     * downloads and uploads it server-side and returns a native `mp:attachments/...`
     * key. No local bitmap is decoded or uploaded — the CDN URL is fetched and
     * forwarded to the worker. Results are cached per URL by [assetKeyResolver],
     * so the conversion happens at most once per URL, not on every presence tick.
     */
    private suspend fun resolvePresenceAssetKey(url: String): String? {
        val isRemote = url.startsWith("http://", ignoreCase = true) ||
            url.startsWith("https://", ignoreCase = true)
        val isLocalTransport =
            Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2] ==
                Prefs.RPC_CONNECTION_METHOD_LOCAL
        // All 40 supported media hosts expose artwork as remote URLs, so the gateway
        // conversion applies to every remote image, not just YouTube's CDN.
        if (!isRemote || isLocalTransport) return resolveExternalAssetKey(url)

        val nativeKey = withTimeoutOrNull(5_000L) {
            runCatching { api.uploadImageUrl(url).getOrNull()?.toAttachmentAsset() }
                .getOrNull()
        }?.trim()?.takeIf {
            // Only a genuine native attachment key fixes gateway rendering. A bare id
            // normalizes to mp:external/..., which the gateway still renders as '?'.
            it.startsWith("mp:attachments/", ignoreCase = true)
        }
        // CancellationException must propagate; other failures fall back to the signed
        // mp:external key so a slow upload worker never drops the image entirely.
        return nativeKey ?: resolveExternalAssetKey(url)
    }

    private val gamesCacheMutex = Mutex()

    @Volatile
    private var cachedGames: List<Game>? = null

    @Volatile
    private var gamesCacheExpiresAtMs: Long = 0L

    companion object {
        private const val GAMES_CACHE_TTL_MS = 3_600_000L // 1 hour
    }

    /**
     * Strips whitespace, surrounding quotes, and any stray `Bearer ` prefix so
     * `/api/v10/applications/{id}/external-assets` receives a clean token.
     */
    private fun normalizeToken(raw: String?): String {
        val cleaned = raw?.trim()?.removeSurrounding("\"").orEmpty()
        if (cleaned.isEmpty()) return ""
        return if (cleaned.startsWith("Bearer ", ignoreCase = true)) {
            cleaned.substringAfter(" ").trim()
        } else {
            cleaned
        }
    }

    /**
     * Builds valid `(applicationId, authToken)` pairs in priority order:
     * 1. Active custom activity application ID + current token
     * 2. OAuth2 client ID + current token (when in OAuth2 mode)
     * 3. Additional configured OAuth apps (using each app's own token if present, else current token)
     *
     * Only entries with both a non-blank `applicationId` and non-blank `authToken` are included.
     */
    private fun resolveCurrentCredentials(): List<DiscordAssetCredential> {
        val credentials = mutableListOf<DiscordAssetCredential>()
        val seenPairs = HashSet<String>()
        val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]
        val currentToken = resolveCurrentAuthToken().orEmpty()

        fun addCredential(rawAppId: String?, rawToken: String?) {
            val appId = rawAppId?.trim().orEmpty()
            val token = normalizeToken(rawToken)
            if (appId.isEmpty() || token.isEmpty()) return
            if (seenPairs.add("$appId|$token")) {
                credentials += DiscordAssetCredential(
                    applicationId = appId,
                    authToken = token,
                )
            }
        }

        addCredential(Prefs[Prefs.CUSTOM_ACTIVITY_APPLICATION_ID, ""], currentToken)

        if (connectionMethod == Prefs.RPC_CONNECTION_METHOD_OAUTH2) {
            val oauthClientId = Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID, ""]
                .takeIf { it.isNotBlank() } ?: Prefs.DEFAULT_OAUTH_APP_ID_1
            addCredential(oauthClientId, currentToken)
        }

        for (app in Prefs.getConfiguredOAuthApps()) {
            val appToken = normalizeToken(app.token).ifEmpty { currentToken }
            addCredential(app.appId, appToken)
        }

        android.util.Log.d(
            "ExternalAssetResolver",
            "resolveCurrentCredentials: method=$connectionMethod validCount=${credentials.size}",
        )
        return credentials
    }

    /**
     * Resolves the active token for direct Discord calls across OAuth2 and Gateway/local modes.
     */
    private fun resolveCurrentAuthToken(): String? {
        val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]
        val raw = if (connectionMethod == Prefs.RPC_CONNECTION_METHOD_OAUTH2) {
            Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""]
        } else {
            Prefs[Prefs.GATEWAY_USER_TOKEN, ""].ifBlank { Prefs[Prefs.TOKEN, ""] }
        }
        return normalizeToken(raw).takeIf { it.isNotEmpty() }
    }

    private suspend fun resolveExternalAssetKey(url: String): String? {
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) return null

        return externalAssetResolver.resolve(
            imageUrl = trimmedUrl,
            credentials = resolveCurrentCredentials(),
        )?.trim()?.takeIf { it.isNotEmpty() }
    }

    override suspend fun getImage(url: String): String? = withContext(Dispatchers.IO) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return@withContext null
        try {
            assetKeyResolver.resolve(trimmed)?.trim()?.takeIf { it.isNotEmpty() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun clearAssetCache() {
        assetKeyResolver.clearCache()
        externalAssetResolver.clearNegativeCache()
    }

    override suspend fun uploadImage(file: File): String? = withContext(Dispatchers.IO) {
        if (!file.exists() || !file.isFile || file.length() <= 0L) return@withContext null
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
                assetKeyResolver.resolve(uploadedUrl)?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                api.uploadImage(file)
                    .getOrNull()
                    ?.toAttachmentAsset()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun getGames(): List<Game> = withContext(Dispatchers.IO) {
        val now = elapsedRealtimeMs()
        val cachedSnapshot = gamesCacheMutex.withLock {
            if (cachedGames != null && now < gamesCacheExpiresAtMs) {
                cachedGames
            } else {
                null
            }
        }
        if (cachedSnapshot != null) {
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
            Prefs.saveLastUpdateCheckMillis(elapsedRealtimeMs())
            release
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Prefs.getSavedLatestRelease() ?: Release()
        }
    }
}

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