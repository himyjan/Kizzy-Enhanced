package com.discord.socialsdk.rpc;

/**
 * An established RPC connection to the Discord app.
 *
 * Frame payloads are JSON strings following Discord's RPC protocol. The
 * transaction ids are part of the binder ABI and must not change:
 *   sendFrame  -> transaction 1
 *   disconnect -> transaction 2
 */
interface IDiscordRpcConnection {
    /** Sends a JSON RPC frame to Discord. */
    void sendFrame(String frame);

    /** Closes this RPC connection. */
    void disconnect();
}
