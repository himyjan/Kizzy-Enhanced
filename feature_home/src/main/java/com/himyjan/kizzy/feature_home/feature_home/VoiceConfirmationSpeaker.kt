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

/**
 * Coordinates non-overlapping spoken confirmations via Android [TextToSpeech].
 *
 * Ensures previous utterances are flushed before speaking a new confirmation and
 * exposes [isSpeaking] so voice capture never overlaps with speaker output.
 */
@Singleton
class VoiceConfirmationSpeaker @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var isInitialized = false

    private val pendingCompletions = mutableMapOf<String, (Boolean) -> Unit>()

    /**
     * Speaks [text] once initialization completes, interrupting any active utterance.
     *
     * @param text Confirmation message to read aloud.
     * @param locale Target locale for synthesis; defaults to current device locale.
     * @return `true` if spoken successfully, `false` if skipped or TTS is unavailable.
     */
    suspend fun speakAndAwaitCompletion(
        text: String,
        locale: Locale = Locale.getDefault(),
    ): Boolean {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return false

        val engine = ensureInitialized() ?: return false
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
     */
    fun shutdown() {
        stopSpeaking()
        tts?.shutdown()
        tts = null
        isInitialized = false
    }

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
