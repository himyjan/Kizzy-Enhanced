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
 * Normalizes a Discord asset reference for the presence activity payload.
 *
 * Accepts:
 * - `mp:external/<id>` and `mp:attachments/<id>` keys (passed through after validation)
 * - Raw asset IDs (alphanumeric/dash/underscore) — prefixed with `mp:external/`
 * - Direct `https://` URLs (Discord accepts these in activity assets)
 *
 * Rejects anything else (raw http:// URLs, malformed keys, empty strings) so Discord
 * never receives an invalid asset reference that would render as [?].
 */
private fun String.safeDiscordAsset(): String? = when {
    startsWith("mp:attachments/", ignoreCase = true) -> this
    startsWith("mp:external/", ignoreCase = true) ->
        takeIf { !contains("/http", ignoreCase = true) }
    startsWith("http://", ignoreCase = true) || startsWith("https://", ignoreCase = true) -> this
    else -> {
        // Raw asset ID (e.g. from uploadImage() without mp: prefix) — add the prefix
        val id = trim()
        if (id.isNotEmpty() && id.length >= 4 && id.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
            "mp:external/$id"
        } else {
            null
        }
    }
}

/**
 * Builds, sanitizes, rate-limits, deduplicates, and sends Discord Rich Presence payloads
 * over [DiscordWebSocket] for a single RPC session instance.
 *
 * All timestamps are stored internally as [kotlin.time.Duration] offsets (elapsed from
 * now for `startOffset`, remaining from now for `endOffset`). They are converted to epoch
 * milliseconds only at the Discord gateway boundary when constructing the transport
 * `Timestamps` payload.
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

    private val logTag = if (!instanceId.isNullOrBlank()) "KizzyRPC[$instanceId]" else "KizzyRPC"

    private val rpcScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val presenceSendMutex = Mutex()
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
    private var largeText: String? = null
    private var smallText: String? = null
    private var status: String? = null

    /** Elapsed offset from now (`Timestamps.start = now - startOffset`). */
    private var startOffset: Duration? = null

    /** Remaining offset from now (`Timestamps.end = now + endOffset`). */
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

    /** Hash of the last successfully sent presence payload, for deduplication across rapid callbacks. */
    private var lastSentPresenceHash: Int = Int.MIN_VALUE
    /** Timestamp of the last presence send, for debouncing bursty updates. */
    private var lastSendTimeMs: Long = 0L

    private var lastPresenceTimeMs: Long = 0L
    private var lastPresenceHash: Int = -1
    private var lastReapplyTimeMs: Long = 0L
    private var lastPresenceStartOffset: Duration? = null
    private var lastPresenceEndOffset: Duration? = null
    private var lastPresence: Presence? = null

    init {
        discordWebSocket.onPresenceDropped = {
            rpcScope.launch {
                // Clear connection state so a closed or half-open socket is never treated
                // as already connected on the next send attempt.
                isConnected = false
                launchReapplyPresence()
            }
        }
    }

    private fun resolveApplicationId(): String =
        pinnedApplicationId?.takeIf { it.isNotBlank() }
            ?: applicationId?.takeIf { it.isNotBlank() }
            ?: Prefs[Prefs.CUSTOM_ACTIVITY_APPLICATION_ID, ""]

    private fun snapshotButtons(): List<ActivityButton>? = buttonsLock.withLock {
        if (buttons.isEmpty()) null else buttons.toList()
    }

    /** Marks the session connected and triggers a guarded presence re-apply if needed. */
    suspend fun markConnected() {
        isConnected = true
        connectionFailures = 0
        launchReapplyPresence()
    }

    /** Refreshes the active token (unless pinned), reconnects if changed on a live socket,
     * and updates gateway `Identify` properties with current platform/device settings. */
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
        val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]

        // Gateway spoof platforms (SPOOF_PLATFORMS) only apply to a raw Gateway IDENTIFY.
        // OAuth2 / Local do not spoof IDENTIFY client properties.
        val (browser, os, spooferDevice) = if (connectionMethod == Prefs.RPC_CONNECTION_METHOD_GATEWAY) {
            PlatformIcons.spoofIdentifyProperties(platformValue)
        } else {
            Triple("Discord Client", "Windows", "ktor")
        }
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

    private suspend fun launchReapplyPresence() {
        val cached = presenceSendMutex.withLock { lastPresence } ?: return
        withContext(Dispatchers.IO) {
            val canStart = reapplyCooldownMutex.withLock {
                val now = System.currentTimeMillis()
                when {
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
                delay(if (attempt == 1) 500L else 2_000L)
                if (!discordWebSocket.isWebSocketConnected()) continue

                attemptedSend = true
                try {
                    val latest = presenceSendMutex.withLock { lastPresence ?: cached }
                    val payloadHash = presenceHash(latest)
                    if (payloadHash == lastSentPresenceHash) {
                        logger.d(logTag, "Skipping duplicate presence re-apply (hash=$payloadHash)")
                        lastSuccessfulSendTimeMs = System.currentTimeMillis()
                        return@withContext
                    }
                    val sent = discordWebSocket.sendActivity(latest)
                    if (sent) {
                        lastSuccessfulSendTimeMs = System.currentTimeMillis()
                        lastSentPresenceHash = payloadHash
                        lastSendTimeMs = System.currentTimeMillis()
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

    /** Hash of a built [Presence] payload for deduplication of identical sends. */
    private fun presenceHash(presence: Presence): Int {
        var result = 1
        presence.activities?.firstOrNull()?.let { activity ->
            result = 31 * result + (activity.name?.hashCode() ?: 0)
            result = 31 * result + (activity.state?.hashCode() ?: 0)
            result = 31 * result + (activity.details?.hashCode() ?: 0)
            result = 31 * result + (activity.detailsUrl?.hashCode() ?: 0)
            result = 31 * result + (activity.type ?: 0)
            result = 31 * result + (activity.platform?.hashCode() ?: 0)
            result = 31 * result + (activity.assets?.largeImage?.hashCode() ?: 0)
            result = 31 * result + (activity.assets?.smallImage?.hashCode() ?: 0)
            result = 31 * result + (activity.assets?.largeText?.hashCode() ?: 0)
            result = 31 * result + (activity.assets?.smallText?.hashCode() ?: 0)
            result = 31 * result + (activity.assets?.largeUrl?.hashCode() ?: 0)
            result = 31 * result + (activity.assets?.smallUrl?.hashCode() ?: 0)
            result = 31 * result + (activity.timestamps?.hashCode() ?: 0)
            result = 31 * result + (activity.url?.hashCode() ?: 0)
            result = 31 * result + (activity.buttons?.hashCode() ?: 0)
            result = 31 * result + (activity.metadata?.hashCode() ?: 0)
            result = 31 * result + (activity.applicationId?.hashCode() ?: 0)
        }
        result = 31 * result + presence.afk.hashCode()
        result = 31 * result + (presence.status?.hashCode() ?: 0)
        return result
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

    /** Closes the gateway connection and cancels background RPC coroutines. */
    fun closeRPC() {
        isConnected = false
        discordWebSocket.close()
        rpcScope.cancel()
    }

    /** Clears active presence on Discord and resets cached deduplication/priority state. */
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
            lastPresenceStartOffset = null
            lastPresenceEndOffset = null
            lastResolvedLargeImage = null
            lastResolvedSmallImage = null
            activeRpcPriority = null
        }
    }

    fun isRpcRunning(): Boolean = discordWebSocket.isWebSocketConnected()

    /**
     * The local transport talks to the installed Discord app over binder IPC and
     * needs no token; remote gateway sessions still require a valid token.
     */
    private fun isUserTokenValid(): Boolean {
        val isLocal = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2] ==
            Prefs.RPC_CONNECTION_METHOD_LOCAL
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

    /** Sets the elapsed-start offset from now (`Duration`). Discord counts upward from this instant. */
    fun setStartOffsetMs(startOffsetMs: Long?): KizzyRPC = apply {
        this.startOffset = startOffsetMs?.coerceAtLeast(0L)?.milliseconds
    }

    /** Sets the remaining offset from now (`Duration`). Discord counts downward toward this instant. */
    fun setEndOffsetMs(endOffsetMs: Long?): KizzyRPC = apply {
        this.endOffset = endOffsetMs?.coerceAtLeast(0L)?.milliseconds
    }

    fun setType(type: Int): KizzyRPC = apply {
        this.type = if (type in Constants.KNOWN_ACTIVITY_TYPES) type else 0
    }

    fun setStatus(status: String?): KizzyRPC = apply { this.status = status }

    fun setPlatform(platform: String?): KizzyRPC = apply { this.platform = platform }

    fun currentButtons(): List<ActivityButton>? = snapshotButtons()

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

    /** Mirrors an updateRPC payload into builder fields used by build() heartbeats. */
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
        setStreamUrl(commonRpc.mediaUrl?.takeIf { it.isNotBlank() })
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

    private fun effectiveStatus(explicit: String?): String? =
        explicit?.takeIf { it.isNotBlank() } ?: status?.takeIf { it.isNotBlank() }

    /** Builds a Rich Presence payload from builder properties and sends it over the gateway. */
    suspend fun build(forceRefresh: Boolean = false, priority: Int = RPC_PRIORITY_DEFAULT) {
        // Fall back to details or a default name so presence is never sent with a blank title
        // (Discord renders just "Playing"/"Listening" when name is empty).
        val effectiveName = activityName?.takeIf { it.isNotBlank() }
            ?: details?.takeIf { it.isNotBlank() }
            ?: "Kizzy Enhanced"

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

        // Convert stored Duration offsets into epoch timestamps right at the Discord gateway boundary.
        val nowMs = System.currentTimeMillis()
        val startMs = startOffset?.let { (nowMs - it.inWholeMilliseconds).coerceAtLeast(0L) }
        val endMs = endOffset?.let { (nowMs + it.inWholeMilliseconds).coerceAtLeast(0L) }

        val built = Presence(
            activities = listOf(
                Activity(
                    name = effectiveName.sanitize(),
                    state = state?.sanitize(),
                    details = details?.sanitize(),
                    detailsUrl = if (type != 1) sanitizeFieldUrl(url) else null,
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
                        largeUrl = if (type != 1) sanitizeFieldUrl(url)?.takeIf { it.isNotBlank() } else null,
                        smallUrl = smallUrl?.sanitize()?.takeIf { it.isNotBlank() },
                    ).takeIf { resolvedLarge != null || resolvedSmall != null },
                    buttons = cleanButtons?.map { it.label },
                    metadata = cleanButtons?.let { Metadata(buttonUrls = it.map { b -> b.url }) },
                    applicationId = applicationIdNumber.takeIf { it.isNotEmpty() },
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

    /** Waits until the WebSocket connects or [timeoutMs] expires. */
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

        // Deduplicate: skip if the payload is identical to the last successfully sent one
        // (unless forced). Prevents bursty duplicate PRESENCE_UPDATE sends when multiple
        // presence or asset callbacks fire together on the same trigger.
        val payloadHash = presenceHash(targetPresence)
        if (!forceRefresh && payloadHash == lastSentPresenceHash) {
            logger.d(logTag, "Skipping duplicate presence send (hash=$payloadHash)")
            return
        }

        // Debounce: skip rapid duplicate sends within the debounce window (unless forced).
        val now = System.currentTimeMillis()
        if (!forceRefresh && now - lastSendTimeMs < PRESENCE_SEND_DEBOUNCE_MS
            && payloadHash == lastSentPresenceHash
        ) {
            logger.d(logTag, "Skipping debounced presence send (hash=$payloadHash)")
            return
        }

        if (discordWebSocket.isWebSocketConnected()) {
            logger.d(logTag, "WebSocket already connected; sending presence on existing connection")
            val sent = presenceSendMutex.withLock {
                discordWebSocket.sendActivity(targetPresence)
            }
            if (sent) {
                lastSuccessfulSendTimeMs = System.currentTimeMillis()
                lastSentPresenceHash = payloadHash
                lastSendTimeMs = now
            }
            if (!forceRefresh) return
        }

        if (!discordWebSocket.isWebSocketConnected()) {
            discordWebSocket.connect()
            if (ensureConnected(CONNECT_WAIT_TIMEOUT_MS)) {
                delay(POST_CONNECT_DELAY_MS)
            }
        }

        val sent = presenceSendMutex.withLock {
            discordWebSocket.sendActivity(targetPresence)
        }
        if (sent) {
            lastSuccessfulSendTimeMs = System.currentTimeMillis()
            lastSentPresenceHash = payloadHash
            lastSendTimeMs = now
        }
    }

    /**
     * Builds and transmits a Rich Presence update from [commonRpc] with priority checks,
     * deduplication, rate limiting, cover-art fallbacks, and optional history recording.
     */
    suspend fun updateRPC(
        commonRpc: CommonRpc,
        enableTimestamps: Boolean? = true,
        status: String? = null,
        forceRefresh: Boolean = false,
        priority: Int = RPC_PRIORITY_DEFAULT,
        rememberLastPresence: Boolean = true,
    ) {
        // When timestamps are enabled but no start offset was supplied, default to Duration.ZERO
        // so Discord renders a live elapsed counter from now.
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

        // Discord renders only the "Playing" header when Activity.name is blank. Fall back to
        // the detected app name, its package, or a stable default so a presence card is never
        // sent without a name (another instance with no context must not hide this one).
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
            return
        }

        val wasConnected = discordWebSocket.isWebSocketConnected()
        if (!wasConnected) {
            discordWebSocket.connect()
            if (!ensureConnected(CONNECT_WAIT_TIMEOUT_MS)) {
                logger.w(logTag, "WebSocket did not connect within ${CONNECT_WAIT_TIMEOUT_MS}ms")
            } else {
                logger.d(logTag, "WebSocket connected after waiting")
                delay(POST_CONNECT_DELAY_MS)
            }

            presenceSendMutex.withLock {
                lastPresenceHash = -1
                lastPresenceTimeMs = 0L
                lastPresenceStartOffset = null
                lastPresenceEndOffset = null
            }
        }

        // Keep the legacy builder state in sync so services that use build() for lightweight
        // heartbeats (Manual RPC, App Detection) can re-apply the same presence without
        // hitting "activity name is empty" or sending a card with missing details.
        applyBuilderState(commonRpc = payload, status = status)

        val buttonsSnapshot = snapshotButtons()
        val hash = presenceHash(payload, buttonsSnapshot)

        val waitMs: Long = presenceSendMutex.withLock {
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

            if (!forceRefresh && !isFirstRun && !contentChanged && !timelineJumped) {
                logger.d(logTag, "Skipping presence update (content unchanged) hash=$hash")
                return@withLock null
            }

            if (!forceRefresh && !isFirstRun) {
                (PRESENCE_MIN_INTERVAL_MS - (System.currentTimeMillis() - lastPresenceTimeMs)).coerceAtLeast(0L)
            } else {
                0L
            }
        } ?: return

        if (waitMs > 0L) {
            delay(waitMs)
        }

        // Resolve images outside the mutex so slow network/icon loads don't block other callers.
        val resolvedLargeImage = commonRpc.largeImage?.resolveImage(kizzyRepository)?.safeDiscordAsset()
        val resolvedSmallImage = commonRpc.smallImage?.resolveImage(kizzyRepository)?.safeDiscordAsset()

        val hideCoverArt = Prefs[Prefs.RPC_HIDE_COVER_ART, false]
        val finalLargeImage = if (hideCoverArt) null else resolvedLargeImage
        val finalSmallImage = if (hideCoverArt) null else resolvedSmallImage

        val defaultLargeImage = Prefs[Prefs.RPC_DEFAULT_COVER_ART_LARGE, ""].takeIf { it.isNotEmpty() }
        val defaultSmallImage = Prefs[Prefs.RPC_DEFAULT_COVER_ART_SMALL, ""].takeIf { it.isNotEmpty() }
        // Resolve default cover art through the repository so gallery-picked content:// URIs
        // are uploaded to an https attachment URL and https URLs are normalized/cached.
        // Falls back to null when no default is configured or resolution fails.
        val resolvedDefaultLarge = defaultLargeImage?.let {
            kizzyRepository.getImage(it)?.safeDiscordAsset()
        }
        val resolvedDefaultSmall = defaultSmallImage?.let {
            kizzyRepository.getImage(it)?.safeDiscordAsset()
        }
        val finalLargeImageWithDefault = if (finalLargeImage != null || hideCoverArt) {
            finalLargeImage
        } else {
            resolvedDefaultLarge
        }
        val finalSmallImageWithDefault = if (finalSmallImage != null || hideCoverArt) {
            finalSmallImage
        } else {
            resolvedDefaultSmall
        }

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

        // Convert Duration offsets into epoch milliseconds only right before sending over the gateway.
        val nowMs = System.currentTimeMillis()
        val gatewayStartMs = resolvedStartOffset?.let { (nowMs - it.inWholeMilliseconds).coerceAtLeast(0L) }
        val gatewayEndMs = resolvedEndOffset?.let { (nowMs + it.inWholeMilliseconds).coerceAtLeast(0L) }

        val builtPresence = Presence(
            activities = listOf(
                Activity(
                    name = presenceName.sanitize(),
                    details = commonRpc.details?.takeIf { it.isNotEmpty() }?.sanitize(),
                    state = commonRpc.state?.takeIf { it.isNotEmpty() }?.sanitize(),
                    detailsUrl = sanitizeFieldUrl(commonRpc.detailsUrl),
                    stateUrl = sanitizeFieldUrl(commonRpc.stateUrl),
                    type = activityType,
                    platform = commonRpc.platform?.sanitize(),
                    timestamps = Timestamps(start = gatewayStartMs, end = gatewayEndMs)
                        .takeIf { gatewayStartMs != null || gatewayEndMs != null },
                    url = sanitizeStreamUrl(commonRpc.mediaUrl, activityType),
                    assets = Assets(
                        largeImage = finalLargeImageWithDefault,
                        smallImage = finalSmallImageWithDefault,
                        largeText = commonRpc.assets?.largeText?.sanitize(),
                        smallText = commonRpc.assets?.smallText?.sanitize(),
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

        presenceSendMutex.withLock {
            val sent = discordWebSocket.sendActivity(builtPresence)
            if (sent) {
                lastSuccessfulSendTimeMs = System.currentTimeMillis()
            } else {
                logger.w(logTag, "Presence not sent (socket not ready); will re-apply on reconnect")
            }

            presence = builtPresence
            lastPresence = builtPresence
            lastPresenceHash = hash
            lastPresenceTimeMs = System.currentTimeMillis()
            lastPresenceStartOffset = resolvedStartOffset
            lastPresenceEndOffset = resolvedEndOffset
            lastResolvedLargeImage = finalLargeImageWithDefault
            lastResolvedSmallImage = finalSmallImageWithDefault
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
        private const val POST_CONNECT_DELAY_MS = 2_000L
        private const val TIMELINE_JUMP_TOLERANCE_MS = 3_000L
        private const val REAPPLY_COOLDOWN_MS = 1_000L
        private const val RECENT_SEND_THRESHOLD_MS = 15_000L
        private const val CONNECT_WAIT_TIMEOUT_MS = 15_000L
        /** Debounce window for rapid duplicate presence sends (milliseconds). */
        private const val PRESENCE_SEND_DEBOUNCE_MS = 300L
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