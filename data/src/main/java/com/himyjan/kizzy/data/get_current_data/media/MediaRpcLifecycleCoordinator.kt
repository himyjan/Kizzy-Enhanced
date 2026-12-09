package com.himyjan.kizzy.data.get_current_data.media

import com.himyjan.kizzy.domain.interfaces.Logger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Coordinates `MediaRpc` start/stop requests and active-session refreshes with debouncing
 * and re-entrancy guards to prevent service restart loops and notification rate-limit shedding.
 */
class MediaRpcLifecycleCoordinator(
    private val scope: CoroutineScope,
    private val logger: Logger,
    private val debounceMs: Long = DEFAULT_DEBOUNCE_MS,
    private val minNotificationIntervalMs: Long = DEFAULT_NOTIFICATION_INTERVAL_MS,
    private val startMediaRpc: suspend () -> Unit,
    private val stopMediaRpc: suspend () -> Unit,
    private val refreshActiveSession: suspend () -> Unit,
) {

    companion object {
        // Coalesces rapid session-change and preference callbacks into a single transition.
        private const val DEFAULT_DEBOUNCE_MS = 250L

        // Keeps notification updates well under Android's NotificationService rate limit (~5/sec).
        private const val DEFAULT_NOTIFICATION_INTERVAL_MS = 250L
    }

    private sealed interface DesiredAction {
        data object Start : DesiredAction
        data object Stop : DesiredAction
        data object Refresh : DesiredAction
    }

    private val stateMutex = Mutex()
    private val lastNotifyMs = AtomicLong(0L)

    private var pendingAction: DesiredAction? = null
    private var debounceJob: Job? = null
    private var drainJob: Job? = null
    private var isDraining: Boolean = false

    /** Request starting MediaRpc; debounces rapid back-to-back triggers. */
    fun requestStart() {
        scheduleAction(DesiredAction.Start)
    }

    /** Request stopping MediaRpc; supersedes any pending start/refresh in the current window. */
    fun requestStop() {
        scheduleAction(DesiredAction.Stop)
    }

    /** Request refreshing the active media session without tearing down a healthy service. */
    fun requestSessionRefresh() {
        scheduleAction(DesiredAction.Refresh)
    }

    /** Cancel pending and active transitions when tearing down the owning component. */
    fun destroy() {
        scope.launch {
            stateMutex.withLock {
                debounceJob?.cancel()
                debounceJob = null
                drainJob?.cancel()
                drainJob = null
                pendingAction = null
                isDraining = false
            }
        }
    }

    private fun scheduleAction(action: DesiredAction) {
        scope.launch {
            stateMutex.withLock {
                // Within the same debounce window, Stop supersedes Start/Refresh;
                // a newer explicit action replaces an older queued action cleanly.
                pendingAction = when {
                    action is DesiredAction.Stop -> DesiredAction.Stop
                    pendingAction is DesiredAction.Stop && action is DesiredAction.Refresh -> DesiredAction.Stop
                    else -> action
                }

                debounceJob?.cancel()
                debounceJob = scope.launch {
                    delay(debounceMs)
                    startDrainIfIdle()
                }
            }
        }
    }

    private suspend fun startDrainIfIdle() {
        stateMutex.withLock {
            if (isDraining || pendingAction == null) return
            isDraining = true
            drainJob = scope.launch {
                try {
                    drainLoop()
                } finally {
                    stateMutex.withLock {
                        isDraining = false
                        drainJob = null
                        // If a new action arrived while clearing state, kick off another drain.
                        if (pendingAction != null) {
                            scope.launch { startDrainIfIdle() }
                        }
                    }
                }
            }
        }
    }

    private suspend fun drainLoop() {
        while (true) {
            val nextAction = stateMutex.withLock {
                val current = pendingAction
                pendingAction = null
                current
            } ?: break

            // Pace transitions so foreground notification updates stay within system rate limits.
            val now = System.currentTimeMillis()
            val elapsedSinceNotify = now - lastNotifyMs.get()
            if (elapsedSinceNotify in 0 until minNotificationIntervalMs) {
                delay(minNotificationIntervalMs - elapsedSinceNotify)
            }

            try {
                when (nextAction) {
                    DesiredAction.Start -> {
                        logger.d("MediaRpcLifecycle", "Executing debounced Start")
                        startMediaRpc()
                    }
                    DesiredAction.Stop -> {
                        logger.d("MediaRpcLifecycle", "Executing debounced Stop")
                        stopMediaRpc()
                    }
                    DesiredAction.Refresh -> {
                        logger.d("MediaRpcLifecycle", "Executing debounced Session Refresh")
                        refreshActiveSession()
                    }
                }
                lastNotifyMs.set(System.currentTimeMillis())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w("MediaRpcLifecycle", "Action $nextAction failed: ${e.message}")
            }
        }
    }
}