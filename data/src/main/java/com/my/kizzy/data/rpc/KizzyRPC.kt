package com.my.kizzy.data.rpc

import android.media.session.PlaybackState
import com.my.kizzy.domain.interfaces.Logger
import com.my.kizzy.domain.repository.KizzyRepository
import com.my.kizzy.preference.Prefs
import com.my.kizzy.preference.Prefs.CUSTOM_ACTIVITY_TYPE
import jakarta.inject.Inject
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs
import kizzy.gateway.DiscordWebSocket
import kizzy.gateway.DiscordWebSocketImpl
import kizzy.gateway.entities.presence.Activity
import kizzy.gateway.entities.presence.ActivityButton
import kizzy.gateway.entities.presence.Assets
import kizzy.gateway.entities.presence.Metadata
import kizzy.gateway.entities.presence.Party
import kizzy.gateway.entities.presence.Presence
import kizzy.gateway.entities.presence.Timestamps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Coordinates building, sanitizing, rate-limiting, deduplicating, and transmitting Discord
 * Rich Presence payloads over [DiscordWebSocket] for an independent RPC instance.
 *
 * Supports both builder-style manual updates ([build]) and media/session updates ([updateRPC])
 * while honoring per-instance pinned tokens/application IDs and priority ownership[cite: 9].
 */
/**
 * Discord rejects an entire activity when it contains an unresolved
 * `mp:external/...` asset key. Drop those keys so the presence itself is
 * delivered; properly hosted `mp:attachments/...` keys are preserved.
 */
private fun String.safeDiscordAsset(): String? = takeIf {
    when {
        startsWith("mp:attachments/", ignoreCase = true) -> true
        // A clean external fallback is allowed; malformed keys with the source
        // URL appended are not.
        startsWith("mp:external/", ignoreCase = true) -> !contains("/http", ignoreCase = true)
        else -> false
    }
}

