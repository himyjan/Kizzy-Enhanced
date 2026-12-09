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
import com.himyjan.kizzy.data.rpc.DiscordAssetCredential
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
import kotlinx.serialization.json.Json

private val UPDATE_CHECK_COOLDOWN = 1.hours

/**
 * Repository implementation backed by Ktor remote endpoints, SharedPreferences (DataStore),
 * and `kotlinx.serialization`.
 *
 * Image resolution now goes through [ExternalAssetResolver], which prefers a direct call to
 * Discord `POST /api/v9/applications/{app_id}/external-assets` and falls back to the
 * Cloudflare Worker endpoint on 401/403/429/5xx, network failure, or an empty/invalid path.
 * The shared [DiscordAssetKeyResolver] (`assetKeyResolver`) keeps LRU caching and
 * single-flight deduplication so the same URL is never re-resolved on every presence tick.
 *
 * Injecting [elapsedRealtimeMs] keeps time-based caches and cooldowns deterministic in JVM
 * unit tests without depending on Android clock APIs.
 */
class KizzyRepositoryImpl @Inject constructor(
    private val api: ApiService,
    private val imgurApi: ImgurApiService,
    private val json: Json,
    private val externalAssetResolver: ExternalAssetResolver,
    private val elapsedRealtimeMs: () -> Long = System::currentTimeMillis,
) : KizzyRepository {

    // Shared across presence updates: LRU cache + single-flight deduplication for resolved keys.
    private val assetKeyResolver = DiscordAssetKeyResolver(
        maxCacheEntries = 128,
        uploadTimeoutMs = 5_000L,
        uploadToWorker = { url -> resolveExternalAssetKey(url) },
        resolveExternalKey = { url -> resolveExternalAssetKey(url) },
    )

    // Guards reads/writes of the in-memory games cache.
    private val gamesCacheMutex = Mutex()

    @Volatile
    private var cachedGames: List<Game>? = null

    @Volatile
    private var gamesCacheExpiresAtMs: Long = 0L

    companion object {
        private const val GAMES_CACHE_TTL_MS = 3_600_000L // 1 hour
    }

    /**
     * Builds the Discord credential pool used to call
     * `POST /api/v9/applications/{app_id}/external-assets`, in priority order:
     *
     * 1. The currently active custom application ID (if configured) paired with the
     *    current connection token.
     * 2. The OAuth2 client ID (current connection) paired with the current connection token.
     * 3. Any other saved OAuth2 applications that already have non-blank tokens and
     *    distinct application IDs.
     *
     * When direct Discord is rate-limited (429) on one applicationId,
     * [ExternalAssetResolver] records a per-applicationId cooldown and rotates to the next
     * already-authenticated credential before falling back to Cloudflare.
     *
     * Returns an empty list when no usable token exists, in which case only Cloudflare
     * (if configured) is attempted.
     */
    private fun resolveCurrentCredentials(): List<DiscordAssetCredential> {
        val credentials = mutableListOf<DiscordAssetCredential>()
        val seenAppIds = HashSet<String>()
        val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]
        // Never bail early: even without a usable token, we still build credentials with the
        // configured applicationId(s) so Discord v9 external-assets is attempted first.
        // Discord will respond 401/403 if auth is invalid, and resolution rotates to the next
        // credential or falls back to Cloudflare.
        val authToken = resolveCurrentAuthToken().orEmpty()
        android.util.Log.d("ExternalAssetResolver", "resolveCurrentCredentials: connectionMethod=$connectionMethod authTokenBlank=${authToken.isBlank()} customAppId=${Prefs[Prefs.CUSTOM_ACTIVITY_APPLICATION_ID, ""].isNotBlank()} oauthClientId=${Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID, ""].isNotBlank()} configuredOAuthApps=${Prefs.getConfiguredOAuthApps().size}")

        fun add(appId: String?, token: String) {
            // Skip credentials with blank applicationId - Discord's external-assets
            // endpoint requires a valid appId; calling with empty appId returns 405
            // and wastes a request before falling back to Cloudflare.
            val id = appId?.trim() ?: ""
            if (id.isEmpty() || (token.isEmpty() && id.isEmpty())) return
            if (seenAppIds.add(id)) {
                credentials += DiscordAssetCredential(id, token)
            }
        }

        // 1. Currently active custom application ID.
        add(Prefs[Prefs.CUSTOM_ACTIVITY_APPLICATION_ID, ""], authToken)

        // 2. OAuth2 client ID (current connection).
        if (connectionMethod == Prefs.RPC_CONNECTION_METHOD_OAUTH2) {
            add(Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID, ""], authToken)
        }

        // 3. Other configured OAuth apps with their own tokens (deduplicated by applicationId).
        for (app in Prefs.getConfiguredOAuthApps()) {
            if (app.appId.isNotBlank()) {
                add(app.appId, app.token.orEmpty())
            }
        }

        android.util.Log.d("ExternalAssetResolver", "resolveCurrentCredentials: credentialCount=${credentials.size}")
        return if (credentials.isEmpty()) emptyList() else credentials
    }

    /**
     * Resolves the Authorization header value for the current connection mode:
     * - OAuth2: `Bearer <access_token>` from [Prefs.DISCORD_OAUTH2_ACCESS_TOKEN].
     * - Gateway/local: the raw [Prefs.TOKEN].
     *
     * Returns null when no usable token exists, which lets [ExternalAssetResolver] skip
     * the direct Discord call and fall straight through to Cloudflare.
     */
    private fun resolveCurrentAuthToken(): String? {
        val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]
        return if (connectionMethod == Prefs.RPC_CONNECTION_METHOD_OAUTH2) {
            val oauthToken = Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""].trim()
            if (oauthToken.isNotEmpty()) "Bearer $oauthToken" else null
        } else {
            // Gateway WebView login stores its raw token separately from OAuth2.
            val gatewayToken = Prefs[Prefs.GATEWAY_USER_TOKEN, ""].trim()
            if (gatewayToken.isNotEmpty()) {
                gatewayToken
            } else {
                Prefs[Prefs.TOKEN, ""].trim().takeIf { it.isNotEmpty() }
            }
        }
    }

    /**
     * Resolves an external image URL to a Discord asset key via [ExternalAssetResolver].
     *
     * Direct Discord is attempted first across the credential pool (custom app ID, current
     * OAuth2 client ID, then other saved OAuth apps). On 401/403/429/5xx, network failure,
     * or an empty/invalid path, resolution automatically rotates to the next credential and
     * finally falls back to the Cloudflare Worker endpoint. Blank results are rejected so
     * invalid asset keys are never cached or returned.
     */
    private suspend fun resolveExternalAssetKey(url: String): String? {
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) return null

        val resolved = externalAssetResolver.resolve(
            imageUrl = trimmedUrl,
            credentials = resolveCurrentCredentials(),
        )?.trim()

        return resolved?.takeIf { it.isNotEmpty() }
    }

    /**
     * Resolves a remote image URL to a Discord asset key. Propagates
     * [CancellationException] so coroutine cancellation is never swallowed; any other
     * exception yields null and lets the caller fall back to a known-good asset.
     */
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

    /**
     * Uploads a local file: when Imgur is enabled, uploads to Imgur first, then resolves the
     * public URL to an external asset key; otherwise uploads directly via
     * [ApiService.uploadImage] and converts the response to an attachment asset string.
     */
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

    /**
     * Returns the parsed games catalog from the 1-hour in-memory cache when valid,
     * falling back to an empty list on network or parse errors.
     */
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

    /**
     * Checks for app updates unless skipped by the 1-hour cooldown window or overridden by [force].
     */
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

/**
 * Decodes a GitHub release response on HTTP 200 and persists it to [Prefs],
 * returning the previously saved release or an empty [Release] on failure.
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
