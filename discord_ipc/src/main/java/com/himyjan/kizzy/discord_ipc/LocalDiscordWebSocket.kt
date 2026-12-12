package com.himyjan.kizzy.discord_ipc

import android.content.Context
import com.himyjan.kizzy.discord_ipc.ActivityGamePlatform.ANDROID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kizzy.gateway.DiscordWebSocket
import kizzy.gateway.entities.presence.Activity as GatewayActivity
import kizzy.gateway.entities.presence.ActivityButton as GatewayButton
import kizzy.gateway.entities.presence.Assets as GatewayAssets
import kizzy.gateway.entities.presence.Party as GatewayParty
import kizzy.gateway.entities.presence.Presence
import kizzy.gateway.entities.presence.Timestamps as GatewayTimestamps

/**
 * [DiscordWebSocket] implementation backed by Discord's local binder RPC instead of
 * the remote Discord Gateway, allowing RPC modes to operate without an OAuth token.
 *
 * @param context Application or service context used to bind Discord's RPC service.
 * @param applicationId Numeric Discord application ID string used for the handshake.
 * @param logTag Tag used for Android [Log] output.
 */
class LocalDiscordWebSocket(
    context: Context,
    private val applicationId: String,
    logTag: String = "LocalDiscordAppRPC",
) : DiscordWebSocket {

    override val coroutineContext = SupervisorJob() + Dispatchers.IO

    private val client = LocalDiscordRpcClient(context, logTag = logTag)
    private val scope = CoroutineScope(coroutineContext)

    override var onPresenceDropped: (() -> Unit)? = null

    @Volatile
    private var firstActivityPushed = false
    private var reconnectJob: Job? = null

    private val handler = object : RpcEventHandler() {
        override fun onDisconnected(code: Int, reason: String?) {
            firstActivityPushed = false
            // Tell the host its last presence was dropped, then re-bind Discord's local
            // RPC service. Without the re-bind the socket stays DISCONNECTED forever and
            // every later SET_ACTIVITY is silently dropped ("socket not ready").
            onPresenceDropped?.invoke()
            scheduleReconnect()
        }
    }

    /**
     * Re-binds Discord's local RPC service with backoff after a disconnect and notifies
     * the host once READY so the last presence is pushed again. Bounded so a permanently
     * missing Discord app doesn't retry forever; `close()` cancels the attempt.
     */
    private fun scheduleReconnect() {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            var attempt = 0
            while (isActive && attempt < MAX_RECONNECT_ATTEMPTS) {
                attempt++
                delay(minOf(RECONNECT_BASE_DELAY_MS * attempt, RECONNECT_MAX_DELAY_MS))
                if (isWebSocketConnected()) return@launch
                try {
                    connect()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Discord may not be accepting RPC right now; try again on the next tick.
                    continue
                }

                // Wait for the binder READY dispatch before asking the host to re-send.
                val deadline = System.currentTimeMillis() + RECONNECT_READY_TIMEOUT_MS
                while (isActive && !isWebSocketConnected() && System.currentTimeMillis() < deadline) {
                    delay(RECONNECT_POLL_MS)
                }
                if (isWebSocketConnected()) {
                    onPresenceDropped?.invoke()
                    return@launch
                }
            }
        }
    }

    init {
        client.addHandler(handler)
    }

    override suspend fun connect() {
        firstActivityPushed = false
        client.connect(applicationId)
    }

    /**
     * Sends a presence frame and awaits Discord's bounded `SET_ACTIVITY` acknowledgement.
     *
     * Rethrows [CancellationException] and always unregisters the correlation nonce in
     * `finally` so timed-out or cancelled calls never leak callbacks.
     */
    override suspend fun sendActivity(presence: Presence): Boolean {
        if (!isWebSocketConnected()) return false
        val activity = presence.activities?.firstOrNull()?.let(::mapActivity)

        // Local IPC: Discord local binder is fire-and-forget. Send the frame and
        // return immediately without waiting for an ack, to avoid 2s timeout spam
        // when Discord app doesn't respond to SET_ACTIVITY within the timeout.
        client.setActivity(activity)

        // Discord's local client can delay registering an initial activity until a
        // follow-up frame arrives; push a single delayed duplicate on the first activity.
        if (activity != null && !firstActivityPushed) {
            firstActivityPushed = true
            scope.launch {
                try {
                    delay(FIRST_ACTIVITY_BOOST_DELAY_MS)
                    if (isWebSocketConnected()) {
                        client.setActivity(activity)
                    }
                } catch (e: CancellationException) {
                    throw e
                }
            }
        }
        return true
    }

    companion object {
        private const val TAG = "LocalDiscordWebSocket"
        private const val SET_ACTIVITY_ACK_TIMEOUT_MS = 2_000L
        private const val FIRST_ACTIVITY_BOOST_DELAY_MS = 700L
        private const val MAX_RECONNECT_ATTEMPTS = 12
        private const val RECONNECT_BASE_DELAY_MS = 1_000L
        private const val RECONNECT_MAX_DELAY_MS = 10_000L
        private const val RECONNECT_READY_TIMEOUT_MS = 15_000L
        private const val RECONNECT_POLL_MS = 250L
    }

    override fun isWebSocketConnected(): Boolean =
        client.state.value == RpcConnectionState.READY

    override fun getSessionId(): String? = null

    /** Discord user profile delivered during `READY`, if available. */
    val currentUser: RpcUser? get() = client.user.value

    override fun close() {
        firstActivityPushed = false
        reconnectJob?.cancel()
        reconnectJob = null
        client.removeHandler(handler)
        client.close()
        scope.cancel()
    }

    private fun mapActivity(src: GatewayActivity): Activity {
        val buttons = src.buttons?.mapIndexedNotNull { index, label ->
            val url = src.metadata?.buttonUrls?.getOrNull(index)
            if (label.isNotBlank() && !url.isNullOrBlank()) {
                ActivityButton(label = label.trim(), url = url.trim())
            } else {
                null
            }
        }?.takeIf { it.isNotEmpty() }

        return Activity(
            applicationId = src.applicationId?.trim()?.toLongOrNull(),
            name = src.name.orEmpty(),
            state = src.state,
            stateUrl = src.stateUrl,
            details = src.details,
            detailsUrl = src.detailsUrl,
            activityType = mapType(src.type),
            statusDisplayType = src.statusDisplayType?.let(::mapStatusDisplay),
            timestamps = src.timestamps?.let(::mapTimestamps),
            assets = src.assets?.let(::mapAssets),
            party = src.party?.let(::mapParty),
            buttons = buttons,
            supportedPlatforms = listOf(ANDROID),
        )
    }

    private fun mapTimestamps(src: GatewayTimestamps): ActivityTimestamps =
        ActivityTimestamps(start = src.start, end = src.end)

    private fun mapAssets(src: GatewayAssets): ActivityAssets =
        ActivityAssets(
            largeImage = src.largeImage,
            largeText = src.largeText,
            largeUrl = src.largeUrl,
            smallImage = src.smallImage,
            smallText = src.smallText,
            smallUrl = src.smallUrl,
        )

    private fun mapParty(src: GatewayParty): ActivityParty? {
        val size = src.size.toList()
        if (size.size != 2 || size.any { it < 0 }) return null
        return ActivityParty(id = src.id.ifBlank { "kizzy" }, size = size)
    }

    private fun mapType(type: Int?): ActivityType = when (type) {
        1 -> ActivityType.STREAMING
        2 -> ActivityType.LISTENING
        3 -> ActivityType.WATCHING
        4 -> ActivityType.CUSTOM_STATUS
        5 -> ActivityType.COMPETING
        6 -> ActivityType.HANG_STATUS
        else -> ActivityType.PLAYING
    }

    private fun mapStatusDisplay(value: Int): StatusDisplayType = when (value) {
        1 -> StatusDisplayType.STATE
        2 -> StatusDisplayType.DETAILS
        else -> StatusDisplayType.NAME
    }
}