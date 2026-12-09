package com.himyjan.kizzy.feature_rpc_base

import android.content.Context
import android.content.Intent
import android.util.Log
import com.himyjan.kizzy.feature_rpc_base.BuildConfig
import com.himyjan.kizzy.domain.interfaces.LogTags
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

import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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
    public fun RpcType.typeInstanceString(): String = when (this) {
        RpcType.MediaRpc -> "media_rpc"
        RpcType.CustomRpc -> "custom_rpc"
        RpcType.ConsoleRpc -> "console_rpc"
        RpcType.ManualRpc -> "manual_rpc"
        RpcType.AppDetectionRpc -> "app_detection_rpc"
        RpcType.DiscordOAuth2Rpc -> "discord_oauth2_rpc"
        RpcType.None -> ""
    }

    private val stateLock = Any()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Tracks instance IDs currently undergoing a start/stop transition to prevent double-tap races. */
    private val _switchingInstances = MutableStateFlow(emptySet<String>())
    /** Emits instance IDs currently being toggled on or off. UI can disable toggles during transitions. */
    val switchingInstances: StateFlow<Set<String>> = _switchingInstances.asStateFlow()

    /**
     * Suppresses service-list reconciliation briefly after start/stop calls because
     * `stopService` / `startForegroundService` transitions asynchronously in system_server.
     */
    @Volatile
    private var ignoreServiceDetectionUntilMs: Long = 0L

    private val _activeRpc = MutableStateFlow<Set<RpcType>>(emptySet())
    val activeRpc: StateFlow<Set<RpcType>> = _activeRpc.asStateFlow()

    private val _activeInstances = MutableStateFlow(Prefs.getActiveRpcInstanceIds())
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
        val persistedIds = Prefs.getActiveRpcInstanceIds()
            .takeIf { it.isNotEmpty() }
            ?: persistedRpcTypes().map(::instanceIdFor).filter { it.isNotEmpty() }.toSet()
        applyActive(sanitizeActiveInstanceIds(persistedIds))
        refreshFromServices()

        // Reconcile once DataStore finishes priming on cold start.
        scope.launch {
            try {
                Prefs.awaitInitialized()
                val ids = Prefs.getActiveRpcInstanceIds()
                if (ids.isNotEmpty()) {
                    applyActive(sanitizeActiveInstanceIds(ids))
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
        RpcType.ConsoleRpc -> "console_rpc"
        RpcType.ManualRpc -> RPC_INSTANCE_MANUAL
        RpcType.AppDetectionRpc -> "app_detection_rpc"
        RpcType.DiscordOAuth2Rpc -> "discord_oauth2_rpc"
        RpcType.None -> ""
    }

    private fun typeFor(id: String): RpcType? = when (id) {
        RPC_INSTANCE_MEDIA -> RpcType.MediaRpc
        RPC_INSTANCE_CUSTOM -> RpcType.CustomRpc
        "console_rpc" -> RpcType.ConsoleRpc
        RPC_INSTANCE_MANUAL -> RpcType.ManualRpc
        "app_detection_rpc" -> RpcType.AppDetectionRpc
        "discord_oauth2_rpc" -> RpcType.DiscordOAuth2Rpc
        else -> when (Prefs.getHomeRpcInstances().firstOrNull { it.id == id }?.type) {
            "media_rpc" -> RpcType.MediaRpc
            "custom_rpc" -> RpcType.CustomRpc
            "manual_rpc" -> RpcType.ManualRpc
            "app_detection_rpc" -> RpcType.AppDetectionRpc
            else -> null
        }
    }

    private fun sanitizeActiveInstanceIds(ids: Set<String>): Set<String> {
        val knownIds = Prefs.getHomeRpcInstances().map { it.id }.toSet() + setOf(
            RPC_INSTANCE_MEDIA,
            RPC_INSTANCE_MANUAL,
            RPC_INSTANCE_CUSTOM,
            "app_detection_rpc",
            "discord_oauth2_rpc",
        )
        return ids.filter { id ->
            when (id) {
                "console_rpc" -> Prefs[Prefs.LAST_RUN_CONSOLE_RPC, ""].isNotBlank()
                RPC_INSTANCE_CUSTOM -> Prefs[Prefs.LAST_RUN_CUSTOM_RPC, ""].isNotBlank()
                else -> id in knownIds
            }
        }.toSet()
    }

    private fun applyActive(ids: Set<String>) = synchronized(stateLock) {
        val filtered = ids.filterTo(LinkedHashSet()) { it.isNotBlank() }
        _activeInstances.value = filtered
        _activeRpc.value = filtered.mapNotNull(::typeFor).toSet()
        Prefs.setActiveRpcInstanceIds(filtered)
        AppUtils.invalidateRunningServicesCache()
    }

    private fun suppressServiceDetection(durationMs: Long = SERVICE_GRACE_PERIOD_MS) {
        ignoreServiceDetectionUntilMs = System.currentTimeMillis() + durationMs
    }

    /**
     * Restarts any active RPC instances whose backing services are not currently running.
     */
    fun refreshFromServices() {
        if (System.currentTimeMillis() < ignoreServiceDetectionUntilMs) return

        AppUtils.invalidateRunningServicesCache()
        val running = runningRpcTypes()
        val toStart = _activeInstances.value.filter { id ->
            val type = typeFor(id)
            type != null && type != RpcType.None && type !in running
        }
        for (id in toStart) {
            Log.d(LogTags.RPC_MANAGER, "RPC instance $id is enabled but not running; restarting")
            startInstanceService(id)
        }
    }

    /**
     * Restores eligible persisted RPC instances after a cold start or process recreation.
     */
    fun restoreActiveRpc() {
        val types = restorableRpcTypes()
        val hasOAuthToken = Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""].isNotBlank()
        val validTypes = if (!hasOAuthToken) types - RpcType.DiscordOAuth2Rpc else types
        if (validTypes != types) {
            persistActiveRpcTypes(validTypes)
        }

        val mergedIds = _activeInstances.value + validTypes.map(::instanceIdFor).filter { it.isNotEmpty() }
        applyActive(mergedIds)

        val running = runningRpcTypes()
        for (id in _activeInstances.value) {
            val type = typeFor(id) ?: continue
            if (type in running) continue
            Log.d(LogTags.RPC_MANAGER, "Restoring RPC instance $id after cold start")
            startInstanceService(id, rpcType = type)
        }
    }

    /**
     * Activates or replaces the active set of [rpcTypes].
     */
    fun switchTo(
        rpcTypes: Set<RpcType>,
        add: Boolean = true,
        rpcConfigString: String? = null,
        isConsoleRpc: Boolean = false,
    ) {
        val previousTypes = _activeRpc.value
        val previousIds = _activeInstances.value
        Log.d(LogTags.RPC_MANAGER, "Switching RPC: $previousTypes -> $rpcTypes (add=$add)")

        val typesToStart = (rpcTypes - RpcType.None)
            .filter { it.isAvailableInFlavor() }
            .toSet()

        val typesToStop = if (add) emptySet() else typesToStart

        // Stop specified types when add=false
        if (typesToStop.isNotEmpty()) {
            stopRpcTypes(typesToStop)
        } else {
            suppressServiceDetection()
        }

        val typesToStartEffective = if (add) typesToStart else emptySet()

        // CustomRpc and ConsoleRpc share CustomRpcService and are mutually exclusive.
        val baseTypes = if (add) {
            when {
                RpcType.ConsoleRpc in typesToStartEffective -> previousTypes - RpcType.CustomRpc
                RpcType.CustomRpc in typesToStartEffective -> previousTypes - RpcType.ConsoleRpc
                else -> previousTypes
            }
        } else {
            emptySet()
        }

        // Media RPC and App Detection RPC are mutually exclusive: Media RPC requires
        // Usage Access (disabled in play flavor) while App Detection reads foreground apps
        // via UsageStatsManager. Only one may run at a time.
        val mediaAndAppDetectionTypes = setOf(RpcType.MediaRpc, RpcType.AppDetectionRpc)
        val baseTypes2 = if (add) {
            when {
                RpcType.MediaRpc in typesToStartEffective -> baseTypes - RpcType.AppDetectionRpc
                RpcType.AppDetectionRpc in typesToStartEffective -> baseTypes - RpcType.MediaRpc
                else -> baseTypes
            }
        } else {
            emptySet()
        }
        val finalTypes = baseTypes2 + typesToStartEffective

        if (RpcType.CustomRpc in typesToStartEffective) {
            Prefs[Prefs.LAST_RUN_CUSTOM_RPC] = rpcConfigString ?: Prefs[Prefs.LAST_RUN_CUSTOM_RPC, ""]
        }
        if (RpcType.ConsoleRpc in typesToStartEffective) {
            Prefs[Prefs.LAST_RUN_CONSOLE_RPC] = rpcConfigString ?: Prefs[Prefs.LAST_RUN_CONSOLE_RPC, ""]
        }
        if (RpcType.DiscordOAuth2Rpc in typesToStartEffective) {
            Prefs[Prefs.RPC_CONNECTION_METHOD] = Prefs.RPC_CONNECTION_METHOD_OAUTH2
        }

        persistActiveRpcTypes(finalTypes)

        val excludedId = when {
            RpcType.ConsoleRpc in typesToStartEffective -> RPC_INSTANCE_CUSTOM
            RpcType.CustomRpc in typesToStartEffective -> "console_rpc"
            else -> null
        }
        val baseIds = if (add) previousIds - excludedId.orEmpty() else emptySet()
        val idsToStart = typesToStartEffective.map(::instanceIdFor).filter { it.isNotEmpty() }.toSet()
        applyActive(baseIds + idsToStart)

        for (rpcType in typesToStartEffective) {
            startRpcService(rpcType, rpcConfigString, isConsoleRpc)
        }
        if (typesToStartEffective.isEmpty() && typesToStop.isEmpty()) {
            Log.d(LogTags.RPC_MANAGER, "All RPCs stopped")
        } else if (typesToStop.isNotEmpty()) {
            Log.d(LogTags.RPC_MANAGER, "Stopped RPC types: $typesToStop")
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
     * Activates or updates a specific [instanceId] for [rpcType].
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
        suppressServiceDetection()

        // Mark instance as switching to prevent double-tap races.
        _switchingInstances.update { current -> current + instanceId }

        val updatedIds = _activeInstances.value + instanceId
        applyActive(updatedIds)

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

        persistActiveRpcTypes(updatedIds.mapNotNull(::typeFor).toSet())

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

        // Clear switching flag after a grace period so UI reflects final state.
        scope.launch {
            kotlinx.coroutines.delay(800L)
            _switchingInstances.update { current -> current - instanceId }
        }
    }

    /**
     * Stops all active instances belonging to [rpcType] and stops its service.
     */
    fun stopAllInstancesOfType(rpcType: RpcType) {
        if (rpcType == RpcType.None) return
        suppressServiceDetection()
        val matchingIds = _activeInstances.value.filter { typeFor(it) == rpcType }.toSet()
        val remaining = _activeInstances.value - matchingIds
        applyActive(remaining)
        persistActiveRpcTypes(remaining.mapNotNull(::typeFor).toSet())
        matchingIds.forEach(::removePresenceConfig)
        serviceClassFor(rpcType)?.let { serviceClass ->
            try {
                context.stopService(Intent(context, serviceClass))
            } catch (_: Exception) {
                // Ignore stop failures for instances of this type
            }
        }
    }

    /**
     * Removes a single [instanceId], stopping the backing service only when no other
     * active instance shares that same [rpcType].
     */
    fun stopInstance(instanceId: String, rpcType: RpcType) {
        if (instanceId.isBlank()) return
        suppressServiceDetection()

        // Mark instance as switching to prevent double-tap races.
        _switchingInstances.update { current -> current + instanceId }

        val remaining = _activeInstances.value - instanceId
        applyActive(remaining)
        persistActiveRpcTypes(remaining.mapNotNull(::typeFor).toSet())
        removePresenceConfig(instanceId)

        val serviceClass = serviceClassFor(rpcType) ?: return
        val removeIntent = Intent(context, serviceClass).apply {
            action = Constants.ACTION_REMOVE_INSTANCE
            putExtra(Constants.EXTRA_INSTANCE_ID, instanceId)
        }
        try {
            context.startService(removeIntent)
        } catch (e: Exception) {
            Log.w(LogTags.RPC_MANAGER, "Failed to dispatch remove-instance intent for $instanceId", e)
        }

        if (remaining.none { typeFor(it) == rpcType }) {
            try {
                context.stopService(Intent(context, serviceClass))
            } catch (_: Exception) {
                // Ignore stop failures for instances of this type
            }
        }

        // Clear switching flag after a grace period so UI reflects final state.
        scope.launch {
            kotlinx.coroutines.delay(800L)
            _switchingInstances.update { current -> current - instanceId }
        }
    }

    private fun startInstanceService(
        instanceId: String,
        rpcType: RpcType? = null,
        config: String? = null,
        oauthIndex: Int = -1,
    ) {
        val resolvedType = rpcType ?: typeFor(instanceId) ?: return
        val instance = Prefs.getHomeRpcInstances().firstOrNull { it.id == instanceId }

        val intent = when (resolvedType) {
            RpcType.MediaRpc -> Intent(context, MediaRpcService::class.java)
            RpcType.CustomRpc, RpcType.ConsoleRpc -> Intent(context, CustomRpcService::class.java).apply {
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
            RpcType.ManualRpc -> Intent(context, ManualRpcService::class.java)
            RpcType.AppDetectionRpc -> Intent(context, AppDetectionRpcService::class.java)
            RpcType.DiscordOAuth2Rpc -> Intent(context, DiscordOAuth2RpcService::class.java)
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
                Intent(context, MediaRpcService::class.java)
            }
            RpcType.CustomRpc -> {
                Log.d(LogTags.RPC_MANAGER, "Starting CustomRpcService (custom mode)")
                Intent(context, CustomRpcService::class.java).apply {
                    putExtra("RPC", rpcConfigString ?: Prefs[Prefs.LAST_RUN_CUSTOM_RPC, ""])
                    putExtra(CustomRpcService.EXTRA_CONSOLE_RPC, false)
                }
            }
            RpcType.ConsoleRpc -> {
                Log.d(LogTags.RPC_MANAGER, "Starting CustomRpcService (console mode)")
                Intent(context, CustomRpcService::class.java).apply {
                    putExtra("RPC", rpcConfigString ?: Prefs[Prefs.LAST_RUN_CONSOLE_RPC, ""])
                    putExtra(CustomRpcService.EXTRA_CONSOLE_RPC, true)
                }
            }
            RpcType.ManualRpc -> {
                Log.d(LogTags.RPC_MANAGER, "Starting ManualRpc")
                Intent(context, ManualRpcService::class.java)
            }
            RpcType.AppDetectionRpc -> {
                Log.d(LogTags.RPC_MANAGER, "Starting AppDetectionService")
                Intent(context, AppDetectionRpcService::class.java)
            }
            RpcType.DiscordOAuth2Rpc -> {
                Log.d(LogTags.RPC_MANAGER, "Starting DiscordOAuth2RpcService")
                Intent(context, DiscordOAuth2RpcService::class.java)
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
                context.startService(intent)
            } else {
                context.startForegroundService(intent)
            }
        } catch (e: Exception) {
            Log.e(LogTags.RPC_MANAGER, "Failed to start ${componentName ?: intent.action}", e)
            try {
                context.startService(intent)
            } catch (fallbackException: Exception) {
                Log.e(LogTags.RPC_MANAGER, "Fallback startService also failed for ${componentName ?: intent.action}", fallbackException)
            }
        }
    }

    /**
     * Stops all instances and services matching [rpcTypes].
     */
    fun stopRpcTypes(rpcTypes: Set<RpcType>) {
        val typesToStop = rpcTypes - RpcType.None
        if (typesToStop.isEmpty()) return
        Log.d(LogTags.RPC_MANAGER, "Stopping RPC services: $typesToStop")
        suppressServiceDetection()

        val effectiveStops = if (typesToStop.any { it == RpcType.CustomRpc || it == RpcType.ConsoleRpc }) {
            typesToStop + setOf(RpcType.CustomRpc, RpcType.ConsoleRpc)
        } else {
            typesToStop
        }

        val remainingIds = _activeInstances.value.filterNot { id ->
            val resolvedType = typeFor(id)
            resolvedType in effectiveStops || instanceIdFor(resolvedType ?: RpcType.None) in effectiveStops.map(::instanceIdFor)
        }.toSet()

        persistActiveRpcTypes(remainingIds.mapNotNull(::typeFor).toSet())
        applyActive(remainingIds)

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

        for (rpcType in effectiveStops) {
            if (remainingIds.any { typeFor(it) == rpcType }) continue
            val serviceClass = serviceClassFor(rpcType) ?: continue
            try {
                // Pass ACTION_STOP_SERVICE so MediaRpcService.onStartCommand handles
                // it and calls stopForeground + stopSelf. Without the action,
                // MediaRpcService ignores stopService() and keeps running.
                val stopIntent = Intent(context, serviceClass).apply {
                    if (rpcType == RpcType.MediaRpc) {
                        action = com.himyjan.kizzy.feature_rpc_base.Constants.ACTION_STOP_SERVICE
                    }
                }
                context.stopService(stopIntent)
            } catch (_: Exception) {
                // Ignore stop failures for instances of this type
            }
        }
    }

    /**
     * Stops every RPC service and clears active/persisted RPC state.
     */
    fun stopAllRpcServices() {
        Log.d(LogTags.RPC_MANAGER, "Stopping all RPC services")
        suppressServiceDetection()

        listOfNotNull(
            serviceClassFor(RpcType.MediaRpc),
            serviceClassFor(RpcType.CustomRpc),
            serviceClassFor(RpcType.ManualRpc),
            serviceClassFor(RpcType.AppDetectionRpc),
            serviceClassFor(RpcType.DiscordOAuth2Rpc),
        ).distinct().forEach { serviceClass ->
            runCatching {
                val stopIntent = Intent(context, serviceClass).apply {
                    if (serviceClass == MediaRpcService::class.java) {
                        action = com.himyjan.kizzy.feature_rpc_base.Constants.ACTION_STOP_SERVICE
                    }
                }
                context.stopService(stopIntent)
            }.onFailure { error ->
                // Optional: log error if needed
            }
        }

        clearAllPresenceConfigs()
        persistActiveRpcTypes(emptySet())
        applyActive(emptySet())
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
        val filtered = types - RpcType.None
        Prefs[Prefs.ACTIVE_RPC_TYPES] = filtered.joinToString(",") { it.name }
        Prefs[Prefs.ACTIVE_RPC_TYPE] = filtered.firstOrNull()?.name.orEmpty()
        Prefs[Prefs.MEDIA_RPC_ENABLED] = RpcType.MediaRpc in filtered
        AppUtils.invalidateRunningServicesCache()
    }

    companion object {
        private const val SERVICE_GRACE_PERIOD_MS = 600L

        @Volatile
        private var instance: RpcManager? = null

        fun getInstance(context: Context): RpcManager {
            return instance ?: synchronized(this) {
                instance ?: RpcManager(context.applicationContext).also { instance = it }
            }
        }
    }
}