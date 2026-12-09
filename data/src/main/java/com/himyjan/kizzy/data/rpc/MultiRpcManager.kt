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
import com.himyjan.kizzy.data.BuildConfig
import com.himyjan.kizzy.discord_ipc.LocalDiscordWebSocket
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.domain.repository.KizzyRepository
import com.himyjan.kizzy.preference.OAuthAppCredential
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.Prefs.DEFAULT_OAUTH_APP_ID_1
import com.himyjan.kizzy.preference.Prefs.DEFAULT_OAUTH_APP_ID_2
import com.himyjan.kizzy.preference.Prefs.DEFAULT_OAUTH_APP_ID_3
import com.himyjan.kizzy.preference.RPC_INSTANCE_CUSTOM
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kizzy.gateway.ClientIdentityProfile
import kizzy.gateway.DiscordWebSocket
import kizzy.gateway.DiscordWebSocketImpl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Manages isolated [KizzyRPC] instances and gateway WebSockets across slots, built-ins,
 * and user-created RPC clones so multiple activities can run without stomping each other.
 */
@Singleton
class MultiRpcManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val kizzyRepository: KizzyRepository,
    private val logger: Logger,
) : CoroutineScope {

    private val job = SupervisorJob()
    private val DEFAULT_CLIENT_VERSION = "16.3.8"
    private val DEFAULT_CLIENT_BUILD_NUMBER = 16388
    private val DEFAULT_PLATFORM = "android"

    override val coroutineContext = Dispatchers.IO + job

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

    /** Returns or lazily creates the built-in [KizzyRPC] session for [slotId]. */
    fun session(slotId: String): KizzyRPC? {
        val group = synchronized(lock) { groups[slotId] } ?: createGroup(slotId) ?: return null
        return synchronized(lock) { group.instances[builtInInstanceId(slotId)] }
    }

    /** Returns the built-in [KizzyRPC] session for [slotId] only if already created. */
    fun sessionWithoutBuiltIn(slotId: String): KizzyRPC? = synchronized(lock) {
        groups[slotId]?.instances?.get(builtInInstanceId(slotId))
    }

    /** Returns or lazily creates an isolated session for [instanceId]. */
    fun customSession(instanceId: String): KizzyRPC? {
        if (instanceId.isBlank()) return null
        synchronized(lock) {
            customSessions[instanceId]?.let { return it.rpc }
        }

        val instance = Prefs.getHomeRpcInstances().firstOrNull { it.id == instanceId } ?: return null
        val slotId = when (instance.type) {
            "media_rpc" -> "1"
            "manual_rpc" -> "2"
            "custom_rpc" -> "3"
            "app_detection_rpc" -> "4"
            else -> return null
        }

        synchronized(lock) {
            groups[slotId]?.instances?.get(instanceId)?.let { return it }
            customSessions[instanceId]?.let { return it.rpc }
        }

        val credential = instance.oauthIndex.takeIf { it > 0 }
            ?.let { Prefs.getOAuthApp(it) }
            ?: firstConfiguredCredential()
            ?: return null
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

        val existing = synchronized(lock) {
            val current = customSessions[instanceId]
            if (current != null) {
                current
            } else {
                customSessions[instanceId] = candidate
                instanceNameSuffixes[instanceId] = nameSuffix
                null
            }
        }

        if (existing != null) {
            launch { closeRpcSafely(candidate) }
            return existing.rpc
        }

        launch { connectSocketSafely(candidate.socket, instanceId) }
        return candidate.rpc
    }

    /** Returns or lazily creates an isolated session for `app_detection_rpc`. */
    fun appDetectionSession(): KizzyRPC? {
        // Play flavor has no Usage Access permission, so App Detection cannot run there.
        if (!BuildConfig.ENABLE_APP_DETECTION) {
            logger.w("MultiRpcManager", "App Detection is disabled in this flavor")
            return null
        }
        val instanceId = "app_detection_rpc"
        synchronized(lock) {
            customSessions[instanceId]?.let { return it.rpc }
        }

        val credential = firstConfiguredCredential() ?: return null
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

        val added = synchronized(lock) {
            if (customSessions.containsKey(instanceId)) {
                false
            } else {
                customSessions[instanceId] = candidate
                true
            }
        }

        if (!added) {
            launch { closeRpcSafely(candidate) }
            return customSessions[instanceId]?.rpc
        }

        launch { connectSocketSafely(candidate.socket, instanceId) }
        return candidate.rpc
    }

    /**
     * Closes and removes a built-in slot group so the next session(slotId) call
     * creates a fresh transport. Needed after logout: the old local-IPC client is
     * permanently closed and cannot be reused for a second login.
     */
    fun closeSessionGroup(slotId: String) {
        val removed = synchronized(lock) { groups.remove(slotId) } ?: return
        removed.instances.values.forEach { launch { closeRpcSafely(it) } }
    }

    /** Closes and removes an isolated session for [instanceId]. */
    fun closeCustomSession(instanceId: String) {
        val removed = synchronized(lock) {
            appIdAssignments.remove(instanceId)
            instanceNameSuffixes.remove(instanceId)
            releaseActivityNamesLocked(instanceId)
            customSessions.remove(instanceId)
        } ?: return
        launch { closeRpcSafely(removed) }
    }

    /** Returns or lazily creates an isolated session for built-in Custom RPC. */
    fun customRpcSession(): KizzyRPC? {
        val instanceId = RPC_INSTANCE_CUSTOM
        synchronized(lock) {
            customSessions[instanceId]?.let { return it.rpc }
            groups.values.firstOrNull { it.instances.containsKey(instanceId) }
                ?.instances?.get(instanceId)?.let { return it }
        }

        val credential = firstConfiguredCredential() ?: return null
        if (credential.appId.isBlank()) return null

        val candidate = buildRpcInstance(
            instanceId = instanceId,
            credential = credential,
            // Built-in Custom RPC must get its own Discord application ID so it can
            // coexist with Media RPC / Manual RPC instead of collapsing to one activity.
            explicitAppId = null,
            pinIdentity = true,
        )

        val added = synchronized(lock) {
            if (customSessions.containsKey(instanceId)) {
                false
            } else {
                customSessions[instanceId] = candidate
                true
            }
        }

        if (!added) {
            launch { closeRpcSafely(candidate) }
            return customSessions[instanceId]?.rpc
        }

        launch { connectSocketSafely(candidate.socket, instanceId) }
        return candidate.rpc
    }

    /** Returns `true` if any session in [slotId] currently has an active WebSocket connection. */
    fun isSessionActive(slotId: String): Boolean = synchronized(lock) {
        groups[slotId]?.instances?.values?.any { it.isRpcRunning() } == true
    }

    /** Returns slot IDs that currently have at least one active session. */
    fun activeSlots(): List<String> = synchronized(lock) {
        groups.filterValues { group -> group.instances.values.any { it.isRpcRunning() } }
            .keys
            .toList()
    }

    /** Registers and connects an RPC instance under [slotId] using [oauthIndex] credentials when set. */
    fun addInstance(slotId: String, instanceId: String, oauthIndex: Int) {
        if (instanceId.isBlank()) return
        val group = synchronized(lock) { groups[slotId] } ?: createGroup(slotId) ?: return

        val credential = oauthIndex.takeIf { it > 0 }
            ?.let { Prefs.getOAuthApp(it) }
            ?: firstConfiguredCredential()
            ?: OAuthAppCredential(
                index = 1,
                token = mainToken(),
                appId = DEFAULT_OAUTH_APP_ID_1,
            )
        if (credential.token.isBlank()) return

        val homeInstance = Prefs.getHomeRpcInstances().firstOrNull { it.id == instanceId }
        val label = homeInstance?.label
        val nameSuffix = if (instanceId == builtInInstanceId(slotId) || label.isNullOrBlank()) {
            ""
        } else {
            " • $label"
        }

        synchronized(lock) {
            if (group.instances.containsKey(instanceId)) return
        }

        val candidate = buildRpcInstance(
            instanceId = instanceId,
            credential = credential,
            explicitAppId = homeInstance?.appId?.takeIf { it.isNotBlank() },
            pinIdentity = true,
        )

        val added = synchronized(lock) {
            if (group.instances.containsKey(instanceId)) {
                false
            } else {
                group.instances[instanceId] = candidate.rpc
                instanceNameSuffixes[instanceId] = nameSuffix
                true
            }
        }

        if (!added) {
            launch { closeRpcSafely(candidate) }
            return
        }
        launch { connectSocketSafely(candidate.socket, instanceId) }
    }

    /** Removes and closes a single instance from [slotId]. */
    fun removeInstance(slotId: String, instanceId: String) {
        val rpc = synchronized(lock) {
            appIdAssignments.remove(instanceId)
            instanceNameSuffixes.remove(instanceId)
            releaseActivityNamesLocked(instanceId)
            groups[slotId]?.instances?.remove(instanceId)
        } ?: return
        launch { closeRpcSafely(rpc) }
    }

    /** Returns the number of instances currently registered under [slotId]. */
    fun instanceCount(slotId: String): Int = synchronized(lock) {
        groups[slotId]?.instances?.size ?: 0
    }

    /** Returns `true` if [instanceId] is registered under [slotId]. */
    fun hasInstance(slotId: String, instanceId: String): Boolean = synchronized(lock) {
        groups[slotId]?.instances?.containsKey(instanceId) == true
    }

    /** Stops and removes all sessions belonging to [slotId]. */
    fun stopSession(slotId: String) {
        val toClose = synchronized(lock) {
            val group = groups.remove(slotId) ?: return
            val builtInId = builtInInstanceId(slotId)
            appIdAssignments.remove(builtInId)
            instanceNameSuffixes.remove(builtInId)
            releaseActivityNamesLocked(builtInId)
            group.instances.keys.forEach { id ->
                appIdAssignments.remove(id)
                instanceNameSuffixes.remove(id)
                releaseActivityNamesLocked(id)
            }
            group.instances.values.toList()
        }
        toClose.forEach { rpc ->
            launch { closeRpcSafely(rpc) }
        }
    }

    /** Stops all slot and custom sessions. */
    fun stopAllSessions() {
        val slotIds = synchronized(lock) { groups.keys.toList() }
        val customIds = synchronized(lock) { customSessions.keys.toList() }
        slotIds.forEach { stopSession(it) }
        customIds.forEach { closeCustomSession(it) }
    }

    /** Initializes built-in slot groups for active instance IDs stored in preferences. */
    fun loadSessionsFromPrefs() {
        val activeTypes = Prefs.getActiveRpcInstanceIds()
        if (activeTypes.isEmpty()) return
        listOf("1", "3").forEach { slot ->
            if (builtInInstanceId(slot) in activeTypes) {
                createGroup(slot)
            }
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
        val formattedToken = Prefs.formatIdentifyToken(credential.token)
        val socket = createSocket(credential, instanceId, resolvedAppId)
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

    private suspend fun connectSocketSafely(socket: DiscordWebSocket, instanceId: String) {
        try {
            socket.connect()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w("MultiRpcManager", "Failed to connect socket for $instanceId: ${e.message}")
        }
    }

    private suspend fun closeRpcSafely(session: BuiltSession) {
        closeRpcSafely(session.rpc)
    }

    private suspend fun closeRpcSafely(rpc: KizzyRPC) {
        try {
            rpc.clearPresence()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort clear before closing the socket.
        }
        try {
            rpc.closeRPC()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Ignore close errors during teardown.
        }
    }

    private fun createGroup(slotId: String): RpcGroup? {
        synchronized(lock) {
            groups[slotId]?.let { return it }
        }
        val credential = firstConfiguredCredential() ?: return null
        if (credential.appId.isBlank()) return null

        val builtInId = builtInInstanceId(slotId)
        // Built-in RPC instances must each get their own Discord application ID so multiple
        // presences (e.g. Media RPC + Manual RPC) can show simultaneously instead of
        // Discord collapsing them to a single activity per application_id.
        // Local mode: pass the credential's appId directly so LocalDiscordWebSocket binds
        // to the correct Discord application. Remote modes: let assignAppIdLocked() pick
        // from the pool as before.
        val explicitAppId = if (Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2] ==
            Prefs.RPC_CONNECTION_METHOD_LOCAL) credential.appId else null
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
            launch { closeRpcSafely(candidate) }
            return created.first
        }

        launch { connectSocketSafely(candidate.socket, builtInId) }
        return created.first
    }

    /**
     * Resolves the active credential for the current connection mode.
     *
     * Best practice: token-free sessions are permitted ONLY when the connection
     * method is LOCAL and a valid appId is present. Gateway/OAuth2 modes still
     * require a non-blank token.
     */
    private fun firstConfiguredCredential(): OAuthAppCredential? {
        val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]
        val localAppId = resolveLocalAppId()

        // OAuth2 apps first (token-based).
        Prefs.getConfiguredOAuthApps().firstOrNull()?.let {
            return OAuthAppCredential(index = it.index, token = it.token, appId = it.appId)
        }

        // Local mode: token-free credential with the configured appId.
        if (connectionMethod == Prefs.RPC_CONNECTION_METHOD_LOCAL && localAppId.isNotBlank()) {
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
        ).takeIf { it.token.isNotBlank() }
    }

    /**
     * Resolves the local Discord application ID from preferences.
     * Returns blank when no local appId is configured.
     */
    private fun resolveLocalAppId(): String {
        return appIdPool().firstOrNull() ?: ""
    }
    private fun mainToken(): String = Prefs[Prefs.TOKEN, ""]
        .takeIf { it.isNotBlank() }
        ?: Prefs[Prefs.GATEWAY_USER_TOKEN, ""]
        ?: Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""]

    private fun appIdPool(): List<String> = (
        Prefs.getConfiguredOAuthApps().map { it.appId } +
            listOf(
                DEFAULT_OAUTH_APP_ID_1,
                DEFAULT_OAUTH_APP_ID_2,
                DEFAULT_OAUTH_APP_ID_3,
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
        "1" -> "media_rpc"
        "2" -> "custom_rpc"
        "3" -> "manual_rpc"
        else -> "slot_$slotId"
    }

    /**
     * Creates the transport for a session. When the user selects the local
     * connection method, presence is delivered through Discord's installed app
     * over binder IPC (no token). Otherwise the remote gateway socket is used.
     */
    private fun createSocket(credential: OAuthAppCredential, instanceId: String, appId: String): DiscordWebSocket {
        // Play flavor disables Gateway RPC (BuildConfig.ENABLE_GATEWAY_RPC=false). Force local
        // binder IPC so Play builds never connect to Discord's Gateway WebSocket (selfbot behavior).
        // GitHub flavor keeps the user-selected connection method (oauth/gateway/local).
        if (!BuildConfig.ENABLE_GATEWAY_RPC ||
            Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2] ==
                Prefs.RPC_CONNECTION_METHOD_LOCAL
        ) {
            return LocalDiscordWebSocket(
                context,
                appId,
                logTag = socketLogTag(instanceId, Prefs.RPC_CONNECTION_METHOD_LOCAL),
            )
        }

        val token = Prefs.formatIdentifyToken(credential.token)

        val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]
        val platformValue: String = Prefs[Prefs.MANUAL_RPC_PLATFORM] ?: DEFAULT_PLATFORM

        // Build a coherent DiscordClientIdentityProfile for Gateway RPC connections.
        // OAuth2 / Local connections do not send a spoofed IDENTIFY, so they fall back
        // to the socket defaults (Discord Client / Windows / ktor).
        val profile = if (connectionMethod == Prefs.RPC_CONNECTION_METHOD_GATEWAY) {
            val (browser, os, spooferDevice) = PlatformIcons.spoofIdentifyProperties(platformValue)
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
            logTag = socketLogTag(instanceId, connectionMethod),
        ).apply {
            refreshIdentifyProperties(token, profile)
        }
    }

    /** Stops all active sessions and cancels the manager coroutine scope. */
    fun onDestroy() {
        stopAllSessions()
        job.cancel()
    }
}