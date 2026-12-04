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

package com.himyjan.kizzy.feature_rpc_base.services

import android.util.Log
import com.himyjan.kizzy.data.rpc.CommonRpc
import com.himyjan.kizzy.data.rpc.KizzyRPC
import com.himyjan.kizzy.data.rpc.OAuthSessionManager
import com.himyjan.kizzy.data.rpc.Timestamps
import com.himyjan.kizzy.domain.interfaces.LogTags
import com.himyjan.kizzy.domain.model.rpc.DesiredPresence
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val INITIAL_BACKOFF_MS = 500L
private const val MAX_BACKOFF_MS = 8_000L
private const val MAX_SEND_ATTEMPTS = 3

/**
 * Gateway transport worker for a single RPC instance.
 *
 * Serializes presence updates and clears via [sendMutex], validates OAuth2 session state,
 * and applies bounded exponential backoff on transient gateway or network errors.
 */
open class PresenceSender @Inject constructor(
    private val instanceId: String,
    private val kizzyRPC: KizzyRPC?,
    private val oAuthSession: OAuthSessionManager?,
    private val presenceFlow: Flow<DesiredPresence?>,
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {

    private val sendMutex = Mutex()
    private var dispatchJob: Job? = null

    /**
     * Starts collecting [presenceFlow] and dispatching presence updates or clears.
     * Cancels any prior collection loop if called again.
     */
    open fun start() {
        dispatchJob?.cancel()
        dispatchJob = scope.launch {
            presenceFlow.collect { desired ->
                sendOrClear(desired)
            }
        }
    }

    /**
     * Serializes and dispatches [desired] presence, or clears presence when [desired] is null/blank.
     */
    open suspend fun sendOrClear(desired: DesiredPresence?) {
        sendMutex.withLock {
            if (desired == null || desired.name.isBlank()) {
                clearPresenceInternal()
                return
            }

            val token = oAuthSession?.ensureValidToken()
            if (token.isNullOrBlank()) {
                Log.d(
                    LogTags.APP_DETECTION,
                    "PresenceSender[$instanceId]: no valid OAuth token; clearing presence",
                )
                clearPresenceInternal()
                return
            }

            val commonRpc = toCommonRpc(desired)
            var backoffMs = INITIAL_BACKOFF_MS

            for (attempt in 1..MAX_SEND_ATTEMPTS) {
                try {
                    kizzyRPC?.updateRPC(
                        commonRpc,
                        enableTimestamps = true,
                        status = desired.status,
                        priority = priorityFor(instanceId),
                    )
                    return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.d(
                        LogTags.APP_DETECTION,
                        "PresenceSender[$instanceId]: send attempt $attempt/$MAX_SEND_ATTEMPTS failed: ${e.message.orEmpty()}",
                    )
                    if (attempt < MAX_SEND_ATTEMPTS) {
                        delay(backoffMs.coerceAtMost(MAX_BACKOFF_MS))
                        backoffMs = (backoffMs * 2L).coerceAtMost(MAX_BACKOFF_MS)
                        try {
                            oAuthSession?.ensureValidToken()
                        } catch (_: Exception) {
                            // Ignore token refresh failures on retry backoff
                        }
                    }
                }
            }

            Log.d(
                LogTags.APP_DETECTION,
                "PresenceSender[$instanceId]: gave up after $MAX_SEND_ATTEMPTS attempts",
            )
        }
    }

    private suspend fun clearPresenceInternal() {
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

    /** Stops the dispatch loop and releases coroutine resources. */
    open fun stop() {
        dispatchJob?.cancel()
        dispatchJob = null
        scope.cancel()
    }

    private fun toCommonRpc(desired: DesiredPresence): CommonRpc = CommonRpc(
        name = desired.name,
        type = desired.type,
        details = desired.details,
        detailsUrl = desired.detailsUrl,
        state = desired.state,
        stateUrl = desired.stateUrl,
        applicationId = desired.applicationId,
        parentApplicationId = desired.parentApplicationId,
        assets = desired.assets,
        party = desired.party,
        secrets = desired.secrets,
        buttons = desired.buttons,
        platform = desired.platform,
        flags = desired.flags,
        url = desired.url,
        statusDisplayType = desired.statusDisplayType,
        status = desired.status,
        source = desired.source,
        packageName = desired.source,
        appName = desired.source,
    )

    private fun priorityFor(instanceId: String): Int = when (instanceId) {
        "manual_rpc" -> 1
        "custom_rpc" -> 2
        "media_rpc" -> 3
        "app_detection_rpc" -> 4
        else -> 4
    }
}