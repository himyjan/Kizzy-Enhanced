/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * OAuthSessionManager.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * *****************************************************************
 *
 */

package com.himyjan.kizzy.data.rpc

import com.himyjan.kizzy.preference.OAuthTokenProvider
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.SecretBytes
import jakarta.inject.Inject
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.text.Charsets.UTF_8

/**
 * Authorization/token state for a single Discord application session slot.
 */
sealed interface OAuthSessionState {
    /** No valid token available; user must authenticate or configure credentials. */
    data object LoggedOut : OAuthSessionState

    /** A token refresh operation is currently in progress. */
    data object Refreshing : OAuthSessionState

    /** A usable token is available. */
    data class Authorized(
        val accessToken: String,
        val expiresAtEpochMs: Long = 0L,
    ) : OAuthSessionState
}

/**
 * Single-flight OAuth2 / gateway token manager for a single Discord session slot.
 *
 * Concurrent callers of [ensureValidToken] share the same in-flight refresh [Deferred]
 * so multiple presence updates never trigger redundant token resolution/refresh work.
 * Generation fencing ensures an in-flight refresh can never resurrect an [Authorized]
 * state after [unauthenticate] is called.
 */
class OAuthSessionManager @Inject constructor(
    private val appIndex: Int,
    private val tokenProvider: OAuthTokenProvider,
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val rawTokenProvider: () -> String = { Prefs[Prefs.TOKEN, ""] },
) {
    /** OAuth 2.1-style safety buffer: refresh before the token actually dies. */
    private val expiryBufferMs = 60_000L

    private val _state = MutableStateFlow<OAuthSessionState>(OAuthSessionState.LoggedOut)
    val state: StateFlow<OAuthSessionState> = _state.asStateFlow()

    /** Incremented on every [unauthenticate] so stale refreshes cannot overwrite [LoggedOut]. */
    private val authGeneration = AtomicLong(0L)

    private val refreshMutex = Mutex()
    private var activeRefresh: Deferred<OAuthSessionState>? = null

    init {
        scope.launch {
            refreshTokenSingleFlight()
        }
    }

    /**
     * Returns a valid access token for this slot, coalescing concurrent refreshes into a single flight.
     * Returns `null` when no valid token is available.
     */
    suspend fun ensureValidToken(): String? {
        val snapshot = _state.value
        if (snapshot is OAuthSessionState.Authorized && !isExpired(snapshot)) {
            return snapshot.accessToken
        }
        val resolved = refreshTokenSingleFlight()
        return (resolved as? OAuthSessionState.Authorized)?.accessToken
    }

    /**
     * Resolves a valid token and hands it to [block] inside a [SecretBytes] zeroing boundary.
     *
     * The resolved token is read from [Prefs] / `OAuthSessionManager` state, both of which
     * retain their own `String` copies in memory. This method therefore only zeros the
     * transient copy passed to [block]; it does not erase the copy already held by the
     * state flow. Treat this as defense-in-depth at the final consumption point
     * (e.g. building an `Authorization` header), not as a way to cache the token longer.
     *
     * Returns the result of [block], or `null` when no valid token exists.
     *
     * ```kotlin
     * val header = oauthSessionManager.useValidToken { token ->
     *     "Bearer $token"
     * }
     * // The `SecretBytes` copy is zeroed here; `header` is a new String you control.
     * ```
     */
    suspend fun <T> useValidToken(block: (String) -> T): T? {
        val token = ensureValidToken() ?: return null
        return SecretBytes.from(token.toByteArray(UTF_8)).use { bytes ->
            block(String(bytes, UTF_8))
        }
    }

    /**
     * Immediately transitions this session to [OAuthSessionState.LoggedOut], bumps the generation
     * fence synchronously so any in-flight refresh result is discarded, and cancels active work.
     */
    fun unauthenticate() {
        authGeneration.incrementAndGet()
        _state.value = OAuthSessionState.LoggedOut
        scope.launch {
            refreshMutex.withLock {
                activeRefresh?.cancel()
                activeRefresh = null
                _state.value = OAuthSessionState.LoggedOut
            }
        }
    }

    private suspend fun refreshTokenSingleFlight(): OAuthSessionState {
        val generationAtStart = authGeneration.get()
        val deferred = refreshMutex.withLock {
            val existing = activeRefresh
            if (existing != null && existing.isActive) {
                existing
            } else {
                _state.value = OAuthSessionState.Refreshing
                scope.async {
                    try {
                        val token = resolveToken()
                        if (token.isBlank()) {
                            OAuthSessionState.LoggedOut
                        } else {
                            OAuthSessionState.Authorized(
                                accessToken = token,
                                expiresAtEpochMs = resolveExpiry(),
                            )
                        }
                    } finally {
                        refreshMutex.withLock {
                            activeRefresh = null
                        }
                    }
                }.also { activeRefresh = it }
            }
        }

        val result = try {
            deferred.await()
        } catch (e: CancellationException) {
            // If cancelled due to unauthenticate(), preserve LoggedOut; otherwise rethrow.
            if (authGeneration.get() != generationAtStart) {
                return OAuthSessionState.LoggedOut
            }
            throw e
        }

        // Discard stale refresh results if unauthenticate() ran while this flight was active.
        if (authGeneration.get() != generationAtStart) {
            return OAuthSessionState.LoggedOut
        }

        _state.value = result
        return result
    }

    /**
     * Resolves a token from the OAuth2 provider when the connection method is OAuth2.
     * Preserves raw account-token / self-bot gateway tokens unchanged.
     */
    private suspend fun resolveToken(): String = withContext(Dispatchers.IO) {
        val isOAuth2 = tokenProvider.isOAuth2()
        val raw = if (!isOAuth2) {
            rawTokenProvider()
        } else {
            val slot = if (appIndex > 0) appIndex.toString() else "1"
            tokenProvider.getValidAccessToken(slot).orEmpty()
        }

        val trimmed = raw.trim()
        when {
            trimmed.isBlank() || trimmed.startsWith("Bearer ") -> trimmed
            trimmed.count { it == '.' } >= 2 || trimmed.startsWith("mfa.") -> trimmed
            isOAuth2 -> "Bearer $trimmed"
            else -> trimmed
        }
    }

    /** Expiry comes from the token owner; raw account tokens have no OAuth expiry. */
    private fun resolveExpiry(): Long {
        if (!tokenProvider.isOAuth2()) return 0L
        val slot = if (appIndex > 0) appIndex.toString() else "1"
        return tokenProvider.expiresAtEpochMs(slot)
    }

    private fun isExpired(authorized: OAuthSessionState.Authorized): Boolean =
        authorized.expiresAtEpochMs > 0L &&
            nowMillis() >= authorized.expiresAtEpochMs - expiryBufferMs

    /** Marks session logged out and cancels background refresh work when torn down. */
    fun shutdown() {
        unauthenticate()
        scope.cancel()
    }
}