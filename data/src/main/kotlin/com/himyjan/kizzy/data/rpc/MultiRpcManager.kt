/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * MultiRpcManager.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * *****************************************************************
 *
 */

package com.himyjan.kizzy.data.rpc

import android.content.Context
import android.content.Intent
import com.himyjan.kizzy.data.BuildConfig
import com.himyjan.kizzy.discord_ipc.LocalDiscordRpcClient
import com.himyjan.kizzy.discord_ipc.LocalDiscordWebSocket
import com.himyjan.kizzy.discord_ipc.LocalRpcLog
import com.himyjan.kizzy.discord_ipc.RpcConnectionState
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.domain.repository.KizzyRepository
import com.himyjan.kizzy.preference.OAuthAppCredential
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.Prefs.DEFAULT_OAUTH_APP_ID_1
import com.himyjan.kizzy.preference.Prefs.DEFAULT_OAUTH_APP_ID_2
import com.himyjan.kizzy.preference.Prefs.DEFAULT_OAUTH_APP_ID_3
import com.himyjan.kizzy.preference.RPC_INSTANCE_CUSTOM
import com.himyjan.kizzy.preference.RPC_INSTANCE_MANUAL
import com.himyjan.kizzy.preference.RPC_INSTANCE_MEDIA
import com.himyjan.kizzy.data.network.NetworkMonitor
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import jakarta.inject.Singleton
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kizzy.gateway.ClientIdentityProfile
import kizzy.gateway.DiscordWebSocket
import kizzy.gateway.DiscordWebSocketImpl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Manages isolated [KizzyRPC] instances and gateway/local WebSockets across slots, built-ins,
 * and user-created RPC clones so multiple activities can run without stomping each other.
 */
