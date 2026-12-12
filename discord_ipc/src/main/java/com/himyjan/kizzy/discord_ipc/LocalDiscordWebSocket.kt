package com.himyjan.kizzy.discord_ipc

import android.content.Context
import android.util.Log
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

    override var onPresenceDropped: (() -> Unit)? = null

    @Volatile
    private var firstActivityPushed = false

    private val handler = object : RpcEventHandler() {
        override fun onDisconnected(code: Int, reason: String?) {
            firstActivityPushed = false
            onPresenceDropped?.invoke()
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
        var nonce: String? = null
        val sent = try {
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
            Log.w(TAG, "setActivity ack timeout after ${SET_ACTIVITY_ACK_TIMEOUT_MS}ms")
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "setActivity failed: ${e.message}")
            false
        } finally {
            client.forgetCallback(nonce)
        }

        // Discord's local client can delay registering an initial activity until a follow-up
        // frame arrives; push a single delayed duplicate on the first non-null activity.
        if (sent && activity != null && !firstActivityPushed) {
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
        return sent
    }

    companion object {
        private const val TAG = "LocalDiscordWebSocket"
        private const val SET_ACTIVITY_ACK_TIMEOUT_MS = 2_000L
        private const val FIRST_ACTIVITY_BOOST_DELAY_MS = 700L
    }

    override fun isWebSocketConnected(): Boolean =
        client.state.value == RpcConnectionState.READY

    override fun getSessionId(): String? = null

    /** Discord user profile delivered during `READY`, if available. */
    val currentUser: RpcUser? get() = client.user.value

    override fun close() {
        firstActivityPushed = false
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