/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * KizzyRPC.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Coordinates building, sanitizing, rate-limiting, deduplicating, and transmitting Discord
 * Rich Presence payloads over [DiscordWebSocket].
 */
class KizzyRPC @Inject constructor(
    private var token: String,
    private val kizzyRepository: KizzyRepository,
    private val discordWebSocket: DiscordWebSocket,
    private val logger: Logger,
    private val applicationId: String? = null,
) {
    private val rpcScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    init {
        if (discordWebSocket is DiscordWebSocketImpl) {
            discordWebSocket.onPresenceDropped = {
                rpcScope.launch {
                    launchReapplyPresence()
                }
            }
        }
    }

    private var presence: Presence = Presence(
        activities = emptyList(),
        afk = true,
        status = null,
    )
    private var activityName: String? = null
    private var applicationIdNumber: String =
        applicationId?.takeIf { it.isNotEmpty() }
            ?: Prefs[Prefs.CUSTOM_ACTIVITY_APPLICATION_ID, Constants.APPLICATION_ID]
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
    private val buttons = ArrayList<ActivityButton>()
    private val buttonsLock = ReentrantLock()
    private var url: String? = null

    // Lower number = higher priority when multiple RPC sources compete for the same user presence.
    @Volatile
    private var activeRpcPriority: Int? = null

    private companion object {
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

        private fun sanitizeButtonUrl(raw: String?): String? {
            val trimmed = raw?.trim() ?: return null
            if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return null
            if (!trimmed.startsWith("http://", ignoreCase = true) &&
                !trimmed.startsWith("https://", ignoreCase = true)
            ) {
                return null
            }
            return trimmed
        }

        private fun sanitizeButtonLabel(raw: String?): String? {
            val trimmed = raw?.trim() ?: return null
            if (trimmed.isEmpty()) return null
            return trimmed.take(MAX_BUTTON_LABEL_LENGTH)
        }

        // Discord only accepts top-level activity `url` for Streaming (type 1) with Twitch/YouTube URLs.
        private fun sanitizeStreamUrl(raw: String?, type: Int?): String? {
            if (type != 1) return null
            val trimmed = raw?.trim() ?: return null
            if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return null
            if (!trimmed.startsWith("http://", ignoreCase = true) &&
                !trimmed.startsWith("https://", ignoreCase = true)
            ) {
                return null
            }
            val lower = trimmed.lowercase()
            val isSupportedHost = lower.contains("twitch.tv") ||
                lower.contains("youtube.com") ||
                lower.contains("youtu.be")
            return if (isSupportedHost) trimmed else null
        }

        private fun sanitizeFieldUrl(raw: String?): String? {
            val trimmed = raw?.trim() ?: return null
            if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH) return null
            if (!trimmed.startsWith("http://", ignoreCase = true) &&
                !trimmed.startsWith("https://", ignoreCase = true)
            ) {
                return null
            }
            val decoded = try {
                URLDecoder.decode(trimmed, StandardCharsets.UTF_8.name())
            } catch (_: Exception) {
                trimmed
            }
            // Replace fullwidth brackets so Discord does not drop activities carrying encoded brackets.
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

    private val presenceSendMutex = Mutex()
    private var lastPresenceTimeMs: Long = 0L
    private var lastPresenceHash: Int = -1
    private var lastReapplyTimeMs: Long = 0L

    @Volatile
    private var isConnected = false

    @Volatile
    private var connectionFailures = 0

    @Volatile
    private var lastResolvedLargeImage: String? = null

    @Volatile
    private var lastResolvedSmallImage: String? = null

    private var lastPresenceStart: Long? = null
    private var lastPresenceEnd: Long? = null
    private var lastConnectedTimeMs: Long = 0L
    private var lastPresence: Presence? = null

    @Volatile
    private var lastSuccessfulSendTimeMs: Long = 0L

    /**
     * Records a connection event and triggers a presence re-apply when needed.
     */
    suspend fun markConnected() {
        lastConnectedTimeMs = System.currentTimeMillis()
        launchReapplyPresence()
    }

    /**
     * Refreshes authentication token, connection mode, and identify spoofing properties
     * from [Prefs], reconnecting if the effective token changed on an active socket.
     */
    suspend fun refreshFromPrefs() {
        val accountToken = Prefs[Prefs.TOKEN, ""]
        val oauthToken = Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""]
        val connectionMethod = Prefs[Prefs.RPC_CONNECTION_METHOD, Prefs.RPC_CONNECTION_METHOD_OAUTH2]

        val isOAuth2Method = connectionMethod == Prefs.RPC_CONNECTION_METHOD_OAUTH2
        val newToken = when {
            isOAuth2Method && oauthToken.isNotBlank() -> "Bearer $oauthToken"
            isOAuth2Method -> ""
            else -> accountToken
        }

        logger.d("KizzyRPC", "refreshFromPrefs: connectionMethod=$connectionMethod tokenLen=${newToken.length}")

        val tokenChanged = newToken != token
        token = newToken

        if (tokenChanged && discordWebSocket.isWebSocketConnected()) {
            logger.d("KizzyRPC", "Token changed, reconnecting WebSocket with new token")
            (discordWebSocket as? DiscordWebSocketImpl)?.updateTokenAndReconnect(token)
        }

        val platformValue = Prefs[Prefs.MANUAL_RPC_PLATFORM, "android"]
            .trim()
            .ifEmpty { "android" }
        val (browser, os, spooferDevice) = Constants.spoofIdentifyProperties(platformValue)
        val device = if (isOAuth2Method) {
            Prefs[Prefs.DISCORD_OAUTH2_APPLICATION_CLIENT_ID, "1571063796418744412"]
                .ifBlank { spooferDevice }
        } else {
            spooferDevice
        }
        (discordWebSocket as? DiscordWebSocketImpl)?.refreshIdentifyProperties(token, browser, os, device)
    }

    private suspend fun launchReapplyPresence() {
        if (lastPresence == null) return
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            if (now - lastSuccessfulSendTimeMs < RECENT_SEND_THRESHOLD_MS) {
                logger.d(
                    "KizzyRPC",
                    "Skipping presence re-apply: sent ${now - lastSuccessfulSendTimeMs}ms ago",
                )
                return@withContext
            }
            if (now - lastReapplyTimeMs < REAPPLY_COOLDOWN_MS) {
                logger.d("KizzyRPC", "Skipping presence re-apply (within cooldown)")
                return@withContext
            }

            lastReapplyTimeMs = now
            val maxAttempts = 3
            var attemptedSend = false

            for (attempt in 1..maxAttempts) {
                delay(if (attempt == 1) 500L else 2000L)
                if (!discordWebSocket.isWebSocketConnected()) {
                    continue
                }
                attemptedSend = true
                try {
                    val sent = presenceSendMutex.withLock {
                        val latest = lastPresence ?: return@withLock false
                        discordWebSocket.sendActivity(latest)
                    }
                    if (sent) {
                        logger.i("KizzyRPC", "Presence re-applied (attempt $attempt)")
                        return@withContext
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.e("KizzyRPC", "Presence re-apply attempt $attempt failed: ${e.message.orEmpty()}")
                }
            }

            if (!attemptedSend) {
                lastReapplyTimeMs = 0L
                logger.d("KizzyRPC", "Presence re-apply postponed: gateway not ready yet")
            } else {
                logger.e("KizzyRPC", "Presence re-apply gave up after $maxAttempts attempts")
            }
        }
    }

    private fun presenceHash(commonRpc: CommonRpc, buttons: List<ActivityButton>?): Int {
        var result = 1
        result = 31 * result + commonRpc.name.hashCode()
        result = 31 * result + (commonRpc.details?.hashCode() ?: 0)
        result = 31 * result + (commonRpc.state?.hashCode() ?: 0)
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

    // Transient buffering/connecting states represent the same active playback session.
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

    private fun isTimelineJump(timestamps: Timestamps?): Boolean {
        if (timestamps == null) return false
        val newStart = timestamps.start
        val newEnd = timestamps.end
        if (newStart != null && lastPresenceStart != null &&
            abs(newStart - lastPresenceStart!!) > TIMELINE_JUMP_TOLERANCE_MS
        ) {
            return true
        }
        if (newEnd != null && lastPresenceEnd != null &&
            abs(newEnd - lastPresenceEnd!!) > TIMELINE_JUMP_TOLERANCE_MS
        ) {
            return true
        }
        return false
    }

    /**
     * Closes the underlying gateway socket without blocking.
     */
    fun closeRPC() {
        discordWebSocket.close()
    }

    /**
     * Clears the active presence while keeping the online profile status and releasing slot ownership.
     */
    suspend fun clearPresence() {
        presenceSendMutex.withLock {
            discordWebSocket.sendActivity(
                Presence(
                    activities = emptyList(),
                    afk = false,
                    since = null,
                    status = effectiveStatus(null),
                ),
            )
            lastPresence = null
            lastPresenceHash = -1
            lastPresenceStart = null
            lastPresenceEnd = null
            lastResolvedLargeImage = null
            lastResolvedSmallImage = null
            activeRpcPriority = null
        }
    }

    /**
     * Returns true when the underlying WebSocket reports an active connection.
     */
    fun isRpcRunning(): Boolean = discordWebSocket.isWebSocketConnected()

    private fun isUserTokenValid(): Boolean = token.isNotBlank()

    /**
     * Returns true if an OAuth2 access token is stored in preferences.
     */
    fun isOAuth2TokenAvailable(): Boolean =
        Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""].isNotEmpty()

    fun setName(activityName: String?): KizzyRPC {
        this.activityName = activityName
        return this
    }

    fun setDetails(details: String?): KizzyRPC {
        this.details = details
        return this
    }

    fun setState(state: String?): KizzyRPC {
        this.state = state
        return this
    }

    fun setPartySize(current: Int?, max: Int?): KizzyRPC {
        if (current != null && max != null) {
            this.party = Party(
                id = "kizzy",
                size = arrayOf(current, max),
            )
        }
        return this
    }

    fun setLargeImage(largeImage: RpcImage?, largeText: String? = null): KizzyRPC {
        this.largeText = largeText.takeIf { !it.isNullOrEmpty() }
        this.largeImage = largeImage
        return this
    }

    fun setSmallImage(smallImage: RpcImage?, smallText: String? = null): KizzyRPC {
        this.smallText = smallText.takeIf { !it.isNullOrEmpty() }
        this.smallImage = smallImage
        return this
    }

    fun setSmallUrl(smallUrl: String?): KizzyRPC {
        this.smallUrl = smallUrl
        return this
    }

    fun setStartTimestamps(startTimestamps: Long?): KizzyRPC {
        this.startTimestamps = startTimestamps
        return this
    }

    fun setStopTimestamps(stopTimestamps: Long?): KizzyRPC {
        this.stopTimestamps = stopTimestamps
        return this
    }

    fun setType(type: Int): KizzyRPC {
        this.type = if (type in Constants.KNOWN_ACTIVITY_TYPES) type else 0
        return this
    }

    fun setStatus(status: String?): KizzyRPC {
        this.status = status
        return this
    }

    fun setPlatform(platform: String?): KizzyRPC {
        this.platform = platform
        return this
    }

    /**
     * Returns a snapshot of configured buttons, or `null` when none are set.
     */
    fun currentButtons(): List<ActivityButton>? {
        buttonsLock.lock()
        return try {
            buttons.toList().ifEmpty { null }
        } finally {
            buttonsLock.unlock()
        }
    }

    /**
     * Returns the last resolved large and small image URLs/identifiers.
     */
    fun currentImageUrls(): Pair<String?, String?> =
        lastResolvedLargeImage to lastResolvedSmallImage

    /**
     * Removes all configured buttons from this builder instance.
     */
    fun clearButtons(): KizzyRPC {
        buttonsLock.lock()
        try {
            buttons.clear()
        } finally {
            buttonsLock.unlock()
        }
        return this
    }

    /**
     * Adds button 1 if both label and HTTP(S) URL are valid.
     */
    fun setButton1(label: String?, url: String?): KizzyRPC {
        val cleanLabel = sanitizeButtonLabel(label)
        val cleanUrl = sanitizeButtonUrl(url)
        if (cleanLabel != null && cleanUrl != null) {
            buttonsLock.lock()
            try {
                buttons.add(ActivityButton(label = cleanLabel, url = cleanUrl))
            } finally {
                buttonsLock.unlock()
            }
        }
        return this
    }

    /**
     * Adds button 2 if both label and HTTP(S) URL are valid.
     */
    fun setButton2(button2Text: String?, url: String? = null): KizzyRPC {
        val cleanLabel = sanitizeButtonLabel(button2Text)
        val cleanUrl = sanitizeButtonUrl(url)
        if (cleanLabel != null && cleanUrl != null) {
            buttonsLock.lock()
            try {
                buttons.add(ActivityButton(label = cleanLabel, url = cleanUrl))
            } finally {
                buttonsLock.unlock()
            }
        }
        return this
    }

    @Deprecated("Use setButton1(label, url) instead")
    fun setButton1URL(url: String?): KizzyRPC = this

    @Deprecated("Use setButton2(text, url) instead")
    fun setButton2URL(url: String?): KizzyRPC = this

    /**
     * Overrides the Discord application ID for this presence, falling back to default when blank.
     */
    fun setApplicationId(applicationId: String?): KizzyRPC {
        this.applicationIdNumber = applicationId?.takeIf { it.isNotEmpty() } ?: Constants.APPLICATION_ID
        return this
    }

    /**
     * Sets the stream URL used for Streaming (`type = 1`) activities.
     */
    fun setStreamUrl(url: String?): KizzyRPC {
        this.url = url
        return this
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
        explicit?.takeIf { it.isNotBlank() } ?: status?.takeIf { it.isNotBlank() } ?: "online"

    /**
     * Builds the configured presence payload and connects/sends to the gateway.
     */
    suspend fun build(forceRefresh: Boolean = false, priority: Int = RPC_PRIORITY_DEFAULT) {
        if (activityName.isNullOrBlank()) {
            logger.w("KizzyRPC", "Skipping presence: activity name is empty")
            return
        }

        val currentOwner = activeRpcPriority
        if (currentOwner != null && priority > currentOwner && !forceRefresh) {
            logger.d(
                "KizzyRPC",
                "build() skipping: priority $priority (owner priority $currentOwner has higher priority)",
            )
            return
        }
        activeRpcPriority = priority

        val rawButtonsSnapshot = buttonsLock.lock()
        val buttonsCopy = try {
            if (buttons.isEmpty()) null else buttons.toList()
        } finally {
            buttonsLock.lock()
            val buttonsCopy = try {
                if (buttons.isEmpty()) null else buttons.toList()
            } finally {
                buttonsLock.unlock()
            }
        }
        val cleanButtons = sanitizeButtons(buttonsCopy)

        val resolvedLarge = largeImage?.resolveImage(kizzyRepository)
        val resolvedSmall = smallImage?.resolveImage(kizzyRepository)
        val currentParty = party

        presence = Presence(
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
                        largeUrl = if (type != 1) sanitizeFieldUrl(url) else null,
                        smallUrl = smallUrl?.sanitize(),
                    ).takeIf { largeImage != null || smallImage != null },
                    buttons = cleanButtons?.map { it.label },
                    metadata = cleanButtons?.let { Metadata(buttonUrls = it.map { b -> b.url }) },
                    applicationId = applicationIdNumber.takeIf { it.isNotEmpty() } ?: Constants.APPLICATION_ID,
                    url = sanitizeStreamUrl(url, type),
                ),
            ),
            afk = false,
            since = null,
            status = effectiveStatus(null),
        )
        lastPresence = presence
        connectToWebSocket(forceRefresh = forceRefresh)
    }

    /**
     * Waits up to [timeoutMs] for the WebSocket connection to become active.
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
            logger.w("KizzyRPC", "WebSocket not connected after ${timeoutMs}ms (failures: $connectionFailures)")
            false
        }
    }

    private suspend fun connectToWebSocket(forceRefresh: Boolean = false) {
        refreshFromPrefs()

        if (!isUserTokenValid()) {
            logger.e(
                tag = "KizzyRPC",
                event = "Token Seems to be invalid, Please Login if you haven't",
            )
            return
        }

        if (discordWebSocket.isWebSocketConnected()) {
            logger.d("KizzyRPC", "WebSocket already connected, sending presence on existing connection")
            val sent = discordWebSocket.sendActivity(presence)
            if (sent) lastSuccessfulSendTimeMs = System.currentTimeMillis()
            if (!forceRefresh) return
        }

        if (!discordWebSocket.isWebSocketConnected()) {
            discordWebSocket.connect()
            markConnected()
            val start = System.currentTimeMillis()
            while (!discordWebSocket.isWebSocketConnected() &&
                System.currentTimeMillis() - start < CONNECT_WAIT_TIMEOUT_MS
            ) {
                delay(500L)
            }
        }

        val sent = discordWebSocket.sendActivity(presence)
        if (sent) lastSuccessfulSendTimeMs = System.currentTimeMillis()
    }

    /**
     * Sends or schedules an updated presence from [commonRpc] with priority control,
     * deduplication, timeline-seek detection, and rate limiting.
     */
    suspend fun updateRPC(
        commonRpc: CommonRpc,
        enableTimestamps: Boolean? = true,
        status: String? = null,
        forceRefresh: Boolean = false,
        priority: Int = RPC_PRIORITY_DEFAULT,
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
                tag = "KizzyRPC",
                event = "Token Seems to be invalid, Please Login if you haven't",
            )
            return
        }

        val wasConnected = discordWebSocket.isWebSocketConnected()
        if (!wasConnected) {
            discordWebSocket.connect()
            markConnected()

            val connectStart = System.currentTimeMillis()
            while (!discordWebSocket.isWebSocketConnected() &&
                System.currentTimeMillis() - connectStart < CONNECT_WAIT_TIMEOUT_MS
            ) {
                delay(500L)
            }
            if (!discordWebSocket.isWebSocketConnected()) {
                logger.w("KizzyRPC", "WebSocket did not connect within ${CONNECT_WAIT_TIMEOUT_MS}ms")
            } else {
                logger.d("KizzyRPC", "WebSocket connected after ${System.currentTimeMillis() - connectStart}ms")
            }

            lastConnectedTimeMs = System.currentTimeMillis()
            val elapsedSinceConnect = System.currentTimeMillis() - lastConnectedTimeMs
            if (elapsedSinceConnect in 1L until POST_CONNECT_DELAY_MS) {
                delay(POST_CONNECT_DELAY_MS - elapsedSinceConnect)
            }
            lastPresenceHash = -1
            lastPresenceTimeMs = 0L
            lastPresenceStart = null
            lastPresenceEnd = null
        }

        presenceSendMutex.withLock {
            val currentOwner = activeRpcPriority
            if (currentOwner != null && priority > currentOwner) {
                logger.d(
                    "KizzyRPC",
                    "Skipping presence update from priority $priority (owner priority $currentOwner)",
                )
                return@withLock
            }
            activeRpcPriority = priority

            buttonsLock.lock()
            val buttonsSnapshot = try {
                buttons.toList().ifEmpty { null }
            } finally {
                buttonsLock.unlock()
            }

            val hash = presenceHash(commonRpc, buttonsSnapshot)
            val contentChanged = hash != lastPresenceHash
            val timelineJumped = isTimelineJump(time)
            val isFirstRun = lastPresenceTimeMs == 0L

            if (!forceRefresh && !isFirstRun && !contentChanged && !timelineJumped) {
                logger.d("KizzyRPC", "Skipping presence update (content unchanged) hash=$hash")
                return@withLock
            }

            if (!forceRefresh && !isFirstRun) {
                val elapsed = System.currentTimeMillis() - lastPresenceTimeMs
                if (elapsed < PRESENCE_MIN_INTERVAL_MS) {
                    delay(PRESENCE_MIN_INTERVAL_MS - elapsed)
                }
            }

            val resolvedLargeImage = commonRpc.largeImage?.resolveImage(kizzyRepository)
            val resolvedSmallImage = commonRpc.smallImage?.resolveImage(kizzyRepository)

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
                    "KizzyRPC",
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
                        details = commonRpc.details?.takeIf { it.isNotEmpty() }?.sanitize(),
                        state = commonRpc.state?.takeIf { it.isNotEmpty() }?.sanitize(),
                        detailsUrl = sanitizeFieldUrl(commonRpc.detailsUrl),
                        stateUrl = sanitizeFieldUrl(commonRpc.stateUrl),
                        type = activityType,
                        platform = commonRpc.platform?.sanitize(),
                        timestamps = time,
                        url = sanitizeStreamUrl(commonRpc.mediaUrl, activityType),
                        assets = Assets(
                            largeImage = finalLargeImageWithDefault,
                            smallImage = finalSmallImageWithDefault,
                            largeText = commonRpc.largeText?.sanitize(),
                            smallText = commonRpc.smallText?.sanitize(),
                            largeUrl = sanitizeFieldUrl(commonRpc.largeUrl),
                            smallUrl = sanitizeFieldUrl(smallUrlFallback),
                        ).takeIf { finalLargeImageWithDefault != null || finalSmallImageWithDefault != null },
                        party = party,
                        buttons = cleanButtons?.map { it.label },
                        metadata = cleanButtons?.let { Metadata(buttonUrls = it.map { b -> b.url }) },
                        applicationId = applicationIdNumber.takeIf { it.isNotEmpty() } ?: Constants.APPLICATION_ID,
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
                logger.w("KizzyRPC", "Presence not sent (socket not ready); will re-apply on reconnect")
            }

            lastPresence = builtPresence
            lastPresenceHash = hash
            lastPresenceTimeMs = System.currentTimeMillis()
            lastPresenceStart = time?.start
            lastPresenceEnd = time?.end
            lastResolvedLargeImage = finalLargeImageWithDefault
            lastResolvedSmallImage = finalSmallImageWithDefault

            rememberLastPresence(
                commonRpc = commonRpc,
                buttonsSnapshot = buttonsSnapshot,
                time = time,
                largeImage = finalLargeImageWithDefault,
                smallImage = finalSmallImageWithDefault,
            )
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
            details = commonRpc.details.orEmpty(),
            state = commonRpc.state.orEmpty(),
            type = (commonRpc.type ?: 0).toString(),
            timestampsStart = time?.start?.toString().orEmpty(),
            timestampsStop = time?.end?.toString().orEmpty(),
            largeImg = largeImage.orEmpty(),
            smallImg = smallImage.orEmpty(),
            largeText = commonRpc.largeText.orEmpty(),
            smallText = commonRpc.smallText.orEmpty(),
            detailsUrl = commonRpc.detailsUrl.orEmpty(),
            stateUrl = commonRpc.stateUrl.orEmpty(),
            largeUrl = commonRpc.largeUrl.orEmpty(),
            smallUrl = smallUrlForConfig.orEmpty(),
            button1 = button1?.label.orEmpty(),
            button1link = button1?.url.orEmpty(),
            button2 = button2?.label.orEmpty(),
            button2link = button2?.url.orEmpty(),
        )
        LastPresence.rememberMedia(config)
    }
}