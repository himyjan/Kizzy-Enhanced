package com.himyjan.kizzy.feature_rpc_base.services

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Pure-Kotlin coordinator for Manual RPC multi-instance fan-out, per-instance dedup,
 * focus tracking, and teardown parity.
 *
 * This class contains **no Android dependencies** so JUnit can exercise the exact
 * production logic on the JVM without Robolectric or live Discord sockets. [ManualRpcService]
 * delegates its stateful orchestration here and supplies Android-bound work through [Config].
 *
 * ## Best practices baked in
 *
 * - **Seam/fake injection**: sessions, prefs, notifications, and teardown are provided via
 *   [Config] / [Session], so tests use deterministic fakes instead of real transports.
 * - **Isolated failures**: each instance dispatch runs under `runCatching`; one reconnecting
 *   or throwing session never aborts the rest.
 * - **Per-instance dedup**: [PresenceState] is keyed by instance id, so Clone B cannot
 *   suppress Clone A's update (verified by `ManualRpcCoordinatorTest`).
 * - **Force bypass**: [updateAll] with `force = true` ignores dedup but still respects
 *   session resolution failures.
 * - **Order-safe teardown**: [onDestroy] cancels background jobs **before** closing any
 *   session, so an in-flight coroutine cannot race a torn-down transport.
 * - **Idempotency**: removing a missing id or a throwing close is a no-op for survivors.
 *
 * @param P Payload type (in production, `CommonRpc`; in tests, a simple String token).
 * @param config Platform-bound collaborators supplied by the host service or a test fake.
 */
