package com.discord.socialsdk.rpc;

/**
 * Callback invoked by Discord for inbound frames and connection close events.
 *
 * Transaction ids are part of the binder ABI:
 *   onFrame -> transaction 1
 *   onClose -> transaction 2
 */
interface IDiscordRpcCallback {
    /** Called when Discord sends a JSON RPC frame. */
    void onFrame(String frame);

    /** Called when Discord closes the connection. */
    void onClose(int code, String reason);
}
