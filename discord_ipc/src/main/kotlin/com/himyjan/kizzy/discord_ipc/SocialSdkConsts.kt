package com.himyjan.kizzy.discord_ipc

/**
 * Protocol constants for Discord's local Social SDK RPC binder service on Android.
 *
 * Inspect candidate service components on a connected device via:
 * `adb shell dumpsys package | grep -A5 "com.discord.socialrpc.DiscordRpcService"`
 */
object SocialSdkConsts {
    /** Official and known community Discord packages exposing the local RPC service. */
    val DISCORD_PACKAGES: List<String> = listOf(
        "com.discord",
        "com.discord.phoenix",
        "app.revenge",
        "cocobo1.pupu.app",
    )

    /** Service action used when resolving Discord's RPC binder via `PackageManager`. */
    const val INTENT_ACTION = "com.discord.socialsdk.rpc.IDiscordRpcService"

    /** RPC protocol version sent during handshake. */
    const val RPC_VERSION = "1"

    /** Close code used for unexpected or abnormal disconnects. */
    const val CLOSE_ABNORMAL = 1006

    /** Close code used when the supplied application ID is invalid. */
    const val INVALID_CLIENT_ID = 4000

    /** Timeout in milliseconds to wait for `DISPATCH/READY` after handshake. */
    const val RPC_READY_TIMEOUT_MS = 15_000L

    /** Maximum number of outbound frames buffered before `READY`. */
    const val FRAME_QUEUE_CAPACITY = 50

    /** Maximum number of pending `SET_ACTIVITY` nonce callbacks retained at once. */
    const val NONCE_CACHE_SIZE = 100
}