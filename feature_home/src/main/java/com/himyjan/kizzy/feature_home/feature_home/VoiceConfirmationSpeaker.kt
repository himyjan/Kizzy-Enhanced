/*
 *
 * ******************************************************************
 * *  *  * VoiceConfirmationSpeaker.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.feature_home.feature_home

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.OptIn
import kotlinx.coroutines.ExperimentalCoroutinesApi

/**
 * Coordinates non-overlapping spoken confirmations via Android [TextToSpeech].
 *
 * This class is the single point through which Kizzy-Enhanced speaks voice confirmations
 * (e.g. "Updated Discord status to Coding") after a hands-free voice-to-RPC command
 * completes. It guarantees that:
 *
 * - **TTS and microphone never overlap**: [stopSpeaking] is always called before
 *   [speakAndAwaitCompletion] begins a new utterance, so the microphone cannot pick up
 *   Kizzy-Enhanced's own spoken reply.
 * - **Utterance tracking**: Each spoken confirmation is tracked via a unique utterance ID
 *   and [UtteranceProgressListener], so callers know exactly when speech finishes.
 * - **Cancellation safety**: If the coroutine is cancelled (e.g. user starts a new voice
 *   turn), speech is stopped immediately and pending completion callbacks are cleared.
 * - **Graceful degradation**: If [TextToSpeech] initialization fails, all methods return
 *   `false` / no-op instead of crashing.
 *
 * Usage in [VoiceRpcViewModel]:
 * - Call [stopSpeaking] before starting a new voice turn (in [VoiceRpcViewModel.onVoiceRpcTriggered]
 *   and [VoiceRpcViewModel.startVoiceCommandInternal]).
 * - Call [speakAndAwaitCompletion] when a turn reaches [VoiceRpcTurnState.Completed] or
 *   [VoiceRpcTurnState.Failed] to give the user an audible confirmation.
 * - Call [shutdown] in [ViewModel.onCleared] to release the TTS engine.
 *
 * @param context Android [Context] used to create the [TextToSpeech] engine.
 */