class KizzyRPC @Inject constructor(
    private var token: String,
    private val kizzyRepository: KizzyRepository,
    private val discordWebSocket: DiscordWebSocket,
    private val logger: Logger,
    private val applicationId: String? = null,
    private val pinnedToken: String? = null,
    private val pinnedApplicationId: String? = null,
    private val instanceId: String? = null,
) {
    // Prefix logs with instanceId so concurrent slot/clone instances are easy to distinguish.
    private val logTag = if (!instanceId.isNullOrBlank()) "KizzyRPC[$instanceId]" else "KizzyRPC"

    // Dedicated coroutine scope for async re-apply tasks; cancelled cleanly on closeRPC().
    private val rpcScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Serializes presence builds, deduplication checks, and gateway sends to prevent races.
    private val presenceSendMutex = Mutex()
    private val reapplyCooldownMutex = Mutex()

    // Protects mutable button list reads/writes from concurrent callers.
    private val buttonsLock = ReentrantLock()
    private val buttons = ArrayList<ActivityButton>()

    private var presence: Presence = Presence(
        activities = emptyList(),
        afk = true,
        status = null,
    )

    // Builder fields populated by set*() methods before calling build().
    private var activityName: String? = null
    private var applicationIdNumber: String = resolveApplicationId()
    private var details: String? = null
    private var state: String? = null
    private var party: Party? = null
    private var largeImage: RpcImage? = null
    private var smallImage: RpcImage? = null
    private var smallUrl: String? = null
    private var largeText: String? = null
    private var smallText: String? = null
    private var status: String? = null
    private var startTimestamps: Long? = null
    private var stopTimestamps: Long? = null
    private var type: Int = 0
    private var platform: String? = null
    private var url: String? = null

    // Lower integer = higher priority; prevents lower-priority sources from overriding an active one.
    @Volatile private var activeRpcPriority: Int? = null
    @Volatile private var isConnected = false
    @Volatile private var connectionFailures = 0
    @Volatile private var lastResolvedLargeImage: String? = null
    @Volatile private var lastResolvedSmallImage: String? = null
    @Volatile private var lastSuccessfulSendTimeMs: Long = 0L

    // Deduplication and rate-limiting state for updateRPC().
    private var lastPresenceTimeMs: Long = 0L
    private var lastPresenceHash: Int = -1
    private var lastReapplyTimeMs: Long = 0L
    private var lastPresenceStart: Long? = null
    private var lastPresenceEnd: Long? = null
    private var lastPresence: Presence? = null

    init {
        // Re-apply the latest cached presence asynchronously when Discord drops or replaces it.
        discordWebSocket.onPresenceDropped = {
            rpcScope.launch {
                launchReapplyPresence()
            }
        }
    }

    // Precedence: pinned per-instance app ID > constructor app ID > custom pref > empty
    private fun resolveApplicationId(): String =
        pinnedApplicationId?.takeIf { it.isNotBlank() }
            ?: applicationId?.takeIf { it.isNotBlank() }
            ?: Prefs[Prefs.CUSTOM_ACTIVITY_APPLICATION_ID, ""]

    // Snapshot buttons under lock so callers never observe partially mutated lists.
    private fun snapshotButtons(): List<ActivityButton>? = buttonsLock.withLock {
        if (buttons.isEmpty()) null else buttons.toList()
    }

    /**
     * Marks the RPC session connected and attempts to re-apply any cached presence.
     */
    suspend fun markConnected() {
        isConnected = true
        connectionFailures = 0
        launchReapplyPresence()
    }

    /**
     * Refreshes the token (unless pinned), reconnects if changed on an active socket,
     * and pushes updated identify properties to [DiscordWebSocketImpl].
     */
    suspend fun refreshFromPrefs() {
        val explicitToken = pinnedToken?.takeIf { it.isNotBlank() }
        val newToken = explicitToken ?: resolvePrefsToken()
        val tokenChanged = newToken != token
        token = newToken

        val wsImpl = discordWebSocket as? DiscordWebSocketImpl
        if (tokenChanged && discordWebSocket.isWebSocketConnected()) {
            logger.d(logTag, "Token changed; reconnecting WebSocket with updated token")
            wsImpl?.updateTokenAndReconnect(token)
        }

        val platformValue = Prefs[Prefs.MANUAL_RPC_PLATFORM, DEFAULT_PLATFORM]
            .trim()
            .ifEmpty { DEFAULT_PLATFORM }
        val (browser, os, spooferDevice) = Constants.spoofIdentifyProperties(platformValue)
        val device = pinnedApplicationId?.takeIf { it.isNotBlank() }
            ?: applicationId?.takeIf { it.isNotBlank() }
            ?: spooferDevice

        wsImpl?.refreshIdentifyProperties(
            token = token,
            browser = browser,
            os = os,
            device = device,
        )
    }

    // Resolves OAuth2 bearer token or account token based on the configured connection method.
    private fun resolvePrefsToken(): String {
        val accountToken = Prefs[Prefs.TOKEN, ""]
        val oauthToken = Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""]
        val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]
        val isOAuth2Method = connectionMethod == Prefs.RPC_CONNECTION_METHOD_OAUTH2
        return when {
            isOAuth2Method && oauthToken.isNotBlank() -> "Bearer $oauthToken"
            isOAuth2Method -> ""
            else -> accountToken
        }
    }

    /**
     * Retries sending [lastPresence] after a drop/reconnect while guarding against duplicate
     * sends right after a fresh update or inside the cooldown window.
     */
    private suspend fun launchReapplyPresence() {
        presenceSendMutex.withLock { lastPresence } ?: return
        withContext(Dispatchers.IO) {
            val canStart = reapplyCooldownMutex.withLock {
                val now = System.currentTimeMillis()
                if (now - lastSuccessfulSendTimeMs < RECENT_SEND_THRESHOLD_MS) {
                    logger.d(logTag, "Skipping presence re-apply: sent ${now - lastSuccessfulSendTimeMs}ms ago")
                    false
                } else if (now - lastReapplyTimeMs < REAPPLY_COOLDOWN_MS) {
                    logger.d(logTag, "Skipping presence re-apply (within cooldown)")
                    false
                } else {
                    lastReapplyTimeMs = now
                    true
                }
            }
            if (!canStart) return@withContext

            val maxAttempts = 3
            var attemptedSend = false

            for (attempt in 1..maxAttempts) {
                delay(if (attempt == 1) 500L else 2000L)
                if (!discordWebSocket.isWebSocketConnected()) {
                    continue
                }
                attemptedSend = true
                try {
                    val latest = presenceSendMutex.withLock { lastPresence } ?: return@withContext
                    val sent = discordWebSocket.sendActivity(latest)
                    if (sent) {
                        lastSuccessfulSendTimeMs = System.currentTimeMillis()
                        logger.i(logTag, "Presence re-applied (attempt $attempt)")
                        return@withContext
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.e(logTag, "Presence re-apply attempt $attempt failed: ${e.message.orEmpty()}")
                }
            }

            if (!attemptedSend) {
                // Allow retry once the gateway socket finishes opening.
                reapplyCooldownMutex.withLock {
                    lastReapplyTimeMs = 0L
                }
                logger.d(logTag, "Presence re-apply postponed: gateway not ready yet")
            } else {
                logger.e(logTag, "Presence re-apply gave up after $maxAttempts attempts")
            }
        }
    }

    // Computes a structural fingerprint of fields that warrant a fresh gateway update.
    private fun presenceHash(commonRpc: CommonRpc, buttons: List<ActivityButton>?): Int {
        var result = 1
        result = 31 * result + commonRpc.name.hashCode()
        result = 31 * result + (commonRpc.songTitle?.hashCode() ?: 0)
        result = 31 * result + (commonRpc.artistName?.hashCode() ?: 0)
        result = 31 * result + normalizedPlaybackState(commonRpc.playbackState)
        result = 31 * result + (commonRpc.type ?: 0)
        result = 31 * result + (commonRpc.platform?.hashCode() ?: 0)
        result = 31 * result + imageFingerprint(commonRpc.largeImage)
        result = 31 * result + imageFingerprint(commonRpc.smallImage)
        result = 31 * result + (commonRpc.time?.start != null).hashCode()
        result = 31 * result + (commonRpc.time?.end != null).hashCode()
        result = 31 * result + (buttons?.hashCode() ?: 0)
        return result
    }

    // Collapse transient buffering/connecting playback states so brief stalls don't thrash RPC.
    private fun normalizedPlaybackState(state: Int?): Int = when (state) {
        PlaybackState.STATE_BUFFERING,
        PlaybackState.STATE_CONNECTING -> PlaybackState.STATE_PLAYING
        else -> state ?: 0
    }

    private fun imageFingerprint(image: RpcImage?): Int = when (image) {
        null -> 0
        is RpcImage.DiscordImage -> image.image.hashCode()
        is RpcImage.ExternalImage -> image.image.hashCode()
        is RpcImage.ApplicationIcon -> image.packageName.hashCode()
        is RpcImage.BitmapImage -> image.title.hashCode()
    }

    // Detects explicit timeline seeks/skips beyond normal clock drift.
    private fun isTimelineJump(timestamps: Timestamps?): Boolean {
        if (timestamps == null) return false
        val newStart = timestamps.start
        val newEnd = timestamps.end
        val prevStart = lastPresenceStart
        val prevEnd = lastPresenceEnd
        if (newStart != null && prevStart != null && abs(newStart - prevStart) > TIMELINE_JUMP_TOLERANCE_MS) {
            return true
        }
        if (newEnd != null && prevEnd != null && abs(newEnd - prevEnd) > TIMELINE_JUMP_TOLERANCE_MS) {
            return true
        }
        return false
    }

    /**
     * Closes the gateway socket and cancels background RPC coroutines.
     */
    fun closeRPC() {
        isConnected = false
        discordWebSocket.close()
        rpcScope.cancel()
    }

    /**
     * Clears the active Discord presence and resets cached deduplication/priority state.
     */
    suspend fun clearPresence() {
        presenceSendMutex.withLock {
            val sent = discordWebSocket.sendActivity(
                Presence(
                    activities = emptyList(),
                    afk = false,
                    since = null,
                    status = effectiveStatus(null),
                ),
            )
            if (sent) {
                lastSuccessfulSendTimeMs = System.currentTimeMillis()
            }
            lastPresence = null
            lastPresenceHash = -1
            lastPresenceStart = null
            lastPresenceEnd = null
            lastResolvedLargeImage = null
            lastResolvedSmallImage = null
            activeRpcPriority = null
        }
    }

    fun isRpcRunning(): Boolean = discordWebSocket.isWebSocketConnected()

    private fun isUserTokenValid(): Boolean = token.isNotBlank()

    fun isOAuth2TokenAvailable(): Boolean =
        Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""].isNotEmpty()

    fun setName(activityName: String?): KizzyRPC = apply { this.activityName = activityName }

    fun setDetails(details: String?): KizzyRPC = apply { this.details = details }

    fun setState(state: String?): KizzyRPC = apply { this.state = state }

    fun setPartySize(current: Int?, max: Int?): KizzyRPC = apply {
        if (current != null && max != null) {
            this.party = Party(
                id = "kizzy",
                size = arrayOf(current, max),
            )
        }
    }

    fun setLargeImage(largeImage: RpcImage?, largeText: String? = null): KizzyRPC = apply {
        this.largeText = largeText.takeIf { !it.isNullOrEmpty() }
        this.largeImage = largeImage
    }

    fun setSmallImage(smallImage: RpcImage?, smallText: String? = null): KizzyRPC = apply {
        this.smallText = smallText.takeIf { !it.isNullOrEmpty() }
        this.smallImage = smallImage
    }

    fun setSmallUrl(smallUrl: String?): KizzyRPC = apply { this.smallUrl = smallUrl }

    fun setStartTimestamps(startTimestamps: Long?): KizzyRPC = apply { this.startTimestamps = startTimestamps }

    fun setStopTimestamps(stopTimestamps: Long?): KizzyRPC = apply { this.stopTimestamps = stopTimestamps }

    fun setType(type: Int): KizzyRPC = apply {
        this.type = if (type in Constants.KNOWN_ACTIVITY_TYPES) type else 0
    }

    fun setStatus(status: String?): KizzyRPC = apply { this.status = status }

    fun setPlatform(platform: String?): KizzyRPC = apply { this.platform = platform }

    fun currentButtons(): List<ActivityButton>? = snapshotButtons()

    fun currentImageUrls(): Pair<String?, String?> = lastResolvedLargeImage to lastResolvedSmallImage

    fun clearButtons(): KizzyRPC = apply {
        buttonsLock.withLock { buttons.clear() }
    }

    fun setButton1(label: String?, url: String?): KizzyRPC = apply {
        addSanitizedButton(label, url)
    }

    fun setButton2(button2Text: String?, url: String? = null): KizzyRPC = apply {
        addSanitizedButton(button2Text, url)
    }

    private fun addSanitizedButton(rawLabel: String?, rawUrl: String?) {
        val cleanLabel = sanitizeButtonLabel(rawLabel) ?: return
        val cleanUrl = sanitizeButtonUrl(rawUrl) ?: return
        buttonsLock.withLock {
            // Discord supports at most two buttons per activity.
            if (buttons.size < MAX_BUTTONS) {
                buttons.add(ActivityButton(label = cleanLabel, url = cleanUrl))
            }
        }
    }

    @Deprecated("Use setButton1(label, url) instead")
    fun setButton1URL(url: String?): KizzyRPC = this

    @Deprecated("Use setButton2(text, url) instead")
    fun setButton2URL(url: String?): KizzyRPC = this

    fun setApplicationId(applicationId: String?): KizzyRPC = apply {
        this.applicationIdNumber = pinnedApplicationId?.takeIf { it.isNotEmpty() }
            ?: applicationId?.takeIf { it.isNotEmpty() }
            ?: ""
    }

    fun setStreamUrl(url: String?): KizzyRPC = apply { this.url = url }

    // Normalize full-width brackets and enforce Discord's 128-character field cap.
    private fun String.sanitize(): String {
        val normalized = FULLWIDTH_BRACKET_REGEX.replace(this) { match ->
            if (match.value == "【") "[" else "]"
        }
        return if (normalized.length > MAX_RPC_TEXT_LENGTH) {
            normalized.substring(0, MAX_RPC_TEXT_LENGTH)
        } else {
            normalized
        }
    }

    private fun effectiveStatus(explicit: String?): String =
        explicit?.takeIf { it.isNotBlank() } ?: status?.takeIf { it.isNotBlank() } ?: "online"

    /**
     * Builds a Rich Presence payload from builder properties and sends it over the gateway.
     */
    suspend fun build(forceRefresh: Boolean = false, priority: Int = RPC_PRIORITY_DEFAULT) {
        if (activityName.isNullOrBlank()) {
            logger.w(logTag, "Skipping presence: activity name is empty")
            return
        }

        val currentOwner = activeRpcPriority
        if (currentOwner != null && priority > currentOwner && !forceRefresh) {
            logger.d(
                logTag,
                "build() skipping: priority $priority (owner priority $currentOwner has higher priority)",
            )
            return
        }
        activeRpcPriority = priority

        val cleanButtons = sanitizeButtons(snapshotButtons())
        val resolvedLarge = largeImage?.resolveImage(kizzyRepository)?.safeDiscordAsset()
        val resolvedSmall = smallImage?.resolveImage(kizzyRepository)?.safeDiscordAsset()
        val currentParty = party

        val built = Presence(
            activities = listOf(
                Activity(
                    name = activityName?.sanitize().orEmpty(),
                    state = state?.sanitize(),
                    details = details?.sanitize(),
                    detailsUrl = if (type != 1) sanitizeFieldUrl(url) else null,
                    party = currentParty,
                    type = type,
                    platform = platform?.sanitize(),
                    timestamps = Timestamps(
                        start = startTimestamps,
                        end = stopTimestamps,
                    ).takeIf { startTimestamps != null || stopTimestamps != null },
                    assets = Assets(
                        largeImage = resolvedLarge,
                        smallImage = resolvedSmall,
                        largeText = largeText?.sanitize(),
                        smallText = smallText?.sanitize(),
                        largeUrl = if (type != 1) sanitizeFieldUrl(url)?.takeIf { it.isNotBlank() } else null,
                        smallUrl = smallUrl?.sanitize()?.takeIf { it.isNotBlank() },
                    ).takeIf { resolvedLarge != null || resolvedSmall != null },
                    buttons = cleanButtons?.map { it.label },
                    metadata = cleanButtons?.let { Metadata(buttonUrls = it.map { b -> b.url }) },
                    applicationId = applicationIdNumber.takeIf { it.isNotEmpty() },
                    url = sanitizeStreamUrl(url, type),
                ),
            ),
            afk = false,
            since = null,
            status = effectiveStatus(null),
        )

        presenceSendMutex.withLock {
            presence = built
            lastPresence = built
            lastResolvedLargeImage = resolvedLarge
            lastResolvedSmallImage = resolvedSmall
        }
        connectAndSend(built, forceRefresh = forceRefresh)
    }

    /**
     * Waits until the WebSocket is connected or [timeoutMs] elapses, tracking failure count.
     */
    suspend fun ensureConnected(timeoutMs: Long = 10_000L): Boolean {
        if (discordWebSocket.isWebSocketConnected()) {
            isConnected = true
            connectionFailures = 0
            return true
        }
        val startTime = System.currentTimeMillis()
        while (!discordWebSocket.isWebSocketConnected() && System.currentTimeMillis() - startTime < timeoutMs) {
            delay(300L)
        }
        return if (discordWebSocket.isWebSocketConnected()) {
            isConnected = true
            connectionFailures = 0
            true
        } else {
            isConnected = false
            connectionFailures++
            logger.w(logTag, "WebSocket not connected after ${timeoutMs}ms (failures: $connectionFailures)")
            false
        }
    }

    private suspend fun connectAndSend(targetPresence: Presence, forceRefresh: Boolean = false) {
        refreshFromPrefs()

        if (!isUserTokenValid()) {
            logger.e(
                tag = logTag,
                event = "Token seems to be invalid; please sign in if you haven't",
            )
            return
        }

        if (discordWebSocket.isWebSocketConnected()) {
            logger.d(logTag, "WebSocket already connected; sending presence on existing connection")
            val sent = presenceSendMutex.withLock {
                discordWebSocket.sendActivity(targetPresence)
            }
            if (sent) {
                lastSuccessfulSendTimeMs = System.currentTimeMillis()
            }
            if (!forceRefresh) return
        }

        if (!discordWebSocket.isWebSocketConnected()) {
            discordWebSocket.connect()
            val connectedInTime = ensureConnected(CONNECT_WAIT_TIMEOUT_MS)
            if (connectedInTime) {
                // Allow READY/session handshake state to settle before sending presence.
                delay(POST_CONNECT_DELAY_MS)
            }
        }

        val sent = presenceSendMutex.withLock {
            discordWebSocket.sendActivity(targetPresence)
        }
        if (sent) {
            lastSuccessfulSendTimeMs = System.currentTimeMillis()
        }
    }

    /**
     * Builds and sends a Rich Presence payload from [commonRpc] with priority checks,
     * deduplication, rate limiting, cover-art fallbacks, and optional history persistence.
     */
    suspend fun updateRPC(
        commonRpc: CommonRpc,
        enableTimestamps: Boolean? = true,
        status: String? = null,
        forceRefresh: Boolean = false,
        priority: Int = RPC_PRIORITY_DEFAULT,
        rememberLastPresence: Boolean = true,
    ) {
        val time = commonRpc.time?.let { t ->
            Timestamps(start = t.start, end = t.end)
        }.takeIf { enableTimestamps == true }

        if (commonRpc.partyCurrentSize != null && commonRpc.partyMaxSize != null) {
            party = Party(
                id = "kizzy",
                size = arrayOf(commonRpc.partyCurrentSize, commonRpc.partyMaxSize),
            )
        }

        refreshFromPrefs()

        if (!isUserTokenValid()) {
            logger.e(
                tag = logTag,
                event = "Token seems to be invalid; please sign in if you haven't",
            )
            return
        }

        val wasConnected = discordWebSocket.isWebSocketConnected()
        if (!wasConnected) {
            discordWebSocket.connect()
            val connectedInTime = ensureConnected(CONNECT_WAIT_TIMEOUT_MS)
            if (!connectedInTime) {
                logger.w(logTag, "WebSocket did not connect within ${CONNECT_WAIT_TIMEOUT_MS}ms")
            } else {
                logger.d(logTag, "WebSocket connected after waiting")
                delay(POST_CONNECT_DELAY_MS)
            }

            // Force a send after a fresh socket connection even if the hash matches a prior session.
            presenceSendMutex.withLock {
                lastPresenceHash = -1
                lastPresenceTimeMs = 0L
                lastPresenceStart = null
                lastPresenceEnd = null
            }
        }

        presenceSendMutex.withLock {
            val currentOwner = activeRpcPriority
            if (currentOwner != null && priority > currentOwner) {
                logger.d(
                    logTag,
                    "Skipping presence update from priority $priority (owner priority $currentOwner)",
                )
                return@withLock
            }
            activeRpcPriority = priority

            val buttonsSnapshot = snapshotButtons()
            val hash = presenceHash(commonRpc, buttonsSnapshot)
            val contentChanged = hash != lastPresenceHash
            val timelineJumped = isTimelineJump(time)
            val isFirstRun = lastPresenceTimeMs == 0L

            if (!forceRefresh && !isFirstRun && !contentChanged && !timelineJumped) {
                logger.d(logTag, "Skipping presence update (content unchanged) hash=$hash")
                return@withLock
            }

            // Pace non-forced updates to stay clear of gateway presence rate limits.
            if (!forceRefresh && !isFirstRun) {
                val elapsed = System.currentTimeMillis() - lastPresenceTimeMs
                if (elapsed < PRESENCE_MIN_INTERVAL_MS) {
                    delay(PRESENCE_MIN_INTERVAL_MS - elapsed)
                }
            }

            // Discord rejects the whole activity when an asset key is an
            // unresolved `mp:external/...` reference. The fallback payload with
            // no assets is accepted, so drop those keys rather than losing the
            // presence entirely. Proper Discord-hosted `mp:attachments/...` keys
            // are kept as-is.
            val resolvedLargeImage = commonRpc.largeImage?.resolveImage(kizzyRepository)?.safeDiscordAsset()
            val resolvedSmallImage = commonRpc.smallImage?.resolveImage(kizzyRepository)?.safeDiscordAsset()

            val hideCoverArt = Prefs[Prefs.RPC_HIDE_COVER_ART, false]
            val finalLargeImage = if (hideCoverArt) null else resolvedLargeImage
            val finalSmallImage = if (hideCoverArt) null else resolvedSmallImage

            val defaultLargeImage = Prefs[Prefs.RPC_DEFAULT_COVER_ART_LARGE, ""]
            val defaultSmallImage = Prefs[Prefs.RPC_DEFAULT_COVER_ART_SMALL, ""]
            val finalLargeImageWithDefault = if (finalLargeImage != null || hideCoverArt) {
                finalLargeImage
            } else {
                defaultLargeImage.ifEmpty { null }
            }
            val finalSmallImageWithDefault = if (finalSmallImage != null || hideCoverArt) {
                finalSmallImage
            } else {
                defaultSmallImage.ifEmpty { null }
            }

            val activityType = commonRpc.type ?: Prefs[CUSTOM_ACTIVITY_TYPE, ActivityTypeResolver.LISTENING]
            if (activityType == ActivityTypeResolver.CUSTOM_STATUS ||
                activityType == ActivityTypeResolver.HANG_STATUS
            ) {
                logger.w(
                    logTag,
                    "Activity type $activityType is not a standard Rich Presence card type.",
                )
            }

            val cleanButtons = sanitizeButtons(buttonsSnapshot)
            val smallUrlFallback = commonRpc.smallUrl?.takeIf { it.isNotEmpty() }
                ?: commonRpc.smallImageChannelUrl?.takeIf { it.isNotEmpty() }
                ?: commonRpc.stateUrl?.takeIf { it.isNotEmpty() }

            val builtPresence = Presence(
                activities = listOf(
                    Activity(
                        name = commonRpc.name.sanitize(),
                        details = commonRpc.songTitle?.takeIf { it.isNotEmpty() }?.sanitize(),
                        state = commonRpc.artistName?.takeIf { it.isNotEmpty() }?.sanitize(),
                        detailsUrl = sanitizeFieldUrl(commonRpc.detailsUrl),
                        stateUrl = sanitizeFieldUrl(commonRpc.stateUrl),
                        type = activityType,
                        platform = commonRpc.platform?.sanitize(),
                        timestamps = time,
                        url = sanitizeStreamUrl(commonRpc.mediaUrl, activityType),
                        assets = Assets(
                            largeImage = finalLargeImageWithDefault,
                            smallImage = finalSmallImageWithDefault,
                            largeText = commonRpc.albumName?.sanitize(),
                            smallText = commonRpc.playbackStatusText?.sanitize(),
                            largeUrl = sanitizeFieldUrl(commonRpc.largeUrl)?.takeIf { it.isNotBlank() },
                            smallUrl = sanitizeFieldUrl(smallUrlFallback)?.takeIf { it.isNotBlank() },
                        ).takeIf { finalLargeImageWithDefault != null || finalSmallImageWithDefault != null },
                        party = party,
                        buttons = cleanButtons?.map { it.label },
                        metadata = cleanButtons?.let { Metadata(buttonUrls = it.map { b -> b.url }) },
                        applicationId = applicationIdNumber.takeIf { it.isNotEmpty() },
                    ),
                ),
                afk = false,
                since = null,
                status = effectiveStatus(status),
            )

            val sent = discordWebSocket.sendActivity(builtPresence)
            if (sent) {
                lastSuccessfulSendTimeMs = System.currentTimeMillis()
            } else {
                logger.w(logTag, "Presence not sent (socket not ready); will re-apply on reconnect")
            }

            // Cache lastPresence even when sendActivity returns false so reconnect re-apply can push it.
            presence = builtPresence
            lastPresence = builtPresence
            lastPresenceHash = hash
            lastPresenceTimeMs = System.currentTimeMillis()
            lastPresenceStart = time?.start
            lastPresenceEnd = time?.end
            lastResolvedLargeImage = finalLargeImageWithDefault
            lastResolvedSmallImage = finalSmallImageWithDefault

            if (rememberLastPresence) {
                rememberLastPresence(
                    commonRpc = commonRpc,
                    buttonsSnapshot = buttonsSnapshot,
                    time = time,
                    largeImage = finalLargeImageWithDefault,
                    smallImage = finalSmallImageWithDefault,
                )
            }
        }
    }

    private fun rememberLastPresence(
        commonRpc: CommonRpc,
        buttonsSnapshot: List<ActivityButton>?,
        time: Timestamps?,
        largeImage: String?,
        smallImage: String?,
    ) {
        val button1 = buttonsSnapshot?.getOrNull(0)
        val button2 = buttonsSnapshot?.getOrNull(1)
        val smallUrlForConfig = commonRpc.smallUrl?.takeIf { it.isNotEmpty() }
            ?: commonRpc.smallImageChannelUrl?.takeIf { it.isNotEmpty() }
            ?: commonRpc.stateUrl?.takeIf { it.isNotEmpty() }

        val config = com.my.kizzy.domain.model.rpc.RpcConfig(
            name = commonRpc.name,
            songTitle = commonRpc.songTitle.orEmpty(),
            artistName = commonRpc.artistName.orEmpty(),
            type = (commonRpc.type ?: 0).toString(),
            timestampsStart = time?.start?.toString().orEmpty(),
            timestampsStop = time?.end?.toString().orEmpty(),
            largeImg = largeImage.orEmpty(),
            smallImg = smallImage.orEmpty(),
            albumName = commonRpc.albumName.orEmpty(),
            playbackStatusText = commonRpc.playbackStatusText.orEmpty(),
            detailsUrl = commonRpc.detailsUrl.orEmpty(),
            stateUrl = commonRpc.stateUrl.orEmpty(),
            largeUrl = commonRpc.largeUrl.orEmpty(),
            smallUrl = smallUrlForConfig.orEmpty(),
            channelUrl = commonRpc.channelUrl.orEmpty(),
            albumUrl = commonRpc.albumUrl.orEmpty(),
            playlistUrl = commonRpc.playlistUrl.orEmpty(),
            largeTextIsPlaylist = commonRpc.largeTextIsPlaylist,
            button1 = button1?.label.orEmpty(),
            button1link = button1?.url.orEmpty(),
            button2 = button2?.label.orEmpty(),
            button2link = button2?.url.orEmpty(),
        )
        LastPresence.rememberMedia(config)
    }

    private companion object {
        private const val DEFAULT_PLATFORM = "android"
        private const val PRESENCE_MIN_INTERVAL_MS = 4000L
        private const val POST_CONNECT_DELAY_MS = 2000L
        private const val TIMELINE_JUMP_TOLERANCE_MS = 3000L
        private const val REAPPLY_COOLDOWN_MS = 1000L
        private const val RECENT_SEND_THRESHOLD_MS = 15_000L
        private const val CONNECT_WAIT_TIMEOUT_MS = 15_000L
        private const val MAX_RPC_TEXT_LENGTH = 128
        private const val MAX_BUTTON_LABEL_LENGTH = 32
        private const val MAX_URL_LENGTH = 512
        private const val MAX_BUTTONS = 2
        private const val RPC_PRIORITY_DEFAULT = 100

        private val FULLWIDTH_BRACKET_REGEX = Regex("[【】]")

        private fun isHttpOrHttps(raw: String?): Boolean {
            val trimmed = raw?.trim() ?: return false
            if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return false
            return trimmed.startsWith("http://", ignoreCase = true) ||
                    trimmed.startsWith("https://", ignoreCase = true)
        }

        private fun sanitizeButtonUrl(raw: String?): String? {
            if (!isHttpOrHttps(raw)) return null
            return raw?.trim()
        }

        private fun sanitizeButtonLabel(raw: String?): String? {
            val trimmed = raw?.trim() ?: return null
            if (trimmed.isEmpty()) return null
            return trimmed.take(MAX_BUTTON_LABEL_LENGTH)
        }

        // Discord accepts top-level activity `url` for Streaming (type 1) with Twitch/YouTube URLs.
        private fun sanitizeStreamUrl(raw: String?, type: Int?): String? {
            if (type != 1 || !isHttpOrHttps(raw)) return null
            val trimmed = raw!!.trim()
            val lower = trimmed.lowercase()
            val isSupportedHost = lower.contains("twitch.tv") ||
                    lower.contains("youtube.com") ||
                    lower.contains("youtu.be")
            return if (isSupportedHost) trimmed else null
        }

        // Decode percent-encoded URLs and normalize full-width brackets before validating.
        private fun sanitizeFieldUrl(raw: String?): String? {
            if (!isHttpOrHttps(raw)) return null
            val trimmed = raw!!.trim()
            val decoded = try {
                URLDecoder.decode(trimmed, StandardCharsets.UTF_8.name())
            } catch (_: Exception) {
                trimmed
            }
            val cleaned = decoded.replace("【", "[").replace("】", "]")
            return cleaned.ifEmpty { null }
        }

        private fun sanitizeButtons(buttons: List<ActivityButton>?): List<ActivityButton>? {
            if (buttons.isNullOrEmpty()) return null
            val clean = buttons.mapNotNull { button ->
                val label = sanitizeButtonLabel(button.label) ?: return@mapNotNull null
                val buttonUrl = sanitizeButtonUrl(button.url) ?: return@mapNotNull null
                ActivityButton(label = label, url = buttonUrl)
            }.take(MAX_BUTTONS)
            return clean.ifEmpty { null }
        }
    }
}