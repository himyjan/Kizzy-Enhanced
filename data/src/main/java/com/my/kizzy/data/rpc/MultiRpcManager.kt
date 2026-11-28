package com.my.kizzy.data.rpc

import com.my.kizzy.domain.interfaces.Logger
import com.my.kizzy.domain.repository.KizzyRepository
import com.my.kizzy.preference.OAuthAppCredential
import com.my.kizzy.preference.Prefs
import com.my.kizzy.preference.Prefs.DEFAULT_OAUTH_APP_ID_1
import com.my.kizzy.preference.Prefs.DEFAULT_OAUTH_APP_ID_2
import com.my.kizzy.preference.Prefs.DEFAULT_OAUTH_APP_ID_3
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kizzy.gateway.DiscordWebSocketImpl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Manages Discord gateway connections and [KizzyRPC] sessions across slots and custom instances.
 *
 * Discord allows a single gateway socket per session key; isolating sockets per instance ID
 * prevents conflicting sessions from kicking each other offline.
 */
@Singleton
class MultiRpcManager @Inject constructor(
    private val kizzyRepository: KizzyRepository,
    private val logger: Logger,
) : CoroutineScope {

    private val job = SupervisorJob()
    override val coroutineContext = Dispatchers.IO + job

    private data class RpcGroup(
        val slotId: String,
        val instances: MutableMap<String, KizzyRPC> = LinkedHashMap(),
    )

    private data class BuiltSession(
        val rpc: KizzyRPC,
        val socket: DiscordWebSocketImpl,
    )

    private val lock = Any()
    private val groups = LinkedHashMap<String, RpcGroup>()
    private val customSessions = LinkedHashMap<String, BuiltSession>()
    private val appIdAssignments = LinkedHashMap<String, String>()

    /**
     * Returns the built-in [KizzyRPC] session for [slotId], creating the slot group if needed.
     */
    fun session(slotId: String): KizzyRPC? {
        val group = synchronized(lock) { groups[slotId] } ?: createGroup(slotId) ?: return null
        return synchronized(lock) { group.instances[builtInInstanceId(slotId)] }
    }

    /**
     * Returns the built-in [KizzyRPC] session for [slotId] only if the group already exists.
     */
    fun sessionWithoutBuiltIn(slotId: String): KizzyRPC? = synchronized(lock) {
        groups[slotId]?.instances?.get(builtInInstanceId(slotId))
    }

    /**
     * Returns or lazily creates a custom/home RPC session for [instanceId].
     */
    fun customSession(instanceId: String): KizzyRPC? {
        if (instanceId.isBlank()) return null
        synchronized(lock) {
            customSessions[instanceId]?.let { return it.rpc }
        }

        val instance = Prefs.getHomeRpcInstances().firstOrNull { it.id == instanceId } ?: return null
        val slotId = when (instance.type) {
            "custom_rpc" -> "2"
            "manual_rpc" -> "3"
            "media_rpc" -> "1"
            else -> return null
        }

        synchronized(lock) {
            groups[slotId]?.instances?.get(instanceId)?.let { return it }
            customSessions[instanceId]?.let { return it.rpc }
        }

        val credential = instance.oauthIndex.takeIf { it > 0 }
            ?.let { Prefs.getOAuthApp(it) }
            ?: credentialForSlot(slotId)
            ?: return null
        if (credential.token.isBlank()) return null

        val candidate = buildRpcInstance(
            instanceId = instanceId,
            credential = credential,
            explicitAppId = null,
        )
        val existing = synchronized(lock) {
            val current = customSessions[instanceId]
            if (current != null) {
                current
            } else {
                customSessions[instanceId] = candidate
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

    /**
     * Closes and removes a custom session for [instanceId].
     */
    fun closeCustomSession(instanceId: String) {
        val removed = synchronized(lock) {
            appIdAssignments.remove(instanceId)
            customSessions.remove(instanceId)
        } ?: return
        launch { closeRpcSafely(removed) }
    }

    /**
     * Returns true if any session in [slotId] currently has an active WebSocket connection.
     */
    fun isSessionActive(slotId: String): Boolean = synchronized(lock) {
        groups[slotId]?.instances?.values?.any { it.isRpcRunning() } == true
    }

    /**
     * Returns slot IDs that currently have at least one active session.
     */
    fun activeSlots(): List<String> = synchronized(lock) {
        groups.filterValues { group -> group.instances.values.any { it.isRpcRunning() } }
            .keys
            .toList()
    }

    /**
     * Adds an additional RPC instance under [slotId] using [oauthIndex] credentials when available.
     */
    fun addInstance(slotId: String, instanceId: String, oauthIndex: Int) {
        if (instanceId.isBlank()) return
        val group = synchronized(lock) { groups[slotId] } ?: createGroup(slotId) ?: return
        val index = slotIndex(slotId)
        val credential = Prefs.getOAuthApp(oauthIndex)
            ?: Prefs.getOAuthApp(index)
            ?: OAuthAppCredential(
                index = index,
                token = mainToken(),
                appId = defaultAppId(index),
            )
        if (credential.token.isBlank()) return

        synchronized(lock) {
            if (group.instances.containsKey(instanceId)) return
        }

        val candidate = buildRpcInstance(
            instanceId = instanceId,
            credential = credential,
            explicitAppId = null,
        )
        val added = synchronized(lock) {
            if (group.instances.containsKey(instanceId)) {
                appIdAssignments.remove(instanceId)
                false
            } else {
                group.instances[instanceId] = candidate.rpc
                true
            }
        }

        if (!added) {
            launch { closeRpcSafely(candidate) }
            return
        }
        launch { connectSocketSafely(candidate.socket, instanceId) }
    }

    /**
     * Removes and closes a single instance from [slotId].
     */
    fun removeInstance(slotId: String, instanceId: String) {
        val rpc = synchronized(lock) {
            appIdAssignments.remove(instanceId)
            groups[slotId]?.instances?.remove(instanceId)
        } ?: return
        launch { closeRpcSafely(rpc) }
    }

    /**
     * Returns the number of instances currently registered under [slotId].
     */
    fun instanceCount(slotId: String): Int = synchronized(lock) {
        groups[slotId]?.instances?.size ?: 0
    }

    /**
     * Returns true if [instanceId] is registered under [slotId].
     */
    fun hasInstance(slotId: String, instanceId: String): Boolean = synchronized(lock) {
        groups[slotId]?.instances?.containsKey(instanceId) == true
    }

    /**
     * Stops and removes all sessions belonging to [slotId].
     */
    fun stopSession(slotId: String) {
        val toClose = synchronized(lock) {
            val group = groups.remove(slotId) ?: return
            appIdAssignments.remove(builtInInstanceId(slotId))
            group.instances.keys.forEach { appIdAssignments.remove(it) }
            group.instances.values.toList()
        }
        toClose.forEach { rpc ->
            launch { closeRpcSafely(rpc) }
        }
    }

    /**
     * Stops all slot and custom sessions.
     */
    fun stopAllSessions() {
        val slotIds = synchronized(lock) { groups.keys.toList() }
        val customIds = synchronized(lock) { customSessions.keys.toList() }
        slotIds.forEach { stopSession(it) }
        customIds.forEach { closeCustomSession(it) }
    }

    /**
     * Initializes built-in slot groups for active instance IDs stored in preferences.
     */
    fun loadSessionsFromPrefs() {
        val activeTypes = Prefs.getActiveRpcInstanceIds()
        listOf("1", "2", "3").forEach { slot ->
            val builtInId = builtInInstanceId(slot)
            if (activeTypes.isEmpty() || builtInId in activeTypes) {
                createGroup(slot)
            }
        }
    }

    private fun buildRpcInstance(
        instanceId: String,
        credential: OAuthAppCredential,
        explicitAppId: String?,
    ): BuiltSession {
        val resolvedAppId = explicitAppId ?: synchronized(lock) { assignAppIdLocked(instanceId) }
        val socket = createSocket(credential, instanceId)
        val rpc = KizzyRPC(
            token = credential.token,
            kizzyRepository = kizzyRepository,
            discordWebSocket = socket,
            logger = logger,
            applicationId = resolvedAppId.takeIf { it.isNotBlank() },
        )
        return BuiltSession(rpc = rpc, socket = socket)
    }

    private suspend fun connectSocketSafely(socket: DiscordWebSocketImpl, instanceId: String) {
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
            // Best-effort presence clear before closing the gateway connection.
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
        val credential = credentialForSlot(slotId)
        if (credential == null || credential.token.isBlank()) return null

        val builtInId = builtInInstanceId(slotId)
        val candidate = buildRpcInstance(
            instanceId = builtInId,
            credential = credential,
            explicitAppId = credential.appId,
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

    private fun credentialForSlot(slotId: String): OAuthAppCredential? {
        val index = slotIndex(slotId)
        return Prefs.getOAuthApp(index)
            ?: Prefs.getConfiguredOAuthApps().firstOrNull()
            ?: OAuthAppCredential(index, mainToken(), defaultAppId(index))
                .takeIf { it.token.isNotBlank() }
    }

    private fun mainToken(): String = Prefs[Prefs.TOKEN, ""]
        .takeIf { it.isNotBlank() }
        ?: Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""]

    private fun slotIndex(slotId: String): Int = slotId.toIntOrNull() ?: 1

    private fun defaultAppId(index: Int): String = when (index) {
        2 -> DEFAULT_OAUTH_APP_ID_2
        3 -> DEFAULT_OAUTH_APP_ID_3
        else -> DEFAULT_OAUTH_APP_ID_1
    }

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

    private fun createSocket(credential: OAuthAppCredential, instanceId: String): DiscordWebSocketImpl {
        val token = Prefs.formatIdentifyToken(credential.token)
        return DiscordWebSocketImpl(
            token = token,
            logger = logger,
            identifyBrowser = "Discord Android",
            identifyOs = "Android",
            identifyDevice = "${credential.appId}-$instanceId",
        )
    }

    /**
     * Stops all managed sessions and cancels the manager's coroutine scope.
     */
    fun onDestroy() {
        stopAllSessions()
        job.cancel()
    }
}