@Singleton
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceConfirmationSpeaker @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    /** Emits `true` while TTS is actively speaking, `false` otherwise. */
    private val _isSpeaking = MutableStateFlow(false)
    /** Exposes [isSpeaking] so voice capture can be gated on TTS state. */
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var isInitialized = false

    /** Pending utterance completion callbacks keyed by utterance ID. */
    private val pendingCompletions = mutableMapOf<String, (Boolean) -> Unit>()

    /**
     * Speaks [text] once initialization completes, interrupting any active utterance.
     *
     * This is a suspend function: it blocks until TTS initialization finishes, then speaks
     * and suspends until the utterance completes (or is cancelled). The return value tells
     * callers whether speech was successfully queued.
     *
     * Uses [TextToSpeech.QUEUE_FLUSH] so any previously queued (but not yet spoken)
     * utterances are dropped before this one starts—preventing stale confirmations from
     * being spoken after a new command has begun.
     *
     * @param text Confirmation message to read aloud (e.g. "Updated Discord status to Coding").
     * @param locale Target locale for synthesis; defaults to current device locale.
     * @return `true` if the utterance was queued successfully, `false` if TTS is unavailable
     *   or the engine could not be initialized.
     * @throws CancellationException if the coroutine is cancelled while waiting for TTS
     *   initialization or utterance completion. In that case [stopSpeaking] is called
     *   automatically to release the microphone guard.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun speakAndAwaitCompletion(
        text: String,
        locale: Locale = Locale.getDefault(),
    ): Boolean {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return false

        val engine = ensureInitialized() ?: return false
        // Flush any pending utterances so stale confirmations are never spoken.
        stopSpeaking()

        val utteranceId = UUID.randomUUID().toString()
        engine.language = locale

        return suspendCancellableCoroutine { continuation ->
            synchronized(pendingCompletions) {
                pendingCompletions[utteranceId] = { finished ->
                    if (continuation.isActive) {
                        continuation.resume(finished)
                    }
                }
            }

            _isSpeaking.value = true
            val params = Bundle().apply {
                putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
            }
            val result = engine.speak(cleanText, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
            if (result != TextToSpeech.SUCCESS) {
                synchronized(pendingCompletions) {
                    pendingCompletions.remove(utteranceId)
                }
                _isSpeaking.value = false
                if (continuation.isActive) {
                    continuation.resume(false)
                }
            }

            continuation.invokeOnCancellation {
                stopSpeaking()
            }
        }
    }

    /**
     * Immediately stops any active speech synthesis and clears pending utterance callbacks.
     *
     * Safe to call from any thread. After calling this, [isSpeaking] emits `false` and no
     * further utterance completion callbacks will fire for the interrupted utterance.
     *
     * This is called:
     * - Before [speakAndAwaitCompletion] starts a new utterance (to prevent overlap).
     * - When [VoiceRpcViewModel] cancels an active voice turn.
     * - When [VoiceRpcViewModel] is cleared ([ViewModel.onCleared]).
     */
    fun stopSpeaking() {
        synchronized(pendingCompletions) {
            val callbacks = pendingCompletions.values.toList()
            pendingCompletions.clear()
            callbacks.forEach { it(false) }
        }
        if (isInitialized) {
            tts?.stop()
        }
        _isSpeaking.value = false
    }

    /**
     * Releases the underlying [TextToSpeech] engine when shutting down.
     *
     * Must be called when the [VoiceConfirmationSpeaker] is no longer needed (e.g.
     * [VoiceRpcViewModel.onCleared]) to avoid leaking the TTS service connection.
     */
    fun shutdown() {
        stopSpeaking()
        tts?.shutdown()
        tts = null
        isInitialized = false
    }

    /**
     * Lazily initializes the [TextToSpeech] engine on first use.
     *
     * Returns the existing engine if already initialized, otherwise creates a new one and
     * suspends until the TTS service reports success or failure. If initialization fails,
     * `null` is returned and all subsequent [speakAndAwaitCompletion] calls return `false`.
     *
     * Cancellation safety: if the coroutine is cancelled before initialization completes,
     * the partially-created engine is shut down to avoid leaking the service connection.
     */
    private suspend fun ensureInitialized(): TextToSpeech? {
        if (isInitialized && tts != null) return tts

        return suspendCancellableCoroutine { continuation ->
            var engineRef: TextToSpeech? = null
            val engine = TextToSpeech(context) { status ->
                if (!continuation.isActive) return@TextToSpeech
                if (status == TextToSpeech.SUCCESS) {
                    isInitialized = true
                    engineRef?.setOnUtteranceProgressListener(createProgressListener())
                    continuation.resume(engineRef)
                } else {
                    isInitialized = false
                    continuation.resume(null)
                }
            }
            engineRef = engine
            tts = engine

            continuation.invokeOnCancellation {
                if (!isInitialized) {
                    engine.shutdown()
                    if (tts === engine) tts = null
                }
            }
        }
    }

    private fun createProgressListener(): UtteranceProgressListener =
        object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                _isSpeaking.value = true
            }

            override fun onDone(utteranceId: String?) {
                completeUtterance(utteranceId, finished = true)
            }

            /**
             * Deprecated in API 21 but kept for backward compatibility with older devices.
             * Delegates to the modern [onError(utteranceId, errorCode)] overload.
             */
            @Deprecated("Deprecated in API 21")
            override fun onError(utteranceId: String?) {
                completeUtterance(utteranceId, finished = false)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                completeUtterance(utteranceId, finished = false)
            }

            private fun completeUtterance(utteranceId: String?, finished: Boolean) {
                val callback = utteranceId?.let { id ->
                    synchronized(pendingCompletions) {
                        pendingCompletions.remove(id)
                    }
                }
                val stillHasPending = synchronized(pendingCompletions) {
                    pendingCompletions.isNotEmpty()
                }
                if (!stillHasPending) {
                    _isSpeaking.value = false
                }
                callback?.invoke(finished)
            }
        }
}
