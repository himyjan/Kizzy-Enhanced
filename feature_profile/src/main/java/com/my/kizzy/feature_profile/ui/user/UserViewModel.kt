package com.my.kizzy.feature_profile.ui.user

import android.app.Service
import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.my.kizzy.data.rpc.LastPresence
import com.my.kizzy.domain.model.Resource
import com.my.kizzy.domain.model.rpc.RpcConfig
import com.my.kizzy.domain.model.user.User
import com.my.kizzy.domain.use_case.get_user.GetUserUseCase
import com.my.kizzy.feature_profile.fetchDiscordUser
import com.my.kizzy.feature_profile.fetchDiscordUserProfile
import com.my.kizzy.feature_profile.fetchUserInfo
import com.my.kizzy.feature_profile.persistDiscordUser
import com.my.kizzy.feature_rpc_base.RpcManager
import com.my.kizzy.feature_rpc_base.RpcManager.RpcType
import com.my.kizzy.feature_rpc_base.security.KizzyStateRepository
import com.my.kizzy.feature_rpc_base.services.AppDetectionService
import com.my.kizzy.feature_rpc_base.services.CustomRpcService
import com.my.kizzy.feature_rpc_base.services.DiscordOAuth2RpcService
import com.my.kizzy.feature_rpc_base.services.ManualRpc
import com.my.kizzy.feature_rpc_base.services.MediaRpcService
import com.my.kizzy.preference.Prefs
import com.my.kizzy.preference.RPC_INSTANCE_APP_DETECTION
import com.my.kizzy.preference.RPC_INSTANCE_CUSTOM
import com.my.kizzy.preference.RPC_INSTANCE_MANUAL
import com.my.kizzy.preference.RPC_INSTANCE_MEDIA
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
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * ViewModel for the profile screen, coordinating authenticated Discord user state
 * and currently active/enabled RPC instance previews[cite: 1].
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class UserViewModel @Inject constructor(
    private val getUserUseCase: GetUserUseCase,
    private val stateRepository: KizzyStateRepository,
    private val rpcManager: RpcManager,
) : ViewModel() {

    private val logger: Logger = LoggerFactory.getLogger("UserViewModel")

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private val _state = MutableStateFlow<UserState>(UserState.Loading)
    val state: StateFlow<UserState> = _state.asStateFlow()

    // Tracks the active identity fetch so rapid preference changes cancel stale work[cite: 1].
    private var identityJob: Job? = null

    @Volatile
    private var lastIdentityKey: String? = null

    private companion object {
        // Refresh full user profile metadata at most once every 6 hours unless forced[cite: 1].
        const val IDENTITY_REFRESH_INTERVAL_MS = 6 * 60 * 60 * 1000L
    }

    init {
        observeLoginState()
        observeRpcState()

        // Seed initial RPC configs if state is already non-loading when init runs[cite: 1].
        val initialConfigs = currentRpcConfigs()
        when (val current = _state.value) {
            is UserState.Error -> _state.value = current.copy(rpcConfigs = initialConfigs)
            is UserState.LoadingCompleted -> _state.value = current.copy(rpcConfigs = initialConfigs)
            UserState.Loading -> Unit
        }
    }

    /**
     * Reacts to changes in auth tokens, user ID, and cached profile JSON[cite: 1].
     */
    private fun observeLoginState() {
        viewModelScope.launch {
            // prefsState starts as an empty map; without waiting for the disk
            // mirror a cold start looks like "no token" and sends the user to
            // login again even though the credentials are still stored.
            Prefs.awaitInitialized()
            Prefs.prefsState
                .map { prefMap ->
                    val token = (prefMap[Prefs.TOKEN] as? String).orEmpty().ifBlank {
                        (prefMap[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN] as? String).orEmpty()
                    }
                    val userId = (prefMap[Prefs.USER_ID] as? String).orEmpty()
                    val cached = (prefMap[Prefs.USER_DATA] as? String).orEmpty()
                    Triple(token, userId, cached)
                }
                .distinctUntilChanged()
                .collect { (token, userId, cachedJson) ->
                    val identityKey = "$token|$userId"
                    if (identityKey == lastIdentityKey) return@collect
                    lastIdentityKey = identityKey

                    identityJob?.cancel()
                    identityJob = launch {
                        loadIdentity(token = token, userId = userId, cachedJson = cachedJson)
                    }
                }
        }
    }

    /**
     * Fetches the user's profile bio in the background and merges it into cached and UI state[cite: 1].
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
     * Checks whether the cached user profile has exceeded the periodic sync interval[cite: 1].
     */
    private fun shouldRefreshIdentity(): Boolean {
        val lastSyncedAt = Prefs[Prefs.USER_PROFILE_SYNCED_AT, 0L]
        return System.currentTimeMillis() - lastSyncedAt >= IDENTITY_REFRESH_INTERVAL_MS
    }

    /**
     * Refreshes full Gateway/account profile metadata (such as Nitro status and bio)
     * in the background when authenticated via an account token[cite: 1].
     */
    private fun refreshIdentityInBackground(token: String, baseUser: User) {
        // Account/user tokens typically contain JWT segments or start with "mfa."[cite: 1].
        val isAccountToken = token.count { it == '.' } >= 2 || token.startsWith("mfa.")
        if (!isAccountToken) return

        viewModelScope.launch {
            val fresh = fetchUserInfo(token) ?: return@launch
            Prefs[Prefs.USER_PROFILE_SYNCED_AT] = System.currentTimeMillis()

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
     * Resolves user identity from cache first, then network, and finally local use-case fallback[cite: 1].
     */
    private suspend fun loadIdentity(token: String, userId: String, cachedJson: String) {
        val cachedUser = decodeCachedUser(cachedJson)

        if (token.isBlank()) {
            _state.value = UserState.Error(
                error = "Not logged in",
                user = User(),
                rpcConfigs = currentRpcConfigs(),
            )
            return
        }

        if (cachedUser != null && !cachedUser.id.isNullOrBlank()) {
            _state.value = UserState.LoadingCompleted(cachedUser, currentRpcConfigs())
            if (cachedUser.bio.isNullOrBlank()) {
                refreshBioInBackground(token, cachedUser)
            }
            if (shouldRefreshIdentity()) {
                refreshIdentityInBackground(token, cachedUser)
            }
            return
        }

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

        val fallbackUser = runCatching {
            var collected: User? = null
            getUserUseCase(userId).collect { resource ->
                if (resource is Resource.Success) {
                    collected = resource.data
                }
            }
            collected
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
     * Stops active RPC services, clears stored credentials/cache, and resets UI state[cite: 1].
     */
    fun logout(
        ctx: Context,
        scope: CoroutineScope = viewModelScope,
        clearScrobbling: Boolean = false,
    ) {
        scope.launch {
            logger.info("Logging out user")

            // Explicitly consume Result from runCatching via helper calls to satisfy Kotlin 2.x return-value checks[cite: 1].
            trySwitchRpcType(RpcType.None)
            listOf(
                MediaRpcService::class.java,
                CustomRpcService::class.java,
                ManualRpc::class.java,
                AppDetectionService::class.java,
                DiscordOAuth2RpcService::class.java,
            ).forEach { serviceClass ->
                tryStopService(ctx, serviceClass)
            }

            // Clear OAuth2 and legacy auth keys. OAUTH2_APPS is Tink-encrypted
            // and holds tokens for all three RPC app slots, so it must be
            // removed on logout together with the per-slot tokens/session flags.
            Prefs.remove(Prefs.TOKEN)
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

            // Clear cached user profile fields[cite: 1].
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
     * Switches the active RPC mode and explicitly handles any failure result[cite: 1].
     */
    private fun trySwitchRpcType(rpcType: RpcType) {
        runCatching { rpcManager.switchTo(rpcType) }
            .getOrElse { ex -> logger.warn("Failed to switch RPC type to $rpcType", ex) }
    }

    /**
     * Stops a running RPC service and explicitly handles any failure result[cite: 1].
     */
    private fun tryStopService(ctx: Context, serviceClass: Class<out Service>) {
        runCatching { ctx.stopService(Intent(ctx, serviceClass)) }
            .getOrElse { ex -> logger.warn("Failed to stop service ${serviceClass.simpleName}", ex) }
    }

    /**
     * Merges enabled RPC instance configs with live presence and media metadata.
     * Observing `rpcManager.activeRpc` directly guarantees that toggling an RPC type
     * off in features immediately updates the profile screen even if other flows do not emit[cite: 1].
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

            // When no RPC type is active, clear any displayed RPC cards on the profile screen[cite: 1].
            if (activeTypeNames.isEmpty()) {
                return@combine emptyList()
            }

            // Start strictly from currently enabled RPC configs rather than unvalidated maps[cite: 1].
            val byId = currentRpcConfigs()
                .associateBy { it.instanceId }
                .toMutableMap()

            // Overlay live presence configs only for instances already filtered into `byId`
            // (which already enforces `activeRpcTypes` and `activeInstances`)[cite: 1].
            configs.forEach { (id, cfg) ->
                if (id in byId && (activeIds.isEmpty() || id in activeIds)) {
                    byId[id] = cfg.copy(instanceId = id)
                }
            }

            val merged = byId.values.toMutableList()

            // Enrich media presence cards with live track metadata only when MediaRpc is active[cite: 1].
            val isMediaActive = RpcType.MediaRpc in activeRpcTypes
            if (isMediaActive) {
                val mediaIdx = merged.indexOfFirst {
                    it.instanceId == RPC_INSTANCE_MEDIA || it.type == "2" || it.type == "3"
                }
                if (mediaIdx >= 0) {
                    val mediaEntry = merged[mediaIdx]
                    merged[mediaIdx] = mediaEntry.copy(
                        name = mediaEntry.name.copyIfNotEmpty(media.title),
                        songTitle = mediaEntry.songTitle.copyIfNotEmpty(media.artist ?: mediaEntry.songTitle),
                        artistName = mediaEntry.artistName.copyIfNotEmpty(media.artist ?: mediaEntry.artistName),
                        timestampsStart = media.tsStart?.toString() ?: mediaEntry.timestampsStart,
                        timestampsStop = media.tsStop?.toString() ?: mediaEntry.timestampsStop,
                        largeImg = images.large ?: mediaEntry.largeImg,
                        smallImg = images.small ?: mediaEntry.smallImg,
                        paused = media.isPaused,
                        pausedPositionMs = images.pausedPosition,
                    )
                }
            } else {
                // Remove any stale media entry if MediaRpc is not currently enabled[cite: 1].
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
     * Disabled RPCs are excluded even if cached configs or `LastPresence` entries still exist[cite: 1].
     */
    private fun currentRpcConfigs(): List<RpcConfig> = try {
        val activeRpcTypes = rpcManager.activeRpc.value
        val activeTypeNames = activeRpcTypes.map { it.typeName() }.toSet()

        // If no RPC feature is enabled, return emptyList() instead of falling back to LastPresence[cite: 1].
        if (activeTypeNames.isEmpty()) {
            emptyList()
        } else {
            val configs = mutableListOf<RpcConfig>()
            val liveConfigs = rpcManager.presenceConfigs.value
            val activeIds = rpcManager.activeInstances.value
            val instances = Prefs.getHomeRpcInstances().associateBy { it.id }

            // Collect enabled instance IDs from active built-in RpcTypes and matching home instances[cite: 1].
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

                // Double-check against activeTypeNames so a stale or mismatched entry cannot leak through[cite: 1].
                if (resolvedType !in activeTypeNames) {
                    continue
                }

                // When activeInstances is tracked and non-empty, only show active instances[cite: 1].
                // Built-in instances must be in activeIds; clones are admitted when their type matches
                // an active RPC type (they were already added to enabledInstanceIds above).
                if (activeIds.isNotEmpty() && instanceId !in activeIds && instanceId !in enabledInstanceIds) {
                    continue
                }

                // Prefer live presence config when available[cite: 1].
                val live = liveConfigs[instanceId]
                if (live != null) {
                    configs += live.copy(instanceId = instanceId)
                    continue
                }

                // Otherwise load saved configuration for the active RPC type[cite: 1].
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

    private fun updateCompletedUser(user: User) {
        if (_state.value is UserState.LoadingCompleted) {
            _state.value = UserState.LoadingCompleted(user, currentRpcConfigs())
        }
    }

    private fun kizzyDefault(name: String = "Kizzy") = RpcConfig(name = name, songTitle = "Using $name")

    private fun String?.copyIfNotEmpty(newValue: String?): String {
        if (newValue?.isNotBlank() == true) return newValue
        return this ?: ""
    }

    /**
     * Converts an [RpcType] enum value into its canonical string identifier[cite: 1].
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
     * `Prefs.getHomeRpcInstances()` record exists[cite: 1].
     */
    private fun String.toRpcTypeName(): String = when (this) {
        RPC_INSTANCE_MEDIA -> "media_rpc"
        RPC_INSTANCE_MANUAL -> "manual_rpc"
        RPC_INSTANCE_CUSTOM -> "custom_rpc"
        RPC_INSTANCE_APP_DETECTION -> "app_detection_rpc"
        else -> ""
    }

    /**
     * Provides a human-readable fallback title for an active RPC type[cite: 1].
     */
    private fun String.defaultLabel(): String = when (this) {
        "media_rpc" -> "Media RPC"
        "manual_rpc" -> "Manual RPC"
        "custom_rpc" -> "Custom RPC"
        "app_detection_rpc" -> "App Detection"
        else -> "Kizzy"
    }

    /**
     * Forces a fresh identity reload using the latest stored preferences[cite: 1].
     */
    fun refresh() {
        val prefMap = Prefs.prefsState.value
        val token = (prefMap[Prefs.TOKEN] as? String).orEmpty().ifBlank {
            (prefMap[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN] as? String).orEmpty()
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