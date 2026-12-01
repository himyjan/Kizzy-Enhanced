package com.my.kizzy.feature_rpc_base

import com.my.kizzy.domain.interfaces.LogTags
import android.content.Context
import android.content.Intent
import android.util.Log
import com.my.kizzy.domain.model.rpc.RpcConfig
import com.my.kizzy.feature_rpc_base.services.AppDetectionService
import com.my.kizzy.feature_rpc_base.services.CustomRpcService
import com.my.kizzy.feature_rpc_base.services.DiscordOAuth2RpcService
import com.my.kizzy.feature_rpc_base.services.ManualRpc
import com.my.kizzy.feature_rpc_base.services.MediaRpcService
import com.my.kizzy.preference.Prefs
import com.my.kizzy.preference.RpcInstance
import com.my.kizzy.preference.RPC_INSTANCE_CUSTOM
import com.my.kizzy.preference.RPC_INSTANCE_MANUAL
import com.my.kizzy.preference.RPC_INSTANCE_MEDIA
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
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Centralized RPC state coordinator for independent built-in and clone RPC instances.
 *
 * Tracks active instance IDs, RPC types, and per-instance presence configurations while
 * coordinating Android foreground/background service lifecycles[cite: 17].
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

    /** Returns the canonical lowercase string identifier used in Prefs (e.g. "custom_rpc"). */
    internal fun RpcType.typeInstanceString(): String = when (this) {
        RpcType.MediaRpc -> "media_rpc"
        RpcType.CustomRpc -> "custom_rpc"
        RpcType.ConsoleRpc -> "console_rpc"
        RpcType.ManualRpc -> "manual_rpc"
        RpcType.AppDetectionRpc -> "app_detection_rpc"
        RpcType.DiscordOAuth2Rpc -> "discord_oauth2_rpc"
        RpcType.None -> ""
    }

    private val tag = "RpcManager"
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * Until this timestamp the service list is not trusted for the active state.
     * `stopService` is asynchronous, so right after a switch or stop the old service
     * can still appear in running services momentarily[cite: 17].
     */
    @Volatile
    private var ignoreServiceDetectionUntil = 0L

    private val _activeRpc = MutableStateFlow<Set<RpcType>>(emptySet())
    val activeRpc: StateFlow<Set<RpcType>> = _activeRpc.asStateFlow()

    private val _activeInstances = MutableStateFlow<Set<String>>(Prefs.getActiveRpcInstanceIds())
    val activeInstances: StateFlow<Set<String>> = _activeInstances.asStateFlow()

    private val _presenceConfigs = MutableStateFlow(emptyMap<String, RpcConfig>())
    val presenceConfigs = _presenceConfigs.asStateFlow()

    // Exposes a single primary config for UI consumers that render one summary card.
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

    private fun applyActive(ids: Set<String>) {
        val filtered = ids - ""
        _activeInstances.value = filtered
        _activeRpc.value = filtered.mapNotNull(::typeFor).toSet()
        Prefs.setActiveRpcInstanceIds(filtered)
        AppUtils.invalidateRunningServicesCache()
    }

    init {
        val persistedIds = Prefs.getActiveRpcInstanceIds()
            .takeIf { it.isNotEmpty() }
            ?: persistedRpcTypes().map(::instanceIdFor).toSet()
        applyActive(sanitizeActiveInstanceIds(persistedIds))
        refreshFromServices()

        // Re-check once Prefs finishes async initialization so persisted state is accurate.
        // Re-read active instance IDs from prefs so clones persisted before a cold start
        // are restored to _activeInstances and appear in the profile/home UI.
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
            } catch (_: Exception) {
                // Ignore preference priming failures on startup.
            }
        }
    }

    /**
     * Restarts any active RPC instances whose backing services are not currently running.
     */
    fun refreshFromServices() {
        if (System.currentTimeMillis() < ignoreServiceDetectionUntil) return

        AppUtils.invalidateRunningServicesCache()
        val running = runningRpcTypes()
        val toStart = _activeInstances.value.filter { id ->
            val type = typeFor(id)
            type != null && type != RpcType.None && type !in running
        }
        for (id in toStart) {
            Log.d(LogTags.RPC_MANAGER, "RPC instance $id is enabled but not running, restarting it")
            startInstanceService(id)
        }
    }

    /**
     * Restores eligible persisted RPC instances after process/cold start.
     */
    fun restoreActiveRpc() {
        val types = restorableRpcTypes()
        val tokenEmpty = Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""].isEmpty()
        val valid = if (tokenEmpty) types - RpcType.DiscordOAuth2Rpc else types
        if (valid != types) persistActiveRpcTypes(valid)

        applyActive(_activeInstances.value + valid.map(::instanceIdFor))
        val running = runningRpcTypes()
        for (id in _activeInstances.value) {
            val type = typeFor(id) ?: continue
            if (type in running) continue
            Log.d(LogTags.RPC_MANAGER, "Restoring RPC instance $id after a cold start")
            startInstanceService(id)
        }
    }

    /**
     * Switches or adds [rpcTypes], replacing or merging with currently active RPCs.
     */
    fun switchTo(
        rpcTypes: Set<RpcType>,
        add: Boolean = true,
        rpcConfigString: String? = null,
        isConsoleRpc: Boolean = false,
    ) {
        val previous = _activeRpc.value
        Log.d(LogTags.RPC_MANAGER, "Switching RPC: $previous -> $rpcTypes (add=$add)")

        if (!add) {
            stopAllRpcServices()
            _activeRpc.value = emptySet()
        } else {
            ignoreServiceDetectionUntil = System.currentTimeMillis() + SERVICE_GRACE_PERIOD_MS
        }

        val typesToStart = rpcTypes - setOf(RpcType.None)

        // CustomRpc and ConsoleRpc share CustomRpcService and are mutually exclusive.
        val previousWithoutMutualExclusions = when {
            RpcType.ConsoleRpc in typesToStart -> previous - RpcType.CustomRpc
            RpcType.CustomRpc in typesToStart -> previous - RpcType.ConsoleRpc
            else -> previous
        }

        val finalTypes = if (add) previousWithoutMutualExclusions + typesToStart else typesToStart

        if (RpcType.CustomRpc in typesToStart) {
            Prefs[Prefs.LAST_RUN_CUSTOM_RPC] =
                rpcConfigString ?: Prefs[Prefs.LAST_RUN_CUSTOM_RPC, ""]
        }
        if (RpcType.ConsoleRpc in typesToStart) {
            Prefs[Prefs.LAST_RUN_CONSOLE_RPC] =
                rpcConfigString ?: Prefs[Prefs.LAST_RUN_CONSOLE_RPC, ""]
        }

        persistActiveRpcTypes(finalTypes)
        if (RpcType.DiscordOAuth2Rpc in typesToStart) {
            Prefs[Prefs.RPC_CONNECTION_METHOD] = Prefs.RPC_CONNECTION_METHOD_OAUTH2
        }

        val idsToStart = typesToStart.map(::instanceIdFor).toSet()
        val excludedId = when {
            RpcType.ConsoleRpc in typesToStart -> RPC_INSTANCE_CUSTOM
            RpcType.CustomRpc in typesToStart -> "console_rpc"
            else -> null
        }
        val previousIds = _activeInstances.value
        val baseIds = if (add) previousIds - excludedId.orEmpty() else emptySet()
        applyActive(baseIds + idsToStart)

        for (rpcType in typesToStart) {
            startRpcService(rpcType, rpcConfigString, isConsoleRpc)
        }
        if (typesToStart.isEmpty()) Log.d(LogTags.RPC_MANAGER, "All RPCs stopped")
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
        ignoreServiceDetectionUntil = System.currentTimeMillis() + SERVICE_GRACE_PERIOD_MS
        applyActive(_activeInstances.value + instanceId)

        // Add instance to Home RPC instances so it appears in Home RPC list.
        // Must be done before persistActiveRpcTypes so typeFor() can resolve the clone's type.
        if (rpcType == RpcType.CustomRpc || rpcType == RpcType.AppDetectionRpc) {
            val currentInstances = Prefs.getHomeRpcInstances()
            if (!currentInstances.any { it.id == instanceId }) {
                Prefs.addHomeRpcInstance(
                    RpcInstance(
                        id = instanceId,
                        type = rpcType.typeInstanceString(),
                        label = instanceId,
                        oauthIndex = oauthIndex,
                    )
                )
            }
        }
        persistActiveRpcTypes(_activeInstances.value.mapNotNull(::typeFor).toSet())

        val effectiveConfig = if (rpcType == RpcType.CustomRpc) {
            Prefs.getCustomRpcConfig(instanceId.takeIf { it != RPC_INSTANCE_CUSTOM })
                .takeIf { it.isNotBlank() }
                ?: config
        } else {
            config
        }
        if (rpcType == RpcType.CustomRpc) {
            Prefs[Prefs.customRpcConfigKey(instanceId.takeIf { it != RPC_INSTANCE_CUSTOM })] = effectiveConfig ?: ""
        }
        startInstanceService(instanceId, rpcType = rpcType, config = effectiveConfig, oauthIndex = oauthIndex)
    }

    /**
     * Removes a single [instanceId], stopping its backing service only when no other active
     * instance uses that same [rpcType].
     */
    fun stopAllInstancesOfType(rpcType: RpcType) {
        if (rpcType == RpcType.None) return
        ignoreServiceDetectionUntil = System.currentTimeMillis() + SERVICE_GRACE_PERIOD_MS
        val ids = _activeInstances.value.filter { typeFor(it) == rpcType }.toSet()
        applyActive(_activeInstances.value - ids)
        ids.forEach(::removePresenceConfig)
        serviceClassFor(rpcType)?.let { context.stopService(Intent(context, it)) }
    }

    fun stopInstance(instanceId: String, rpcType: RpcType) {
        if (instanceId.isBlank()) return
        ignoreServiceDetectionUntil = System.currentTimeMillis() + SERVICE_GRACE_PERIOD_MS
        val remaining = _activeInstances.value - instanceId
        applyActive(remaining)
        persistActiveRpcTypes(remaining.mapNotNull(::typeFor).toSet())

        removePresenceConfig(instanceId)

        val serviceClass = serviceClassFor(rpcType) ?: return
        val intent = Intent(context, serviceClass).apply {
            action = Constants.ACTION_REMOVE_INSTANCE
            putExtra(Constants.EXTRA_INSTANCE_ID, instanceId)
        }
        try {
            context.startService(intent)
        } catch (e: Exception) {
            Log.w(LogTags.RPC_MANAGER, "Failed to dispatch remove-instance intent for $instanceId", e)
        }

        // Only stop the underlying Android Service when no other active instance uses it.
        if (remaining.none { typeFor(it) == rpcType }) {
            context.stopService(Intent(context, serviceClass))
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
        val rpcType = resolvedType
        val intent = when (rpcType) {
            RpcType.MediaRpc -> Intent(context, MediaRpcService::class.java)
            RpcType.CustomRpc, RpcType.ConsoleRpc -> Intent(context, CustomRpcService::class.java).apply {
                val rpcData = if (instanceId == RPC_INSTANCE_CUSTOM) {
                    Prefs.getCustomRpcConfig(null)
                        .ifBlank {
                            config
                                ?: instance?.config?.takeIf { it.isNotBlank() }
                                ?: Prefs[Prefs.LAST_RUN_CUSTOM_RPC, ""]
                        }
                } else {
                    Prefs.getCustomRpcConfig(instanceId)
                        .ifBlank { config ?: instance?.config?.takeIf { it.isNotBlank() } ?: "" }
                }
                putExtra("RPC", rpcData)
                putExtra(CustomRpcService.EXTRA_CONSOLE_RPC, rpcType == RpcType.ConsoleRpc)
            }
            RpcType.ManualRpc -> Intent(context, ManualRpc::class.java)
            RpcType.AppDetectionRpc -> Intent(context, AppDetectionService::class.java)
            else -> null
        } ?: return

        val index = oauthIndex.takeIf { it > 0 }
            ?: instance?.oauthIndex?.takeIf { it > 0 }
            ?: defaultOauthIndex(rpcType)
        intent.action = Constants.ACTION_ADD_INSTANCE
        intent.putExtra(Constants.EXTRA_INSTANCE_ID, instanceId)
        intent.putExtra(Constants.EXTRA_OAUTH_INDEX, index)
        intent.putExtra(
            Constants.EXTRA_NOTIFICATION_ID,
            abs(instanceId.hashCode()),
        )
        launchServiceIntent(intent)
    }

    private fun defaultOauthIndex(type: RpcType): Int {
        // Dynamic slot assignment: use the first configured OAuth2 app so all
        // RPC types share one app when only one is configured. Fall back to
        // slot 1 when no OAuth app exists.
        return Prefs.getConfiguredOAuthApps().firstOrNull()?.index ?: 1
    }

    private fun serviceClassFor(type: RpcType) = when (type) {
        RpcType.MediaRpc -> MediaRpcService::class.java
        RpcType.CustomRpc, RpcType.ConsoleRpc -> CustomRpcService::class.java
        RpcType.ManualRpc -> ManualRpc::class.java
        RpcType.AppDetectionRpc -> AppDetectionService::class.java
        RpcType.DiscordOAuth2Rpc -> DiscordOAuth2RpcService::class.java
        RpcType.None -> null
    }

    private fun startRpcService(
        rpcType: RpcType,
        rpcConfigString: String?,
        isConsoleRpc: Boolean,
    ) {
        val intent = when (rpcType) {
            RpcType.MediaRpc -> {
                Log.d(LogTags.RPC_MANAGER, "Starting MediaRpcService")
                Intent(context, MediaRpcService::class.java)
            }
            RpcType.CustomRpc -> {
                Log.d(LogTags.RPC_MANAGER, "Starting CustomRpcService (custom mode)")
                Intent(context, CustomRpcService::class.java).apply {
                    putExtra(
                        "RPC",
                        rpcConfigString ?: Prefs[Prefs.LAST_RUN_CUSTOM_RPC, ""],
                    )
                    putExtra(CustomRpcService.EXTRA_CONSOLE_RPC, false)
                }
            }
            RpcType.ConsoleRpc -> {
                Log.d(LogTags.RPC_MANAGER, "Starting CustomRpcService (console mode)")
                Intent(context, CustomRpcService::class.java).apply {
                    putExtra(
                        "RPC",
                        rpcConfigString ?: Prefs[Prefs.LAST_RUN_CONSOLE_RPC, ""],
                    )
                    putExtra(CustomRpcService.EXTRA_CONSOLE_RPC, true)
                }
            }
            RpcType.ManualRpc -> {
                Log.d(LogTags.RPC_MANAGER, "Starting ManualRpc")
                Intent(context, ManualRpc::class.java)
            }
            RpcType.AppDetectionRpc -> {
                Log.d(LogTags.RPC_MANAGER, "Starting AppDetectionService")
                Intent(context, AppDetectionService::class.java)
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
        val isRunning = componentName != null && AppUtils.isServiceClassRunning(componentName)
        try {
            if (isRunning) {
                context.startService(intent)
            } else {
                context.startForegroundService(intent)
            }
        } catch (e: Exception) {
            Log.e(LogTags.RPC_MANAGER, "Failed to start ${componentName ?: intent.action}", e)
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Stops all instances and services matching [rpcTypes].
     */
    fun stopRpcTypes(rpcTypes: Set<RpcType>) {
        val typesToStop = rpcTypes - setOf(RpcType.None)
        if (typesToStop.isEmpty()) return
        Log.d(LogTags.RPC_MANAGER, "Stopping RPC services: $typesToStop")

        ignoreServiceDetectionUntil = System.currentTimeMillis() + SERVICE_GRACE_PERIOD_MS
        val effectiveStops = if (typesToStop.any {
                it == RpcType.CustomRpc || it == RpcType.ConsoleRpc
            }
        ) {
            typesToStop + setOf(RpcType.CustomRpc, RpcType.ConsoleRpc)
        } else {
            typesToStop
        }
        val idsToStop = effectiveStops.map(::instanceIdFor).toSet()
        val remainingIds = _activeInstances.value - idsToStop
        persistActiveRpcTypes(remainingIds.mapNotNull(::typeFor).toSet())
        applyActive(remainingIds)

        for (rpcType in typesToStop) {
            removePresenceConfig(instanceIdFor(rpcType))
        }

        if (typesToStop.any { it == RpcType.CustomRpc || it == RpcType.ConsoleRpc } &&
            remainingIds.none { typeFor(it) == RpcType.CustomRpc || typeFor(it) == RpcType.ConsoleRpc }
        ) {
            Prefs[Prefs.LAST_RUN_CUSTOM_RPC] = ""
            Prefs[Prefs.LAST_RUN_CONSOLE_RPC] = ""
            Prefs[Prefs.ACTIVE_RPC_TYPE] = ""
        }

        for (rpcType in typesToStop.toList()) {
            if (remainingIds.any { typeFor(it) == rpcType }) continue
            val serviceClass = serviceClassFor(rpcType) ?: continue
            context.stopService(Intent(context, serviceClass))
        }
    }

    /**
     * Stops every RPC service and clears active/persisted RPC state.
     */
    fun stopAllRpcServices() {
        Log.d(LogTags.RPC_MANAGER, "Stopping all RPC services")
        ignoreServiceDetectionUntil = System.currentTimeMillis() + SERVICE_GRACE_PERIOD_MS
        context.stopService(Intent(context, MediaRpcService::class.java))
        context.stopService(Intent(context, CustomRpcService::class.java))
        context.stopService(Intent(context, ManualRpc::class.java))
        context.stopService(Intent(context, AppDetectionService::class.java))
        context.stopService(Intent(context, DiscordOAuth2RpcService::class.java))

        clearAllPresenceConfigs()
        persistActiveRpcTypes(emptySet())
        applyActive(emptySet())
    }

    private fun runningRpcTypes(): Set<RpcType> = buildSet {
        if (AppUtils.mediaRpcRunning()) add(RpcType.MediaRpc)
        if (AppUtils.customRpcRunning()) add(RpcType.CustomRpc)
        if (AppUtils.consoleRpcRunning()) add(RpcType.ConsoleRpc)
        if (AppUtils.ManualRpcRunning()) add(RpcType.ManualRpc)
        if (AppUtils.appDetectionRunning()) add(RpcType.AppDetectionRpc)
    }

    private fun persistedRpcTypes(): Set<RpcType> = activeRpcTypesFromPrefs()

    private fun activeRpcTypesFromPrefs(): Set<RpcType> {
        val raw = Prefs[Prefs.ACTIVE_RPC_TYPES, ""]
        val fromSet = raw.split(',')
            .mapNotNull { runCatching { RpcType.valueOf(it.trim()) }.getOrNull() }
            .toSet() - RpcType.None
        if (fromSet.isNotEmpty()) return fromSet
        return legacyRpcTypes()
    }

    // Fallback for preferences written before ACTIVE_RPC_TYPES existed.
    private fun legacyRpcTypes(): Set<RpcType> {
        // Last-run config blobs are caches, not enable flags. Do not auto-start
        // Custom/Console RPC from them; only explicit legacy booleans are restorable.
        val types = mutableSetOf<RpcType>()
        if (Prefs[Prefs.MEDIA_RPC_ENABLED, false]) types.add(RpcType.MediaRpc)
        return types
    }

    private fun restorableRpcTypes(): Set<RpcType> =
        activeRpcTypesFromPrefs().filterTo(mutableSetOf()) { type ->
            when (type) {
                RpcType.CustomRpc -> Prefs[Prefs.LAST_RUN_CUSTOM_RPC, ""].isNotEmpty()
                RpcType.ConsoleRpc -> Prefs[Prefs.LAST_RUN_CONSOLE_RPC, ""].isNotEmpty()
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