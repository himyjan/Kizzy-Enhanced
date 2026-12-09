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
import kotlinx.coroutines.flow.catch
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
    parentScope: CoroutineScope? = null,
) {

    // Own a dedicated SupervisorJob child so stopping this sender never cancels an external
    // caller/DI scope, while still respecting cancellation from an optional parent scope.
    private val baseScope: CoroutineScope = parentScope
        ?: CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ownsBaseScope: Boolean = parentScope == null

    private val lifecycleMutex = Mutex()
    private val sendMutex = Mutex()
    private var workerJob: Job? = null

    /**
     * Starts collecting [presenceFlow] and dispatching presence updates or clears.
     * Cancels any prior collection loop cleanly if called again.
     */
    open fun start() {
        baseScope.launch {
            lifecycleMutex.withLock {
                workerJob?.cancel()
                workerJob = launch {
                    presenceFlow
                        .catch { e ->
                            if (e is CancellationException) throw e
                            Log.w(
                                LogTags.APP_DETECTION,
                                "PresenceSender[$instanceId]: presenceFlow error: ${e.message.orEmpty()}",
                            )
                        }
                        .collect { desired ->
                            sendOrClear(desired)
                        }
                }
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

            val token = try {
                oAuthSession?.ensureValidToken()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(
                    LogTags.APP_DETECTION,
                    "PresenceSender[$instanceId]: token validation failed: ${e.message.orEmpty()}",
                )
                null
            }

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
                    // Always propagate coroutine cancellation immediately.
                    throw e
                } catch (e: Exception) {
                    // Only log the first and last attempt to avoid log spam. Local IPC usually
                    // connects quickly, and retry attempts are expected during initial connection.
                    val shouldLog = attempt == 1 || attempt == MAX_SEND_ATTEMPTS
                    if (shouldLog) {
                        Log.d(
                            LogTags.APP_DETECTION,
                            "PresenceSender[$instanceId]: send attempt $attempt/$MAX_SEND_ATTEMPTS failed: ${e.message.orEmpty()}",
                        )
                    }
                    if (attempt < MAX_SEND_ATTEMPTS) {
                        delay(backoffMs.coerceAtMost(MAX_BACKOFF_MS))
                        backoffMs = (backoffMs * 2L).coerceAtMost(MAX_BACKOFF_MS)
                        try {
                            oAuthSession?.ensureValidToken()
                        } catch (refreshCancel: CancellationException) {
                            throw refreshCancel
                        } catch (_: Exception) {
                            // Ignore transient token refresh failure during retry backoff;
                            // next send attempt will re-check token state.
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

    /** Stops the dispatch loop and releases owned coroutine resources. */
    open fun stop() {
        workerJob?.cancel()
        workerJob = null
        if (ownsBaseScope) {
            baseScope.cancel()
        }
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