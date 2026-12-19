package com.himyjan.kizzy.feature_profile.ui.user

import kizzy.gateway.DiscordWebSocketImpl

import android.app.Service
import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.himyjan.kizzy.data.rpc.Constants
import com.himyjan.kizzy.data.rpc.LastPresence
import com.himyjan.kizzy.data.rpc.MultiRpcManager
import com.himyjan.kizzy.domain.model.Resource
import com.himyjan.kizzy.domain.model.rpc.RpcConfig
import com.himyjan.kizzy.domain.model.user.User
import com.himyjan.kizzy.domain.use_case.get_user.GetUserUseCase
import com.himyjan.kizzy.feature_profile.fetchDiscordUser
import com.himyjan.kizzy.feature_profile.fetchDiscordUserProfile
import com.himyjan.kizzy.feature_profile.fetchUserInfo
import com.himyjan.kizzy.feature_profile.persistDiscordUser
import com.himyjan.kizzy.feature_rpc_base.RpcManager
import com.himyjan.kizzy.feature_rpc_base.RpcManager.RpcType
import com.himyjan.kizzy.feature_rpc_base.security.KizzyStateRepository
import com.himyjan.kizzy.feature_rpc_base.services.AppDetectionRpcService
import com.himyjan.kizzy.feature_rpc_base.services.CustomRpcService
import com.himyjan.kizzy.feature_rpc_base.services.DiscordOAuth2RpcService
import com.himyjan.kizzy.feature_rpc_base.services.ManualRpcService
import com.himyjan.kizzy.feature_rpc_base.services.MediaRpcService
import com.himyjan.kizzy.data.work.WorkManagerHelper
import com.himyjan.kizzy.preference.Prefs
import com.himyjan.kizzy.preference.Prefs.ENABLE_PROFILE_WIDGETS
import com.himyjan.kizzy.preference.RPC_INSTANCE_APP_DETECTION
import com.himyjan.kizzy.preference.WidgetPrefs
import com.himyjan.kizzy.preference.RPC_INSTANCE_CUSTOM
import com.himyjan.kizzy.preference.RPC_INSTANCE_MANUAL
import com.himyjan.kizzy.preference.RPC_INSTANCE_MEDIA
import dagger.hilt.android.lifecycle.HiltViewModel
import jakarta.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import org.slf4j.Logger
import kotlin.time.Clock
import org.slf4j.LoggerFactory

/** Identity inputs observed from prefs, including token-free local IPC login state. */
private data class IdentitySnapshot(
    val token: String,
    val userId: String,
    val cachedJson: String,
    val localLogin: Boolean,
)

