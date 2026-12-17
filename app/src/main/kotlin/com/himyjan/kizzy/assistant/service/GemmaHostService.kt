/*
 *
 * ******************************************************************
 * *  *  * GemmaHostService.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.service

import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ConversationConfig
import com.himyjan.kizzy.assistant.KizzyAssistantBridge
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Host service for the Gemma 4 E2B LiteRT-LM model.
 *
 * [`@AndroidEntryPoint`](dagger.hilt.android.AndroidEntryPoint) injects [`LiteRtEngineManager`]
 * (the [`KizzyAssistantBridge`] implementation) so model switching and per-turn streaming
 * share the same [`Engine`] / [`Conversation`] state as the UI layer. The service does not
 * own duplicate Engine state.
 *
 * Declared `android:exported="false"` — only internal components bind/use it. Client apps
 * on the same device would use a separate exported IPC service if multi-app sharing is needed.
 */
@AndroidEntryPoint
class GemmaHostService : Service() {

    @Inject
    lateinit var engineManager: KizzyAssistantBridge

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Streams a single audio + text turn through the active Engine. Delegates to
     * [`KizzyAssistantBridge.streamTurnAudio`].
     */
    fun streamAudio(audioBytes: ByteArray, prompt: String) =
        engineManager.streamTurnAudio(
            audioBytes = audioBytes,
            prompt = prompt,
            conversationConfig = ConversationConfig(),
        )

    /** Switches the active model asynchronously on the service scope. */
    fun switchModelAsync(modelId: String, modelPath: String) {
        serviceScope.launch {
            engineManager.switchActiveModel(modelId = modelId, modelPath = modelPath, backend = Backend.CPU())
        }
    }

    override fun onDestroy() {
        serviceScope.launch(Dispatchers.IO) {
            engineManager.releaseAll()
            serviceScope.cancel()
        }
        super.onDestroy()
    }
}
