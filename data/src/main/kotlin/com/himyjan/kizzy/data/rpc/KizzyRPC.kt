/*
 *
 * ******************************************************************
 * *  * Copyright (C) 2022
 * *  * KizzyRPC.kt is part of Kizzy
 * *  *  and can not be copied and/or distributed without the express
 * *  * permission of yzziK(Vaibhav)
 * * *****************************************************************
 *
 */

package com.himyjan.kizzy.data.rpc

import android.media.session.PlaybackState
import com.himyjan.kizzy.data.utils.isValidDiscordExternalAssetKey
import com.himyjan.kizzy.discord_ipc.LocalDiscordWebSocket
import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.domain.repository.KizzyRepository
import com.himyjan.kizzy.preference.Prefs
import jakarta.inject.Inject
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kizzy.gateway.ClientIdentityProfile
import kizzy.gateway.DiscordWebSocket
import kizzy.gateway.DiscordWebSocketImpl
import kizzy.gateway.entities.presence.Activity
import kizzy.gateway.entities.presence.ActivityButton
import kizzy.gateway.entities.presence.Assets
import kizzy.gateway.entities.presence.Metadata
import kizzy.gateway.entities.presence.Party
import kizzy.gateway.entities.presence.Presence
import kizzy.gateway.entities.presence.Secrets
import kizzy.gateway.entities.presence.Timestamps
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Log tag for a Discord socket, named after the active transport so the log
 * page shows e.g. `LocalDiscordAppRPC[media_rpc]` instead of always `OAuth2RPC`.
 */
internal fun socketLogTag(instanceId: String, connectionMethod: String?): String {
    val prefix = when (connectionMethod) {
        Prefs.RPC_CONNECTION_METHOD_LOCAL -> "LocalDiscordAppRPC"
        Prefs.RPC_CONNECTION_METHOD_GATEWAY -> "GatewayRPC"
        else -> "OAuth2RPC"
    }
    return "$prefix[$instanceId]"
}

/**
 * Resolves an [RpcImage] into a final presence asset string.
 */
private suspend fun RpcImage?.resolveAssetKey(repository: KizzyRepository): String? {
    val resolved = this?.resolveImage(repository) ?: return null
    return resolved.safeDiscordAsset()
}

/**
 * Normalizes asset strings for presence payloads.
 * Remote `http(s)://` URLs pass straight through without uploading.
 */
internal fun String.safeDiscordAsset(): String? {
    val trimmed = trim()
    if (trimmed.isEmpty()) return null

    return when {
        trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true) -> null // Reject raw un-resolved HTTP(S) URLs for Discord asset keys

        trimmed.matches(Regex("""^app-assets/\d+/[A-Za-z0-9._-]+$""")) -> trimmed

        trimmed.startsWith("mp:attachments/", ignoreCase = true) -> trimmed.takeIf { Regex("""^mp:attachments/\d+/\d+/\S+""").matches(it) }

        // Discord's canonical external key embeds the source URL
        // (`mp:external/<id>/<source-url>`), so "/https/..." is valid here.
        // Validate the asset ID instead of rejecting any key with an embedded URL.
        trimmed.startsWith("mp:external/", ignoreCase = true) ->
            trimmed.takeIf { isValidDiscordExternalAssetKey(it) }

        // Normalized manual-override keys (e.g. `mp:example.com/cover.jpg`) are
        // already Discord-usable `mp:` references — pass them through.
        trimmed.startsWith("mp:", ignoreCase = true) -> trimmed

        else -> {
            if (trimmed.length >= 4 && trimmed.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
                "mp:external/$trimmed"
            } else {
                null
            }
        }
    }
}