class ManualRpcCoordinator<P>(
    private val config: Config<P>,
) {

    /** Minimal transport contract the coordinator needs from a Discord RPC session. */
    interface Session<P> {
        /** Applies [payload] to Discord. Returns `true` when accepted (dedup commits only then). */
        fun update(payload: P, forceRefresh: Boolean): Boolean

        /** Clears presence on this session (used by pause / focus teardown). */
        fun clearPresence()

        /** Re-applies the last payload after a transport rebind. */
        fun build(forceRefresh: Boolean)
    }

    /** Platform seams. The service supplies Android-bound implementations; tests supply fakes. */
    interface Config<P> {
        /** Id of the built-in primary instance (e.g. "manual_rpc"). */
        val primaryInstanceId: String

        /** `true` when the primary built-in instance is active. */
        fun isPrimaryActive(): Boolean

        /** All instance ids currently marked active by the RPC manager. */
        fun activeInstanceIds(): Set<String>

        /** Resolves the session for [instanceId], or `null` when unavailable. */
        fun resolveSession(instanceId: String): Session<P>?

        /** Cancels the notification for [instanceId] (no-op for the primary in fakes). */
        fun cancelNotification(instanceId: String)

        /** Closes/removes the underlying transport for [instanceId]. */
        fun closeSession(instanceId: String)

        /** Cancels background fan-out / widget coroutines before transports close. */
        fun cancelBackgroundJobs()

        /** Structured logging seam (TAG + message). */
        fun log(tag: String, message: String)
    }

    /** Per-instance dedup state. Kept immutable as a whole so tests can snapshot it. */
    data class PresenceState<P>(
        /** Last payload key accepted by Discord for this instance. */
        var lastKey: String? = null,
        /** Whether this instance currently has presence published. */
        var lastHadPresence: Boolean = false,
    ) {
        fun reset() {
            lastKey = null
            lastHadPresence = false
        }
    }

    /** A built payload plus the key used to dedup it. */
    data class Dispatch<P>(
        val dedupKey: String,
        val payload: P,
    )

    /** Guards [states], [cloneIds], and [focusId] for in-memory snapshots/mutations only. */
    private val stateLock = Mutex()

    private val states = linkedMapOf<String, PresenceState<P>>()
    private val cloneIds = linkedSetOf<String>()
    private var focusId: String = config.primaryInstanceId

    /** Registers a clone instance id (idempotent). */
    suspend fun addClone(instanceId: String) {
        if (instanceId.isBlank()) return
        stateLock.withLock { cloneIds += instanceId }
    }

    /** Sets the UI/command focus instance (never used as a dispatch target by [updateAll]). */
    suspend fun setFocus(instanceId: String) {
        stateLock.withLock { focusId = instanceId }
    }

    /** Returns the current focus id (UI only). */
    suspend fun focus(): String = stateLock.withLock { focusId }

    /** Returns an immutable snapshot of registered clone ids. */
    suspend fun clones(): Set<String> = stateLock.withLock { cloneIds.toSet() }

    /** Returns an immutable snapshot of one instance's dedup state, or `null`. */
    suspend fun state(instanceId: String): PresenceState<P>? = stateLock.withLock { states[instanceId]?.copy() }

    /**
     * Deterministic dispatch targets: primary (if active) followed by clones in insertion
     * order. Falls back to the focused id so a freshly-started clone is never skipped.
     */
    suspend fun targetInstances(): List<String> = stateLock.withLock {
        val result = linkedSetOf<String>()
        if (config.isPrimaryActive() || config.primaryInstanceId in config.activeInstanceIds()) {
            result += config.primaryInstanceId
        }
        result += cloneIds
        if (result.isEmpty()) result += focusId
        result.toList()
    }

    /**
     * Fans out a payload to every active instance with per-instance dedup and failure isolation.
     *
     * @param reason Diagnostic label used in logs (e.g. "track_change", "manual_force").
     * @param force When `true`, bypasses dedup but still skips unresolvable sessions.
     * @param build Returns a [Dispatch] for [instanceId], or `null` to skip that instance.
     */
    suspend fun updateAll(
        reason: String,
        force: Boolean = false,
        build: (instanceId: String) -> Dispatch<P>?,
    ) {
        val targets = targetInstances()
        if (targets.isEmpty()) return

        for (instanceId in targets) {
            runCatching {
                val session = config.resolveSession(instanceId) ?: return@runCatching
                val dispatch = build(instanceId) ?: return@runCatching
                val state = stateLock.withLock { states.getOrPut(instanceId) { PresenceState() } }

                // Dedup: identical key is skipped unless forced.
                if (!force && dispatch.dedupKey == state.lastKey) return@runCatching

                // Apply on the session. A failure must NOT commit dedup state.
                val accepted = session.update(dispatch.payload, forceRefresh = force)
                if (accepted) {
                    state.lastKey = dispatch.dedupKey
                    state.lastHadPresence = true
                }
            }.onFailure { error ->
                config.log("ManualRpcCoordinator", "fan-out failed instance=$instanceId reason=$reason: ${error.message}")
            }
        }
    }

    /**
     * Targeted removal of one clone: cleans dedup state, reassigns focus to a survivor,
     * cancels only that notification, and closes only that session. Missing ids are no-ops.
     */
    suspend fun removeInstance(instanceId: String) {
        if (instanceId.isBlank()) return
        val nextFocus: String
        stateLock.withLock {
            cloneIds.remove(instanceId)
            states.remove(instanceId)
            nextFocus = if (focusId == instanceId) {
                val survivors = linkedSetOf<String>()
                if (config.isPrimaryActive() || config.primaryInstanceId in config.activeInstanceIds()) {
                    survivors += config.primaryInstanceId
                }
                survivors += cloneIds
                survivors.firstOrNull() ?: config.primaryInstanceId
            } else {
                focusId
            }
            focusId = nextFocus
        }
        runCatching { config.cancelNotification(instanceId) }
            .onFailure { config.log("ManualRpcCoordinator", "cancel notification failed for $instanceId: ${it.message}") }
        runCatching { config.closeSession(instanceId) }
            .onFailure { config.log("ManualRpcCoordinator", "close session failed for $instanceId: ${it.message}") }
    }

    /**
     * Full teardown with strict call order: cancel background jobs FIRST, snapshot and clear
     * all state, then close every session (one throwing close never aborts the rest).
     * Widget storage is intentionally untouched — account logout owns that wipe path.
     */
    suspend fun onDestroy() {
        val targets: List<String>
        stateLock.withLock {
            val all = linkedSetOf<String>()
            all += targetInstancesUnsafe()
            all += cloneIds
            all += focusId
            targets = all.toList()
            cloneIds.clear()
            states.clear()
            focusId = config.primaryInstanceId
        }

        // Order invariant: cancel coroutines before closing any transport.
        runCatching { config.cancelBackgroundJobs() }
            .onFailure { config.log("ManualRpcCoordinator", "cancelBackgroundJobs failed: ${it.message}") }

        targets.forEach { id ->
            runCatching { config.cancelNotification(id) }
                .onFailure { config.log("ManualRpcCoordinator", "cancel notification failed for $id: ${it.message}") }
            runCatching { config.closeSession(id) }
                .onFailure { config.log("ManualRpcCoordinator", "close session failed for $id: ${it.message}") }
        }
    }

    /** Caller must hold [stateLock]. */
    private fun targetInstancesUnsafe(): List<String> {
        val result = linkedSetOf<String>()
        if (config.isPrimaryActive() || config.primaryInstanceId in config.activeInstanceIds()) {
            result += config.primaryInstanceId
        }
        result += cloneIds
        if (result.isEmpty()) result += focusId
        return result.toList()
    }
}
