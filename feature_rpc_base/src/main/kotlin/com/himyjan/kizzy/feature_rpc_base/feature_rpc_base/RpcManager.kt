package com.himyjan.kizzy.feature_rpc_base

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.himyjan.kizzy.domain.interfaces.LogTags
import com.himyjan.kizzy.data.rpc.KizzyRPC
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.data.work.WorkManagerHelper
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.feature_rpc_base.services.AppDetectionRpcService
import com.himyjan.kizzy.feature_rpc_base.services.CustomRpcService
import com.himyjan.kizzy.feature_rpc_base.services.DiscordOAuth2RpcService
import com.himyjan.kizzy.feature_rpc_base.services.ManualRpcService
import com.himyjan.kizzy.feature_rpc_base.services.MediaRpcService
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.RPC_INSTANCE_CUSTOM
import com.himyjan.kizzy.preference.RPC_INSTANCE_MANUAL
import com.himyjan.kizzy.preference.RPC_INSTANCE_MEDIA
import com.himyjan.kizzy.preference.RpcInstance
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import jakarta.inject.Inject
import jakarta.inject.Singleton
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private typealias PresenceConfigMap = Map<String, RpcConfig>

/**
 * Centralized RPC state coordinator for built-in and cloned RPC instances.
 *
 * Maintains active instance IDs, active [RpcType]s, and per-instance [RpcConfig]
 * snapshots while starting/stopping backing Android services without race conditions.
 */
