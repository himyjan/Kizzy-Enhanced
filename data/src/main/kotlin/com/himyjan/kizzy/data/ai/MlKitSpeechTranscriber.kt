package com.himyjan.kizzy.data.ai

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Emits real-time speech recognition events produced by [MlKitSpeechTranscriber.transcribeFromMic].
 */
sealed interface MlKitSpeechEvent {
    /** Intermediate hypothesis text while the user is still speaking. */
    data class Partial(val text: String) : MlKitSpeechEvent

    /** Final recognized transcript once an utterance completes. */
    data class Final(val text: String) : MlKitSpeechEvent

    /** Progress callback when speech recognition assets/models are downloading. */
    data class Downloading(val bytesDownloaded: Long) : MlKitSpeechEvent

    /** Terminal failure emitted when speech recognition cannot complete or encounters an error. */
    data class Failed(val reason: String, val cause: Throwable? = null) : MlKitSpeechEvent
}

/**
 * Wraps Android's [SpeechRecognizer] in a coroutine [Flow] for microphone transcription.
 *
 * @param context Application context used to instantiate [SpeechRecognizer] and check availability.
 */
@Singleton
class MlKitSpeechTranscriber @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val mutex = Mutex()
    private var recognizer: SpeechRecognizer? = null

    /**
     * Checks whether on-device or system speech recognition is currently available.
     */
    suspend fun ensureSpeechModelReady(onDownloadBytes: (Long) -> Unit = {}): Boolean = mutex.withLock {
        SpeechRecognizer.isRecognitionAvailable(context)
    }

    /**
     * Starts microphone speech recognition and streams [MlKitSpeechEvent] updates until completion or error.
     */
    fun transcribeFromMic(): Flow<MlKitSpeechEvent> = callbackFlow {
        val sr = SpeechRecognizer.createSpeechRecognizer(context)
        mutex.withLock { recognizer = sr }

        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit

            override fun onError(error: Int) {
                // Include both the human-readable meaning and raw code to aid debugging on device.
                trySend(MlKitSpeechEvent.Failed(formatSpeechError(error)))
                close()
            }

            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (text.isNotEmpty()) trySend(MlKitSpeechEvent.Final(text))
                close()
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()?.trim().orEmpty()
                if (text.isNotEmpty()) trySend(MlKitSpeechEvent.Partial(text))
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        sr.startListening(intent)

        awaitClose {
            // Release the stored reference only if it still points to this recognizer instance.
            launch { mutex.withLock { if (recognizer === sr) recognizer = null } }
            sr.destroy()
        }
    }

    /**
     * Destroys any active [SpeechRecognizer] instance and clears the held reference.
     */
    suspend fun close() = mutex.withLock {
        recognizer?.destroy()
        recognizer = null
    }

    // Translates Android SpeechRecognizer error constants into clearer user-facing messages.
    private fun formatSpeechError(error: Int): String {
        val detail = when (error) {
            SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
            SpeechRecognizer.ERROR_CLIENT -> "Client recognition error"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission missing"
            SpeechRecognizer.ERROR_NETWORK -> "Network error"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network timeout"
            SpeechRecognizer.ERROR_NO_MATCH -> "No speech matched"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer busy"
            SpeechRecognizer.ERROR_SERVER -> "Speech server error"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected"
            else -> "Unknown speech error"
        }
        return " (code )"
    }
}
