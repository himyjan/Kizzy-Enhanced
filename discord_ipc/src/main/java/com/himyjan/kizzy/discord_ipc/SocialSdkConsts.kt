package com.himyjan.kizzy.discord_ipc

/**
 * Constants for Discord's local Social SDK RPC (binder IPC) protocol.
 *
 * These mirror the reverse-engineered contract of the installed Discord Android
 * app. Discover the service on a device with:
 *   adb shell dumpsys package | grep -A5 "com.discord.socialrpc.DiscordRpcService"
 */
object SocialSdkConsts {
    /** Discord official client and known community clients that expose the RPC service. */
    val DISCORD_PACKAGES = listOf(
        "com.discord",
        "app.revenge",
        "cocobo1.pupu.app",
    )

    /** Action used to resolve Discord's RPC service via PackageManager. */
    const val INTENT_ACTION = "com.discord.socialsdk.rpc.IDiscordRpcService"

    /** Protocol version Discord expects during the RPC handshake. */
    const val RPC_VERSION = "1"

    /** Close code Discord uses for an abnormal / unexpected disconnect. */
    const val CLOSE_ABNORMAL = 1006

    /** Close code Discord uses when the application id is invalid. */
    const val INVALID_CLIENT_ID = 4000

    /** Maximum time to wait for the READY handshake before giving up. */
    const val RPC_READY_TIMEOUT_MS = 15_000L

    /** Capacity of the outbound frame queue used while the connection is not ready. */
    const val FRAME_QUEUE_CAPACITY = 50

    /** Maximum number of pending set-activity callbacks retained. */
    const val NONCE_CACHE_SIZE = 100
}