@Singleton
class RpcManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val multiRpc: MultiRpcManager,
) {

    enum class RpcType {
        None,
        MediaRpc,
        CustomRpc,
        ConsoleRpc,
        ManualRpc,
        AppDetectionRpc,
        DiscordOAuth2Rpc,
    }

    /**
     * App Detection reads foreground apps via UsageStatsManager. The Play flavor does not
     * declare PACKAGE_USAGE_STATS (ENABLE_APP_DETECTION=false), so the RPC must never be
     * started, persisted or reported active there — not even from a shortcut, tile or
     * widget that bypasses the settings screen.
     */
    private fun RpcType.isAvailableInFlavor(): Boolean =
        this != RpcType.AppDetectionRpc || BuildConfig.ENABLE_APP_DETECTION

    /** Returns the canonical lowercase identifier stored in preferences for each [RpcType]. */
    fun RpcType.typeInstanceString(): String = when (this) {
        RpcType.MediaRpc -> "media_rpc"
        RpcType.CustomRpc -> "custom_rpc"
        RpcType.ConsoleRpc -> "console_rpc"
        RpcType.ManualRpc -> "manual_rpc"
        RpcType.AppDetectionRpc -> "app_detection_rpc"
        RpcType.DiscordOAuth2Rpc -> "discord_oauth2_rpc"
        RpcType.None -> ""
    }

    private val appContext: Context = context.applicationContext
    private val stateLock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Monotonic token counter and per-instance jobs so overlapping toggles never prematurely clear locks. */
    private val transitionSeq = AtomicLong(0L)
    private val switchingTokens = mutableMapOf<String, Long>()
    private val switchingJobs = mutableMapOf<String, Job>()

    /** Tracks instance IDs currently undergoing a start/stop transition to prevent double-tap races. */
    private val _switchingInstances = MutableStateFlow(emptySet<String>())

    /** Emits instance IDs currently being toggled on or off. UI can disable toggles during transitions. */
    val switchingInstances: StateFlow<Set<String>> = _switchingInstances.asStateFlow()

    /**
     * Suppresses service-list reconciliation briefly after start/stop calls because
     * `stopService` / `startForegroundService` transitions asynchronously in system_server.
     * Always read and written under [stateLock].
     */
    private var ignoreServiceDetectionUntilMs: Long = 0L

    private val _activeRpc = MutableStateFlow<Set<RpcType>>(emptySet())
    val activeRpc: StateFlow<Set<RpcType>> = _activeRpc.asStateFlow()

    private val _activeInstances = MutableStateFlow<Set<String>>(emptySet())
    val activeInstances: StateFlow<Set<String>> = _activeInstances.asStateFlow()

    private val _presenceConfigs = MutableStateFlow<PresenceConfigMap>(emptyMap())
    val presenceConfigs: StateFlow<PresenceConfigMap> = _presenceConfigs.asStateFlow()

    // Primary config exposed for summary/preview cards in priority order.
    private val _singleConfig = _presenceConfigs
        .map { configs ->
            configs[RPC_INSTANCE_MANUAL]
                ?: configs.entries.firstOrNull { it.key.startsWith("manual_") }?.value
                ?: configs[RPC_INSTANCE_MEDIA]
                ?: configs.entries.firstOrNull { it.key.startsWith("media_") }?.value
                ?: configs[RPC_INSTANCE_CUSTOM]
                ?: configs.entries.firstOrNull { it.key.startsWith("custom_") }?.value
                ?: configs.values.firstOrNull()
        }
        .distinctUntilChanged()

    val currentPresenceConfig: StateFlow<RpcConfig?> = _singleConfig
        .stateIn(scope, SharingStarted.Eagerly, null)

    init {
        // Align getInstance(appContext) with the Hilt singleton so there is only one coordinator instance.
        synchronized(RpcManager::class.java) {
            if (instance == null) {
                instance = this
            }
        }

        // Seed initial state from currently available prefs without mutating prefs before DataStore primes.
        // A durable manual-stop guard means the user deliberately turned everything off; seed empty
        // so no stale ACTIVE_RPC_TYPES / LAST_RUN_CUSTOM_RPC pref can resurrect a ghost presence.
        val stopSuppressed = Prefs[Prefs.RPC_MANUAL_STOP_SUPPRESSED, false]
        val initialIds = if (stopSuppressed) {
            emptySet()
        } else {
            Prefs.getActiveRpcInstanceIds()
                .takeIf { it.isNotEmpty() }
                ?: persistedRpcTypes().map(::instanceIdFor).filter { it.isNotEmpty() }.toSet()
        }
        seedStateWithoutPersisting(initialIds)

        // Wait for DataStore to prime on cold start before sanitizing or reconciling running services.
        scope.launch {
            try {
                Prefs.awaitInitialized()
                val primedStopSuppressed = Prefs[Prefs.RPC_MANUAL_STOP_SUPPRESSED, false]
                val primedIds = if (primedStopSuppressed) {
                    emptySet()
                } else {
                    Prefs.getActiveRpcInstanceIds()
                        .takeIf { it.isNotEmpty() }
                        ?: persistedRpcTypes().map(::instanceIdFor).filter { it.isNotEmpty() }.toSet()
                }
                val sanitizedIds = sanitizeActiveInstanceIds(primedIds)
                if (sanitizedIds.isNotEmpty()) {
                    applyActive(sanitizedIds)
                }
                refreshFromServices()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(LogTags.RPC_MANAGER, "Failed to reconcile RPC state after Prefs init: ${e.message}")
            }
        }
    }

    fun setCurrentPresenceConfig(config: RpcConfig, instanceId: String) {
        if (instanceId.isBlank()) return
        _presenceConfigs.update { current -> current + (instanceId to config) }
    }

    fun removePresenceConfig(instanceId: String) {
        if (instanceId.isBlank()) return
        _presenceConfigs.update { current -> current - instanceId }
    }

    fun clearAllPresenceConfigs() {
        _presenceConfigs.value = emptyMap()
    }

    fun copyToCustomRpc(config: RpcConfig) {
        Prefs[Prefs.LAST_RUN_CUSTOM_RPC] = json.encodeToString(config)
    }

    private fun instanceIdFor(type: RpcType): String = when (type) {
        RpcType.MediaRpc -> RPC_INSTANCE_MEDIA
        RpcType.CustomRpc -> RPC_INSTANCE_CUSTOM
        RpcType.ConsoleRpc -> INSTANCE_ID_CONSOLE
        RpcType.ManualRpc -> RPC_INSTANCE_MANUAL
        RpcType.AppDetectionRpc -> INSTANCE_ID_APP_DETECTION
        RpcType.DiscordOAuth2Rpc -> INSTANCE_ID_OAUTH2
        RpcType.None -> ""
    }

    private fun typeFor(id: String): RpcType? = when (id) {
        RPC_INSTANCE_MEDIA -> RpcType.MediaRpc
        RPC_INSTANCE_CUSTOM -> RpcType.CustomRpc
        INSTANCE_ID_CONSOLE -> RpcType.ConsoleRpc
        RPC_INSTANCE_MANUAL -> RpcType.ManualRpc
        INSTANCE_ID_APP_DETECTION -> RpcType.AppDetectionRpc
        INSTANCE_ID_OAUTH2 -> RpcType.DiscordOAuth2Rpc
        else -> when (Prefs.getHomeRpcInstances().firstOrNull { it.id == id }?.type) {
            "media_rpc" -> RpcType.MediaRpc
            "custom_rpc" -> RpcType.CustomRpc
            "console_rpc" -> RpcType.ConsoleRpc
            "manual_rpc" -> RpcType.ManualRpc
            "app_detection_rpc" -> RpcType.AppDetectionRpc
            "discord_oauth2_rpc" -> RpcType.DiscordOAuth2Rpc
            else -> null
        }
    }

    /**
     * Returns all [RpcType]s that cannot coexist with [type] and must be stopped first.
     *
     * Every RPC instance now owns an isolated [MultiRpcManager] session (its own
     * `KizzyRPC`/socket), so there is no longer any mutual exclusion between types.
     * Media, Manual, Custom, App Detection, Console and any clones may all run at the
     * same time and in any number. Kept as an always-empty hook so the start/stop
     * call sites stay simple and no caller has to special-case a limit.
     */
    private fun conflictingTypesFor(@Suppress("UNUSED_PARAMETER") type: RpcType): Set<RpcType> = emptySet()

    private fun sanitizeActiveInstanceIds(ids: Set<String>): Set<String> {
        val knownIds = Prefs.getHomeRpcInstances().map { it.id }.toSet() + setOf(
            RPC_INSTANCE_MEDIA,
            RPC_INSTANCE_MANUAL,
            RPC_INSTANCE_CUSTOM,
            INSTANCE_ID_CONSOLE,
            INSTANCE_ID_APP_DETECTION,
            INSTANCE_ID_OAUTH2,
        )
        return ids.filter { id ->
            if (id.isBlank()) return@filter false
            val resolvedType = typeFor(id)
            if (resolvedType != null && !resolvedType.isAvailableInFlavor()) return@filter false
            when (id) {
                INSTANCE_ID_CONSOLE -> Prefs[Prefs.LAST_RUN_CONSOLE_RPC, ""].isNotBlank()
                RPC_INSTANCE_CUSTOM -> Prefs[Prefs.LAST_RUN_CUSTOM_RPC, ""].isNotBlank()
                else -> id in knownIds
            }
        }.toSet()
    }

    /** Updates in-memory state on startup without overwriting persisted prefs before DataStore primes. */
    private fun seedStateWithoutPersisting(ids: Set<String>) {
        val filtered = ids.filterTo(LinkedHashSet()) { id ->
            id.isNotBlank() && (typeFor(id)?.isAvailableInFlavor() != false)
        }
        synchronized(stateLock) {
            _activeInstances.value = filtered
            _activeRpc.value = filtered.mapNotNull(::typeFor).toSet()
        }
        AppUtils.invalidateRunningServicesCache()
    }

    private fun applyActive(ids: Set<String>) {
        val (filtered, resolvedTypes) = synchronized(stateLock) {
            val validIds = ids.filterTo(LinkedHashSet()) { id ->
                id.isNotBlank() && (typeFor(id)?.isAvailableInFlavor() != false)
            }
            val validTypes = validIds.mapNotNull(::typeFor).toSet()
            _activeInstances.value = validIds
            _activeRpc.value = validTypes
            validIds to validTypes
        }
        Prefs.setActiveRpcInstanceIds(filtered)
        persistActiveRpcTypes(resolvedTypes)
        AppUtils.invalidateRunningServicesCache()
    }

    private fun suppressServiceDetection(durationMs: Long = SERVICE_GRACE_PERIOD_MS) = synchronized(stateLock) {
        val candidateDeadline = System.currentTimeMillis() + durationMs
        if (candidateDeadline > ignoreServiceDetectionUntilMs) {
            ignoreServiceDetectionUntilMs = candidateDeadline
        }
    }

    private fun isServiceDetectionSuppressed(): Boolean = synchronized(stateLock) {
        System.currentTimeMillis() < ignoreServiceDetectionUntilMs
    }

    /**
     * Marks [instanceId] as transitioning and schedules an automatic unlock after [TRANSITION_LOCK_MS].
     * Uses a monotonic token so an earlier toggle's timer never clears a newer toggle's lock.
     */
    private fun markSwitching(instanceId: String) {
        val token = transitionSeq.incrementAndGet()
        synchronized(stateLock) {
            switchingTokens[instanceId] = token
            switchingJobs.remove(instanceId)?.cancel()
            _switchingInstances.update { it + instanceId }
            switchingJobs[instanceId] = scope.launch {
                delay(TRANSITION_LOCK_MS)
                synchronized(stateLock) {
                    if (switchingTokens[instanceId] == token) {
                        switchingTokens.remove(instanceId)
                        switchingJobs.remove(instanceId)
                        _switchingInstances.update { it - instanceId }
                    }
                }
            }
        }
    }

    /**
     * Restarts any active RPC instances whose backing services are not currently running.
     */
    fun refreshFromServices() {
        if (isServiceDetectionSuppressed()) return

        // A deliberate "stop all RPC" must survive service reconciliation. Without this,
        // console_rpc (a sibling on CustomRpcService) is seen as enabled and restarted here,
        // bypassing the restoreActiveRpc guard and resurrecting the ghost Custom RPC notification.
        if (Prefs[Prefs.RPC_MANUAL_STOP_SUPPRESSED, false]) {
            Log.d(LogTags.RPC_MANAGER, "refreshFromServices skipped: user explicitly stopped all RPC")
            return
        }

        AppUtils.invalidateRunningServicesCache()
        val running = runningRpcTypes()
        val snapshotIds = synchronized(stateLock) { _activeInstances.value.toList() }
        val toStart = snapshotIds.filter { id ->
            val type = typeFor(id)
            type != null && type != RpcType.None && type.isAvailableInFlavor() && type !in running &&
                // Don't restart built-in slots whose persisted last-run config was cleared —
                // that is the signal the user turned them off.
                when (id) {
                    INSTANCE_ID_CONSOLE -> Prefs[Prefs.LAST_RUN_CONSOLE_RPC, ""].isNotBlank()
                    RPC_INSTANCE_CUSTOM -> Prefs[Prefs.LAST_RUN_CUSTOM_RPC, ""].isNotBlank()
                    else -> true
                }
        }
        for (id in toStart) {
            Log.d(LogTags.RPC_MANAGER, "RPC instance $id is enabled but not running; restarting")
            startInstanceService(id)
        }
    }

    /**
     * Restores eligible persisted RPC instances after a cold start or process recreation.
     *
     * When [forceRestart] is `true`, active RPC instances are started even if their
     * backing service class is currently detected as running. This is used after
     * switching to the local IPC transport so each service's cached RPC reference
     * re-binds to the new local Discord WebSocket session.
     */
    fun restoreActiveRpc(forceRestart: Boolean = false) {
        // Cold-start restoration must honor the user's explicit "stop all RPC" decision.
        // Otherwise App.onCreate()'s delayed restore re-launches a service the user turned
        // off, showing a ghost "Custom RPC / Kizzy Enhanced" notification. forceRestart is
        // used only for deliberate login/transport rebinds, which should still proceed.
        if (!forceRestart && Prefs[Prefs.RPC_MANUAL_STOP_SUPPRESSED, false]) {
            Log.d(LogTags.RPC_MANAGER, "Cold-start RPC restore skipped: user explicitly stopped all RPC")
            return
        }

        val types = restorableRpcTypes()
        val hasOAuthToken = Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""].isNotBlank()
        val validTypes = if (!hasOAuthToken) types - RpcType.DiscordOAuth2Rpc else types
        if (validTypes != types) {
            persistActiveRpcTypes(validTypes)
        }

        val currentIds = synchronized(stateLock) { _activeInstances.value }
        val mergedIds = sanitizeActiveInstanceIds(
            currentIds + validTypes.map(::instanceIdFor).filter { it.isNotEmpty() },
        )
        applyActive(mergedIds)

        val running = runningRpcTypes()
        val idsToRestore = synchronized(stateLock) { _activeInstances.value.toList() }
        for (id in idsToRestore) {
            val type = typeFor(id) ?: continue
            if (!forceRestart && type in running) continue
            Log.d(LogTags.RPC_MANAGER, "Restoring RPC instance $id after cold start" + (if (forceRestart) " (forceRestart)" else ""))
            startInstanceService(id, rpcType = type)
        }
    }

    /**
     * Captures the active RPC instance IDs before a logout wipes them.
     *
     * [stopAllRpcServices] clears both the in-memory and persisted active set, so the
     * post-login restore otherwise has nothing to resume. Keeping this snapshot lets
     * the next login restore the same Media/Manual/Custom/App Detection RPCs.
     */
    fun preserveActiveRpcForNextLogin() {
        val snapshot = synchronized(stateLock) { _activeInstances.value.toList() }
        Prefs[Prefs.RPC_RESTORE_AFTER_LOGIN] = snapshot.joinToString(",")
        Log.d(LogTags.RPC_MANAGER, "Preserved ${snapshot.size} RPC instance(s) for next login")
    }

    /**
     * Restores the RPC set captured by [preserveActiveRpcForNextLogin] after a successful
     * login and rebinds every backing service to the transport the user just logged in with.
     *
     * [UserViewModel.logout] already stops all RPC services, so no teardown is needed here.
     * We only drop sessions that belong to the previous connection method (OAuth2 vs Gateway
     * vs local Discord IPC) and re-deliver the start intent: every service resolves its
     * `KizzyRPC` again in `onStartCommand`, which opens a session on the new transport.
     * Re-delivering is also safe when a service is already running (it just rebinds).
     */
    fun restoreRpcAfterLogin() {
        val saved = Prefs[Prefs.RPC_RESTORE_AFTER_LOGIN, ""]
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .filter { typeFor(it) != null }
        val rawTarget = if (saved.isNotEmpty()) {
            saved.toSet()
        } else {
            synchronized(stateLock) { _activeInstances.value }
        }
        // Clear the snapshot so a later transport switch does not resurrect a stale set.
        // `Prefs.remove` is suspend, but the non-suspend string setter is enough here.
        Prefs[Prefs.RPC_RESTORE_AFTER_LOGIN] = ""

        val target = sanitizeActiveInstanceIds(rawTarget)
        if (target.isEmpty()) {
            Log.d(LogTags.RPC_MANAGER, "No RPC instances to restore after login")
            return
        }
        relaunchRpcInstances(target, reason = "login")
    }

    /**
     * Rebinds every active RPC service/session after the Discord transport changes
     * (OAuth2 <-> Gateway <-> local Discord IPC) without a logout, e.g. from RPC settings.
     * Sessions from the previous transport are dropped first so no service keeps writing
     * presence to a closed or wrong socket.
     */
    fun rebuildActiveRpcSessions() {
        val target = sanitizeActiveInstanceIds(synchronized(stateLock) { _activeInstances.value })
        if (target.isEmpty()) return
        relaunchRpcInstances(target, reason = "transport change")
    }

    private fun relaunchRpcInstances(target: Set<String>, reason: String) {
        suppressServiceDetection(SERVICE_GRACE_PERIOD_MS + TRANSITION_LOCK_MS)

        // A KizzyRPC whose socket was closed during logout/transport switch can never
        // reconnect, so clear sessions from the previous connection method before the
        // services resolve theirs again.
        // Force remote session reset on transport change so OAuth2 <-> Gateway switches rebuild with active tokens.
        multiRpc.dropSessionsForStaleTransport(forceRemoteReset = reason == "transport change")

        applyActive(target)
        target.forEach { id -> startInstanceService(id, rpcType = typeFor(id)) }
        Log.d(LogTags.RPC_MANAGER, "Relaunched ${target.size} RPC instance(s) after $reason")
    }

    /**
     * Activates, adds, or stops a set of [rpcTypes].
     *
     * - When [add] is `true`, starts [rpcTypes] while preserving every other active RPC.
     *   All RPC types are independent, so starting one never stops another.
     * - When [add] is `false`, stops ONLY [rpcTypes] (or all RPCs if [rpcTypes] is empty / [RpcType.None])
     *   without wiping unrelated active RPCs.
     */
    fun switchTo(
        rpcTypes: Set<RpcType>,
        add: Boolean = true,
        rpcConfigString: String? = null,
        isConsoleRpc: Boolean = false,
    ) {
        val (previousTypes, previousIds) = synchronized(stateLock) {
            _activeRpc.value to _activeInstances.value
        }
        Log.d(LogTags.RPC_MANAGER, "Switching RPC: $previousTypes -> $rpcTypes (add=$add)")

        val normalizedInput = (rpcTypes - RpcType.None)
            .filter { it.isAvailableInFlavor() }
            .toSet()

        // When add=false: stop only the requested types, or stop everything if None/empty was passed.
        if (!add) {
            if (normalizedInput.isEmpty()) {
                stopAllRpcServices()
            } else {
                stopRpcTypes(normalizedInput)
            }
            return
        }

        suppressServiceDetection()

        // No mutual exclusivity: every RPC type runs in its own isolated session so any
        // number of RPCs can stay active in parallel. (conflictingTypesFor is always empty.)
        val conflictsToStop = normalizedInput
            .flatMap(::conflictingTypesFor)
            .toSet() - normalizedInput
        if (conflictsToStop.isNotEmpty()) {
            stopRpcTypes(conflictsToStop)
        }

        val baseIdsAfterConflicts = synchronized(stateLock) { _activeInstances.value }
            .filterNot { id -> typeFor(id) in conflictsToStop }
            .toSet()

        if (RpcType.CustomRpc in normalizedInput) {
            Prefs[Prefs.LAST_RUN_CUSTOM_RPC] = rpcConfigString ?: Prefs[Prefs.LAST_RUN_CUSTOM_RPC, ""]
        }
        if (RpcType.ConsoleRpc in normalizedInput) {
            Prefs[Prefs.LAST_RUN_CONSOLE_RPC] = rpcConfigString ?: Prefs[Prefs.LAST_RUN_CONSOLE_RPC, ""]
        }
        if (RpcType.DiscordOAuth2Rpc in normalizedInput) {
            Prefs[Prefs.RPC_CONNECTION_METHOD] = Prefs.RPC_CONNECTION_METHOD_OAUTH2
            multiRpc.dropSessionsForStaleTransport(forceRemoteReset = true)
        }

        val idsToStart = normalizedInput
            .map(::instanceIdFor)
            .filter { it.isNotEmpty() }
            .toSet()

        applyActive(baseIdsAfterConflicts + idsToStart)

        for (rpcType in normalizedInput) {
            startRpcService(rpcType, rpcConfigString, isConsoleRpc)
        }
        if (normalizedInput.isEmpty() && previousIds.isEmpty()) {
            Log.d(LogTags.RPC_MANAGER, "No RPCs active")
        }
    }

    /**
     * Convenience overload for switching or adding a single [rpcType].
     */
    fun switchTo(
        rpcType: RpcType,
        add: Boolean = true,
        rpcConfigString: String? = null,
        isConsoleRpc: Boolean = false,
    ) {
        switchTo(setOf(rpcType), add, rpcConfigString, isConsoleRpc)
    }

    /**
     * Activates or updates a specific [instanceId] for [rpcType] while enforcing
     * flavor availability. Every RPC type is independent, so activating this instance
     * never stops any other RPC type or instance.
     */
    fun switchToInstance(
        instanceId: String,
        rpcType: RpcType,
        oauthIndex: Int = -1,
        config: String? = null,
    ) {
        if (instanceId.isBlank() || rpcType == RpcType.None) return
        if (!rpcType.isAvailableInFlavor()) {
            Log.d(LogTags.RPC_MANAGER, "Ignoring $rpcType: unavailable in this flavor")
            return
        }
        // A fresh user-initiated start means presence should be recoverable again.
        Prefs[Prefs.RPC_MANUAL_STOP_SUPPRESSED] = false
        WorkManagerHelper.cancelRpcRecovery(appContext)
        suppressServiceDetection()
        markSwitching(instanceId)

        // No mutual exclusion: all RPC types/instances run in parallel. This is always empty.
        val conflicts = conflictingTypesFor(rpcType)
        if (conflicts.isNotEmpty()) {
            stopRpcTypes(conflicts)
        }

        val baseIds = synchronized(stateLock) { _activeInstances.value }
            .filterNot { id -> typeFor(id) in conflicts }
            .toSet()
        applyActive(baseIds + instanceId)

        if (rpcType == RpcType.CustomRpc || rpcType == RpcType.AppDetectionRpc) {
            val existingInstances = Prefs.getHomeRpcInstances()
            if (existingInstances.none { it.id == instanceId }) {
                Prefs.addHomeRpcInstance(
                    RpcInstance(
                        id = instanceId,
                        type = rpcType.typeInstanceString(),
                        label = instanceId,
                        oauthIndex = oauthIndex,
                    ),
                )
            }
        }

        val effectiveConfig = if (rpcType == RpcType.CustomRpc) {
            Prefs.getCustomRpcConfig(instanceId.takeIf { it != RPC_INSTANCE_CUSTOM })
                .ifBlank { config.orEmpty() }
        } else {
            config
        }
        if (rpcType == RpcType.CustomRpc) {
            Prefs[Prefs.customRpcConfigKey(instanceId.takeIf { it != RPC_INSTANCE_CUSTOM })] =
                effectiveConfig.orEmpty()
        }

        startInstanceService(
            instanceId = instanceId,
            rpcType = rpcType,
            config = effectiveConfig,
            oauthIndex = oauthIndex,
        )
    }

    /**
     * Stops all active instances belonging to [rpcType] and stops its backing service cleanly.
     */
    fun stopAllInstancesOfType(rpcType: RpcType) {
        if (rpcType == RpcType.None) return
        stopRpcTypes(setOf(rpcType))
    }

    /**
     * Removes a single [instanceId], stopping the backing service only when no other
     * active instance shares that same [rpcType].
     */
    fun stopInstance(instanceId: String, rpcType: RpcType) {
        if (instanceId.isBlank()) return
        suppressServiceDetection()
        markSwitching(instanceId)

        val remaining = synchronized(stateLock) { _activeInstances.value - instanceId }
        applyActive(remaining)
        removePresenceConfig(instanceId)

        // Clear the built-in slot's persisted config so stale LAST_RUN_* prefs cannot
        // re-arm refreshFromServices()/restoreActiveRpc() for this stopped instance.
        when (instanceId) {
            INSTANCE_ID_CONSOLE -> Prefs[Prefs.LAST_RUN_CONSOLE_RPC] = ""
            RPC_INSTANCE_CUSTOM -> Prefs[Prefs.LAST_RUN_CUSTOM_RPC] = ""
        }

        // When the last active instance is removed, mark this as a deliberate stop so
        // async service teardown cannot schedule a recovery worker that resurrects it.
        if (remaining.isEmpty()) {
            Prefs[Prefs.RPC_MANUAL_STOP_SUPPRESSED] = true
            WorkManagerHelper.cancelRpcRecovery(appContext)
        }

        val serviceClass = serviceClassFor(rpcType) ?: return
        val hasSiblingOnSameService = remaining.any { id ->
            val otherType = typeFor(id)
            otherType != null && serviceClassFor(otherType) == serviceClass
        }

        if (hasSiblingOnSameService) {
            // Keep the shared foreground service alive for sibling instances and only remove this slot.
            val removeIntent = Intent(appContext, serviceClass).apply {
                action = Constants.ACTION_REMOVE_INSTANCE
                putExtra(Constants.EXTRA_INSTANCE_ID, instanceId)
            }
            try {
                appContext.startService(removeIntent)
            } catch (e: Exception) {
                Log.w(LogTags.RPC_MANAGER, "Failed to dispatch remove-instance intent for $instanceId", e)
            }
        } else {
            stopServiceGracefully(serviceClass)
        }
    }

    private fun startInstanceService(
        instanceId: String,
        rpcType: RpcType? = null,
        config: String? = null,
        oauthIndex: Int = -1,
    ) {
        val resolvedType = rpcType ?: typeFor(instanceId) ?: return
        if (!resolvedType.isAvailableInFlavor()) return
        // Any deliberate service start (user toggle, cold-start restore, login restore,
        // transport switch) clears the manual-stop guard so recovery works going forward.
        Prefs[Prefs.RPC_MANUAL_STOP_SUPPRESSED] = false
        val instance = Prefs.getHomeRpcInstances().firstOrNull { it.id == instanceId }

        val intent = when (resolvedType) {
            RpcType.MediaRpc -> Intent(appContext, MediaRpcService::class.java)
            RpcType.CustomRpc, RpcType.ConsoleRpc -> Intent(appContext, CustomRpcService::class.java).apply {
                val rpcData = if (instanceId == RPC_INSTANCE_CUSTOM) {
                    Prefs.getCustomRpcConfig(null).ifBlank {
                        config
                            ?: instance?.config?.takeIf { it.isNotBlank() }
                            ?: Prefs[Prefs.LAST_RUN_CUSTOM_RPC, ""]
                    }
                } else {
                    Prefs.getCustomRpcConfig(instanceId).ifBlank {
                        config ?: instance?.config?.takeIf { it.isNotBlank() } ?: ""
                    }
                }
                putExtra("RPC", rpcData)
                putExtra(CustomRpcService.EXTRA_CONSOLE_RPC, resolvedType == RpcType.ConsoleRpc)
            }
            RpcType.ManualRpc -> Intent(appContext, ManualRpcService::class.java)
            RpcType.AppDetectionRpc -> Intent(appContext, AppDetectionRpcService::class.java)
            RpcType.DiscordOAuth2Rpc -> Intent(appContext, DiscordOAuth2RpcService::class.java)
            RpcType.None -> return
        }

        val resolvedOauthIndex = oauthIndex.takeIf { it > 0 }
            ?: instance?.oauthIndex?.takeIf { it > 0 }
            ?: defaultOauthIndex()

        intent.action = Constants.ACTION_ADD_INSTANCE
        intent.putExtra(Constants.EXTRA_INSTANCE_ID, instanceId)
        intent.putExtra(Constants.EXTRA_OAUTH_INDEX, resolvedOauthIndex)
        intent.putExtra(Constants.EXTRA_NOTIFICATION_ID, abs(instanceId.hashCode()).coerceAtLeast(1))
        launchServiceIntent(intent)
    }

    private fun defaultOauthIndex(): Int =
        Prefs.getConfiguredOAuthApps().firstOrNull()?.index ?: 1

    private fun serviceClassFor(type: RpcType): Class<*>? = when (type) {
        RpcType.MediaRpc -> MediaRpcService::class.java
        RpcType.CustomRpc, RpcType.ConsoleRpc -> CustomRpcService::class.java
        RpcType.ManualRpc -> ManualRpcService::class.java
        RpcType.AppDetectionRpc -> AppDetectionRpcService::class.java
        RpcType.DiscordOAuth2Rpc -> DiscordOAuth2RpcService::class.java
        RpcType.None -> null
    }

    private fun startRpcService(
        rpcType: RpcType,
        rpcConfigString: String?,
        isConsoleRpc: Boolean,
    ) {
        if (!rpcType.isAvailableInFlavor()) {
            Log.d(LogTags.RPC_MANAGER, "Not starting $rpcType: unavailable in this flavor")
            return
        }
        val intent = when (rpcType) {
            RpcType.MediaRpc -> {
                Log.d(LogTags.RPC_MANAGER, "Starting MediaRpcService")
                Intent(appContext, MediaRpcService::class.java)
            }
            RpcType.CustomRpc -> {
                Log.d(LogTags.RPC_MANAGER, "Starting CustomRpcService (custom mode)")
                Intent(appContext, CustomRpcService::class.java).apply {
                    putExtra("RPC", rpcConfigString ?: Prefs[Prefs.LAST_RUN_CUSTOM_RPC, ""])
                    putExtra(CustomRpcService.EXTRA_CONSOLE_RPC, isConsoleRpc)
                }
            }
            RpcType.ConsoleRpc -> {
                Log.d(LogTags.RPC_MANAGER, "Starting CustomRpcService (console mode)")
                Intent(appContext, CustomRpcService::class.java).apply {
                    putExtra("RPC", rpcConfigString ?: Prefs[Prefs.LAST_RUN_CONSOLE_RPC, ""])
                    putExtra(CustomRpcService.EXTRA_CONSOLE_RPC, true)
                }
            }
            RpcType.ManualRpc -> {
                Log.d(LogTags.RPC_MANAGER, "Starting ManualRpc")
                Intent(appContext, ManualRpcService::class.java)
            }
            RpcType.AppDetectionRpc -> {
                Log.d(LogTags.RPC_MANAGER, "Starting AppDetectionService")
                Intent(appContext, AppDetectionRpcService::class.java)
            }
            RpcType.DiscordOAuth2Rpc -> {
                Log.d(LogTags.RPC_MANAGER, "Starting DiscordOAuth2RpcService")
                Intent(appContext, DiscordOAuth2RpcService::class.java)
            }
            RpcType.None -> return
        }
        launchServiceIntent(intent)
    }

    private fun launchServiceIntent(intent: Intent) {
        val componentName = intent.component?.className
        val alreadyRunning = componentName != null && AppUtils.isServiceClassRunning(componentName)
        try {
            if (alreadyRunning) {
                appContext.startService(intent)
            } else {
                appContext.startForegroundService(intent)
            }
        } catch (e: Exception) {
            // Do not attempt an unpromoted startService fallback when Android blocks FGS creation.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                Log.w(
                    LogTags.RPC_MANAGER,
                    "Foreground service start not allowed for ${componentName ?: intent.action}",
                    e,
                )
                return
            }
            Log.e(LogTags.RPC_MANAGER, "Failed to start ${componentName ?: intent.action}", e)
            try {
                appContext.startService(intent)
            } catch (fallbackException: Exception) {
                Log.e(
                    LogTags.RPC_MANAGER,
                    "Fallback startService also failed for ${componentName ?: intent.action}",
                    fallbackException,
                )
            }
        }
    }

    /**
     * Stops all instances and backing services matching [rpcTypes] while leaving
     * unrelated active RPC types untouched.
     */
    private val stoppingRpcTypes = java.util.concurrent.atomic.AtomicBoolean(false)
    private var lastStopRpcTypesAtMs = 0L
    private var lastStoppedTypes: Set<RpcType> = emptySet()

    fun stopRpcTypes(rpcTypes: Set<RpcType>) {
        val typesToStop = rpcTypes - RpcType.None
        if (typesToStop.isEmpty()) return
        val now = System.currentTimeMillis()
        if (!stoppingRpcTypes.compareAndSet(false, true)) return
        try {
            if (typesToStop == lastStoppedTypes && now - lastStopRpcTypesAtMs < 250L) return
            lastStoppedTypes = typesToStop
            lastStopRpcTypesAtMs = now
        Log.d(LogTags.RPC_MANAGER, "Stopping RPC services: $typesToStop")
        suppressServiceDetection(SERVICE_GRACE_PERIOD_MS + TRANSITION_LOCK_MS)

        val effectiveStops = if (typesToStop.any { it == RpcType.CustomRpc || it == RpcType.ConsoleRpc }) {
            typesToStop + setOf(RpcType.CustomRpc, RpcType.ConsoleRpc)
        } else {
            typesToStop
        }

        val currentIds = synchronized(stateLock) { _activeInstances.value }
        val removedIds = currentIds.filter { id ->
            val resolvedType = typeFor(id)
            resolvedType in effectiveStops ||
                instanceIdFor(resolvedType ?: RpcType.None) in effectiveStops.map(::instanceIdFor)
        }.toSet()

        val remainingIds = currentIds - removedIds
        applyActive(remainingIds)

        // No instances left means the user deliberately turned everything off. Keep the
        // durable guard set so onDestroy/onTaskRemoved recovery cannot rebuild a ghost RPC.
        if (remainingIds.isEmpty()) {
            Prefs[Prefs.RPC_MANUAL_STOP_SUPPRESSED] = true
            WorkManagerHelper.cancelRpcRecovery(appContext)
        }

        removedIds.forEach(::removePresenceConfig)
        for (rpcType in effectiveStops) {
            removePresenceConfig(instanceIdFor(rpcType))
        }

        val hasRemainingCustomOrConsole = remainingIds.any { id ->
            val t = typeFor(id)
            t == RpcType.CustomRpc || t == RpcType.ConsoleRpc
        }
        if (typesToStop.any { it == RpcType.CustomRpc || it == RpcType.ConsoleRpc } && !hasRemainingCustomOrConsole) {
            Prefs[Prefs.LAST_RUN_CUSTOM_RPC] = ""
            Prefs[Prefs.LAST_RUN_CONSOLE_RPC] = ""
            Prefs[Prefs.ACTIVE_RPC_TYPE] = ""
        }

        val servicesToStop = effectiveStops
            .filter { stopType -> remainingIds.none { typeFor(it) == stopType } }
            .mapNotNull(::serviceClassFor)
            .distinct()

        for (serviceClass in servicesToStop) {
            val stillNeededByOtherType = remainingIds.any { id ->
                val remainingType = typeFor(id)
                remainingType != null && serviceClassFor(remainingType) == serviceClass
            }
            if (!stillNeededByOtherType) {
                stopServiceGracefully(serviceClass)
            }
        }
        } finally {
            stoppingRpcTypes.set(false)
        }
    }
    /**
     * Stops all RPC backing services cleanly.
     *
     * When [clearPersistedActive] is `true` (default), active RPC instance/selection
     * preferences are wiped so `restoreActiveRpc()` has nothing to restore on a full
     * reset. When `false` (used during logout→local-IPC login transition), services
     * stop and presence configs clear, but the user's active RPC selections are
     * preserved so they can be re-bound to the new transport session.
     */
    fun stopAllRpcServices(clearPersistedActive: Boolean = true) {
        Log.d(LogTags.RPC_MANAGER, "Stopping all RPC services (clearPersistedActive=$clearPersistedActive)")
        suppressServiceDetection(SERVICE_GRACE_PERIOD_MS + TRANSITION_LOCK_MS)

        // Explicit teardown: cancel any queued recovery and keep the durable guard set so
        // async onDestroy/onTaskRemoved callbacks cannot resurrect a stopped presence.
        WorkManagerHelper.cancelRpcRecovery(appContext)
        if (clearPersistedActive) {
            Prefs[Prefs.RPC_MANUAL_STOP_SUPPRESSED] = true
        }

        listOfNotNull(
            serviceClassFor(RpcType.MediaRpc),
            serviceClassFor(RpcType.CustomRpc),
            serviceClassFor(RpcType.ManualRpc),
            serviceClassFor(RpcType.AppDetectionRpc),
            serviceClassFor(RpcType.DiscordOAuth2Rpc),
        ).distinct().forEach(::stopServiceGracefully)

        clearAllPresenceConfigs()

        if (clearPersistedActive) {
            applyActive(emptySet())
        } else {
            // Keep persisted RPC selections so they can be restored under the new transport.
            // Clear only the in-memory snapshot of running instances; prefs are left intact.
            synchronized(stateLock) {
                _activeInstances.value = emptySet()
                _activeRpc.value = emptySet()
            }
            AppUtils.invalidateRunningServicesCache()
        }
    }

    /**
     * Stops a backing service cleanly without racing start and stop commands on the same tick.
     *
     * [MediaRpcService] and [AppDetectionRpcService] receive [Constants.ACTION_STOP_SERVICE] via
     * `startService` when running. Their handlers set `explicitStop=true` and cancel pending
     * recovery before tearing down, which prevents an async onDestroy/onTaskRemoved from
     * scheduling a WorkManager recovery that resurrects the just-stopped presence (the "ghost
     * RPC" bug). Their re-entry into stopAllInstancesOfType is safe: stopRpcTypes' AtomicBoolean
     * guard blocks recursion and the nested stopServiceGracefully uses plain stopService.
     *
     * Custom/Console/Manual/OAuth2 are stopped with plain `stopService` because their
     * ACTION_STOP_SERVICE handlers call back into RpcManager in a way that previously recursed
     * and hung the app; their explicit-stop bookkeeping is covered by the durable
     * `RPC_MANUAL_STOP_SUPPRESSED` pref plus their onDestroy/onTaskRemoved guards.
     */
    private fun stopServiceGracefully(serviceClass: Class<*>) {
        val sendsStopAction = serviceClass == MediaRpcService::class.java ||
            serviceClass == AppDetectionRpcService::class.java
        runCatching {
            val stopIntent = Intent(appContext, serviceClass).apply {
                if (sendsStopAction) {
                    action = Constants.ACTION_STOP_SERVICE
                }
            }
            if (sendsStopAction && AppUtils.isServiceClassRunning(serviceClass.name)) {
                appContext.startService(stopIntent)
            } else {
                appContext.stopService(stopIntent)
            }
        }.onFailure { error ->
            Log.w(LogTags.RPC_MANAGER, "Failed to stop ${serviceClass.simpleName}: ${error.message}")
        }
    }

    private fun runningRpcTypes(): Set<RpcType> = buildSet {
        if (AppUtils.mediaRpcRunning()) add(RpcType.MediaRpc)
        if (AppUtils.customRpcRunning()) add(RpcType.CustomRpc)
        if (AppUtils.consoleRpcRunning()) add(RpcType.ConsoleRpc)
        if (AppUtils.manualRpcRunning()) add(RpcType.ManualRpc)
        if (BuildConfig.ENABLE_APP_DETECTION && AppUtils.appDetectionRunning()) {
            add(RpcType.AppDetectionRpc)
        }
        if (AppUtils.isServiceClassRunning(DiscordOAuth2RpcService::class.java.name)) {
            add(RpcType.DiscordOAuth2Rpc)
        }
    }

    private fun persistedRpcTypes(): Set<RpcType> = activeRpcTypesFromPrefs()

    private fun activeRpcTypesFromPrefs(): Set<RpcType> {
        val raw = Prefs[Prefs.ACTIVE_RPC_TYPES, ""]
        val parsed = raw.split(',')
            .mapNotNull { token ->
                val trimmed = token.trim()
                if (trimmed.isEmpty()) null
                else runCatching { RpcType.valueOf(trimmed) }.getOrNull()
            }
            .filter { it.isAvailableInFlavor() }
            .toSet() - RpcType.None
        return parsed.ifEmpty { legacyRpcTypes() }
    }

    private fun legacyRpcTypes(): Set<RpcType> = buildSet {
        if (Prefs[Prefs.MEDIA_RPC_ENABLED, false]) add(RpcType.MediaRpc)
    }

    private fun restorableRpcTypes(): Set<RpcType> =
        activeRpcTypesFromPrefs().filterTo(LinkedHashSet()) { type ->
            when (type) {
                RpcType.CustomRpc -> Prefs[Prefs.LAST_RUN_CUSTOM_RPC, ""].isNotBlank()
                RpcType.ConsoleRpc -> Prefs[Prefs.LAST_RUN_CONSOLE_RPC, ""].isNotBlank()
                else -> true
            }
        }

    private fun persistActiveRpcTypes(types: Set<RpcType>) {
        val filtered = (types - RpcType.None).filter { it.isAvailableInFlavor() }.toSet()
        Prefs[Prefs.ACTIVE_RPC_TYPES] = filtered.joinToString(",") { it.name }
        Prefs[Prefs.ACTIVE_RPC_TYPE] = filtered.firstOrNull()?.name.orEmpty()
        Prefs[Prefs.MEDIA_RPC_ENABLED] = RpcType.MediaRpc in filtered
        AppUtils.invalidateRunningServicesCache()
    }

    /** Releases all RPC resources and stops all RPC services. */
    fun releaseAll() {
        stopAllRpcServices()
    }

    companion object {
        private const val SERVICE_GRACE_PERIOD_MS = 600L
        private const val TRANSITION_LOCK_MS = 800L

        private const val INSTANCE_ID_CONSOLE = "console_rpc"
        private const val INSTANCE_ID_APP_DETECTION = "app_detection_rpc"
        private const val INSTANCE_ID_OAUTH2 = "discord_oauth2_rpc"

        @Volatile
        private var instance: RpcManager? = null

        fun getInstance(context: Context): RpcManager {
            return instance ?: synchronized(this) {
                instance ?: run {
                    val appContext = context.applicationContext
                    // Always resolve the Hilt @Singleton so UI (getInstance) and services
                    // (@Inject) share ONE _activeInstances flow. Constructing a second
                    // RpcManager here desynced toggles from service teardown and caused
                    // RPC cards to disappear when App Detection was enabled.
                    val entryPoint = EntryPointAccessors.fromApplication(
                        appContext,
                        RpcManagerEntryPoint::class.java,
                    )
                    entryPoint.rpcManager().also { instance = it }
                }
            }
        }
    }
}

/** Hilt access point for the legacy [RpcManager.getInstance] fallback. */
@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface RpcManagerEntryPoint {
    fun multiRpcManager(): MultiRpcManager
    fun rpcManager(): RpcManager
}
