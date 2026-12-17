/*
 *
 * ******************************************************************
 * *  *  * VoiceAssistantBridge.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.bridge

import com.himyjan.kizzy.assistant.rpc.ActivePresenceState
import com.himyjan.kizzy.assistant.rpc.ClearReason

/**
 * Narrow boundary between the voice-to-RPC pipeline and Kizzy's LiteRT-LM Engine / Rich
 * Presence layer.
 *
 * Keeping this interface small lets [RpcCommandDispatcher](com.himyjan.kizzy.assistant.rpc.RpcCommandDispatcher)
 * be unit-tested with a fake/mock implementation and ensures all presence mutations flow
 * through one shared path used by voice commands, UI, and shortcuts alike.
 */
interface VoiceAssistantBridge {

    /** Loads the `.litertlm` model at [modelPath] as the active Engine model. */
    suspend fun switchActiveModel(modelId: String, modelPath: String)

    /** Releases the currently loaded Engine/Conversation native resources. */
    suspend fun unloadActiveModel()

    /**
     * Runs one voice turn through the active model and returns its raw text/JSON output.
     */
    suspend fun runVoiceToRpc(modelId: String, modelPath: String): String

    /** Publishes a fully-formed, normalized presence state to Discord. */
    suspend fun publishPresenceState(state: ActivePresenceState)

    /** Pauses/hides or resumes/unhides presence without discarding activity metadata. */
    suspend fun setPresencePaused(paused: Boolean, source: String)

    /** Clears the active Discord activity for the given [reason]. */
    suspend fun clearPresence(reason: ClearReason)
}
