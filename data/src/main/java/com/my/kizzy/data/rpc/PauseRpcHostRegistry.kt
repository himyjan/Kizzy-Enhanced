package com.my.kizzy.enhanced.rpc.pause

/**
 * App-scoped registry for the object that can actually pause/resume RPC targets.
 *
 * The data layer and WorkManager worker never hold Android Service references.
 * Feature services register an implementation while they are alive.
 */
object PauseRpcHostRegistry {
    @Volatile
    private var host: RpcTargetHost? = null

    fun register(newHost: RpcTargetHost) {
        host = newHost
    }

    fun unregister(oldHost: RpcTargetHost) {
        if (host === oldHost) host = null
    }

    fun current(): RpcTargetHost? = host
}
