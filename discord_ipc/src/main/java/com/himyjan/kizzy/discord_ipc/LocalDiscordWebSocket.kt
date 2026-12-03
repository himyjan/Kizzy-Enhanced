package com.himyjan.kizzy.discord_ipc

import android.content.Context
import com.himyjan.kizzy.discord_ipc.ActivityGamePlatform.ANDROID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
) : DiscordWebSocket {

    override val coroutineContext = SupervisorJob() + Dispatchers.IO

    private val client = LocalDiscordRpcClient(context)
    private val scope = CoroutineScope(coroutineContext)

    override var onPresenceDropped: (() -> Unit)? = null

    private val handler = object : RpcEventHandler() {
        override fun onDisconnected(code: Int, reason: String?) {
            // A lost local connection means Discord is no longer showing our activity.
            onPresenceDropped?.invoke()
        }
    }

    init {
        client.addHandler(handler)
    }

    override suspend fun connect() {
        client.connect(applicationId)
    }

    override suspend fun sendActivity(presence: Presence): Boolean {
        if (!isWebSocketConnected()) return false
        val activity = presence.activities?.firstOrNull()?.let(::mapActivity)
        // An empty activity list is how Kizzy clears presence.
        client.setActivity(activity)
        return true
    }

    override fun isWebSocketConnected(): Boolean =
        client.state.value == RpcConnectionState.READY

    override fun getSessionId(): String? = null // Local RPC has no gateway session.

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
