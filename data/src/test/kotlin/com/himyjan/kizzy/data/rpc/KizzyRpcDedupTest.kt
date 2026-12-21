package com.himyjan.kizzy.data.rpc

import com.himyjan.kizzy.domain.interfaces.Logger
import com.himyjan.kizzy.domain.repository.KizzyRepository
import com.himyjan.kizzy.preference.Prefs
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kizzy.gateway.DiscordWebSocket
import kizzy.gateway.entities.presence.Presence
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * Presence dedup must not permanently suppress identical content after a reconnect,
 * session rebuild or clear. The first frame of a new connection has to be sent even
 * when its content hash matches the previous session.
 */
class KizzyRpcDedupTest {

    private class FakeSocket : DiscordWebSocket {
        override val coroutineContext = SupervisorJob()
        var connected = true
        val sends = mutableListOf<Presence>()

        override suspend fun connect() {
            connected = true
        }

        override suspend fun sendActivity(presence: Presence): Boolean {
            if (!connected) return false
            sends += presence
            return true
        }

        override fun isWebSocketConnected(): Boolean = connected
        override fun getSessionId(): String? = null
        override fun close() {
            connected = false
        }

        override var onPresenceDropped: (() -> Unit)? = null
        override var onCustomStatusChanged: ((String?) -> Unit)? = null
        override var onLoginRejected: (() -> Unit)? = null
    }

    @Before
    fun setUp() {
        Prefs[Prefs.RPC_CONNECTION_METHOD] = Prefs.RPC_CONNECTION_METHOD_LOCAL
    }

    private fun commonRpc() = CommonRpc(
        name = "Test App",
        details = "wonderland demo",
        state = "Kenny",
        type = 2,
    )

    private fun newRpc(socket: FakeSocket) = KizzyRPC(
        token = "",
        kizzyRepository = mockk<KizzyRepository>(relaxed = true),
        discordWebSocket = socket,
        logger = mockk<Logger>(relaxed = true),
        applicationId = "1234567890",
        instanceId = "manual_rpc",
    )

    @Test
    fun `identical content is deduped within the keepalive window`() = runBlocking {
        val socket = FakeSocket()
        val rpc = newRpc(socket)

        rpc.updateRPC(commonRpc(), enableTimestamps = false)
        rpc.updateRPC(commonRpc(), enableTimestamps = false)

        assertEquals(1, socket.sends.size)
    }

    @Test
    fun `resetPresenceDedup forces the next identical update to send`() = runBlocking {
        val socket = FakeSocket()
        val rpc = newRpc(socket)

        rpc.updateRPC(commonRpc(), enableTimestamps = false)
        rpc.updateRPC(commonRpc(), enableTimestamps = false)
        rpc.resetPresenceDedup()
        rpc.updateRPC(commonRpc(), enableTimestamps = false)

        assertEquals(2, socket.sends.size)
    }

    @Test
    fun `reconnect forces the first identical update to send`() = runBlocking {
        val socket = FakeSocket()
        val rpc = newRpc(socket)

        rpc.updateRPC(commonRpc(), enableTimestamps = false)
        socket.connected = false
        socket.onPresenceDropped?.invoke()
        socket.connected = true
        rpc.updateRPC(commonRpc(), enableTimestamps = false)

        assertEquals(2, socket.sends.size)
    }

    @Test
    fun `real small image arriving after null changes hash and triggers update`() = runBlocking {
        val socket = FakeSocket()
        val rpc = newRpc(socket)
        val withoutSmall = commonRpc()

        rpc.updateRPC(withoutSmall, enableTimestamps = false)
        val realKey =
            "mp:external/Q3HdmhrvNplsonGUwqf0vUV4KVciTzviBQyThorPMG4/https/yt3.ggpht.com/avatar%3Ds0"
        val withSmall = withoutSmall.copy(
            smallImage = RpcImage.ExternalImage(realKey),
        )
        rpc.updateRPC(withSmall, enableTimestamps = false)

        // First frame (small=null) + follow-up once the real channel icon resolves.
        assertEquals(2, socket.sends.size)
        assertEquals(
            realKey,
            socket.sends.last().activities?.firstOrNull()?.assets?.smallImage,
        )
    }

    @Test
    fun `clear followed by identical content sends again`() = runBlocking {
        val socket = FakeSocket()
        val rpc = newRpc(socket)

        rpc.updateRPC(commonRpc(), enableTimestamps = false)
        rpc.clearPresence()
        rpc.updateRPC(commonRpc(), enableTimestamps = false)

        // first update + clear + re-applied identical update
        assertEquals(3, socket.sends.size)
    }
}
