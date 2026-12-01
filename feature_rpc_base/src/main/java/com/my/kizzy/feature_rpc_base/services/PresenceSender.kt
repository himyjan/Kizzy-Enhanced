/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * PresenceSender.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * ******************************************************************
 *
 */

package com.my.kizzy.feature_rpc_base.services

import android.util.Log
import com.my.kizzy.data.rpc.CommonRpc
import com.my.kizzy.data.rpc.KizzyRPC
import com.my.kizzy.data.rpc.OAuthSessionManager
import com.my.kizzy.data.rpc.Timestamps
import com.my.kizzy.domain.interfaces.LogTags
import com.my.kizzy.domain.model.rpc.DesiredPresence
import com.my.kizzy.feature_rpc_base.RpcManager
import com.my.kizzy.preference.Prefs
import com.my.kizzy.resources.R
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.launch

/**
 * OAuth2 RPC / Gateway Layer — transport and auth for a single RPC instance.
 *
 * Subscribes to a [Flow<DesiredPresence?>] (from the [Presence Engine]) and:
 *   • Ensures a valid OAuth2 token (single-flight via [OAuthSessionManager])
 *   • Dispatches presence updates or clears presence (null / empty activity)
 *     when stopped or idle
 *   • Applies bounded exponential backoff on socket drops, auth failures,
 *     or rate limits — so reconnect/retry loops never form tight loops
 *
 * One [PresenceSender] per RPC instance/slot keeps transports isolated:
 * App Detection has its own sender, so it never stomps Media/Custom/Manual
 * presence on the shared gateway.
 */
open class PresenceSender @Inject constructor(
    private val instanceId: String,
    private val kizzyRPC: KizzyRPC?,
    private val oAuthSession: OAuthSessionManager?,
    private val presenceFlow: Flow<DesiredPresence?>,
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {

    /** Backoff base, doubled per failure, capped at max. */
    private var backoffMs: Long = 500L
    private val MAX_BACKOFF_MS: Long = 8000L

    /**
     * Starts the dispatch loop: collects desired presence and sends/clears
     * over the gateway whenever it changes.
     */
    open fun start() {
        scope.launch {
            presenceFlow.collect { desired ->
                sendOrClear(desired)
            }
        }
    }

    /**
     * Sends [desired] presence over the gateway, or clears presence when
     * [desired] is empty / null. Token refresh is single-flight; on failure
     * we back off and retry.
     */
    open suspend fun sendOrClear(desired: DesiredPresence?) {
        if (desired == null || desired.name.isBlank()) {
            clearPresence()
            backoffMs = 500L
            return
        }

        val token = oAuthSession?.ensureValidToken() ?: run {
            Log.d(
                LogTags.APP_DETECTION,
                "PresenceSender[$instanceId]: no OAuth token; clearing presence",
            )
            clearPresence()
            return
        }

        val commonRpc = toCommonRpc(desired)

        var attempt = 0
        val maxAttempts = 3
        while (attempt < maxAttempts) {
            attempt++
            try {
                kizzyRPC?.updateRPC(
                    commonRpc,
                    enableTimestamps = true,
                    status = desired.status,
                    priority = priorityFor(instanceId),
                )
                backoffMs = 500L
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(
                    LogTags.APP_DETECTION,
                    "PresenceSender[$instanceId]: send attempt $attempt failed: ${e.message.orEmpty()}",
                )
                if (attempt < maxAttempts) {
                    val delayMs = minOf(backoffMs, MAX_BACKOFF_MS)
                    delay(delayMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                    // Re-ensure token on retry (may have expired mid-backoff).
                    oAuthSession?.ensureValidToken()
                }
            }
        }

        Log.d(
            LogTags.APP_DETECTION,
            "PresenceSender[$instanceId]: gave up after $maxAttempts attempts",
        )
    }

    /** Clears Discord presence for this instance and resets backoff. */
    private suspend fun clearPresence() {
        try {
            kizzyRPC?.clearPresence()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(
                LogTags.APP_DETECTION,
                "PresenceSender[$instanceId]: clear failed: ${e.message.orEmpty()}",
            )
        }
    }

    /** Stops the dispatch loop. Call when the RPC instance is torn down. */
    open fun stop() {
        scope.cancel()
    }

    // ---- Helpers -------------------------------------------------------

    private fun toCommonRpc(desired: DesiredPresence): CommonRpc {
        return CommonRpc(
            name = desired.name,
            type = desired.type,
            songTitle = desired.details,
            artistName = desired.state,
            time = Timestamps(start = desired.startTimestamp, end = desired.endTimestamp),
            statusDisplayType = null,
            packageName = desired.source,
            appName = desired.source,
        )
    }

    private fun priorityFor(instanceId: String): Int = when (instanceId) {
        "media_rpc" -> 3
        "manual_rpc" -> 1
        "custom_rpc" -> 2
        "app_detection_rpc" -> 4 // App Detection: lowest priority, yields to manual/media
        else -> 4
    }
}