@Singleton
class MultiRpcManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val kizzyRepository: KizzyRepository,
    private val logger: Logger,
    private val networkMonitor: NetworkMonitor,
) : CoroutineScope {

    // SupervisorJob isolates child session coroutines so a single session failure or cancellation
    // does not cancel the manager's top-level scope.
    private val job = SupervisorJob()
    override val coroutineContext = Dispatchers.IO + job

    init {
        // Mirror local binder-IPC diagnostics into the in-app Logs screen. The discord_ipc
        // module only writes to logcat, which made local-login RPC look like it produced
        // no logs at all after switching away from OAuth2/Gateway.
        LocalRpcLog.sink = { level, tag, message ->
            when (level) {
                LocalRpcLog.Level.VERBOSE -> logger.v(tag, message)
                LocalRpcLog.Level.DEBUG -> logger.d(tag, message)
                LocalRpcLog.Level.INFO -> logger.i(tag, message)
                LocalRpcLog.Level.WARN -> logger.w(tag, message)
                LocalRpcLog.Level.ERROR -> logger.e(tag, message)
            }
        }
        // Discord's local RPC service can keep activities from a previous app session
        // (e.g. after an uninstall/reinstall) even though no client is connected. Clear
        // every app-pool slot once at startup so the Activity tab reflects only the
        // instances that are actually open now. New sessions set their presence after this.
        clearStaleLocalActivities()
    }

    private fun clearStaleLocalActivities() {
        if (!isLocalMode()) return
        launch {
            val pool = runCatching { appIdPool() }.getOrDefault(emptyList())
            for (appId in pool) {
                val numeric = appId.toLongOrNull() ?: continue
                val client = LocalDiscordRpcClient(context, "StaleClear")
                try {
                    client.connect(numeric)
                    val ready = withTimeoutOrNull(2_000L) {
                        client.state.first { it == RpcConnectionState.READY }
                    }
                    if (ready != null) client.setActivity(null)
                } catch (_: Exception) {
                    // Best-effort clear; ignore bind/connect failures.
                } finally {
                    client.close()
                }
            }
        }
    }

    private data class RpcGroup(
        val slotId: String,
        val instances: MutableMap<String, KizzyRPC> = LinkedHashMap(),
    )

    private data class BuiltSession(
        val rpc: KizzyRPC,
        val socket: DiscordWebSocket,
    )

    private val lock = Any()
    private val groups = LinkedHashMap<String, RpcGroup>()
    private val customSessions = LinkedHashMap<String, BuiltSession>()
    private val appIdAssignments = LinkedHashMap<String, String>()
    private val instanceNameSuffixes = LinkedHashMap<String, String>()

    private val _liveCustomStatus = MutableStateFlow<String?>(null)
    val liveCustomStatus: StateFlow<String?> = _liveCustomStatus.asStateFlow()

    // Bumped whenever a fresh transport session is created (e.g. after switching from
    // OAuth2/Gateway to local Discord IPC). Foreground services cache the KizzyRPC they
    // received in onStartCommand; without this signal they keep sending presence over a
    // closed socket, which makes RPC silently disappear with no new KizzyRPC log lines.
    private val _sessionGeneration = MutableStateFlow(0)
    val sessionGeneration: StateFlow<Int> = _sessionGeneration.asStateFlow()

    /**
     * Transport of the most recently built session ("local" / "remote"). StateFlow
     * conflates repeated equal values, so services can react to a *transport change*
     * instead of rebinding on every generation bump from duplicate session requests.
     */
    private val _sessionTransport = MutableStateFlow("")
    val sessionTransport: StateFlow<String> = _sessionTransport.asStateFlow()

    private fun bumpSessionGeneration() {
        _sessionGeneration.value++
        _sessionTransport.value = if (isLocalMode()) "local" else "remote"
        // Asset keys are transport-specific: gateway sessions use native mp:attachments
        // keys while local IPC uses signed mp:external keys. Reusing a stale key after a
        // switch makes Discord silently drop the presence even though it ACKs the frame.
        val sessions = synchronized(lock) {
            buildList {
                groups.values.forEach { group -> addAll(group.instances.values) }
                customSessions.values.forEach { add(it.rpc) }
            }.distinct()
        }
        launch {
            try {
                kizzyRepository.clearAssetCache()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            // A new transport must not inherit the previous session's content hash,
            // otherwise the first frame is skipped as "content unchanged" forever.
            sessions.forEach { session ->
                try {
                    session.resetPresenceDedup()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
    }

    // Tracks in-flight socket connection jobs per instanceId so duplicate connects do not stack.
    private val connectJobs = ConcurrentHashMap<String, Job>()
    private val quarantinedIndices = ConcurrentHashMap<Int, Long>()
    private val roundRobinCounter = AtomicInteger(0)

    // Activity titles claimed by each instance. Discord merges activities that share a title,
    // so a collision gets an instance-specific suffix to keep the cards separate.
    private val activityNameOwners = LinkedHashMap<String, String>()

    /** Returns the display name suffix assigned to [instanceId], or an empty string. */
    fun instanceNameSuffix(instanceId: String): String =
        synchronized(lock) { instanceNameSuffixes[instanceId].orEmpty() }

    /**
     * Returns an activity title unique to [instanceId]. If another instance already claimed
     * [baseName], an instance label/id suffix is appended so Discord does not combine them.
     */
    fun uniqueActivityName(baseName: String, instanceId: String): String = synchronized(lock) {
        if (baseName.isBlank()) return@synchronized baseName
        val owner = activityNameOwners[baseName]
        if (owner == null || owner == instanceId) {
            activityNameOwners[baseName] = instanceId
            return@synchronized baseName
        }
        val suffix = instanceNameSuffixes[instanceId]
            ?.removePrefix(" • ")
            ?.takeIf { it.isNotBlank() }
            ?: instanceId.take(12)
        val unique = "$baseName • $suffix"
        activityNameOwners[unique] = instanceId
        unique
    }

    /** Releases all activity titles owned by [instanceId]; must be called under [lock]. */
    private fun releaseActivityNamesLocked(instanceId: String) {
        val iterator = activityNameOwners.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value == instanceId) iterator.remove()
        }
    }

    /** Cleans up all per-instance metadata maps; must be called under [lock]. */
    private fun cleanupInstanceMetadataLocked(instanceId: String) {
        appIdAssignments.remove(instanceId)
        instanceNameSuffixes.remove(instanceId)
        releaseActivityNamesLocked(instanceId)
        connectJobs.remove(instanceId)?.cancel()
    }

    /**
     * Resolves the credential for a given [instanceId], honoring explicit `oauthIndex` when
     * present in [Prefs.getHomeRpcInstances] before falling back to the default credential pool.
     */
    private fun resolveCredentialForInstance(
        instanceId: String,
        explicitOauthIndex: Int? = null,
    ): OAuthAppCredential? {
        val homeInstance = Prefs.getHomeRpcInstances().firstOrNull { it.id == instanceId }
        val preferredIndex = explicitOauthIndex?.takeIf { it > 0 }
            ?: homeInstance?.oauthIndex?.takeIf { it > 0 }

        if (preferredIndex != null) {
            val oauthApp = Prefs.getOAuthApp(preferredIndex)
            // Require both a valid auth credential and a non-blank client/application ID
            // (supports user-added OAuth2 apps and parallel RPC slots sharing a credential).
            if (oauthApp != null && hasAuthCredential(oauthApp.token) && oauthApp.appId.isNotBlank()) {
                return OAuthAppCredential(
                    index = oauthApp.index,
                    token = oauthApp.token,
                    appId = oauthApp.appId,
                )
            }
        }
        return firstConfiguredCredential()
    }

    /** Returns or lazily creates the built-in [KizzyRPC] session for [slotId]. */
    fun session(slotId: String): KizzyRPC? {
        if (slotId == SLOT_APP_DETECTION && !BuildConfig.ENABLE_APP_DETECTION) {
            logger.w("MultiRpcManager", "App Detection is disabled in this flavor")
            return null
        }
        val builtInId = builtInInstanceId(slotId)
        synchronized(lock) {
            groups[slotId]?.instances?.get(builtInId)?.let { return it }
            customSessions[builtInId]?.let { return it.rpc }
        }
        val group = createGroup(slotId) ?: return null
        return synchronized(lock) {
            group.instances[builtInId] ?: customSessions[builtInId]?.rpc
        }
    }

    /** Returns the built-in [KizzyRPC] session for [slotId] only if already created. */
    fun sessionWithoutBuiltIn(slotId: String): KizzyRPC? = synchronized(lock) {
        val builtInId = builtInInstanceId(slotId)
        groups[slotId]?.instances?.get(builtInId) ?: customSessions[builtInId]?.rpc
    }

    /** Returns an existing isolated [KizzyRPC] for [instanceId] without creating a transport. */
    fun existingCustomSession(instanceId: String): KizzyRPC? = synchronized(lock) {
        customSessions[instanceId]?.rpc
            ?: groups.values.firstOrNull { it.instances.containsKey(instanceId) }?.instances?.get(instanceId)
    }

    /** Returns or lazily creates an isolated session for [instanceId]. */
    fun customSession(instanceId: String): KizzyRPC? {
        if (instanceId.isBlank()) return null
        synchronized(lock) {
            customSessions[instanceId]?.let { return it.rpc }
        }

        val instance = Prefs.getHomeRpcInstances().firstOrNull { it.id == instanceId } ?: return null
        if (instance.type == INSTANCE_APP_DETECTION && !BuildConfig.ENABLE_APP_DETECTION) {
            logger.w("MultiRpcManager", "App Detection is disabled in this flavor")
            return null
        }
        val slotId = slotIdForType(instance.type) ?: return null

        synchronized(lock) {
            groups[slotId]?.instances?.get(instanceId)?.let { return it }
            customSessions[instanceId]?.let { return it.rpc }
        }

        val credential = resolveCredentialForInstance(instanceId, instance.oauthIndex) ?: return null
        if (credential.appId.isBlank()) return null

        val label = instance.label.takeIf { it.isNotBlank() }
        val nameSuffix = if (instanceId == builtInInstanceId(slotId) || label.isNullOrBlank()) {
            ""
        } else {
            " • $label"
        }

        val candidate = buildRpcInstance(
            instanceId = instanceId,
            credential = credential,
            explicitAppId = instance.appId.takeIf { it.isNotBlank() },
            pinIdentity = true,
        )

        val winner = synchronized(lock) {
            val current = customSessions[instanceId]
            if (current != null) {
                current to false
            } else {
                customSessions[instanceId] = candidate
                instanceNameSuffixes[instanceId] = nameSuffix
                candidate to true
            }
        }

        if (!winner.second) {
            launchCloseSafely(candidate)
            return winner.first.rpc
        }

        scheduleSocketConnect(candidate.socket, instanceId)
        bumpSessionGeneration()
        return candidate.rpc
    }

    /** Returns or lazily creates an isolated session for `app_detection_rpc`. */
    fun appDetectionSession(): KizzyRPC? {
        if (!BuildConfig.ENABLE_APP_DETECTION) {
            logger.w("MultiRpcManager", "App Detection is disabled in this flavor")
            return null
        }
        val instanceId = INSTANCE_APP_DETECTION
        synchronized(lock) {
            customSessions[instanceId]?.let { return it.rpc }
            groups[SLOT_APP_DETECTION]?.instances?.get(instanceId)?.let { return it }
        }

        val credential = resolveCredentialForInstance(instanceId) ?: return null
        if (credential.appId.isBlank()) {
            logger.w(
                "MultiRpcManager",
                "App detection session: no appId available — configure an OAuth2 app or local appId",
            )
            return null
        }

        val candidate = buildRpcInstance(
            instanceId = instanceId,
            credential = credential,
            explicitAppId = null,
            pinIdentity = true,
        )

        val winner = synchronized(lock) {
            val current = customSessions[instanceId]
            if (current != null) {
                current to false
            } else {
                customSessions[instanceId] = candidate
                candidate to true
            }
        }

        if (!winner.second) {
            launchCloseSafely(candidate)
            return winner.first.rpc
        }

        scheduleSocketConnect(candidate.socket, instanceId)
        bumpSessionGeneration()
        return candidate.rpc
    }

    /**
     * Closes and removes a built-in slot group (and any matching built-in custom session)
     * so the next session(slotId) call creates a fresh transport.
     */
    fun closeSessionGroup(slotId: String) {
        stopSession(slotId)
    }

    /** Closes and removes an isolated session for [instanceId]. */
    fun closeCustomSession(instanceId: String) {
        val removed = synchronized(lock) {
            cleanupInstanceMetadataLocked(instanceId)
            customSessions.remove(instanceId)
        } ?: return
        launchCloseSafely(removed)
    }

    /**
     * Starts the foreground service for the RPC watcher at [slotId].
     * Slot IDs: "1"=Media RPC, "2"=Custom RPC, "3"=Manual RPC, "4"=App Detection RPC.
     */
    fun startWatcher(slotId: String) {
        val className = when (slotId) {
            "1" -> "com.himyjan.kizzy.feature_rpc_base.services.MediaRpcService"
            "2" -> "com.himyjan.kizzy.feature_rpc_base.services.CustomRpcService"
            "3" -> "com.himyjan.kizzy.feature_rpc_base.services.ManualRpcService"
            "4" -> "com.himyjan.kizzy.feature_rpc_base.services.AppDetectionRpcService"
            else -> null
        }
        if (className != null) {
            val intent = Intent().setClassName(context.packageName, className)
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                logger.w("MultiRpcManager", "Failed to start watcher service for slot $slotId", e)
            }
        }
    }

    /**
     * Stops the foreground service for the RPC watcher at [slotId].
     */
    fun stopWatcher(slotId: String) {
        val className = when (slotId) {
            "1" -> "com.himyjan.kizzy.feature_rpc_base.services.MediaRpcService"
            "2" -> "com.himyjan.kizzy.feature_rpc_base.services.CustomRpcService"
            "3" -> "com.himyjan.kizzy.feature_rpc_base.services.ManualRpcService"
            "4" -> "com.himyjan.kizzy.feature_rpc_base.services.AppDetectionRpcService"
            else -> null
        }
        if (className != null) {
            val intent = Intent().setClassName(context.packageName, className)
            try {
                context.stopService(intent)
            } catch (e: Exception) {
                logger.w("MultiRpcManager", "Failed to stop watcher service for slot $slotId", e)
            }
        }
    }

    /** Returns or lazily creates an isolated session for built-in Custom RPC. */
    fun customRpcSession(): KizzyRPC? {
        val instanceId = RPC_INSTANCE_CUSTOM
        synchronized(lock) {
            customSessions[instanceId]?.let { return it.rpc }
            // `group.instances` already maps instance IDs directly to `KizzyRPC` (no `.rpc` needed).
            groups.values.firstOrNull { it.instances.containsKey(instanceId) }
                ?.instances?.get(instanceId)?.let { return it }
        }

        val homeInstance = Prefs.getHomeRpcInstances().firstOrNull { it.id == instanceId }
        val credential = resolveCredentialForInstance(instanceId, homeInstance?.oauthIndex) ?: return null
        if (credential.appId.isBlank()) return null

        val candidate = buildRpcInstance(
            instanceId = instanceId,
            credential = credential,
            explicitAppId = homeInstance?.appId?.takeIf { it.isNotBlank() },
            pinIdentity = true,
        )

        val winner = synchronized(lock) {
            val current = customSessions[instanceId]
            if (current != null) {
                current to false
            } else {
                customSessions[instanceId] = candidate
                candidate to true
            }
        }

        if (!winner.second) {
            launchCloseSafely(candidate)
            return winner.first.rpc
        }

        scheduleSocketConnect(candidate.socket, instanceId)
        bumpSessionGeneration()
        return candidate.rpc
    }

    /** Returns `true` if any session in [slotId] currently has an active WebSocket connection. */
    fun isSessionActive(slotId: String): Boolean = synchronized(lock) {
        val builtInId = builtInInstanceId(slotId)
        val groupActive = groups[slotId]?.instances?.values?.any { it.isRpcRunning() } == true
        val customActive = customSessions[builtInId]?.rpc?.isRpcRunning() == true
        groupActive || customActive
    }

    /** Returns slot IDs that currently have at least one active session. */
    fun activeSlots(): List<String> = synchronized(lock) {
        val fromGroups = groups
            .filterValues { group -> group.instances.values.any { it.isRpcRunning() } }
            .keys
        val fromCustom = customSessions
            .filterValues { it.rpc.isRpcRunning() }
            .keys
            .mapNotNull(::slotIdForBuiltInInstance)
        (fromGroups + fromCustom).distinct()
    }

    /** Registers and connects an RPC instance under [slotId] using [oauthIndex] credentials when set. */
    fun addInstance(slotId: String, instanceId: String, oauthIndex: Int) {
        if (instanceId.isBlank()) return
        if (slotId == SLOT_APP_DETECTION && !BuildConfig.ENABLE_APP_DETECTION) return
        val group = synchronized(lock) { groups[slotId] } ?: createGroup(slotId) ?: return

        val credential = resolveCredentialForInstance(instanceId, oauthIndex)
            ?: OAuthAppCredential(
                index = 1,
                token = mainToken(),
                appId = DEFAULT_OAUTH_APP_ID_1,
            )
        if (credential.token.isBlank() && !isLocalMode()) return

        val homeInstance = Prefs.getHomeRpcInstances().firstOrNull { it.id == instanceId }
        val label = homeInstance?.label
        val nameSuffix = if (instanceId == builtInInstanceId(slotId) || label.isNullOrBlank()) {
            ""
        } else {
            " • $label"
        }

        synchronized(lock) {
            if (group.instances.containsKey(instanceId) || customSessions.containsKey(instanceId)) return
        }

        val candidate = buildRpcInstance(
            instanceId = instanceId,
            credential = credential,
            explicitAppId = homeInstance?.appId?.takeIf { it.isNotBlank() },
            pinIdentity = true,
        )

        val added = synchronized(lock) {
            if (group.instances.containsKey(instanceId) || customSessions.containsKey(instanceId)) {
                false
            } else {
                group.instances[instanceId] = candidate.rpc
                instanceNameSuffixes[instanceId] = nameSuffix
                true
            }
        }

        if (!added) {
            launchCloseSafely(candidate)
            return
        }
        scheduleSocketConnect(candidate.socket, instanceId)
        // Notify collectors that a new transport session was registered for this clone/instance.
        bumpSessionGeneration()
    }

    /** Removes and closes a single instance from [slotId] and [customSessions]. */
    fun removeInstance(slotId: String, instanceId: String) {
        val toClose = synchronized(lock) {
            cleanupInstanceMetadataLocked(instanceId)
            val fromGroup = groups[slotId]?.instances?.remove(instanceId)
            val fromCustom = customSessions.remove(instanceId)?.rpc
            listOfNotNull(fromGroup, fromCustom).distinct()
        }
        toClose.forEach { rpc -> launchCloseSafely(rpc) }
    }

    /** Returns the number of instances currently registered under [slotId]. */
    fun instanceCount(slotId: String): Int = synchronized(lock) {
        val groupCount = groups[slotId]?.instances?.size ?: 0
        val builtInId = builtInInstanceId(slotId)
        val hasBuiltInInCustom = customSessions.containsKey(builtInId) &&
                groups[slotId]?.instances?.containsKey(builtInId) != true
        groupCount + if (hasBuiltInInCustom) 1 else 0
    }

    /** Returns `true` if [instanceId] is registered under [slotId] or [customSessions]. */
    fun hasInstance(slotId: String, instanceId: String): Boolean = synchronized(lock) {
        groups[slotId]?.instances?.containsKey(instanceId) == true ||
                customSessions.containsKey(instanceId)
    }

    /** Stops and removes all sessions belonging to [slotId], including built-in custom sessions. */
    fun stopSession(slotId: String) {
        val toClose = synchronized(lock) {
            val builtInId = builtInInstanceId(slotId)
            cleanupInstanceMetadataLocked(builtInId)
            val group = groups.remove(slotId)
            group?.instances?.keys?.forEach(::cleanupInstanceMetadataLocked)
            val groupRpcs = group?.instances?.values?.toList().orEmpty()
            val builtInCustomRpc = customSessions.remove(builtInId)?.rpc
            (groupRpcs + listOfNotNull(builtInCustomRpc)).distinct()
        }
        toClose.forEach { rpc -> launchCloseSafely(rpc) }
    }

    /** Stops all slot and custom sessions. */
    fun stopAllSessions() {
        _liveCustomStatus.value = null
        val toClose = synchronized(lock) {
            val allGroupRpcs = groups.values.flatMap { it.instances.values }
            val allCustomRpcs = customSessions.values.map { it.rpc }
            groups.clear()
            customSessions.clear()
            appIdAssignments.clear()
            instanceNameSuffixes.clear()
            activityNameOwners.clear()
            connectJobs.values.forEach { it.cancel() }
            connectJobs.clear()
            (allGroupRpcs + allCustomRpcs).distinct()
        }
        toClose.forEach { rpc -> launchCloseSafely(rpc) }
    }

    /**
     * Drops every cached session whose transport no longer matches the selected
     * connection method (local Discord IPC vs OAuth2/Gateway).
     *
     * Services cache the [KizzyRPC] they received, and [KizzyRPC.closeRPC] permanently
     * cancels its scope and closes the socket. Keeping a session from the previous login
     * method would make the next `session()` / `customSession()` call return a dead or
     * wrong-transport socket, so presence silently stops after switching login methods.
     * Matching sessions are kept so a freshly connected local session can be reused.
     */
    /**
     * Drops cached sessions that no longer match the active connection mode.
     *
     * When [forceRemoteReset] is `true` (such as switching between OAuth2 and Gateway where
     * both use [DiscordWebSocketImpl] with different tokens or identity profiles), existing
     * non-local sessions are also dropped so fresh credentials and profiles take effect.
     */
    fun dropSessionsForStaleTransport(forceRemoteReset: Boolean = false) {
        // A connection-method switch must clear any terminal auth latch from the old transport,
        // otherwise a 4004 from the previous Gateway/OAuth2 token would block the newly selected
        // method's socket. This is the shared path called by every switch in Settings/Profile.
        DiscordWebSocketImpl.clearAuthLatchForMethodSwitch()
        val localMode = isLocalMode()
        fun isStaleSocket(socket: DiscordWebSocket): Boolean {
            val isLocalSocket = socket is LocalDiscordWebSocket
            if (isLocalSocket != localMode) return true
            return forceRemoteReset && !localMode && !isLocalSocket
        }
        val stale = mutableListOf<BuiltSession>()
        synchronized(lock) {
            val slotIterator = groups.entries.iterator()
            while (slotIterator.hasNext()) {
                val (slotId, group) = slotIterator.next()
                val staleIds = group.instances
                    .filterValues { isStaleSocket(it.socket) }
                    .keys
                    .toList()
                if (staleIds.isEmpty()) continue
                staleIds.forEach { instanceId ->
                    group.instances.remove(instanceId)?.let { stale += BuiltSession(it, it.socket) }
                    cleanupInstanceMetadataLocked(instanceId)
                }
                if (group.instances.isEmpty()) {
                    cleanupInstanceMetadataLocked(builtInInstanceId(slotId))
                    slotIterator.remove()
                }
            }

            val customIterator = customSessions.entries.iterator()
            while (customIterator.hasNext()) {
                val (instanceId, session) = customIterator.next()
                if (isStaleSocket(session.socket)) {
                    cleanupInstanceMetadataLocked(instanceId)
                    stale += session
                    customIterator.remove()
                }
            }
        }
        if (stale.isNotEmpty()) {
            logger.d("MultiRpcManager", "Dropping ${stale.size} cached session(s) from the previous transport")
        }
        stale.forEach(::launchCloseSafely)
    }

    /** Initializes built-in slot groups for active instance IDs stored in preferences. */
    fun loadSessionsFromPrefs() {
        val activeTypes = Prefs.getActiveRpcInstanceIds()
        if (activeTypes.isEmpty()) return
        listOf(SLOT_MEDIA, SLOT_MANUAL).forEach { slot ->
            if (builtInInstanceId(slot) in activeTypes) {
                createGroup(slot)
            }
        }
        if (RPC_INSTANCE_CUSTOM in activeTypes) {
            customRpcSession()
        }
        if (INSTANCE_APP_DETECTION in activeTypes && BuildConfig.ENABLE_APP_DETECTION) {
            appDetectionSession()
        }
    }

    private fun buildRpcInstance(
        instanceId: String,
        credential: OAuthAppCredential,
        explicitAppId: String?,
        pinIdentity: Boolean = false,
    ): BuiltSession {
        val resolvedAppId = synchronized(lock) {
            val appId = explicitAppId?.takeIf { it.isNotBlank() } ?: assignAppIdLocked(instanceId)
            appIdAssignments[instanceId] = appId
            appId
        }
        val isGatewayMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2] == Prefs.RPC_CONNECTION_METHOD_GATEWAY
        val sessionRawToken = if (isGatewayMethod) mainToken().ifBlank { credential.token } else credential.token
        val formattedToken = Prefs.formatIdentifyToken(sessionRawToken)
        val socket = createSocket(credential, instanceId, resolvedAppId).apply {
            onLoginRejected = {
                if (isGatewayMethod && mainToken().isNotBlank()) {
                    logger.w("MultiRpcManager", "4004 LOGIN_REJECTED on $instanceId (gateway mainToken); skipping credential index=${credential.index} quarantine")
                } else {
                    logger.w("MultiRpcManager", "4004 LOGIN_REJECTED on $instanceId (credential index=${credential.index}), quarantining")
                    quarantineCredential(credential.index)
                }
            }
        }
        logger.d(
            "MultiRpcManager",
            "Built session instanceId=$instanceId appId=$resolvedAppId oauthIndex=${credential.index} transport=${if (isLocalMode()) "local" else "remote"}",
        )
        val rpc = KizzyRPC(
            token = formattedToken,
            kizzyRepository = kizzyRepository,
            discordWebSocket = socket,
            logger = logger,
            applicationId = resolvedAppId.takeIf { it.isNotBlank() },
            pinnedToken = if (pinIdentity) formattedToken else null,
            pinnedApplicationId = if (pinIdentity) resolvedAppId.takeIf { it.isNotBlank() } else null,
            instanceId = instanceId,
        )
        return BuiltSession(rpc = rpc, socket = socket)
    }

    private fun scheduleSocketConnect(socket: DiscordWebSocket, instanceId: String) {
        if (socket.isWebSocketConnected()) return
        connectJobs[instanceId]?.cancel()
        connectJobs[instanceId] = launch {
            try {
                socket.connect()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w("MultiRpcManager", "Failed to connect socket for $instanceId: ${e.message}")
            } finally {
                connectJobs.remove(instanceId)
            }
        }
    }

    private fun launchCloseSafely(session: BuiltSession) {
        launchCloseSafely(session.rpc)
    }

    /**
     * Launches presence clear and socket close in a non-cancellable block so teardown runs
     * reliably even if the caller or manager is shutting down.
     */
    private fun launchCloseSafely(rpc: KizzyRPC) {
        launch {
            withContext(NonCancellable) {
                try {
                    rpc.clearPresence()
                } catch (_: Exception) {
                    // Best-effort clear before closing the socket.
                }
                try {
                    rpc.closeRPC()
                } catch (_: Exception) {
                    // Ignore close errors during teardown.
                }
            }
        }
    }

    private fun createGroup(slotId: String): RpcGroup? {
        if (slotId == SLOT_APP_DETECTION && !BuildConfig.ENABLE_APP_DETECTION) return null
        val builtInId = builtInInstanceId(slotId)
        synchronized(lock) {
            groups[slotId]?.let { return it }
            // Avoid opening a duplicate group transport if a custom session for builtInId already exists.
            if (customSessions.containsKey(builtInId)) return null
        }
        val credential = resolveCredentialForInstance(builtInId)
        if (credential == null) {
            logger.w("MultiRpcManager", "createGroup($slotId): no credential for instance=$builtInId localMode=${isLocalMode()} oauthCount=${Prefs.getConfiguredOAuthApps().size} hasMainToken=${mainToken().isNotBlank()}")
            return null
        }
        if (credential.appId.isBlank()) {
            logger.w("MultiRpcManager", "createGroup($slotId): blank appId for instance=$builtInId oauthIndex=${credential.index}")
            return null
        }

        val homeAppId = Prefs.getHomeRpcInstances().firstOrNull { it.id == builtInId }?.appId
            ?.takeIf { it.isNotBlank() }
        // Every built-in instance (Media, Manual, Custom, App Detection) must use a DISTINCT
        // Discord application ID so all four presences display simultaneously without racing.
        // Passing null lets buildRpcInstance -> assignAppIdLocked pick an unused ID from the pool.
        // Previously local mode forced `credential.appId` (the same ID for all sessions), which
        // collapsed every presence into one card. This mirrors the working OAuth2/Gateway path.
        val explicitAppId = homeAppId
        val candidate = buildRpcInstance(
            instanceId = builtInId,
            credential = credential,
            explicitAppId = explicitAppId,
        )

        val created = synchronized(lock) {
            val existing = groups[slotId]
            if (existing != null) {
                existing to false
            } else {
                RpcGroup(
                    slotId = slotId,
                    instances = linkedMapOf(builtInId to candidate.rpc),
                ).also { groups[slotId] = it } to true
            }
        }

        if (!created.second) {
            launchCloseSafely(candidate)
            return created.first
        }

        scheduleSocketConnect(candidate.socket, builtInId)
        bumpSessionGeneration()
        return created.first
    }

    /**
     * Returns `true` when [token] is non-blank or local Discord IPC mode is active.
     *
     * Keeps Manual, Custom, and App Detection RPCs gated on an authenticated credential
     * (including when sharing a single OAuth2 app or user-added custom application IDs)
     * instead of opening unauthenticated sessions.
     */
    private fun hasAuthCredential(token: String): Boolean = token.isNotBlank() || isLocalMode()

    private fun isLocalMode(): Boolean =
        !BuildConfig.ENABLE_GATEWAY_RPC ||
                Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2] ==
                Prefs.RPC_CONNECTION_METHOD_LOCAL

    /**
     * Resolves the active credential for the current connection mode.
     *
     * Token-free sessions are permitted ONLY when the connection method is LOCAL and a
     * valid appId is present. Gateway/OAuth2 modes require a non-blank token.
     */
    private fun selectRoundRobinCredential(candidates: List<OAuthAppCredential>): OAuthAppCredential? {
        val now = System.currentTimeMillis()
        quarantinedIndices.entries.removeIf { it.value <= now }
        val healthy = candidates.filter { !quarantinedIndices.containsKey(it.index) }
        val pool = healthy.ifEmpty { candidates }
        if (pool.isEmpty()) return null
        val idx = Math.floorMod(roundRobinCounter.getAndIncrement(), pool.size)
        return pool[idx]
    }

    fun quarantineCredential(index: Int, cooldownMs: Long = 300_000L) {
        quarantinedIndices[index] = System.currentTimeMillis() + cooldownMs
    }

    private fun firstConfiguredCredential(): OAuthAppCredential? {
        val localAppId = resolveLocalAppId()

        // OAuth2 apps first (token-based) with quarantine-aware round-robin.
        selectRoundRobinCredential(Prefs.getConfiguredOAuthApps())?.let { return it }

        // Local IPC: token-free credential with the configured appId when local mode is active
        // or when no token is configured so binder IPC can still bind without blocking.
        if ((isLocalMode() || mainToken().isBlank()) && localAppId.isNotBlank()) {
            return OAuthAppCredential(
                index = 0,
                token = "",
                appId = localAppId,
            )
        }

        // Fallback to main token (OAuth2 / legacy) for non-local modes.
        val token = mainToken()
        return OAuthAppCredential(
            index = 1,
            token = token,
            appId = DEFAULT_OAUTH_APP_ID_1,
        ).takeIf { hasAuthCredential(it.token) }
    }

    private fun resolveLocalAppId(): String = appIdPool().firstOrNull() ?: ""

    /**
     * Resolves the primary account/session token across supported token keys,
     * skipping blank values so fallback token sources remain reachable.
     */
    private fun mainToken(): String {
        val isGateway = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2] ==
            Prefs.RPC_CONNECTION_METHOD_GATEWAY
        // Gateway mode must send the user token from its own key first. A stale OAuth2 token in
        // Prefs.TOKEN would otherwise win and be rejected at IDENTIFY (4004).
        val gatewayFirst = Prefs[Prefs.GATEWAY_USER_TOKEN, ""].trim().takeIf { it.isNotEmpty() }
        return if (isGateway) {
            gatewayFirst.orEmpty()
        } else {
            Prefs[Prefs.TOKEN, ""].trim().takeIf { it.isNotEmpty() }
                ?: gatewayFirst
                ?: Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""].trim()
        }
    }

    private fun appIdPool(): List<String> = (
            Prefs.getConfiguredOAuthApps().map { it.appId } +
                    listOf(
                        DEFAULT_OAUTH_APP_ID_1,
                        DEFAULT_OAUTH_APP_ID_2,
                        DEFAULT_OAUTH_APP_ID_3,
                        // 4th distinct ID so all four built-in RPC types (Media, Manual,
                        // Custom, App Detection) can display simultaneously in local mode.
                        Constants.APPLICATION_ID,
                    )
            ).filter { it.isNotBlank() }.distinct()

    private fun assignAppIdLocked(instanceId: String): String {
        appIdAssignments[instanceId]?.let { return it }
        val pool = appIdPool()
        if (pool.isEmpty()) return Constants.APPLICATION_ID
        val used = appIdAssignments.values.toSet()
        val appId = pool.firstOrNull { it !in used }
            ?: pool[appIdAssignments.size % pool.size]
        appIdAssignments[instanceId] = appId
        return appId
    }

    private fun builtInInstanceId(slotId: String): String = when (slotId) {
        SLOT_MEDIA -> RPC_INSTANCE_MEDIA
        SLOT_CUSTOM -> RPC_INSTANCE_CUSTOM
        SLOT_MANUAL -> RPC_INSTANCE_MANUAL
        SLOT_APP_DETECTION -> INSTANCE_APP_DETECTION
        else -> "slot_$slotId"
    }

    private fun slotIdForType(type: String): String? = when (type) {
        "media_rpc" -> SLOT_MEDIA
        "custom_rpc" -> SLOT_CUSTOM
        "manual_rpc" -> SLOT_MANUAL
        "app_detection_rpc" -> SLOT_APP_DETECTION
        else -> null
    }

    private fun slotIdForBuiltInInstance(instanceId: String): String? = when (instanceId) {
        RPC_INSTANCE_MEDIA -> SLOT_MEDIA
        RPC_INSTANCE_CUSTOM -> SLOT_CUSTOM
        RPC_INSTANCE_MANUAL -> SLOT_MANUAL
        INSTANCE_APP_DETECTION -> SLOT_APP_DETECTION
        else -> null
    }

    /**
     * Creates the transport for a session. When the user selects the local
     * connection method (or in Play builds), presence is delivered through Discord's
     * installed app over binder IPC (no token). Otherwise the remote gateway socket is used.
     */
    private fun createSocket(
        credential: OAuthAppCredential,
        instanceId: String,
        appId: String,
    ): DiscordWebSocket {
        if (isLocalMode()) {
            return LocalDiscordWebSocket(
                context,
                appId,
                logTag = socketLogTag(instanceId, Prefs.RPC_CONNECTION_METHOD_LOCAL),
            )
        }

        val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]
        val rawToken = if (connectionMethod == Prefs.RPC_CONNECTION_METHOD_GATEWAY) {
            mainToken().ifBlank { credential.token }
        } else {
            credential.token
        }
        val token = Prefs.formatIdentifyToken(rawToken)
        // Prefs[key] returns a non-nullable String; use ifBlank so blank values fall back.
        val platformValue: String = Prefs[Prefs.MANUAL_RPC_PLATFORM, DEFAULT_PLATFORM].ifBlank { DEFAULT_PLATFORM }

        val profile = if (connectionMethod == Prefs.RPC_CONNECTION_METHOD_GATEWAY) {
            val (browser, os, _) = PlatformIcons.spoofIdentifyProperties(platformValue)
            ClientIdentityProfile(
                os = os,
                operatingSystem = if (os.equals("Android", ignoreCase = true)) "android" else "windows",
                systemVersion = if (os.equals("Android", ignoreCase = true)) "14" else "10.0.19041",
                browser = browser,
                device = "${credential.appId}-$instanceId",
                clientVersion = DEFAULT_CLIENT_VERSION,
                clientBuildNumber = DEFAULT_CLIENT_BUILD_NUMBER,
            )
        } else {
            ClientIdentityProfile.desktopDefault(
                clientVersion = DEFAULT_CLIENT_VERSION,
                clientBuildNumber = DEFAULT_CLIENT_BUILD_NUMBER,
            )
        }

        return DiscordWebSocketImpl(
            token = token,
            logger = logger,
            identifyProfile = profile,
            externalScope = this,
            trackAsPrimaryInstance = false,
            isOnlineState = networkMonitor.isOnline,
            logTag = socketLogTag(instanceId, connectionMethod),
        ).apply {
            onCustomStatusChanged = { status ->
                _liveCustomStatus.value = status?.takeIf { it.isNotBlank() }
            }
            refreshIdentifyProperties(token, profile)
        }
    }

    /** Stops all active sessions and cancels the manager coroutine scope. */
    fun onDestroy() {
        stopAllSessions()
        // Wait briefly for close coroutines to start before cancelling the parent job.
        launch {
            withContext(NonCancellable) {
                job.cancel()
            }
        }
    }

    companion object {
        private const val DEFAULT_CLIENT_VERSION = "16.3.8"
        private const val DEFAULT_CLIENT_BUILD_NUMBER = 16388
        private const val DEFAULT_PLATFORM = "android"

        private const val SLOT_MEDIA = "1"
        private const val SLOT_CUSTOM = "2"
        private const val SLOT_MANUAL = "3"
        private const val SLOT_APP_DETECTION = "4"

        private const val INSTANCE_APP_DETECTION = "app_detection_rpc"
    }
}
