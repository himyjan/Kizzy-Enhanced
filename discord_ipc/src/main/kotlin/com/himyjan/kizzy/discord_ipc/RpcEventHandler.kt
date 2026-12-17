package com.himyjan.kizzy.discord_ipc

/**
 * Callback interface for connection lifecycle and activity events from [LocalDiscordRpcClient].
 *
 * Methods may be invoked on binder or background threads; UI updates should be dispatched
 * to the main thread.
 */
abstract class RpcEventHandler {
    open fun onConnected() {}
    open fun onReady() {}
    open fun onActivityResult(success: Boolean, message: String?) {}
    open fun onDisconnected(code: Int, reason: String?) {}
}