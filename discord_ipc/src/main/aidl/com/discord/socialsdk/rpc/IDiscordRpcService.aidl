// IDiscordRpcService.aidl
// Reverse-engineered binder contract of Discord's local "Social SDK" RPC service.
// The package name and method signature must match exactly or binding fails.
package com.discord.socialsdk.rpc;

import com.discord.socialsdk.rpc.IDiscordRpcCallback;
import com.discord.socialsdk.rpc.IDiscordRpcConnection;

/**
 * Entry point exposed by the installed Discord Android app.
 *
 * A client binds to this service, then calls [connect] with its application id
 * and a callback used to receive frames and close notifications.
 */
interface IDiscordRpcService {
    IDiscordRpcConnection connect(long applicationId, String rpcVersion, IDiscordRpcCallback callback);
}
