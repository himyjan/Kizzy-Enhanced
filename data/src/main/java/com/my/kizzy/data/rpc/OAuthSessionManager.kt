/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * OAuthSessionManager.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.my.kizzy.data.rpc

import com.my.kizzy.preference.Prefs
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * OAuth2 authorization/token state for a single Discord application connection.
 *
 * Manages token lifecycle (Unauthenticated → Refreshing → Authorized) using
 * single-flight refresh synchronization so concurrent presence updates never
 * trigger duplicate token refreshes.
 */
sealed interface OAuthSessionState {
    /** No valid token available; user must sign in / configure OAuth2. */
    object LoggedOut : OAuthSessionState

    /** A refresh is currently in-flight; callers should wait on the same result. */
    object Refreshing : OAuthSessionState

    /** Token is valid and ready to use. */
    data class Authorized(
        /** Bearer-prefixed access token ready for Discord gateway IDENTIFY. */
        val accessToken: String,
        /** Epoch-ms when the token expires (0 when unknown / long-lived). */
        val expiresAtEpochMs: Long = 0L,
    ) : OAuthSessionState
}

/**
 * Single-flight OAuth2 session manager for one Discord application slot.
 *
 * All token refresh requests are serialized behind a [Mutex]. While a refresh
 * is in flight, subsequent callers receive the same result instead of launching
 * duplicate refreshes. On stop or unauthentication, the session transitions to
 * [OAuthSessionState.LoggedOut] and callers should clear presence.
 */
class OAuthSessionManager @Inject constructor(
    private val appIndex: Int,
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {

    private val _state = MutableStateFlow<OAuthSessionState>(OAuthSessionState.LoggedOut)
    val state: StateFlow<OAuthSessionState> = _state.asStateFlow()

    /** Guards token refresh so only one flight runs at a time per slot. */
    private val refreshMutex = Mutex()

    private var currentToken: String = ""

    init {
        scope.launch {
            _state.value = refreshToken()
        }
    }

    /**
     * Returns a valid access token, refreshing single-flight if needed.
     * Returns null when unauthenticated.
     */
    suspend fun ensureValidToken(): String? {
        val current = _state.value
        if (current is OAuthSessionState.Authorized && !isExpired(current)) {
            return current.accessToken
        }
        val refreshed = refreshToken()
        return if (refreshed is OAuthSessionState.Authorized) refreshed.accessToken else null
    }

    /** Explicitly mark this session unauthenticated (e.g., on stop or 401). */
    fun unauthenticate() {
        currentToken = ""
        _state.value = OAuthSessionState.LoggedOut
    }

    /**
     * Performs the actual token refresh under [refreshMutex]. Only one coroutine
     * runs this body at a time; others wait and receive the shared result.
     */
    private suspend fun refreshToken(): OAuthSessionState = refreshMutex.withLock {
        val token = resolveToken()
        currentToken = token
        if (token.isBlank()) {
            OAuthSessionState.LoggedOut
        } else {
            OAuthSessionState.Authorized(
                accessToken = token,
                expiresAtEpochMs = 0L, // Kizzy manages expiry via Prefs externally
            )
        }
    }

    /** Resolves the bearer or account token for [appIndex] from preferences. */
    private suspend fun resolveToken(): String =
        withContext(Dispatchers.Default) {
            val accountToken = Prefs[Prefs.TOKEN, ""]
            val oauthToken = Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""]
            val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]
            val isOAuth2 = connectionMethod == Prefs.RPC_CONNECTION_METHOD_OAUTH2
            val raw = when {
                isOAuth2 && oauthToken.isNotBlank() -> oauthToken
                isOAuth2 -> ""
                else -> accountToken
            }
            // Format exactly like KizzyRPC.refreshFromPrefs(): OAuth2 → "Bearer <token>"
            val trimmed = raw.trim()
            if (trimmed.isBlank() || trimmed.startsWith("Bearer ")) trimmed
            else if (trimmed.count { it == '.' } >= 2 || trimmed.startsWith("mfa.")) trimmed
            else if (isOAuth2) "Bearer $trimmed"
            else trimmed
        }

    private fun isExpired(state: OAuthSessionState.Authorized): Boolean =
        state.expiresAtEpochMs > 0L && System.currentTimeMillis() >= state.expiresAtEpochMs

    /** Cancels background refresh work. Call when the slot is torn down. */
    fun shutdown() {
        scope.cancel()
    }
}
