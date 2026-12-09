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
 * A [DiscordWebSocket] backed by Discord's local binder RPC instead of the
 * remote gateway. Plug this into [com.himyjan.kizzy.data.rpc.KizzyRPC] and every
 * RPC mode (Media / Manual / Custom / App Detection) works unchanged, with no
 * token or OAuth required.
 *
 * @param context application context
 * @param applicationId numeric Discord application id used for the handshake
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

    /** True once the first activity has been pushed for this connection. */
    @Volatile
    private var firstActivityPushed = false

    private val handler = object : RpcEventHandler() {
        override fun onDisconnected(code: Int, reason: String?) {
            // A lost local connection means Discord is no longer showing our activity.
            firstActivityPushed = false
            onPresenceDropped?.invoke()
        }
    }

    init {
        client.addHandler(handler)
    }

    override suspend fun connect() {
        client.connect(applicationId)
    }

    /**
     * Sends a presence frame and waits for Discord's bounded acknowledgement.
     *
     * Best practice: never report success optimistically. The client correlates the
     * SET_ACTIVITY response by nonce; a timeout/error is returned as false so KizzyRPC
     * can decide (with its own cooldown) whether to retry. Cancellation is rethrown,
     * and the nonce callback is unregistered on every exit path to avoid leaks.
     */
    override suspend fun sendActivity(presence: Presence): Boolean {
        if (!isWebSocketConnected()) return false
        val activity = presence.activities?.firstOrNull()?.let(::mapActivity)
        var nonce: String? = null
        val sent = try {
            withTimeout(SET_ACTIVITY_ACK_TIMEOUT_MS) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    // An empty activity list is how Kizzy clears presence.
                    nonce = client.setActivity(activity) { result ->
                        if (cont.isActive) {
                            cont.resumeWith(Result.success(result.isSuccess))
                        }
                    }
                    // Cleanup is handled by the outer `finally` (also runs on cancellation).
                }
            }
        } catch (e: TimeoutCancellationException) {
            // Transient binder/app hiccup: report failure, no tight retry loop here.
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

        // Discord's local client can take a while to register a brand-new activity
        // when it only receives one frame (the next one is paced ~14s later by the
        // service). Push an immediate duplicate to make it appear right away.
        if (sent && activity != null && !firstActivityPushed) {
            firstActivityPushed = true
            scope.launch {
                delay(FIRST_ACTIVITY_BOOST_DELAY_MS)
                if (isWebSocketConnected()) client.setActivity(activity)
            }
        }
        return sent
    }

    companion object {
        private const val TAG = "LocalDiscordWebSocket"
        private const val SET_ACTIVITY_ACK_TIMEOUT_MS = 2_000L
        /** Rapid follow-up so Discord registers a brand-new activity immediately. */
        private const val FIRST_ACTIVITY_BOOST_DELAY_MS = 700L
    }

    override fun isWebSocketConnected(): Boolean =
        client.state.value == RpcConnectionState.READY

    override fun getSessionId(): String? = null // Local RPC has no gateway session.

    /** Discord profile delivered with the local RPC READY event (no token needed). */
    val currentUser: RpcUser? get() = client.user.value

    override fun close() {
        client.removeHandler(handler)
        client.close()
        scope.cancel()
    }

    /** Maps Kizzy's gateway presence activity to the local RPC activity schema. */
    private fun mapActivity(src: GatewayActivity): Activity {
        val buttons = src.buttons?.mapIndexedNotNull { index, label ->
            val url = src.metadata?.buttonUrls?.getOrNull(index)
            if (label.isNotBlank() && !url.isNullOrBlank()) {
                ActivityButton(label = label, url = url)
            } else {
                null
            }
        }?.takeIf { it.isNotEmpty() }

        return Activity(
            applicationId = src.applicationId?.toLongOrNull(),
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
        if (size.size != 2) return null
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
