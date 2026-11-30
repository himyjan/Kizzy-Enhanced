package com.my.kizzy.data.rpc

import com.my.kizzy.domain.interfaces.Logger
import com.my.kizzy.domain.repository.KizzyRepository
import com.my.kizzy.preference.OAuthAppCredential
import com.my.kizzy.preference.Prefs
import com.my.kizzy.preference.Prefs.DEFAULT_OAUTH_APP_ID_1
import com.my.kizzy.preference.Prefs.DEFAULT_OAUTH_APP_ID_2
import com.my.kizzy.preference.Prefs.DEFAULT_OAUTH_APP_ID_3
import com.my.kizzy.preference.RPC_INSTANCE_CUSTOM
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
 * Manages Discord gateway connections and independent [KizzyRPC] sessions across slots and clones.
 *
 * Isolating sockets and credentials per [instanceId] lets multiple built-in and clone RPCs run
 * concurrently without kicking each other offline or clobbering each other's session state[cite: 11].
 */
@Singleton
class MultiRpcManager @Inject constructor(
    private val kizzyRepository: KizzyRepository,
    private val logger: Logger,
) : CoroutineScope {

    // SupervisorJob ensures a single failing session does not cancel the manager or sibling sessions.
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

    // Guards groups, customSessions, and appIdAssignments against concurrent map mutations[cite: 11].
    private val lock = Any()
    private val groups = LinkedHashMap<String, RpcGroup>()
    private val customSessions = LinkedHashMap<String, BuiltSession>()
    private val appIdAssignments = LinkedHashMap<String, String>()
    /** Distinct name suffix per instance (e.g. " • Clone 1") so Discord renders clones separately. */
    private val instanceNameSuffixes = LinkedHashMap<String, String>()

    /**
     * Returns the stored name suffix for [instanceId], or empty string if none.
     * Presence builders can append this to the activity name so Discord shows
     * each clone as a separate activity (e.g. "Media RPC • Clone 1").
     */
    fun instanceNameSuffix(instanceId: String): String =
        synchronized(lock) { instanceNameSuffixes[instanceId] ?: "" }

    /**
     * Returns the built-in [KizzyRPC] session for [slotId], creating the slot group if needed[cite: 11].
     */
    fun session(slotId: String): KizzyRPC? {
        val group = synchronized(lock) { groups[slotId] } ?: createGroup(slotId) ?: return null
        return synchronized(lock) { group.instances[builtInInstanceId(slotId)] }
    }

    /**
     * Returns the built-in [KizzyRPC] session for [slotId] only if the group already exists[cite: 11].
     */
    fun sessionWithoutBuiltIn(slotId: String): KizzyRPC? = synchronized(lock) {
        groups[slotId]?.instances?.get(builtInInstanceId(slotId))
    }

    /**
     * Returns or lazily creates an independent session for [instanceId][cite: 11].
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
        val slotIndex = slotId.toIntOrNull() ?: 1

        synchronized(lock) {
            groups[slotId]?.instances?.get(instanceId)?.let { return it }
            customSessions[instanceId]?.let { return it.rpc }
        }

        // Prefer the slot's own OAuth2 app (slot 1 -> app 1, slot 2 -> app 2,
        // slot 3 -> app 3). Fall back to the first configured app when that
        // slot has none configured, so all RPC types still work with a single
        // OAuth2 app. Clones also get a unique Discord application ID via
        // [appIdPool] so Discord never merges them with another RPC.
        val credential = instance.oauthIndex.takeIf { it > 0 }
            ?.let { Prefs.getOAuthApp(it) }
            ?: Prefs.getOAuthApp(slotIndex)
            ?: firstConfiguredCredential()
            ?: return null
        if (credential.token.isBlank()) return null

        // Give each clone a distinct suffix so Discord renders them as separate
        // activities instead of merging identical titles.
        val label = instance.label.takeIf { it.isNotBlank() }
        val nameSuffix = if (instanceId == builtInInstanceId(slotId) || label.isNullOrBlank()) {
            ""
        } else {
            " • $label"
        }

        val candidate = buildRpcInstance(
            instanceId = instanceId,
            credential = credential,
            // Use the clone's own app ID when set; otherwise auto-assign a unique
            // one so Discord does not merge this clone with another RPC.
            explicitAppId = instance.appId.takeIf { it.isNotBlank() },
            pinIdentity = true,
        )

        // Double-check under lock so only one thread registers a newly built session for instanceId[cite: 11].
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

        // Discard duplicate candidate outside the lock if another thread won the race.
        if (existing != null) {
            launch { closeRpcSafely(candidate) }
            return existing.rpc
        }

        launch { connectSocketSafely(candidate.socket, instanceId) }
        return candidate.rpc
    }

    /**
     * Returns or lazily creates an independent session for app detection RPC.
     *
     * Slot assignment is dynamic: uses any already-configured OAuth2 app so
     * App Detection gets its own Discord application ID when multiple apps are
     * configured, and falls back to the single configured app (or the main
     * account token) when only one is available. App Detection never steals
     * slot 4 from another RPC type.
     */
    fun appDetectionSession(): KizzyRPC? {
        val instanceId = "app_detection_rpc"
        synchronized(lock) {
            customSessions[instanceId]?.let { return it.rpc }
        }

        // Dynamic slot assignment: prefer any configured OAuth app.
        // If only one app is configured, all RPC types share it.
        // Fall back to the main account token when no OAuth app exists.
        val credential = firstConfiguredCredential() ?: return null
        if (credential.token.isBlank()) {
            logger.w("MultiRpcManager", "App detection session: no OAuth token available — configure an OAuth2 app or legacy token")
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
     * Closes and removes an independent session for [instanceId][cite: 11].
     */
    fun closeCustomSession(instanceId: String) {
        val removed = synchronized(lock) {
            appIdAssignments.remove(instanceId)
            customSessions.remove(instanceId)
        } ?: return
        launch { closeRpcSafely(removed) }
    }

    /**
     * Returns or lazily creates an independent session for built-in Custom RPC.
     * Uses slot "2" credentials but without requiring home instance registration.
     */
    fun customRpcSession(): KizzyRPC? {
        val instanceId = RPC_INSTANCE_CUSTOM
        synchronized(lock) {
            customSessions[instanceId]?.let { return it.rpc }
            // Reuse a built-in custom session if a slot group was created earlier,
            // otherwise two sockets would identify with the same account and
            // Discord would keep replacing our presence.
            groups.values.firstOrNull { it.instances.containsKey(instanceId) }
                ?.instances?.get(instanceId)?.let { return it }
        }

        // Built-in Custom RPC uses slot 2's OAuth2 app, falling back to the
        // first configured app when slot 2 has none configured.
        val credential = Prefs.getOAuthApp(2)
            ?: firstConfiguredCredential()
            ?: return null
        if (credential.token.isBlank()) return null

        val candidate = buildRpcInstance(
            instanceId = instanceId,
            credential = credential,
            explicitAppId = credential.appId.takeIf { it.isNotBlank() },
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
     * Returns true if any session in [slotId] currently has an active WebSocket connection[cite: 11].
     */
    fun isSessionActive(slotId: String): Boolean = synchronized(lock) {
        groups[slotId]?.instances?.values?.any { it.isRpcRunning() } == true
    }

    /**
     * Returns slot IDs that currently have at least one active session[cite: 11].
     */
    fun activeSlots(): List<String> = synchronized(lock) {
        groups.filterValues { group -> group.instances.values.any { it.isRpcRunning() } }
            .keys
            .toList()
    }

    /**
     * Adds an independent RPC instance under [slotId] using [oauthIndex] credentials when available[cite: 11].
     */
    fun addInstance(slotId: String, instanceId: String, oauthIndex: Int) {
        if (instanceId.isBlank()) return
        val group = synchronized(lock) { groups[slotId] } ?: createGroup(slotId) ?: return
        val slotIndex = slotId.toIntOrNull() ?: 1
        // Prefer the slot's own OAuth2 app (slot 1 -> app 1, slot 2 -> app 2,
        // slot 3 -> app 3). Fall back to the first configured app when that
        // slot has none configured.
        val credential = oauthIndex.takeIf { it > 0 }
            ?.let { Prefs.getOAuthApp(it) }
            ?: Prefs.getOAuthApp(slotIndex)
            ?: firstConfiguredCredential()
            ?: OAuthAppCredential(
                index = 1,
                token = mainToken(),
                appId = DEFAULT_OAUTH_APP_ID_1,
            )
        if (credential.token.isBlank()) return

        val label = Prefs.getHomeRpcInstances().firstOrNull { it.id == instanceId }?.label
        // Give each clone a distinct suffix so Discord renders them as separate
        // activities instead of merging identical titles. Built-ins keep their
        // canonical name; clones append their label (e.g. "Media RPC • Clone 1").
        val nameSuffix = if (instanceId == builtInInstanceId(slotId) || label.isNullOrBlank()) {
            ""
        } else {
            " • $label"
        }

        synchronized(lock) {
            if (group.instances.containsKey(instanceId)) return
        }

        val instanceAppId = Prefs.getHomeRpcInstances()
            .firstOrNull { it.id == instanceId }
            ?.appId
            ?.takeIf { it.isNotBlank() }
        val candidate = buildRpcInstance(
            instanceId = instanceId,
            credential = credential,
            // Use the clone's own app ID when set; otherwise auto-assign a unique
            // one so Discord does not merge this clone with another RPC.
            explicitAppId = instanceAppId,
            pinIdentity = true,
        )
        val added = synchronized(lock) {
            if (group.instances.containsKey(instanceId)) {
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

        // Store the distinct suffix so presence/payload builders can append it
        // to the activity name (e.g. "YouTube Music • Clone 1").
        instanceNameSuffixes[instanceId] = nameSuffix
    }

    /**
     * Removes and closes a single instance from [slotId][cite: 11].
     */
    fun removeInstance(slotId: String, instanceId: String) {
        val rpc = synchronized(lock) {
            appIdAssignments.remove(instanceId)
            groups[slotId]?.instances?.remove(instanceId)
        } ?: return
        launch { closeRpcSafely(rpc) }
    }

    /**
     * Returns the number of instances currently registered under [slotId][cite: 11].
     */
    fun instanceCount(slotId: String): Int = synchronized(lock) {
        groups[slotId]?.instances?.size ?: 0
    }

    /**
     * Returns true if [instanceId] is registered under [slotId][cite: 11].
     */
    fun hasInstance(slotId: String, instanceId: String): Boolean = synchronized(lock) {
        groups[slotId]?.instances?.containsKey(instanceId) == true
    }

    /**
     * Stops and removes all sessions belonging to [slotId][cite: 11].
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
     * Stops all slot and custom sessions[cite: 11].
     */
    fun stopAllSessions() {
        val slotIds = synchronized(lock) { groups.keys.toList() }
        val customIds = synchronized(lock) { customSessions.keys.toList() }
        slotIds.forEach { stopSession(it) }
        customIds.forEach { closeCustomSession(it) }
    }

    /**
     * Initializes built-in slot groups for active instance IDs stored in preferences[cite: 11].
     */
    fun loadSessionsFromPrefs() {
        val activeTypes = Prefs.getActiveRpcInstanceIds()
        // Only reconnect instances that are actually active. Creating groups for an
        // empty set used to open gateway sessions for media/manual/custom even when
        // no RPC was enabled, and slot "2" duplicated the custom_rpc socket that
        // customRpcSession() already owns (two sessions per account => Discord
        // replaces one presence with the other in a loop).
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
        // Resolve and register the app ID atomically under lock so concurrent
        // instances cannot pick the same application_id from the pool. Discord
        // merges activities that share an application_id, so distinct instances
        // must have distinct app IDs to show up as separate RPCs.
        val resolvedAppId = synchronized(lock) {
            val appId = explicitAppId?.takeIf { it.isNotBlank() } ?: assignAppIdLocked(instanceId)
            appIdAssignments[instanceId] = appId
            appId
        }
        val formattedToken = Prefs.formatIdentifyToken(credential.token)
        val socket = createSocket(credential, instanceId)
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
            // Best-effort presence clear before closing the gateway connection[cite: 11].
        }
        try {
            rpc.closeRPC()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Ignore close errors during teardown[cite: 11].
        }
    }

    private fun createGroup(slotId: String): RpcGroup? {
        synchronized(lock) {
            groups[slotId]?.let { return it }
        }
        val slotIndex = slotId.toIntOrNull() ?: 1
        // Prefer the slot's own OAuth2 app (slot 1 -> app 1, slot 2 -> app 2,
        // slot 3 -> app 3). Fall back to the first configured app when that
        // slot has none configured.
        val credential = Prefs.getOAuthApp(slotIndex)
            ?: firstConfiguredCredential()
            ?: return null
        if (credential.token.isBlank()) return null

        val builtInId = builtInInstanceId(slotId)
        val candidate = buildRpcInstance(
            instanceId = builtInId,
            credential = credential,
            // Use the configured app's own app ID so Discord identifies this
            // instance with the right application. All slots share the same
            // first configured app; each instance gets a unique Discord
            // application ID assignment via appIdPool().
            explicitAppId = credential.appId.takeIf { it.isNotBlank() },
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
     * Returns the first configured OAuth2 application credential, or falls back
     * to the main account token. All RPC types (built-in and clone) use this
     * same credential when no per-instance oauthIndex is assigned — so if only
     * one OAuth2 app is configured, every RPC type shares it, and each instance
     * still gets its own Discord application ID via [appIdPool].
     */
    private fun firstConfiguredCredential(): OAuthAppCredential? =
        Prefs.getConfiguredOAuthApps().firstOrNull()?.let {
            OAuthAppCredential(index = it.index, token = it.token, appId = it.appId)
        } ?: OAuthAppCredential(
            index = 1,
            token = mainToken(),
            appId = DEFAULT_OAUTH_APP_ID_1,
        ).takeIf { it.token.isNotBlank() }

    private fun mainToken(): String = Prefs[Prefs.TOKEN, ""]
        .takeIf { it.isNotBlank() }
        ?: Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""]

    private fun appIdPool(): List<String> = (
            Prefs.getConfiguredOAuthApps().map { it.appId } +
                    listOf(
                        DEFAULT_OAUTH_APP_ID_1,
                        DEFAULT_OAUTH_APP_ID_2,
                        DEFAULT_OAUTH_APP_ID_3,
                    )
            ).filter { it.isNotBlank() }.distinct()

    // Rotate through distinct app IDs across instances when no explicit app ID is provided[cite: 11].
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

    // Keep clone/slot sockets non-primary so they do not overwrite the primary socket reference,
    // and pass `token = ...` to match DiscordWebSocketImpl.refreshIdentifyProperties's parameter name.
    private fun createSocket(credential: OAuthAppCredential, instanceId: String): DiscordWebSocketImpl {
        val token = Prefs.formatIdentifyToken(credential.token)
        val browser = "Discord Android"
        val os = "Android"
        val device = "${credential.appId}-$instanceId"
        return DiscordWebSocketImpl(
            token = token,
            logger = logger,
            identifyBrowser = browser,
            identifyOs = os,
            identifyDevice = device,
            externalScope = this,
            trackAsPrimaryInstance = false,
            logTag = "OAuth2RPC[$instanceId]",
        ).apply {
            refreshIdentifyProperties(
                token = token,
                browser = browser,
                os = os,
                device = device,
            )
        }
    }

    /**
     * Stops all managed sessions and cancels the manager's coroutine scope[cite: 11].
     */
    fun onDestroy() {
        stopAllSessions()
        job.cancel()
    }
}