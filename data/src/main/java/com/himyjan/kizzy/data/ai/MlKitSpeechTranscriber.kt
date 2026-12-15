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

sealed interface MlKitSpeechEvent {
    data class Partial(val text: String) : MlKitSpeechEvent
    data class Final(val text: String) : MlKitSpeechEvent
    data class Downloading(val bytesDownloaded: Long) : MlKitSpeechEvent
    data class Failed(val reason: String, val cause: Throwable? = null) : MlKitSpeechEvent
}

@Singleton
class MlKitSpeechTranscriber @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val mutex = Mutex()
    private var recognizer: SpeechRecognizer? = null

    suspend fun ensureSpeechModelReady(onDownloadBytes: (Long) -> Unit = {}): Boolean = mutex.withLock {
        SpeechRecognizer.isRecognitionAvailable(context)
    }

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
                trySend(MlKitSpeechEvent.Failed("Speech error code: $error"))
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
            launch { mutex.withLock { if (recognizer === sr) recognizer = null } }
            sr.destroy()
        }
    }

    suspend fun close() = mutex.withLock {
        recognizer?.destroy()
        recognizer = null
    }
}