/**
 * ViewModel for the profile screen, coordinating authenticated Discord user state
 * and currently active/enabled RPC instance previews.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class UserViewModel @Inject constructor(
    private val getUserUseCase: GetUserUseCase,
    private val stateRepository: KizzyStateRepository,
    private val rpcManager: RpcManager,
    private val multiRpc: MultiRpcManager,
) : ViewModel() {

    private val logger: Logger = LoggerFactory.getLogger("UserViewModel")

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private val _state = MutableStateFlow<UserState>(UserState.Loading)
    val state: StateFlow<UserState> = _state.asStateFlow()

    // Tracks the active identity fetch so rapid preference changes cancel stale work.
    private var identityJob: Job? = null

    @Volatile
    private var lastIdentityKey: String? = null

    private companion object {
        // Refresh full user profile metadata at most once every 6 hours unless forced.
        const val IDENTITY_REFRESH_INTERVAL_MS = 6 * 60 * 60 * 1000L
    }

    init {
        observeLoginState()
        observeRpcState()
        observeLiveCustomStatus()

        // Seed initial RPC configs if state is already non-loading when init runs.
        val initialConfigs = currentRpcConfigs()
        when (val current = _state.value) {
            is UserState.Error -> _state.value = current.copy(rpcConfigs = initialConfigs)
            is UserState.LoadingCompleted -> _state.value = current.copy(rpcConfigs = initialConfigs)
            UserState.Loading -> Unit
        }
    }

    /**
     * Reacts to changes in auth tokens, user ID, and cached profile JSON.
     */
    private fun observeLoginState() {
        viewModelScope.launch {
            // prefsState starts as an empty map; without waiting for the disk
            // mirror a cold start looks like "no token" and sends the user to
            // login again even though the credentials are still stored.
            Prefs.awaitInitialized()
            Prefs.prefsState
                .map { prefMap ->
                    val token = (prefMap[Prefs.GATEWAY_USER_TOKEN] as? String).orEmpty().ifBlank {
                        (prefMap[Prefs.TOKEN] as? String).orEmpty().ifBlank {
                            (prefMap[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN] as? String).orEmpty()
                        }
                    }
                    val userId = (prefMap[Prefs.USER_ID] as? String).orEmpty()
                    val cached = (prefMap[Prefs.USER_DATA] as? String).orEmpty()
                    val localLogin = prefMap[Prefs.LOCAL_DISCORD_LOGGED_IN] as? Boolean == true
                    IdentitySnapshot(token, userId, cached, localLogin)
                }
                .distinctUntilChanged()
                .collect { (token, userId, cachedJson, localLogin) ->
                    val identityKey = "$token|$userId|$localLogin"
                    if (identityKey == lastIdentityKey) return@collect
                    lastIdentityKey = identityKey

                    identityJob?.cancel()
                    identityJob = launch {
                        loadIdentity(
                            token = token,
                            userId = userId,
                            cachedJson = cachedJson,
                            localLogin = localLogin,
                        )
                    }
                }
        }
    }

    /**
     * Fetches the user's profile bio in the background and merges it into cached and UI state.
     */
    private fun refreshBioInBackground(token: String, baseUser: User) {
        viewModelScope.launch {
            val bio = fetchDiscordUserProfile(token)?.takeIf { it.isNotBlank() } ?: return@launch
            val currentUser = currentUserOrNull() ?: baseUser
            if (currentUser.bio == bio) return@launch

            val merged = currentUser.copy(bio = bio)
            persistDiscordUser(merged)
            updateCompletedUser(merged)
        }
    }

    /**
     * Checks whether the cached user profile has exceeded the periodic sync interval.
     */
    private fun shouldRefreshIdentity(): Boolean {
        val lastSyncedAtMs = Prefs[Prefs.USER_PROFILE_SYNCED_AT, 0L]
        val nowMs = Clock.System.now().toEpochMilliseconds()
        return (nowMs - lastSyncedAtMs) >= IDENTITY_REFRESH_INTERVAL_MS
    }

    /**
     * Refreshes full Gateway/account profile metadata (such as Nitro status and bio)
     * in the background when authenticated via an account token.
     */
    private fun refreshIdentityInBackground(token: String, baseUser: User) {
        // Account/user tokens typically contain JWT segments or start with "mfa.".
        val isAccountToken = token.count { it == '.' } >= 2 || token.startsWith("mfa.")
        if (!isAccountToken) return

        viewModelScope.launch {
            val fresh = fetchUserInfo(token) ?: return@launch
            Prefs[Prefs.USER_PROFILE_SYNCED_AT] = Clock.System.now().toEpochMilliseconds()

            val currentUser = currentUserOrNull() ?: baseUser
            val merged = fresh.copy(
                bio = fresh.bio?.takeIf { it.isNotBlank() } ?: currentUser.bio,
                nitro = (fresh.nitro == true) || (currentUser.nitro == true),
            )
            if (merged == currentUser) return@launch

            persistDiscordUser(merged)
            updateCompletedUser(merged)
        }
    }

    /**
     * Resolves user identity. Always attempts network first so bio/nitro are fresh on every load.
     * Falls back to cached data only when network is unavailable.
     */
    private suspend fun loadIdentity(
        token: String,
        userId: String,
        cachedJson: String,
        localLogin: Boolean = false,
    ) {
        val cachedUser = decodeCachedUser(cachedJson)

        if (token.isBlank()) {
            // Local Discord IPC needs no token: a successful Binder handshake IS the
            // login. Show the cached/local profile instead of "Not logged in".
            if (localLogin) {
                val localUser = cachedUser?.takeIf { !it.id.isNullOrBlank() }
                    ?: User(username = "Discord App", discriminator = "0")
                _state.value = UserState.LoadingCompleted(localUser, currentRpcConfigs())
                return
            }
            _state.value = UserState.Error(
                error = "Not logged in",
                user = User(),
                rpcConfigs = currentRpcConfigs(),
            )
            return
        }

        // Always try network first so bio/nitro are always fresh on every load.
        val isAccountToken = token.count { it == '.' } >= 2 || token.startsWith("mfa.")
        val fetchedUser = if (!isAccountToken) {
            fetchDiscordUser(token)
        } else {
            fetchUserInfo(token) ?: fetchDiscordUser(token) ?: cachedUser?.takeIf { !it.id.isNullOrBlank() }
        }

        if (fetchedUser != null) {
            val profileBio = fetchDiscordUserProfile(token)?.takeIf { it.isNotBlank() }
            val enrichedUser = if (profileBio != null) {
                fetchedUser.copy(bio = profileBio)
            } else {
                fetchedUser
            }
            persistDiscordUser(enrichedUser)
            _state.value = UserState.LoadingCompleted(enrichedUser, currentRpcConfigs())
            return
        }

        // Network failed: fall back to cached user if available.
        if (cachedUser != null && !cachedUser.id.isNullOrBlank()) {
            _state.value = UserState.LoadingCompleted(cachedUser, currentRpcConfigs())
            // Still try to refresh in background for next time.
            if (cachedUser.bio.isNullOrBlank()) {
                refreshBioInBackground(token, cachedUser)
            }
            if (shouldRefreshIdentity()) {
                refreshIdentityInBackground(token, cachedUser)
            }
            return
        }

        // Fallback to local use-case.
        val fallbackUser = runCatching {
            val resource = getUserUseCase(userId).first()
            if (resource is Resource.Success) resource.data else null
        }.getOrNull()

        _state.value = if (fallbackUser != null) {
            UserState.LoadingCompleted(fallbackUser, currentRpcConfigs())
        } else {
            UserState.Error(
                error = "Could not load profile",
                user = User(),
                rpcConfigs = currentRpcConfigs(),
            )
        }
    }

    /**
     * Stops active RPC services, clears stored credentials/cache, and resets UI state.
     */
    fun logout(
        ctx: Context,
        scope: CoroutineScope = viewModelScope,
        clearScrobbling: Boolean = false,
    ) {
        scope.launch {
            logger.info("Logging out user")

            // Local IPC login is token-less: the only persisted marker is the
            // LOCAL_DISCORD_LOGGED_IN flag. Clear it FIRST so the identity observer
            // cannot re-read a stale "logged in" snapshot while services tear down,
            // and cancel any queued RPC recovery before stopping services (their
            // onDestroy otherwise schedules RpcRecoveryWorker, which rebuilds the
            // local presence/socket and makes logout look like an auto re-login).
            Prefs.remove(Prefs.LOCAL_DISCORD_LOGGED_IN)
            // Durable guard read by WorkManagerHelper.scheduleRpcRecovery: service
            // onDestroy/onTaskRemoved fire asynchronously after the stop below, so a
            // simple cancel() is not enough — the guard keeps them from re-enqueuing.
            Prefs[Prefs.RPC_LOGOUT_SUPPRESSED] = true
            try {
                WorkManagerHelper.cancelRpcRecovery(ctx.applicationContext)
            } catch (e: Exception) {
                logger.warn("Failed to cancel RPC recovery on logout: ${e.message}")
            }

            // Snapshot the active RPC set before stopAllRpcServices() clears both the
            // in-memory and persisted state, so the next login can resume the same
            // Media/Manual/Custom/App Detection RPCs on the new transport.
            rpcManager.preserveActiveRpcForNextLogin()

            // Stop all RPC services via RpcManager (handles MediaRpc stop action,
            // instance cleanup, and presence config clearing). Keep persisted RPC
            // selections intact so they can be re-bound under the new local IPC
            // transport when the user logs back in.
            rpcManager.stopAllRpcServices(clearPersistedActive = false)

            // Close every transport session too. A local-IPC login leaves Binder
            // sockets cached in MultiRpcManager; if they survive logout, the next
            // OAuth2/Gateway login reuses those stale local sessions and RPC never
            // switches to the new token.
            multiRpc.stopAllSessions()

            // Give the asynchronous onDestroy recovery-scheduling a brief window to
            // observe the guard, then release it so future explicit RPC starts work.
            kotlinx.coroutines.delay(500L)
            Prefs.remove(Prefs.RPC_LOGOUT_SUPPRESSED)

            // Clear OAuth2 and legacy auth keys. OAUTH2_APPS is Tink-encrypted
            // and holds tokens for all three RPC app slots, so it must be
            // removed on logout together with the per-slot tokens/session flags.
            Prefs.remove(Prefs.TOKEN)
            Prefs.remove(Prefs.GATEWAY_USER_TOKEN)
            DiscordWebSocketImpl.clearAuthLatchForMethodSwitch()
            Prefs.remove(Prefs.DISCORD_OAUTH2_ACCESS_TOKEN)
            Prefs.remove(Prefs.DISCORD_OAUTH2_ACCESS_TOKEN_2)
            Prefs.remove(Prefs.DISCORD_OAUTH2_ACCESS_TOKEN_3)
            Prefs.remove(Prefs.DISCORD_OAUTH2_REFRESH_TOKEN)
            Prefs.remove(Prefs.DISCORD_OAUTH2_EXPIRES_AT)
            Prefs.remove(Prefs.DISCORD_OAUTH2_USER_ID)
            Prefs.remove(Prefs.DISCORD_OAUTH2_USERNAME)
            Prefs.remove(Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID)
            Prefs.remove(Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID_2)
            Prefs.remove(Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID_3)
            Prefs.remove(Prefs.RPC_SESSION_2_ENABLED)
            Prefs.remove(Prefs.RPC_SESSION_3_ENABLED)
            Prefs.remove(Prefs.OAUTH2_APPS)
            Prefs.remove(Prefs.OAUTH2_APPS_MIGRATED)
            Prefs.remove(Prefs.RPC_CONNECTION_METHOD)
            // Clear widget bot tokens on logout — they must not survive a sign-out.
            WidgetPrefs.clearWidgetConfigs()
            multiRpc.dropSessionsForStaleTransport(forceRemoteReset = true)
            Prefs.remove(Prefs.LOCAL_DISCORD_LOGGED_IN)

            // Clear cached user profile fields.
            Prefs.remove(Prefs.USER_ID)
            Prefs.remove(Prefs.USER_DATA)
            Prefs.remove(Prefs.USER_BIO)
            Prefs.remove(Prefs.USER_NITRO)

            // Scrobbling services keep their own authorization: only clear them
            // when the user explicitly opted in on the logout dialog.
            if (clearScrobbling) {
                Prefs.remove(Prefs.LASTFM_API_KEY)
                Prefs.remove(Prefs.LASTFM_SECRET)
                Prefs.remove(Prefs.LASTFM_USERNAME)
                Prefs.remove(Prefs.LASTFM_PASSWORD)
                Prefs.remove(Prefs.LASTFM_SESSION_KEY)
                Prefs.remove(Prefs.LIBREFM_API_KEY)
                Prefs.remove(Prefs.LIBREFM_SECRET)
                Prefs.remove(Prefs.LIBREFM_USERNAME)
                Prefs.remove(Prefs.LIBREFM_PASSWORD)
                Prefs.remove(Prefs.LIBREFM_SESSION_KEY)
                Prefs.remove(Prefs.LISTENBRAINZ_USER_TOKEN)
            }

            lastIdentityKey = null
            identityJob?.cancel()
            _state.value = UserState.Error(
                error = "Not logged in",
                user = User(),
                rpcConfigs = currentRpcConfigs(),
            )
            logger.info("User logged out successfully")
        }
    }

    /**
     * Establishes a local Discord RPC connection via MultiRpcManager.
     *
     * No OAuth2 token is required: when RPC_CONNECTION_METHOD == local and an
     * appId is configured, MultiRpcManager creates a token-free LocalDiscordWebSocket
     * session that talks to the installed Discord app over binder IPC.
     *
     * Uses slot "1" (media_rpc) so the same session is shared with MediaRpcService
     * and ManualRpcService — no duplicate Binder connections.
     *
     * After the Binder connection reaches READY, presence updates from
     * MediaRpcService / ManualRpcService / etc. flow through the same session.
     * If media was already playing before login, the next media detection cycle
     * will trigger updateRPC() on the now-connected socket.
     */
    suspend fun startLocalLogin() {
        logger.info("Starting local Discord RPC login")

        // A previous logout may still have the recovery-suppression guard set; a
        // fresh explicit login must lift it so RPC recovery works normally again.
        Prefs.remove(Prefs.RPC_LOGOUT_SUPPRESSED)

        // Ensure local connection method is selected.
        Prefs[Prefs.RPC_CONNECTION_METHOD] = Prefs.RPC_CONNECTION_METHOD_LOCAL
        multiRpc.dropSessionsForStaleTransport(forceRemoteReset = false)

        // After logout the old local-IPC client is permanently closed; reuse it
        // would hang forever. Always replace any existing slot-1 session so the
        // transport is recreated with the local connection method (LocalDiscordWebSocket
        // with LocalDiscordAppRPC log tag) instead of reusing a stale OAuth2/Gateway
        // session that would keep logging as OAuth2RPC/GatewayRPC.
        val existing = multiRpc.sessionWithoutBuiltIn("1")
        if (existing != null) {
            multiRpc.closeSessionGroup("1")
        }

        // Create/get the slot-1 session (media_rpc). MultiRpcManager instantiates
        // LocalDiscordWebSocket (token-free Binder IPC) when connection method is
        // local and appId is configured. The socket connects to Discord's Binder
        // service in the background.
        val session = multiRpc.session("1") ?: run {
            logger.warn("Failed to create local RPC session: no appId configured")
            throw IllegalStateException("No local Discord application ID configured")
        }

        // Wait for the Binder connection to reach READY.
        if (!session.ensureConnected(15_000L)) {
            logger.warn("Local Discord RPC connection timed out")
            throw IllegalStateException("Local Discord app did not respond within 15s")
        }

        // Persist the logged-in state. Local IPC has no OAuth token, so the UI's
        // identity observer needs this flag to stop showing "Not logged in".
        Prefs[Prefs.LOCAL_DISCORD_LOGGED_IN] = true

        // Manual/Custom/Media services cache their KizzyRPC instance from before the
        // switch; rebuild them so their next presence update goes over the new
        // Local IPC session instead of the stale OAuth2/Gateway socket.
        rpcManager.restoreActiveRpc(forceRestart = true)

        val localUser = (session.socket as? com.himyjan.kizzy.discord_ipc.LocalDiscordWebSocket)
            ?.currentUser
        if (localUser != null) {
            val user = User(
                id = localUser.id,
                username = localUser.username,
                globalName = localUser.globalName,
                discriminator = localUser.discriminator ?: "0",
                avatar = localUser.avatar,
            )
            persistDiscordUser(user)
        }

        lastIdentityKey = null
        _state.value = UserState.LoadingCompleted(
            user = cachedLocalUserOrPlaceholder(),
            rpcConfigs = currentRpcConfigs(),
        )
        logger.info("Local Discord RPC login completed")
    }

    private fun cachedLocalUserOrPlaceholder(): User =
        decodeCachedUser(Prefs[Prefs.USER_DATA, ""])?.takeIf { !it.id.isNullOrBlank() }
            ?: User(username = "Discord App", discriminator = "0")

    /**
     * Switches the active RPC mode and explicitly handles any failure result.
     */
    private fun trySwitchRpcType(rpcType: RpcType) {
        runCatching { rpcManager.switchTo(rpcType) }
            .onFailure { ex -> logger.warn("Failed to switch RPC type to $rpcType", ex) }
    }

    /**
     * Merges enabled RPC instance configs with live presence and media metadata.
     * Observing `rpcManager.activeRpc` directly guarantees that toggling an RPC type
     * off in features immediately updates the profile screen even if other flows do not emit.
     */
    private fun observeRpcState() {
        val mediaStateFlow: Flow<MediaLiveState> = combine(
            stateRepository.currentTrackTitle,
            stateRepository.currentArtist,
            stateRepository.isPaused,
            stateRepository.currentTimestampStart,
            stateRepository.currentTimestampStop,
        ) { title, artist, isPaused, tsStart, tsStop ->
            MediaLiveState(title, artist, isPaused, tsStart, tsStop)
        }

        val mediaImagesFlow: Flow<MediaImagesLiveState> = combine(
            stateRepository.currentLargeImageUrl,
            stateRepository.currentSmallImageUrl,
            stateRepository.pausedPositionMs,
        ) { largeImg, smallImg, pausedPosition ->
            MediaImagesLiveState(largeImg, smallImg, pausedPosition)
        }

        combine(
            rpcManager.activeRpc,
            rpcManager.activeInstances,
            rpcManager.presenceConfigs,
            mediaStateFlow,
            mediaImagesFlow,
        ) { activeRpcTypes, activeIds, configs, media, images ->
            val activeTypeNames = activeRpcTypes.map { it.typeName() }.toSet()

            // When no RPC type is active, clear any displayed RPC cards on the profile screen.
            if (activeTypeNames.isEmpty()) {
                return@combine emptyList()
            }

            // Start strictly from currently enabled RPC configs rather than unvalidated maps.
            val byId = currentRpcConfigs()
                .associateBy { it.instanceId }
                .toMutableMap()

            // Overlay live presence configs only for instances already filtered into `byId`
            // (which already enforces `activeRpcTypes` and `activeInstances`).
            configs.forEach { (id, cfg) ->
                if (id in byId && (activeIds.isEmpty() || id in activeIds)) {
                    byId[id] = cfg.copy(instanceId = id)
                }
            }

            val merged = byId.values.toMutableList()

            // Enrich media presence cards with live track metadata only when MediaRpc is active.
            val isMediaActive = RpcType.MediaRpc in activeRpcTypes
            if (isMediaActive) {
                val mediaIdx = merged.indexOfFirst {
                    it.instanceId == RPC_INSTANCE_MEDIA || it.type == "2" || it.type == "3"
                }
                if (mediaIdx >= 0) {
                    val mediaEntry = merged[mediaIdx]
                    merged[mediaIdx] = mediaEntry.copy(
                        name = mediaEntry.name.copyIfNotEmpty(media.title),
                        details = mediaEntry.details.copyIfNotEmpty(media.artist ?: mediaEntry.details),
                        state = mediaEntry.state.copyIfNotEmpty(media.artist ?: mediaEntry.state),
                        timestampsStart = media.tsStart?.toString() ?: mediaEntry.timestampsStart,
                        timestampsStop = media.tsStop?.toString() ?: mediaEntry.timestampsStop,
                        largeImage = images.large ?: mediaEntry.largeImage,
                        smallImage = images.small ?: mediaEntry.smallImage,
                        paused = media.isPaused,
                        pausedPositionMs = images.pausedPosition,
                    )
                }
            } else {
                // Remove any stale media entry if MediaRpc is not currently enabled.
                merged.removeAll { it.instanceId == RPC_INSTANCE_MEDIA || it.type == "media_rpc" }
            }

            merged.distinctBy { it.instanceId.ifBlank { it.name } }
        }
            .distinctUntilChanged()
            .onEach { newConfigs ->
                viewModelScope.launch(Dispatchers.Main) {
                    val current = _state.value
                    if (current is UserState.LoadingCompleted && current.rpcConfigs != newConfigs) {
                        _state.value = current.copy(rpcConfigs = newConfigs)
                    }
                }
            }
            .launchIn(viewModelScope)
    }

    private data class MediaLiveState(
        val title: String?,
        val artist: String?,
        val isPaused: Boolean,
        val tsStart: Long?,
        val tsStop: Long?,
    )

    private data class MediaImagesLiveState(
        val large: String?,
        val small: String?,
        val pausedPosition: Long?,
    )

    /**
     * Returns configurations strictly for RPCs whose `RpcType` is currently active in `rpcManager.activeRpc`.
     * Disabled RPCs are excluded even if cached configs or `LastPresence` entries still exist.
     */
    private fun currentRpcConfigs(): List<RpcConfig> = try {
        val activeRpcTypes = rpcManager.activeRpc.value
        val activeTypeNames = activeRpcTypes.map { it.typeName() }.toSet()

        // If no RPC feature is enabled, return emptyList() instead of falling back to LastPresence.
        if (activeTypeNames.isEmpty()) {
            emptyList()
        } else {
            val configs = mutableListOf<RpcConfig>()
            val liveConfigs = rpcManager.presenceConfigs.value
            val activeIds = rpcManager.activeInstances.value
            val instances = Prefs.getHomeRpcInstances().associateBy { it.id }

            // Collect enabled instance IDs from active built-in RpcTypes and matching home instances.
            val enabledInstanceIds = linkedSetOf<String>()

            activeRpcTypes.forEach { rpcType ->
                val instanceId = when (rpcType) {
                    RpcType.MediaRpc -> RPC_INSTANCE_MEDIA
                    RpcType.ManualRpc -> RPC_INSTANCE_MANUAL
                    RpcType.CustomRpc -> RPC_INSTANCE_CUSTOM
                    RpcType.AppDetectionRpc -> RPC_INSTANCE_APP_DETECTION
                    else -> null
                }
                if (instanceId != null) {
                    enabledInstanceIds += instanceId
                }
            }

            instances.values.forEach { instance ->
                if (instance.type in activeTypeNames) {
                    enabledInstanceIds += instance.id
                }
            }

            for (instanceId in enabledInstanceIds) {
                val instance = instances[instanceId]
                val resolvedType = instance?.type ?: instanceId.toRpcTypeName()

                // Double-check against activeTypeNames so a stale or mismatched entry cannot leak through.
                if (resolvedType !in activeTypeNames) {
                    continue
                }

                // When activeInstances is tracked and non-empty, only show active instances.
                // Built-in instances must be in activeIds; clones are admitted when their type matches
                // an active RPC type (they were already added to enabledInstanceIds above).
                if (activeIds.isNotEmpty() && instanceId !in activeIds && instanceId !in enabledInstanceIds) {
                    continue
                }

                // Prefer live presence config when available.
                val live = liveConfigs[instanceId]
                if (live != null) {
                    configs += live.copy(instanceId = instanceId)
                    continue
                }

                // Otherwise load saved configuration for the active RPC type.
                val saved = when (resolvedType) {
                    "custom_rpc" -> Prefs.getCustomRpcConfig(instanceId.takeIf { it != RPC_INSTANCE_CUSTOM })
                        .takeIf { it.isNotBlank() }
                        ?.let { raw -> runCatching { json.decodeFromString<RpcConfig>(raw) }.getOrNull() }

                    "manual_rpc" -> if (instanceId == RPC_INSTANCE_MANUAL) {
                        LastPresence.experimental()
                    } else {
                        Prefs.getCustomRpcConfig(instanceId)
                            .takeIf { it.isNotBlank() }
                            ?.let { raw -> runCatching { json.decodeFromString<RpcConfig>(raw) }.getOrNull() }
                            ?: LastPresence.experimental()
                    }

                    "media_rpc" -> LastPresence.media()
                    else -> null
                }

                configs += (saved ?: kizzyDefault(instance?.label ?: resolvedType.defaultLabel()))
                    .copy(instanceId = instanceId)
            }

            configs
        }
    } catch (_: Exception) {
        emptyList()
    }

    private fun decodeCachedUser(cachedJson: String): User? = runCatching {
        if (cachedJson.isNotBlank()) json.decodeFromString<User>(cachedJson) else null
    }.getOrNull()

    private fun currentUserOrNull(): User? = when (val current = _state.value) {
        is UserState.LoadingCompleted -> current.user
        is UserState.Error -> current.user
        UserState.Loading -> null
    }

    private fun observeLiveCustomStatus() {
        multiRpc.liveCustomStatus
            .onEach { liveStatus ->
                val trimmed = liveStatus?.trim()?.takeIf { it.isNotEmpty() } ?: return@onEach
                val current = _state.value
                if (current is UserState.LoadingCompleted) {
                    val existingUser = current.user ?: return@onEach
                    if (existingUser.special != trimmed) {
                        _state.value = current.copy(user = existingUser.copy(special = trimmed))
                    }
                }
            }
            .launchIn(viewModelScope)
    }

    private fun updateCompletedUser(user: User) {
        if (_state.value is UserState.LoadingCompleted) {
            val liveStatus = multiRpc.liveCustomStatus.value?.trim()?.takeIf { it.isNotEmpty() }
            val mergedUser = if (liveStatus != null) user.copy(special = liveStatus) else user
            _state.value = UserState.LoadingCompleted(mergedUser, currentRpcConfigs())
        }
    }

    private fun kizzyDefault(name: String = "Kizzy") = RpcConfig(name = name, details = "Using $name")

    private fun String?.copyIfNotEmpty(newValue: String?): String {
        if (newValue?.isNotBlank() == true) return newValue
        return this ?: ""
    }

    /**
     * Converts an [RpcType] enum value into its canonical string identifier.
     */
    private fun RpcType.typeName(): String = when (this) {
        RpcType.MediaRpc -> "media_rpc"
        RpcType.ManualRpc -> "manual_rpc"
        RpcType.CustomRpc -> "custom_rpc"
        RpcType.AppDetectionRpc -> "app_detection_rpc"
        else -> ""
    }

    /**
     * Maps built-in instance IDs to their canonical RPC type name when no
     * `Prefs.getHomeRpcInstances()` record exists.
     */
    private fun String.toRpcTypeName(): String = when (this) {
        RPC_INSTANCE_MEDIA -> "media_rpc"
        RPC_INSTANCE_MANUAL -> "manual_rpc"
        RPC_INSTANCE_CUSTOM -> "custom_rpc"
        RPC_INSTANCE_APP_DETECTION -> "app_detection_rpc"
        else -> ""
    }

    /**
     * Provides a human-readable fallback title for an active RPC type.
     */
    private fun String.defaultLabel(): String = when (this) {
        "media_rpc" -> "Media RPC"
        "manual_rpc" -> "Manual RPC"
        "custom_rpc" -> "Custom RPC"
        "app_detection_rpc" -> "App Detection"
        else -> "Kizzy"
    }

    /**
     * Forces a fresh identity reload using the latest stored preferences.
     */
    fun refresh() {
        val prefMap = Prefs.prefsState.value
        val token = (prefMap[Prefs.GATEWAY_USER_TOKEN] as? String).orEmpty().ifBlank {
            (prefMap[Prefs.TOKEN] as? String).orEmpty().ifBlank {
                (prefMap[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN] as? String).orEmpty()
            }
        }
        val userId = (prefMap[Prefs.USER_ID] as? String).orEmpty()
        val cachedJson = (prefMap[Prefs.USER_DATA] as? String).orEmpty()

        lastIdentityKey = null
        identityJob?.cancel()
        identityJob = viewModelScope.launch {
            loadIdentity(token = token, userId = userId, cachedJson = cachedJson)
        }
    }
}