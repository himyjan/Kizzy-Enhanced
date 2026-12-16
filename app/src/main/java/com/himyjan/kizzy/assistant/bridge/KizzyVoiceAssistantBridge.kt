/*
 *
 * ******************************************************************
 * *  *  * KizzyVoiceAssistantBridge.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.bridge

import com.himyjan.kizzy.assistant.KizzyAssistantBridge
import com.himyjan.kizzy.assistant.rpc.ActivePresenceState
import com.himyjan.kizzy.assistant.rpc.ClearReason
import com.himyjan.kizzy.rpc.image.ArtworkBitmapResolver
import com.himyjan.kizzy.rpc.image.IconSlot
import com.himyjan.kizzy.data.rpc.CustomStatusInput
import com.himyjan.kizzy.data.rpc.KizzyRpcController
import kotlinx.coroutines.flow.firstOrNull

/**
 * Concrete [VoiceAssistantBridge] that routes model lifecycle operations to
 * [KizzyAssistantBridge] and presence mutations to [KizzyRpcController].
 *
 * This is the single adapter through which [RpcCommandDispatcher](com.himyjan.kizzy.assistant.rpc.RpcCommandDispatcher)
 * mutates live Discord state, so voice commands and manual UI controls share the same
 * [KizzyRpcController] action layer.
 *
 * @param engineBridge Model/streaming boundary backed by LiteRtEngineManager.
 * @param rpcController The shared RPC action layer.
 */
class KizzyVoiceAssistantBridge(
    private val engineBridge: KizzyAssistantBridge,
    private val rpcController: KizzyRpcController,
    private val artworkBitmapResolver: ArtworkBitmapResolver? = null,
) : VoiceAssistantBridge {

    override suspend fun switchActiveModel(modelId: String, modelPath: String) {
        engineBridge.switchActiveModel(modelId = modelId, modelPath = modelPath)
    }

    override suspend fun unloadActiveModel() {
        engineBridge.releaseAll()
    }

    /**
     * Runs a text-only inference turn with the RPC system prompt and returns the model's
     * raw output. Voice-audio turns use [KizzyAssistantBridge.streamTurnAudio] directly via
     * [VoiceToRpcController](com.himyjan.kizzy.assistant.voice.VoiceToRpcController).
     */
    override suspend fun runVoiceToRpc(modelId: String, modelPath: String): String {
        return engineBridge.streamTurnAudio(
            audioBytes = ByteArray(0),
            prompt = "Emit exactly one RpcCommand JSON object describing the user's intent.",
        ).firstOrNull().orEmpty()
    }

    override suspend fun publishPresenceState(state: ActivePresenceState) {
        val resolvedLarge = resolveValidMpKey(state.largeImageKey, IconSlot.LARGE)
        val resolvedSmall = resolveValidMpKey(state.smallImageKey, IconSlot.SMALL)
        rpcController.setCustomStatus(
            CustomStatusInput(
                title = state.name.orEmpty(),
                details = state.details,
                state = state.state,
                activityType = state.activityType?.name ?: "PLAYING",
                largeImage = resolvedLarge,
                smallImage = resolvedSmall,
            )
        )
    }

    override suspend fun setPresencePaused(paused: Boolean, source: String) {
        if (paused) rpcController.stopPresence() else rpcController.getPresenceStatus()
    }

    override suspend fun clearPresence(reason: ClearReason) {
        rpcController.stopPresence()
    }

    private suspend fun resolveValidMpKey(raw: String?, slot: IconSlot): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val candidate = if (isValidMpAsset(trimmed)) {
            trimmed
        } else if (trimmed.startsWith("http", ignoreCase = true) || trimmed.contains("ytimg.com", ignoreCase = true)) {
            artworkBitmapResolver?.resolveFromUrl(trimmed, slot)
        } else {
            null
        }
        return candidate?.trim()?.takeIf { isValidMpAsset(it) }
    }

    private fun isValidMpAsset(value: String): Boolean {
        val v = value.trim()
        return v.startsWith("mp:") && v.length > 3 && !v.contains("test.png", ignoreCase = true)
    }
}
