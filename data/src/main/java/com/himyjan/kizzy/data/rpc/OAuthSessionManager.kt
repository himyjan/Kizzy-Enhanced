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

import com.himyjan.kizzy.preference.Prefs
import jakarta.inject.Inject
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
 */
class OAuthSessionManager @Inject constructor(
    private val appIndex: Int,
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {

    private val _state = MutableStateFlow<OAuthSessionState>(OAuthSessionState.LoggedOut)
    val state: StateFlow<OAuthSessionState> = _state.asStateFlow()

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
     * Marks this session as [OAuthSessionState.LoggedOut] and cancels any in-flight refresh.
     */
    fun unauthenticate() {
        scope.launch {
            refreshMutex.withLock {
                activeRefresh?.cancel()
                activeRefresh = null
                _state.value = OAuthSessionState.LoggedOut
            }
        }
    }

    private suspend fun refreshTokenSingleFlight(): OAuthSessionState {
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
                                expiresAtEpochMs = 0L,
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

        val result = deferred.await()
        _state.value = result
        return result
    }

    private suspend fun resolveToken(): String = withContext(Dispatchers.Default) {
        val slotApp = if (appIndex > 0) Prefs.getOAuthApp(appIndex) else null
        val accountToken = Prefs[Prefs.TOKEN, ""]
        val oauthToken = slotApp?.token?.takeIf { it.isNotBlank() }
            ?: Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""]
        val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]
        val isOAuth2 = connectionMethod == Prefs.RPC_CONNECTION_METHOD_OAUTH2

        val raw = when {
            isOAuth2 && oauthToken.isNotBlank() -> oauthToken
            isOAuth2 -> ""
            else -> accountToken
        }

        val trimmed = raw.trim()
        when {
            trimmed.isBlank() || trimmed.startsWith("Bearer ") -> trimmed
            trimmed.count { it == '.' } >= 2 || trimmed.startsWith("mfa.") -> trimmed
            isOAuth2 -> "Bearer $trimmed"
            else -> trimmed
        }
    }

    private fun isExpired(authorized: OAuthSessionState.Authorized): Boolean =
        authorized.expiresAtEpochMs > 0L && System.currentTimeMillis() >= authorized.expiresAtEpochMs

    /** Cancels background refresh work when this session manager is torn down. */
    fun shutdown() {
        scope.cancel()
    }
}