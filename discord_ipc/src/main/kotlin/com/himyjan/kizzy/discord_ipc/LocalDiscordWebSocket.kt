package com.himyjan.kizzy.discord_ipc

import android.content.Context
import com.himyjan.kizzy.discord_ipc.ActivityGamePlatform.ANDROID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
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
    private val sendMutex = Mutex()

    override var onPresenceDropped: (() -> Unit)? = null

    override var onCustomStatusChanged: ((String?) -> Unit)? = null

    override var onLoginRejected: (() -> Unit)? = null

    @Volatile
    private var firstActivityPushed = false

    /**
     * Most recent non-null activity, used by the one-shot initial-activity boost. A `null`
     * value means a clear/teardown happened and any pending boost must not re-apply presence.
     */
    @Volatile
    private var latestActivity: Activity? = null

    /** Monotonic send sequence so a queued boost is dropped once a newer update exists. */
    @Volatile
    private var activitySequence = 0

    private val handler = object : RpcEventHandler() {
        override fun onDisconnected(code: Int, reason: String?) {
            firstActivityPushed = false
            latestActivity = null
            onPresenceDropped?.invoke()
        }
    }

    init {
        client.addHandler(handler)
    }

    override suspend fun connect() {
        firstActivityPushed = false
        latestActivity = null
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
        val sendSequence = ++activitySequence
        val sent = sendMutex.withLock {
            var nonce: String? = null
            try {
                withTimeout(SET_ACTIVITY_ACK_TIMEOUT_MS) {
                    suspendCancellableCoroutine { cont ->
                        nonce = client.setActivity(activity) { result ->
                            if (cont.isActive) {
                                cont.resumeWith(Result.success(result.isSuccess))
                            }
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                LocalRpcLog.w(TAG, "setActivity ack timeout after ${SET_ACTIVITY_ACK_TIMEOUT_MS}ms")
                false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LocalRpcLog.w(TAG, "setActivity failed: ${e.message}")
                false
            } finally {
                client.forgetCallback(nonce)
            }
        }

        // Discord's local client can ACK SET_ACTIVITY yet keep rendering a cached card until
        // a follow-up frame arrives. Push a single delayed duplicate when registering a fresh
        // activity — both on initial connect and after an explicit clear (track/app-id change).
        // A rapid second update (media sources re-emit within ~500ms with only timestamp
        // changes) must not cancel that boost, so track the latest payload instead of keying
        // off a raw dispatch sequence. A clear (activity == null) nulls the slot so a pending
        // boost can never resurrect presence after teardown.
        latestActivity = activity
        if (sent && activity == null) {
            firstActivityPushed = false
        }
        if (sent && activity != null && !firstActivityPushed) {
            firstActivityPushed = true
            scope.launch {
                try {
                    delay(FIRST_ACTIVITY_BOOST_DELAY_MS)
                    // A newer presence arrived while this boost was waiting: that update
                    // already carries the latest activity, so drop the stale duplicate
                    // instead of stacking a third SET_ACTIVITY behind it.
                    val boosted = latestActivity
                    if (sendSequence == activitySequence && boosted != null && isWebSocketConnected()) {
                        client.setActivity(boosted) // always carries a unique nonce
                    }
                } catch (e: CancellationException) {
                    throw e
                }
            }
        }
        return sent
    }

    companion object {
        private const val TAG = "LocalDiscordWebSocket"
        // Discord's local RPC can take >2s to ACK right after READY / a transport rebuild.
        // Keep the ACK window above that observed latency so a successful frame is not
        // misreported as "socket not ready" and re-queued behind newer updates.
        private const val SET_ACTIVITY_ACK_TIMEOUT_MS = 5_000L
        // Must land outside the 500ms force-update burst window so a same-song refresh cannot
        // race the one-shot echo. The boost is one-shot per session (firstActivityPushed), so
        // 14.5s same-song keepalives never re-arm it.
        private const val FIRST_ACTIVITY_BOOST_DELAY_MS = 900L
    }

    override fun isWebSocketConnected(): Boolean =
        client.state.value == RpcConnectionState.READY

    override fun getSessionId(): String? = null

    /** Discord user profile delivered during `READY`, if available. */
    val currentUser: RpcUser? get() = client.user.value

    override fun close() {
        firstActivityPushed = false
        latestActivity = null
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
            stateUrl = src.stateUrl?.trim()?.takeIf { it.isNotEmpty() }, // Forward artist/state click link to local RPC activity
            details = src.details,
            detailsUrl = src.detailsUrl?.trim()?.takeIf { it.isNotEmpty() }, // Forward track/details click link to local RPC activity
            activityType = mapType(src.type),
            statusDisplayType = src.statusDisplayType?.let(::mapStatusDisplay),
            timestamps = src.timestamps?.let(::mapTimestamps),
            assets = src.assets?.let(::mapAssets),
            party = src.party?.let(::mapParty),
            buttons = buttons,
        )
    }

    private fun mapTimestamps(src: GatewayTimestamps): ActivityTimestamps =
        ActivityTimestamps(start = src.start, end = src.end)

    private fun mapAssets(src: GatewayAssets): ActivityAssets =
        ActivityAssets(
            largeImage = src.largeImage,
            largeUrl = src.largeUrl?.trim()?.takeIf { it.isNotEmpty() }, // Forward large image click link to local RPC assets
            largeText = src.largeText,
            smallImage = src.smallImage,
            smallUrl = src.smallUrl?.trim()?.takeIf { it.isNotEmpty() }, // Forward small image click link to local RPC assets
            smallText = src.smallText,
        )

    private fun mapParty(src: GatewayParty): ActivityParty? {
        val size = src.size.toList()
        if (size.size != 2 || size.any { it < 0 }) return null
        return ActivityParty(id = src.id.ifBlank { "kizzy" }, size = size)
    }

    private fun mapType(type: Int?): ActivityType =
        ActivityType.entries.firstOrNull { it.value == type } ?: ActivityType.PLAYING

    private fun mapStatusDisplay(value: Int): StatusDisplayType = when (value) {
        1 -> StatusDisplayType.STATE
        2 -> StatusDisplayType.DETAILS
        else -> StatusDisplayType.NAME
    }
}