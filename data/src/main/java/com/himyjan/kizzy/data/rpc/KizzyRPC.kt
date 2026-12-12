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
import com.himyjan.kizzy.data.BuildConfig
import com.himyjan.kizzy.data.utils.isValidAttachmentAssetKey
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
 * Stable party id used for the size-only party indicator. No join secret is sent,
 * so Discord renders the "current / max" count but not an "Ask to Join" button.
 */
private const val PARTY_ID = "kizzy"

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
 *
 * Discord Rich Presence does NOT accept raw `http(s)://` image URLs — they render as
 * a '?' placeholder. Only Discord asset keys (`mp:external/...`, `mp:attachments/...`,
 * `app-assets/...`) are valid. Raw URLs must be resolved to an `mp:` key by
 * [RpcImage.resolveImage] before reaching this gate; any raw URL here is rejected so
 * a broken reference is never sent to Discord.
 */
internal fun String.safeDiscordAsset(): String? {
    val trimmed = trim()
    if (trimmed.isEmpty()) return null

    return when {
        // Raw URLs are not valid presence assets — reject instead of sending '?' images.
        trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true) -> null

        // Discord attachment keys require their CDN signature query params
        // (ex=, is=, hm=) to resolve the asset — keep them intact, but still
        // validate the channel/attachment path so malformed keys are dropped.
        trimmed.startsWith("mp:attachments/", ignoreCase = true) ->
            trimmed.takeIf(::isValidAttachmentAssetKey)

        // Discord's canonical external key embeds the source URL
        // (`mp:external/<id>/<source-url>`), so "/https/..." is valid here.
        // Validate the asset ID instead of rejecting any key with an embedded URL.
        trimmed.startsWith("mp:external/", ignoreCase = true) ->
            trimmed.takeIf { isValidDiscordExternalAssetKey(it) }

        // Built-in media state icons (play/pause/stop) use app-owned asset keys.
        trimmed.startsWith("app-assets/", ignoreCase = true) -> trimmed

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
    private val connectionMethod: String? = null,
) {

    private val logTag = socketLogTag(instanceId ?: "", connectionMethod)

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

    private var lastPresenceTimeMs: Long = 0L
    private var lastPresenceHash: Int = -1
    private var lastReapplyTimeMs: Long = 0L
    private var lastPresenceStartOffset: Duration? = null
    private var lastPresenceEndOffset: Duration? = null
    private var lastPresence: Presence? = null

    init {
        discordWebSocket.onPresenceDropped = {
            rpcScope.launch {
                launchReapplyPresence()
            }
        }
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
        val connectionMethod = Prefs.effectiveConnectionMethod(BuildConfig.ENABLE_GATEWAY_RPC)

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

    /**
     * The stored connection-method preference defaults to OAuth2 even in Play builds,
     * but Play builds cannot open a Gateway socket. The effective transport there is
     * local IPC, which needs no token. Every token-related check must use this value
     * instead of reading the raw preference, otherwise play-flavor sessions are
     * rejected as "invalid token" before a single presence is sent.
     */
    private fun isLocalTransport(): Boolean =
        Prefs.effectiveConnectionMethod(BuildConfig.ENABLE_GATEWAY_RPC) ==
            Prefs.RPC_CONNECTION_METHOD_LOCAL

    private fun resolvePrefsToken(): String {
        if (isLocalTransport()) return ""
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
                delay(if (attempt == 1) 500L else 2_000L)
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
            lastPresenceTimeMs = 0L
            lastPresenceStartOffset = null
            lastPresenceEndOffset = null
            lastResolvedLargeImage = null
            lastResolvedSmallImage = null
            activeRpcPriority = null
        }
    }

    fun isRpcRunning(): Boolean = discordWebSocket.isWebSocketConnected()

    /** Underlying transport, exposed so callers can inspect local-IPC identity. */
    val socket: DiscordWebSocket get() = discordWebSocket

    private fun isUserTokenValid(): Boolean = isLocalTransport() || token.isNotBlank()

    fun isOAuth2TokenAvailable(): Boolean =
        Prefs[Prefs.DISCORD_OAUTH2_ACCESS_TOKEN, ""].isNotEmpty()

    fun setName(activityName: String?): KizzyRPC = apply { this.activityName = activityName }

    fun setDetails(details: String?): KizzyRPC = apply { this.details = details }

    fun setState(state: String?): KizzyRPC = apply { this.state = state }

    /**
     * Builds the party payload for a presence.
     *
     * Discord only renders a party when BOTH sizes are valid, so anything else maps to
     * null. Returning null (instead of leaving the previous value untouched) is important:
     * [KizzyRPC] instances are reused across presence sends, so without an explicit clear
     * a config with no party would keep showing the party from the config before it.
     */
    private fun resolveParty(current: Int?, max: Int?): Party? =
        if (current != null && max != null && current >= 0 && max >= current) {
            Party(id = PARTY_ID, size = arrayOf(current, max))
        } else {
            null
        }

    /**
     * Sets or clears the party size indicator for this RPC session.
     * Pass null for missing/invalid values to clear any party left by a previous send.
     */
    fun setPartySize(current: Int?, max: Int?): KizzyRPC = apply {
        party = resolveParty(current, max)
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

    /**
     * Atomically replaces all buttons with [button1] and [button2].
     *
     * Clears existing buttons first, then adds both valid buttons in a single locked operation.
     * Use this instead of calling [setButton1] and [setButton2] separately to avoid a window
     * where only one button exists — which could cause Discord to briefly show 1 button
     * before correcting to 2 when the second button is added.
     */
    fun setButtons(
        button1Label: String?, button1Url: String?,
        button2Label: String?, button2Url: String?,
    ): KizzyRPC = apply {
        clearButtons()
        addSanitizedButton(button1Label, button1Url)
        addSanitizedButton(button2Label, button2Url)
    }

    /**
     * Applies default RPC buttons only when no buttons are currently set.
     *
     * This lets each RPC service resolve its own buttons first (media link, artist link,
     * manual buttons, custom RPC config), and fall back to the user-configured defaults
     * when none exist — e.g. App Detection RPC which may have no RPC link of its own.
     * Safe to call on every presence update; it's a no-op when buttons already exist.
     */
    fun applyDefaultButtons(): KizzyRPC = apply {
        buttonsLock.withLock {
            if (buttons.isNotEmpty()) return@withLock
            val b1Label = Prefs[Prefs.RPC_DEFAULT_BUTTON1_LABEL, ""].takeIf { it.isNotBlank() }
            val b1Url = Prefs[Prefs.RPC_DEFAULT_BUTTON1_URL, ""].takeIf { it.isNotBlank() }
            val b2Label = Prefs[Prefs.RPC_DEFAULT_BUTTON2_LABEL, ""].takeIf { it.isNotBlank() }
            val b2Url = Prefs[Prefs.RPC_DEFAULT_BUTTON2_URL, ""].takeIf { it.isNotBlank() }
            if (b1Label == null && b2Label == null) return@withLock
            buttons.clear()
            addSanitizedButtonUnsafe(b1Label, b1Url)
            addSanitizedButtonUnsafe(b2Label, b2Url)
        }
    }

    /** Like [addSanitizedButton] but assumes the caller already holds [buttonsLock]. */
    private fun addSanitizedButtonUnsafe(rawLabel: String?, rawUrl: String?) {
        val cleanLabel = sanitizeButtonLabel(rawLabel) ?: return
        val cleanUrl = sanitizeButtonUrl(rawUrl) ?: return
        if (buttons.size < MAX_BUTTONS) {
            buttons.add(ActivityButton(label = cleanLabel, url = cleanUrl))
        }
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

    /**
     * Discord's Gateway PRESENCE_UPDATE (op 3) requires a non-null status string.
     * Sending `status: null` makes Discord silently discard the whole activity.
     */
    private fun effectiveStatus(explicit: String?): String =
        explicit?.takeIf { it.isNotBlank() }
            ?: status?.takeIf { it.isNotBlank() }
            ?: "online"

    suspend fun build(forceRefresh: Boolean = false, priority: Int = RPC_PRIORITY_DEFAULT) {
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
        val resolvedLarge = largeImage.resolveAssetKey(kizzyRepository)
        val resolvedSmall = smallImage.resolveAssetKey(kizzyRepository)
        val currentParty = party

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
            // Only log for gateway connections; local IPC usually connects quickly and log spam is annoying.
            if (discordWebSocket !is LocalDiscordWebSocket) {
                logger.w(logTag, "WebSocket not connected after ${timeoutMs}ms (failures: $connectionFailures)")
            }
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

        val isLocal = discordWebSocket is LocalDiscordWebSocket

        // For local IPC, socket connection is managed by MultiRpcManager.scheduleSocketConnect.
        // Don't block here trying to connect/reconnect; just send and let the manager handle reconnects.
        val sent = presenceSendMutex.withLock {
            discordWebSocket.sendActivity(targetPresence)
        }
        if (sent) {
            lastSuccessfulSendTimeMs = System.currentTimeMillis()
            return
        }

        // Gateway-only: attempt connect + retry once. Local IPC is handled by the manager.
        if (!isLocal && !discordWebSocket.isWebSocketConnected()) {
            logger.d(logTag, "WebSocket not connected; attempting connect")
            discordWebSocket.connect()
            if (ensureConnected(CONNECT_WAIT_TIMEOUT_MS)) {
                val warmupMs = POST_CONNECT_DELAY_MS
                if (warmupMs > 0L) delay(warmupMs)
                val sentRetry = presenceSendMutex.withLock {
                    discordWebSocket.sendActivity(targetPresence)
                }
                if (sentRetry) {
                    lastSuccessfulSendTimeMs = System.currentTimeMillis()
                    return
                }
            }
            logger.w(logTag, "Presence send failed after connect attempt")
        }

        // Local IPC: send failed but we won't block here. The socket may not be READY yet
        // (Discord app not running, or IPC not initialized). Don't spam logs or block.
    }

    suspend fun updateRPC(
        commonRpc: CommonRpc,
        enableTimestamps: Boolean? = true,
        status: String? = null,
        forceRefresh: Boolean = false,
        priority: Int = RPC_PRIORITY_DEFAULT,
        rememberLastPresence: Boolean = true,
    ) {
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

        // Always assign, even when the incoming config has no party. updateRPC reuses this
        // instance, so an explicit null clears a party from a previous presence.
        party = resolveParty(commonRpc.partyCurrentSize, commonRpc.partyMaxSize)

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
            // Local IPC sockets are created and reconnected by MultiRpcManager. Calling
            // connect() here on a closed LocalDiscordRpcClient throws LocalRpcException,
            // which escaped this suspend function and killed the whole app process from
            // a media callback (Manual RPC presence then disappeared). Only the Gateway
            // transport may connect from here, and even that must not crash the caller.
            if (discordWebSocket !is LocalDiscordWebSocket) {
                runCatching { discordWebSocket.connect() }
                    .onFailure { logger.w(logTag, "WebSocket connect failed: ${it.message}") }
                if (!ensureConnected(CONNECT_WAIT_TIMEOUT_MS)) {
                    logger.w(logTag, "WebSocket did not connect within ${CONNECT_WAIT_TIMEOUT_MS}ms")
                } else {
                    logger.d(logTag, "WebSocket connected after waiting")
                    delay(POST_CONNECT_DELAY_MS)
                }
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
            val sendTimestampMs = System.currentTimeMillis()
            if (sent) {
                lastSuccessfulSendTimeMs = sendTimestampMs
                // Advance rate-limit timestamp only when a send actually succeeded so failed/queued
                // attempts do not block subsequent retries for 4 seconds.
                lastPresenceTimeMs = sendTimestampMs
            } else {
                logger.w(logTag, "Presence not sent (socket not ready); will re-apply on reconnect")
            }

            presence = builtPresence
            lastPresence = builtPresence
            lastPresenceHash = hash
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