/**
 * Coordinates presence state assembly, rate limiting, deduplication, and gateway dispatch.
 */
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

    // Named after the active transport so the in-app Logs page shows
    // LocalDiscordAppRPC[manual_rpc] / GatewayRPC[...] / OAuth2RPC[...] instead of a
    // generic KizzyRPC tag. A getter keeps it correct after a transport switch.
    private val logTag: String
        get() {
            if (instanceId.isNullOrBlank()) return "KizzyRPC"
            val method = runCatching {
                Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]
            }.getOrDefault(Prefs.RPC_CONNECTION_METHOD_OAUTH2)
            return socketLogTag(instanceId, method)
        }

    private val rpcScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val presenceSendMutex = Mutex()
    private val inFlightUpdateByHash = ConcurrentHashMap<Int, Deferred<Boolean>>()
    private val reapplyCooldownMutex = Mutex()
    private val buttonsLock = ReentrantLock()
    private val buttons = ArrayList<ActivityButton>()

    private var presence: Presence = Presence(
        activities = emptyList(),
        afk = true,
        status = null,
    )

    private var activityName: String? = null
    private var applicationIdNumber: String = resolveApplicationId()
    private var details: String? = null
    private var state: String? = null
    private var party: Party? = null
    private var largeImage: RpcImage? = null
    private var smallImage: RpcImage? = null
    private var smallUrl: String? = null
    private var stateUrl: String? = null
    private var largeText: String? = null
    private var smallText: String? = null
    private var status: String? = null
    private var startOffset: Duration? = null
    private var endOffset: Duration? = null
    private var type: Int = 0
    private var platform: String? = null
    private var url: String? = null

    @Volatile private var activeRpcPriority: Int? = null
    @Volatile private var isConnected = false
    @Volatile private var connectionFailures = 0
    @Volatile private var lastResolvedLargeImage: String? = null
    @Volatile private var lastResolvedSmallImage: String? = null
    @Volatile private var lastSuccessfulSendTimeMs: Long = 0L
    @Volatile private var lastKnownConnected: Boolean = false

    // Discord's local IPC client can ACK SET_ACTIVITY yet keep rendering the previous
    // activity when the application id or activity name changes. Clearing once on that
    // boundary forces the client to invalidate its cached presence card.
    private var lastSentActivityName: String? = null
    private var lastSentApplicationId: String? = null

    private var lastPresenceTimeMs: Long = 0L
    private var lastPresenceHash: Int = -1
    private var lastReapplyTimeMs: Long = 0L
    private var lastPresenceStartOffset: Duration? = null
    private var lastPresenceEndOffset: Duration? = null
    private var lastPresence: Presence? = null

    init {
        discordWebSocket.onPresenceDropped = {
            lastKnownConnected = false
            rpcScope.launch {
                launchReapplyPresence()
            }
        }
    }

    /**
     * Forces the next update to be sent even when its content hash is unchanged.
     *
     * Without this, a reconnect / READY / transport rebuild keeps the previous
     * session's hash and skips the first frame forever ("content unchanged"), so
     * Discord never gets a presence to display. Also called after a confirmed
     * clear (see [clearPresence]) and when the keepalive window expires.
     */
    suspend fun resetPresenceDedup() {
        presenceSendMutex.withLock {
            lastPresenceHash = -1
            lastPresenceTimeMs = 0L
            lastReapplyTimeMs = 0L
            lastPresenceStartOffset = null
            lastPresenceEndOffset = null
            inFlightUpdateByHash.clear()
            logger.d(logTag, "Presence dedup reset; next update will be sent")
        }
    }

    /** Detects a fresh READY/connection and clears stale dedup state exactly once. */
    private suspend fun noteConnectionTransition() {
        val connected = discordWebSocket.isWebSocketConnected()
        if (connected && !lastKnownConnected) resetPresenceDedup()
        lastKnownConnected = connected
    }

    private fun resolveApplicationId(): String =
        pinnedApplicationId?.takeIf { it.isNotBlank() }
            ?: applicationId?.takeIf { it.isNotBlank() }
            ?: Prefs[Prefs.CUSTOM_ACTIVITY_APPLICATION_ID, ""]

    private fun snapshotButtons(): List<ActivityButton> = buttonsLock.withLock {
        if (buttons.isEmpty()) emptyList() else buttons.toList()
    }

    suspend fun markConnected() {
        isConnected = true
        connectionFailures = 0
        launchReapplyPresence()
    }

    suspend fun refreshFromPrefs() {
        val explicitToken = pinnedToken?.takeIf { it.isNotBlank() }
        val newToken = explicitToken ?: resolvePrefsToken()
        val tokenChanged = newToken != token
        token = newToken

        val ws = discordWebSocket as? DiscordWebSocketImpl
        if (tokenChanged && discordWebSocket.isWebSocketConnected()) {
            logger.d(logTag, "Token changed; reconnecting WebSocket with updated token")
            ws?.updateTokenAndReconnect(token)
        }

        val platformValue = Prefs[Prefs.MANUAL_RPC_PLATFORM, DEFAULT_PLATFORM]
            .trim()
            .ifEmpty { DEFAULT_PLATFORM }
        val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]

        // Spoofed identity fields apply only when using the raw Gateway connection method.
        if (connectionMethod == Prefs.RPC_CONNECTION_METHOD_GATEWAY && ws != null) {
            val (spoofBrowser, spoofOs, spoofDevice) = PlatformIcons.spoofIdentifyProperties(platformValue)
            val profile = ClientIdentityProfile(
                os = spoofOs,
                operatingSystem = if (spoofOs.equals("Android", ignoreCase = true)) "android" else "windows",
                systemVersion = if (spoofOs.equals("Android", ignoreCase = true)) "14" else "10.0.19041",
                browser = browserOrDefault(spoofBrowser),
                device = pinnedApplicationId?.takeIf { it.isNotBlank() }
                    ?: applicationId?.takeIf { it.isNotBlank() }
                    ?: spoofDevice,
                clientVersion = DEFAULT_CLIENT_VERSION,
                clientBuildNumber = DEFAULT_CLIENT_BUILD_NUMBER,
            )
            val issue = profile.consistencyCheck()
            if (issue != null) {
                logger.w(logTag, "Ignoring inconsistent spoof profile: $issue")
            } else {
                val identityChanged = profile != ws.currentIdentifyProfile
                ws.refreshIdentifyProperties(token, profile)
                if (tokenChanged || identityChanged) {
                    ws.updateTokenAndReconnect(token)
                }
            }
        }
    }

    private fun browserOrDefault(browser: String): String = browser

    private fun resolvePrefsToken(): String {
        val accountToken = Prefs[Prefs.TOKEN, ""]
        val gatewayToken = Prefs[Prefs.GATEWAY_USER_TOKEN, ""]
        val oauthToken = Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""]
        val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]
        val isOAuth2Method = connectionMethod == Prefs.RPC_CONNECTION_METHOD_OAUTH2
        return when {
            isOAuth2Method && oauthToken.isNotBlank() -> "Bearer $oauthToken"
            isOAuth2Method -> ""
            // Gateway WebView login uses its own raw account token key; fall back to the
            // legacy account-token key for users who pasted a token manually.
            else -> gatewayToken.takeIf { it.isNotBlank() } ?: accountToken
        }
    }

    private suspend fun launchReapplyPresence() {
        if (resolvePrefsToken().trim().startsWith("Bearer ", ignoreCase = true)) {
            logger.d(logTag, "Skipping presence re-apply for Bearer OAuth2 token")
            return
        }
        val cached = presenceSendMutex.withLock { lastPresence } ?: return
        withContext(Dispatchers.IO) {
            val canStart = reapplyCooldownMutex.withLock {
                val now = System.currentTimeMillis()
                when {
                    // Only skip immediate echoes within a short window so genuine SESSIONS_REPLACE
                    // drops are not suppressed for 15 seconds.
                    now - lastSuccessfulSendTimeMs < RECENT_SEND_THRESHOLD_MS -> {
                        logger.d(logTag, "Skipping presence re-apply: sent ${now - lastSuccessfulSendTimeMs}ms ago")
                        false
                    }
                    now - lastReapplyTimeMs < REAPPLY_COOLDOWN_MS -> {
                        logger.d(logTag, "Skipping presence re-apply (within cooldown)")
                        false
                    }
                    else -> {
                        lastReapplyTimeMs = now
                        true
                    }
                }
            }
            if (!canStart) return@withContext

            val maxAttempts = 3
            var attemptedSend = false

            for (attempt in 1..maxAttempts) {
                delay(if (attempt == 1) 500L else (1_000L shl (attempt - 1)).coerceAtMost(16_000L))
                if (!discordWebSocket.isWebSocketConnected()) continue

                attemptedSend = true
                try {
                    val sent = presenceSendMutex.withLock {
                        val latest = lastPresence ?: cached
                        discordWebSocket.sendActivity(latest)
                    }
                    if (sent) {
                        lastSuccessfulSendTimeMs = System.currentTimeMillis()
                        logger.d(logTag, "Presence re-applied (attempt $attempt)")
                        return@withContext
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.e(logTag, "Presence re-apply attempt $attempt failed: ${e.message.orEmpty()}")
                }
            }

            if (!attemptedSend) {
                reapplyCooldownMutex.withLock { lastReapplyTimeMs = 0L }
                logger.d(logTag, "Presence re-apply postponed: gateway not ready yet")
            } else {
                logger.e(logTag, "Presence re-apply gave up after $maxAttempts attempts")
            }
        }
    }

    private fun presenceHash(commonRpc: CommonRpc, buttons: List<ActivityButton>?): Int {
        var result = 1
        result = 31 * result + commonRpc.name.hashCode()
        result = 31 * result + (commonRpc.details?.hashCode() ?: 0)
        result = 31 * result + (commonRpc.state?.hashCode() ?: 0)
        result = 31 * result + (commonRpc.assets?.largeText?.hashCode() ?: 0)
        result = 31 * result + (commonRpc.assets?.smallText?.hashCode() ?: 0)
        result = 31 * result + (commonRpc.detailsUrl?.hashCode() ?: 0)
        result = 31 * result + (commonRpc.stateUrl?.hashCode() ?: 0)
        result = 31 * result + (commonRpc.largeUrl?.hashCode() ?: 0)
        result = 31 * result + (commonRpc.smallUrl?.hashCode() ?: 0)
        result = 31 * result + normalizedPlaybackState(commonRpc.playbackState)
        result = 31 * result + commonRpc.type
        result = 31 * result + (commonRpc.platform?.hashCode() ?: 0)
        result = 31 * result + imageFingerprint(commonRpc.largeImage)
        result = 31 * result + imageFingerprint(commonRpc.smallImage)
        result = 31 * result + (commonRpc.startOffset != null).hashCode()
        result = 31 * result + (commonRpc.endOffset != null).hashCode()
        result = 31 * result + (buttons?.hashCode() ?: 0)
        return result
    }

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

    private fun isTimelineJump(nextStartOffset: Duration?, nextEndOffset: Duration?): Boolean {
        if (nextStartOffset == null && nextEndOffset == null) return false
        val prevStart = lastPresenceStartOffset
        val prevEnd = lastPresenceEndOffset
        if (nextStartOffset != null && prevStart != null &&
            abs((nextStartOffset - prevStart).inWholeMilliseconds) > TIMELINE_JUMP_TOLERANCE_MS
        ) {
            return true
        }
        if (nextEndOffset != null && prevEnd != null &&
            abs((nextEndOffset - prevEnd).inWholeMilliseconds) > TIMELINE_JUMP_TOLERANCE_MS
        ) {
            return true
        }
        return false
    }

    fun closeRPC() {
        isConnected = false
        discordWebSocket.close()
        rpcScope.cancel()
    }

    /**
     * Clears the active Discord presence by sending an empty activity payload.
     *
     * Internal deduplication, timestamp, resolved-asset, and priority caches are only reset when
     * the outgoing frame is actually accepted by the socket so a failed clear can still be retried.
     *
     * @return `true` if the clear activity frame was sent successfully, `false` otherwise.
     */
    suspend fun clearPresence(): Boolean {
        return presenceSendMutex.withLock {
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
                // Reset dedup/cache state only after confirmed clear so failed clears remain retryable.
                lastPresence = null
                lastPresenceHash = -1
                lastPresenceTimeMs = 0L
                lastPresenceStartOffset = null
                lastPresenceEndOffset = null
                lastResolvedLargeImage = null
                lastResolvedSmallImage = null
                lastSentActivityName = null
                lastSentApplicationId = null
                activeRpcPriority = null
            }
            sent
        }
    }

    fun isRpcRunning(): Boolean = discordWebSocket.isWebSocketConnected()

    /** Underlying transport, exposed so callers can inspect local-IPC identity. */
    val socket: DiscordWebSocket get() = discordWebSocket

    private fun isUserTokenValid(): Boolean {
        val isLocal = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2] ==
            Prefs.RPC_CONNECTION_METHOD_LOCAL || discordWebSocket is LocalDiscordWebSocket
        return isLocal || token.isNotBlank()
    }

    fun isOAuth2TokenAvailable(): Boolean =
        Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""].isNotEmpty()

    fun setName(activityName: String?): KizzyRPC = apply { this.activityName = activityName }

    fun setDetails(details: String?): KizzyRPC = apply { this.details = details }

    fun setState(state: String?): KizzyRPC = apply { this.state = state }

    fun setPartySize(current: Int?, max: Int?): KizzyRPC = apply {
        if (current != null && max != null) {
            this.party = Party(id = "kizzy", size = arrayOf(current, max))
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

    fun setStartOffsetMs(startOffsetMs: Long?): KizzyRPC = apply {
        this.startOffset = startOffsetMs?.coerceAtLeast(0L)?.milliseconds
    }

    fun setEndOffsetMs(endOffsetMs: Long?): KizzyRPC = apply {
        this.endOffset = endOffsetMs?.coerceAtLeast(0L)?.milliseconds
    }

    fun setType(type: Int): KizzyRPC = apply {
        this.type = if (type in Constants.KNOWN_ACTIVITY_TYPES) type else 0
    }

    fun setStatus(status: String?): KizzyRPC = apply { this.status = status }

    fun setPlatform(platform: String?): KizzyRPC = apply { this.platform = platform }

    fun currentButtons(): List<ActivityButton>? = snapshotButtons()

    fun clearButtons(): KizzyRPC = apply { buttonsLock.withLock { buttons.clear() } }

    fun setButton1(label: String?, url: String?): KizzyRPC = apply { addSanitizedButton(label, url) }

    fun setButton2(button2Text: String?, url: String? = null): KizzyRPC = apply { addSanitizedButton(button2Text, url) }

    private fun addSanitizedButton(rawLabel: String?, rawUrl: String?) {
        val cleanLabel = sanitizeButtonLabel(rawLabel) ?: return
        val cleanUrl = sanitizeButtonUrl(rawUrl) ?: return
        buttonsLock.withLock {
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

    private fun applyBuilderState(commonRpc: CommonRpc, status: String?) {
        setName(commonRpc.name.takeIf { it.isNotBlank() })
        setDetails(commonRpc.details?.takeIf { it.isNotBlank() })
        setState(commonRpc.state?.takeIf { it.isNotBlank() })
        setType(commonRpc.type)
        setPlatform(commonRpc.platform?.takeIf { it.isNotBlank() })
        setStatus(effectiveStatus(status))
        setStartOffsetMs(commonRpc.startOffset?.inWholeMilliseconds)
        setEndOffsetMs(commonRpc.endOffset?.inWholeMilliseconds)
        setLargeImage(commonRpc.largeImage, commonRpc.largeText)
        setSmallImage(commonRpc.smallImage, commonRpc.smallText)
        setSmallUrl(
            (commonRpc.smallUrl ?: commonRpc.smallImageChannelUrl ?: commonRpc.stateUrl)
                ?.trim()
                ?.takeIf { it.isNotEmpty() },
        ) // Wire small image click link from builder state
        setStreamUrl((commonRpc.mediaUrl ?: commonRpc.largeUrl ?: commonRpc.detailsUrl)?.trim()?.takeIf { it.isNotEmpty() }) // Preserve primary media/activity URL
    }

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
        explicit?.trim()?.takeIf { it.isNotEmpty() }
            ?: status?.trim()?.takeIf { it.isNotEmpty() }
            ?: "online"

    private fun sanitizeAppAssetKeyForAppId(assetKey: String?, activeAppId: String): String? {
        val key = assetKey?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val targetAppId = activeAppId.trim().takeIf { it.isNotEmpty() } ?: return key
        if (!key.startsWith("app-assets/", ignoreCase = true)) return key
        val assetAppId = key.split('/').getOrNull(1)?.trim()
        // Prevent Discord [?] badges when an app-assets key belongs to a different application_id.
        return if (assetAppId != null && assetAppId == targetAppId) key else null
    }

    suspend fun build(forceRefresh: Boolean = false, priority: Int = RPC_PRIORITY_DEFAULT): Boolean {
        val effectiveName = activityName?.takeIf { it.isNotBlank() }
            ?: details?.takeIf { it.isNotBlank() }
            ?: "Kizzy Enhanced"

        val currentOwner = activeRpcPriority
        if (currentOwner != null && priority > currentOwner && !forceRefresh) {
            logger.d(
                logTag,
                "build() skipping: priority $priority (owner priority $currentOwner has higher priority)",
            )
            return false
        }
        activeRpcPriority = priority

        val cleanButtons = sanitizeButtons(snapshotButtons())
        val resolvedLarge = largeImage.resolveAssetKey(kizzyRepository)
        val resolvedSmall = smallImage.resolveAssetKey(kizzyRepository)
        val cleanDetailsUrl = sanitizeFieldUrl(url).takeIf { type != 1 }
        val cleanStateUrl = sanitizeFieldUrl(stateUrl)
        val cleanLargeUrl = sanitizeFieldUrl(url).takeIf { type != 1 }
        val cleanSmallUrl = sanitizeFieldUrl(smallUrl)
        val currentParty = party

        val nowMs = System.currentTimeMillis()
        val startMs = startOffset?.let { (nowMs - it.inWholeMilliseconds).coerceAtLeast(0L) }
        val endMs = endOffset?.let { (nowMs + it.inWholeMilliseconds).coerceAtLeast(0L) }

        val built = Presence(
            activities = listOf(
                Activity(
                    name = effectiveName.sanitize(),
                    state = state?.sanitize(),
                    stateUrl = cleanStateUrl,
                    details = details?.sanitize(),
                    detailsUrl = cleanDetailsUrl,
                    party = currentParty,
                    type = type,
                    platform = platform?.sanitize(),
                    timestamps = Timestamps(start = startMs, end = endMs)
                        .takeIf { startMs != null || endMs != null },
                    url = sanitizeStreamUrl(url, type),
                    assets = Assets(
                        largeImage = resolvedLarge,
                        smallImage = resolvedSmall,
                        largeText = largeText?.sanitize(),
                        smallText = smallText?.sanitize(),
                        largeUrl = cleanLargeUrl,
                        smallUrl = cleanSmallUrl,
                    ).takeIf { resolvedLarge != null || resolvedSmall != null },
                    buttons = cleanButtons?.map { it.label },
                    metadata = cleanButtons?.let { Metadata(buttonUrls = it.map { b -> b.url }) },
                    applicationId = applicationIdNumber.takeIf { it.isNotEmpty() },
                ),
            ),
            afk = false,
            since = null,
            status = effectiveStatus(status),
        )

        presenceSendMutex.withLock {
            presence = built
            lastPresence = built
            lastResolvedLargeImage = resolvedLarge
            lastResolvedSmallImage = resolvedSmall
        }
        return connectAndSend(built, forceRefresh = forceRefresh)
    }

    suspend fun ensureConnected(timeoutMs: Long = 10_000L): Boolean {
        noteConnectionTransition()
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

    private suspend fun connectAndSend(targetPresence: Presence, forceRefresh: Boolean = false): Boolean {
        noteConnectionTransition()
        refreshFromPrefs()

        if (!isUserTokenValid()) {
            logger.e(
                tag = logTag,
                event = "Token seems to be invalid; please sign in if you haven't",
            )
            return false
        }

        var sentAny = false
        if (discordWebSocket.isWebSocketConnected()) {
            logger.d(logTag, "WebSocket already connected; sending presence on existing connection")
            val sent = presenceSendMutex.withLock {
                discordWebSocket.sendActivity(targetPresence)
            }
            if (sent) {
                lastSuccessfulSendTimeMs = System.currentTimeMillis()
                sentAny = true
            }
            if (!forceRefresh) return sent
        }

        if (!discordWebSocket.isWebSocketConnected()) {
            // A cached session can hold a websocket that was closed by an earlier service
            // teardown. connect() throws for a closed local client; never let that escape
            // and crash the presence caller (which runs on the service main thread).
            try {
                discordWebSocket.connect()
            } catch (e: Exception) {
                logger.w(logTag, "Failed to reconnect Discord RPC: ${e.message}")
                return sentAny
            }
            if (ensureConnected(CONNECT_WAIT_TIMEOUT_MS)) {
                val warmupMs = if (discordWebSocket is LocalDiscordWebSocket) 0L else POST_CONNECT_DELAY_MS
                if (warmupMs > 0L) delay(warmupMs)
            }
        }

        val sent = presenceSendMutex.withLock {
            discordWebSocket.sendActivity(targetPresence)
        }
        if (sent) {
            lastSuccessfulSendTimeMs = System.currentTimeMillis()
            sentAny = true
        }
        return sentAny
    }

    suspend fun updateRPC(
        commonRpc: CommonRpc,
        enableTimestamps: Boolean? = true,
        status: String? = null,
        forceRefresh: Boolean = false,
        priority: Int = RPC_PRIORITY_DEFAULT,
        rememberLastPresence: Boolean = true,
    ): Boolean {
        noteConnectionTransition()
        val resolvedStartOffset: Duration? = if (enableTimestamps == true) {
            (commonRpc.startOffset ?: Duration.ZERO).coerceAtLeast(Duration.ZERO)
        } else {
            null
        }
        val resolvedEndOffset: Duration? = if (enableTimestamps == true) {
            commonRpc.endOffset?.coerceAtLeast(Duration.ZERO)
        } else {
            null
        }

        if (commonRpc.partyCurrentSize != null && commonRpc.partyMaxSize != null) {
            party = Party(id = "kizzy", size = arrayOf(commonRpc.partyCurrentSize, commonRpc.partyMaxSize))
        }

        val presenceName = commonRpc.name.takeIf { it.isNotBlank() }
            ?: commonRpc.appName.takeIf { it.isNotBlank() }
            ?: commonRpc.packageName.takeIf { it.isNotBlank() }
            ?: "Kizzy Enhanced"
        val payload = commonRpc.copy(name = presenceName)

        refreshFromPrefs()

        if (!isUserTokenValid()) {
            logger.e(
                tag = logTag,
                event = "Token seems to be invalid; please sign in if you haven't",
            )
            return false
        }

        val wasConnected = discordWebSocket.isWebSocketConnected()
        if (!wasConnected) {
            // Local IPC sockets are permanently closed on service teardown. If a stale,
            // cached session is reused, connect() throws LocalRpcException - catch it so a
            // presence update can never take down the foreground service.
            try {
                discordWebSocket.connect()
            } catch (e: Exception) {
                logger.w(logTag, "Failed to reconnect Discord RPC: ${e.message}")
                return false
            }
            if (!ensureConnected(CONNECT_WAIT_TIMEOUT_MS)) {
                logger.w(logTag, "WebSocket did not connect within ${CONNECT_WAIT_TIMEOUT_MS}ms")
            } else {
                logger.d(logTag, "WebSocket connected after waiting")
                // Local IPC is READY immediately after the Binder handshake; the 2s
                // Gateway settle delay only wastes time there.
                val warmupMs = if (discordWebSocket is LocalDiscordWebSocket) 0L else POST_CONNECT_DELAY_MS
                if (warmupMs > 0L) delay(warmupMs)
            }

            presenceSendMutex.withLock {
                lastPresenceHash = -1
                lastPresenceTimeMs = 0L
                lastPresenceStartOffset = null
                lastPresenceEndOffset = null
            }
        }

        applyBuilderState(commonRpc = payload, status = status)

        val buttonsSnapshot = snapshotButtons()
        val hash = presenceHash(payload, buttonsSnapshot)

        if (!forceRefresh) {
            inFlightUpdateByHash[hash]?.let { existing ->
                logger.d(logTag, "Joining in-flight updateRPC for hash=$hash")
                return existing.await()
            }
        }

        val worker = rpcScope.async {
            executeUpdateRpc(
                commonRpc = commonRpc,
                payload = payload,
                presenceName = presenceName,
                buttonsSnapshot = buttonsSnapshot,
                hash = hash,
                resolvedStartOffset = resolvedStartOffset,
                resolvedEndOffset = resolvedEndOffset,
                status = status,
                forceRefresh = forceRefresh,
                priority = priority,
                rememberLastPresence = rememberLastPresence,
            )
        }
        val raced = if (!forceRefresh) inFlightUpdateByHash.putIfAbsent(hash, worker) else null
        if (raced != null) {
            worker.cancel()
            return raced.await()
        }
        return try {
            worker.await()
        } finally {
            inFlightUpdateByHash.remove(hash, worker)
        }
    }

    private suspend fun executeUpdateRpc(
        commonRpc: CommonRpc,
        payload: CommonRpc,
        presenceName: String,
        buttonsSnapshot: List<ActivityButton>?,
        hash: Int,
        resolvedStartOffset: Duration?,
        resolvedEndOffset: Duration?,
        status: String?,
        forceRefresh: Boolean,
        priority: Int,
        rememberLastPresence: Boolean,
    ): Boolean {


            val dispatchPlan: Pair<Long, Timestamps?> = presenceSendMutex.withLock {
                val currentOwner = activeRpcPriority
                if (currentOwner != null && priority > currentOwner) {
                    logger.d(
                        logTag,
                        "Skipping presence update from priority $priority (owner priority $currentOwner)",
                    )
                    return@withLock null
                }
                activeRpcPriority = priority

                val contentChanged = hash != lastPresenceHash
                val timelineJumped = isTimelineJump(resolvedStartOffset, resolvedEndOffset)
                val isFirstRun = lastPresenceTimeMs == 0L
                // Content dedup is only valid inside the keepalive window. Beyond it, a
                // same-song tick must re-send so a presence lost to background cleanup,
                // account switching or IPC state desync can be re-established.
                val withinKeepalive = !isFirstRun &&
                    System.currentTimeMillis() - lastPresenceTimeMs < PRESENCE_KEEPALIVE_MAX_MS
                // Reuse prior timestamps when content and timeline stay within tolerance.
                val canReuseTimestamps = !forceRefresh && !isFirstRun && !contentChanged &&
                    !timelineJumped && withinKeepalive
                val cachedTimestamps = if (canReuseTimestamps) {
                    lastPresence?.activities?.firstOrNull()?.timestamps
                } else {
                    null
                }

                if (!forceRefresh && !isFirstRun && !contentChanged && !timelineJumped && withinKeepalive) {
                    logger.d(logTag, "Skipping presence update (content unchanged) hash=$hash")
                    return@withLock null
                }

                val delayMs = if (!forceRefresh && !isFirstRun) {
                    (PRESENCE_MIN_INTERVAL_MS - (System.currentTimeMillis() - lastPresenceTimeMs)).coerceAtLeast(0L)
                } else {
                    0L
                }
                // Return both delay and cached timestamps so dispatch uses consistent anchors.
                delayMs to cachedTimestamps
            } ?: return false

            val (waitMs, previousTimestamps) = dispatchPlan

            if (waitMs > 0L) {
                delay(waitMs)
            }

            val resolvedLargeImage = commonRpc.largeImage.resolveAssetKey(kizzyRepository)
            val resolvedSmallImage = commonRpc.smallImage.resolveAssetKey(kizzyRepository)

            val hideCoverArt = Prefs[Prefs.RPC_HIDE_COVER_ART, false]
            val finalLargeImage = if (hideCoverArt) null else resolvedLargeImage
            val finalSmallImage = if (hideCoverArt) null else resolvedSmallImage

            val defaultLargeImage = Prefs[Prefs.RPC_DEFAULT_COVER_ART_LARGE, ""].takeIf { it.isNotEmpty() }
            val defaultSmallImage = Prefs[Prefs.RPC_DEFAULT_COVER_ART_SMALL, ""].takeIf { it.isNotEmpty() }

            val resolvedDefaultLarge = defaultLargeImage?.let {
                RpcImage.ExternalImage(it).resolveAssetKey(kizzyRepository)
            }
            val resolvedDefaultSmall = defaultSmallImage?.let {
                RpcImage.ExternalImage(it).resolveAssetKey(kizzyRepository)
            }
            val rawLargeWithDefault = if (finalLargeImage != null || hideCoverArt) {
                finalLargeImage
            } else {
                resolvedDefaultLarge
            }
            val rawSmallWithDefault = if (finalSmallImage != null || hideCoverArt) {
                finalSmallImage
            } else {
                resolvedDefaultSmall
            }
            val finalLargeImageWithDefault = sanitizeAppAssetKeyForAppId(rawLargeWithDefault, applicationIdNumber)
            val finalSmallImageWithDefault = sanitizeAppAssetKeyForAppId(rawSmallWithDefault, applicationIdNumber)

            logger.i(
                logTag,
                "Resolved activity assets: " +
                    "large=${finalLargeImageWithDefault?.take(500) ?: "null"} " +
                    "small=${finalSmallImageWithDefault?.take(500) ?: "null"} " +
                    "rawLarge=${commonRpc.largeImage?.toString()?.take(500) ?: "null"} " +
                    "hideCoverArt=$hideCoverArt",
            )

            val activityType = commonRpc.type
            if (activityType == ActivityTypeResolver.CUSTOM_STATUS ||
                activityType == ActivityTypeResolver.HANG_STATUS
            ) {
                logger.w(logTag, "Activity type $activityType is not a standard Rich Presence card type.")
            }

            val cleanButtons = sanitizeButtons(buttonsSnapshot)
            val smallUrlFallback = commonRpc.smallUrl?.takeIf { it.isNotEmpty() }
                ?: commonRpc.smallImageChannelUrl?.takeIf { it.isNotEmpty() }
                ?: commonRpc.stateUrl?.takeIf { it.isNotEmpty() }

            val nowMs = System.currentTimeMillis()
            // Keep existing start anchor across minor offset jitter to prevent clock drift.
            val gatewayStartMs = previousTimestamps?.start
                ?: resolvedStartOffset?.let { (nowMs - it.inWholeMilliseconds).coerceAtLeast(0L) }
            // Keep existing end anchor across minor offset jitter to prevent clock drift.
            val gatewayEndMs = previousTimestamps?.end
                ?: resolvedEndOffset?.let { (nowMs + it.inWholeMilliseconds).coerceAtLeast(0L) }

            val builtPresence = Presence(
                activities = listOf(
                    Activity(
                        name = presenceName.sanitize(),
                        details = commonRpc.details?.takeIf { it.isNotEmpty() }?.sanitize(),
                        state = commonRpc.state?.takeIf { it.isNotEmpty() }?.sanitize(),
                        detailsUrl = sanitizeFieldUrl(commonRpc.detailsUrl), // Keep details text clickable
                        stateUrl = sanitizeFieldUrl(commonRpc.stateUrl), // Keep state/artist text clickable
                        type = activityType,
                        platform = commonRpc.platform?.sanitize(),
                        timestamps = Timestamps(start = gatewayStartMs, end = gatewayEndMs)
                            .takeIf { gatewayStartMs != null || gatewayEndMs != null },
                        url = sanitizeStreamUrl(commonRpc.mediaUrl ?: commonRpc.largeUrl ?: commonRpc.detailsUrl, activityType), // Keep activity stream/media link populated
                        assets = Assets(
                            largeImage = finalLargeImageWithDefault,
                            smallImage = finalSmallImageWithDefault,
                            largeText = if (finalLargeImageWithDefault != null) commonRpc.assets?.largeText?.sanitize() else null,
                            smallText = if (finalSmallImageWithDefault != null) commonRpc.assets?.smallText?.sanitize() else null,
                            largeUrl = sanitizeFieldUrl(commonRpc.largeUrl)?.takeIf { it.isNotBlank() }, // Keep large image clickable
                            smallUrl = sanitizeFieldUrl(smallUrlFallback)?.takeIf { it.isNotBlank() }, // Keep small image clickable
                        ).takeIf { finalLargeImageWithDefault != null || finalSmallImageWithDefault != null },
                        party = party?.let { cached ->
                            cached.copy(
                                id = commonRpc.party?.id?.takeIf { it.isNotBlank() } ?: cached.id,
                            )
                        },
                        // Canonical capability mapping: secrets (join/spectate/match), flags,
                        // parent app id, and status display type from the CommonRpc payload.
                        secrets = commonRpc.secrets?.let {
                            Secrets(
                                join = it.join?.takeIf { v -> v.isNotBlank() },
                                spectate = it.spectate?.takeIf { v -> v.isNotBlank() },
                                match = it.match?.takeIf { v -> v.isNotBlank() },
                            )
                        },
                        flags = commonRpc.flags.takeIf { it != 0 },
                        parentApplicationId = commonRpc.parentApplicationId.takeIf { it.isNotBlank() },
                        statusDisplayType = commonRpc.statusDisplayType,
                        buttons = cleanButtons?.map { it.label },
                        metadata = cleanButtons?.let { Metadata(buttonUrls = it.map { b -> b.url }) },
                        applicationId = applicationIdNumber.takeIf { it.isNotEmpty() },
                    ),
                ),
                afk = false,
                since = null,
                status = effectiveStatus(status),
            )

            val sentResult = presenceSendMutex.withLock {
                val currentName = builtPresence.activities?.firstOrNull()?.name
                val currentAppId = builtPresence.activities?.firstOrNull()?.applicationId
                val identityChanged = lastSentActivityName != null &&
                    (lastSentActivityName != currentName || lastSentApplicationId != currentAppId)
                if (identityChanged) {
                    // Clear the cached activity before publishing the new track so Discord
                    // cannot keep displaying the previous song's card.
                    discordWebSocket.sendActivity(
                        Presence(activities = emptyList(), afk = false, since = null, status = effectiveStatus(status)),
                    )
                    delay(120L)
                }
                val sent = discordWebSocket.sendActivity(builtPresence)
                if (sent) {
                    lastSentActivityName = currentName
                    lastSentApplicationId = currentAppId
                }
                val sendTimestampMs = System.currentTimeMillis()
                presence = builtPresence
                lastPresence = builtPresence
                if (sent) {
                    lastSuccessfulSendTimeMs = sendTimestampMs
                    // Advance rate-limit timestamp and deduplication hash only when a send actually
                    // succeeded so failed/queued attempts do not suppress retries for the same track.
                    lastPresenceTimeMs = sendTimestampMs
                    lastPresenceHash = hash
                    lastPresenceStartOffset = resolvedStartOffset
                    lastPresenceEndOffset = resolvedEndOffset
                    lastResolvedLargeImage = finalLargeImageWithDefault
                    lastResolvedSmallImage = finalSmallImageWithDefault
                } else {
                    logger.w(logTag, "Presence not sent (socket not ready); will re-apply on reconnect")
                }
                sent
            }

            if (rememberLastPresence) {
                rememberLastPresence(
                    commonRpc = payload,
                    buttonsSnapshot = buttonsSnapshot,
                    startOffset = resolvedStartOffset,
                    endOffset = resolvedEndOffset,
                    largeImage = finalLargeImageWithDefault,
                    smallImage = finalSmallImageWithDefault,
                )
            }
            return sentResult
 
    }

    private fun rememberLastPresence(
        commonRpc: CommonRpc,
        buttonsSnapshot: List<ActivityButton>?,
        startOffset: Duration?,
        endOffset: Duration?,
        largeImage: String?,
        smallImage: String?,
    ) {
        val button1 = buttonsSnapshot?.getOrNull(0)
        val button2 = buttonsSnapshot?.getOrNull(1)
        val smallUrlForConfig = commonRpc.smallUrl?.takeIf { it.isNotEmpty() }
            ?: commonRpc.smallImageChannelUrl?.takeIf { it.isNotEmpty() }
            ?: commonRpc.stateUrl?.takeIf { it.isNotEmpty() }

        val config = com.himyjan.kizzy.domain.model.rpc.RpcConfig(
            name = commonRpc.name,
            details = commonRpc.details.orEmpty(),
            state = commonRpc.state.orEmpty(),
            type = commonRpc.type.toString(),
            timestampsStart = startOffset?.inWholeMilliseconds?.toString().orEmpty(),
            timestampsStop = endOffset?.inWholeMilliseconds?.toString().orEmpty(),
            largeImage = largeImage.orEmpty(),
            smallImage = smallImage.orEmpty(),
            largeText = commonRpc.assets?.largeText.orEmpty(),
            smallText = commonRpc.assets?.smallText.orEmpty(),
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
        private const val PRESENCE_MIN_INTERVAL_MS = 4_000L
        // Upper bound for content dedup: same content may be skipped only within this
        // window; after it, one keepalive presence re-send is allowed.
        private const val PRESENCE_KEEPALIVE_MAX_MS = 90_000L
        private const val POST_CONNECT_DELAY_MS = 2_000L
        private const val TIMELINE_JUMP_TOLERANCE_MS = 3_000L
        private const val REAPPLY_COOLDOWN_MS = 30_000L
        // Short echo guard (750ms) to absorb immediate gateway echoes without suppressing
        // recovery if SESSIONS_REPLACE drops a presence after a send.
        private const val RECENT_SEND_THRESHOLD_MS = 750L
        private const val CONNECT_WAIT_TIMEOUT_MS = 15_000L
        private const val MAX_RPC_TEXT_LENGTH = 128
        private const val MAX_BUTTON_LABEL_LENGTH = 32
        private const val MAX_URL_LENGTH = 512
        private const val MAX_BUTTONS = 2
        private const val RPC_PRIORITY_DEFAULT = 100

        private const val DEFAULT_CLIENT_VERSION = "16.3.8"
        private const val DEFAULT_CLIENT_BUILD_NUMBER = 16388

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

        private fun sanitizeStreamUrl(raw: String?, type: Int?): String? {
            if (type != 1 || !isHttpOrHttps(raw)) return null
            val trimmed = raw!!.trim()
            val lower = trimmed.lowercase()
            val isSupportedHost = lower.contains("twitch.tv") ||
                lower.contains("youtube.com") ||
                lower.contains("youtu.be")
            return if (isSupportedHost) trimmed else null
        }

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