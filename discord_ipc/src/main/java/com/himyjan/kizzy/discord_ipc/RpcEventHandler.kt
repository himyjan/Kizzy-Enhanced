package com.himyjan.kizzy.discord_ipc

/**
 * Receives lifecycle and activity events from [LocalDiscordRpcClient].
 *
 * Callbacks may arrive on a binder thread; implementations must switch to the
 * main thread before touching UI.
 */
abstract class RpcEventHandler {
    open fun onConnected() {}
    open fun onReady() {}
    open fun onActivityResult(success: Boolean, message: String?) {}
    open fun onDisconnected(code: Int, reason: String?) {}
}
