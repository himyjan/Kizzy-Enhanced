/*
 *
 * ******************************************************************
 * *  *  * WavAudioRecorder.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Captures 16 kHz mono 16-bit PCM via [AudioRecord] and wraps it in a standard 44-byte
 * RIFF/WAVE header suitable for `Content.AudioBytes` in LiteRT-LM.
 *
 * `startRecording()` begins a background capture; `stopRecording()` ends it and returns the
 * complete WAV byte array (header + accumulated PCM). Callers must hold [Manifest.permission.RECORD_AUDIO].
 * All native handles are released in `finally` blocks so cancellation never leaks [AudioRecord].
 *
 * @param sampleRateHz Capture sample rate; 16 kHz is the model-supported default.
 */
class WavAudioRecorder(
    private val sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
) {
    private val isRecording = AtomicBoolean(false)
    private var recorderScope: CoroutineScope? = null
    private var captureJob: Job? = null
    private var pendingWavDeferred: Deferred<ByteArray>? = null
    private var audioRecord: AudioRecord? = null

    /** Returns true when [Manifest.permission.RECORD_AUDIO] has been granted. */
    fun hasRecordAudioPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Starts background PCM capture. Returns `Result.failure` if already recording, the audio
     * format is unsupported, or permission is missing.
     */
    @SuppressLint("MissingPermission")
    fun startRecording(): Result<Unit> {
        if (!isRecording.compareAndSet(false, true)) {
            return Result.failure(IllegalStateException("Recording is already in progress"))
        }

        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val audioFormat = AudioFormat.ENCODING_PCM_16BIT
        val minBufferBytes = AudioRecord.getMinBufferSize(sampleRateHz, channelConfig, audioFormat)
        if (minBufferBytes <= 0) {
            isRecording.set(false)
            return Result.failure(
                IllegalStateException("Unsupported AudioRecord buffer size: $minBufferBytes")
            )
        }

        val readBufferSize = maxOf(minBufferBytes * 2, DEFAULT_CHUNK_BYTES)
        val record = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, sampleRateHz, channelConfig, audioFormat, readBufferSize)
        } catch (e: SecurityException) {
            isRecording.set(false)
            return Result.failure(e)
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            isRecording.set(false)
            return Result.failure(IllegalStateException("Failed to initialize AudioRecord"))
        }

        audioRecord = record
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        recorderScope = scope

        val pcmBuffer = ByteArrayOutputStream(readBufferSize)
        val pendingWav: Deferred<ByteArray> = scope.async {
            val readChunk = ByteArray(readBufferSize)
            try {
                record.startRecording()
                while (isActive && isRecording.get()) {
                    val bytesRead = record.read(readChunk, 0, readChunk.size)
                    if (bytesRead > 0) {
                        pcmBuffer.write(readChunk, 0, bytesRead)
                    } else if (bytesRead < 0) {
                        break
                    }
                }
            } finally {
                runCatching {
                    if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
                }.fold({ }, { })
                runCatching { record.release() }.fold({ }, { })
            }
            wrapPcm16MonoAsWav(
                pcmData = pcmBuffer.toByteArray(),
                sampleRateHz = sampleRateHz,
                channels = CHANNELS_MONO,
                bitsPerSample = BITS_PER_SAMPLE,
            )
        }

        pendingWavDeferred = pendingWav
        captureJob = scope.launch { pendingWav.await() }
        return Result.success(Unit)
    }

    /**
     * Stops recording and returns the complete WAV byte array. If no PCM frames were captured,
     * returns a valid 44-byte header with zero data bytes (detect via `size <= 44`).
     */
    suspend fun stopRecording(): ByteArray {
        val wasRecording = isRecording.getAndSet(false)
        val scope = recorderScope
        val currentRecord = audioRecord
        val wavDeferred = pendingWavDeferred

        if (!wasRecording || scope == null || wavDeferred == null) {
            cancelRecording()
            return wrapPcm16MonoAsWav(ByteArray(0), sampleRateHz, CHANNELS_MONO, BITS_PER_SAMPLE)
        }

        return withContext(Dispatchers.IO) {
            try {
                runCatching {
                    if (currentRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        currentRecord.stop()
                    }
                }
                wavDeferred.await()
            } catch (_: Throwable) {
                wrapPcm16MonoAsWav(ByteArray(0), sampleRateHz, CHANNELS_MONO, BITS_PER_SAMPLE)
            } finally {
                audioRecord = null
                captureJob = null
                pendingWavDeferred = null
                recorderScope = null
                scope.cancel()
            }
        }
    }

    /** Cancels an in-flight recording immediately and releases all native handles. */
    fun cancelRecording() {
        isRecording.set(false)
        runCatching {
            if (audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) audioRecord?.stop()
        }.fold({ }, { })
        runCatching { audioRecord?.release() }.fold({ }, { })
        audioRecord = null
        pendingWavDeferred?.cancel()
        pendingWavDeferred = null
        captureJob?.cancel()
        captureJob = null
        recorderScope?.cancel()
        recorderScope = null
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE_HZ = 16_000
        const val CHANNELS_MONO = 1
        const val BITS_PER_SAMPLE = 16
        private const val DEFAULT_CHUNK_BYTES = 4_096

        /**
         * Wraps raw PCM16 mono samples in a 44-byte RIFF/WAVE header with little-endian fields.
         * Valid for empty PCM (dataSize = 0) so callers can detect zero-sample captures.
         */
        fun wrapPcm16MonoAsWav(
            pcmData: ByteArray,
            sampleRateHz: Int = DEFAULT_SAMPLE_RATE_HZ,
            channels: Int = CHANNELS_MONO,
            bitsPerSample: Int = BITS_PER_SAMPLE,
        ): ByteArray {
            val byteRate = sampleRateHz * channels * (bitsPerSample / 8)
            val blockAlign = channels * (bitsPerSample / 8)
            val dataSize = pcmData.size
            val chunkSize = 36 + dataSize

            val output = ByteArrayOutputStream(44 + dataSize)
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)

            // RIFF chunk descriptor
            header.put("RIFF".toByteArray(StandardCharsets.US_ASCII))
            header.putInt(chunkSize)
            header.put("WAVE".toByteArray(StandardCharsets.US_ASCII))

            // fmt sub-chunk
            header.put("fmt ".toByteArray(StandardCharsets.US_ASCII))
            header.putInt(16)
            header.putShort(1.toShort())
            header.putShort(channels.toShort())
            header.putInt(sampleRateHz)
            header.putInt(byteRate)
            header.putShort(blockAlign.toShort())
            header.putShort(bitsPerSample.toShort())

            // data sub-chunk
            header.put("data".toByteArray(StandardCharsets.US_ASCII))
            header.putInt(dataSize)

            output.write(header.array())
            if (dataSize > 0) output.write(pcmData)
            return output.toByteArray()
        }
    }
}
