package com.syncbridge.android.services

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Base64
import android.util.Log
import com.google.gson.JsonObject
import com.syncbridge.android.core.MessageType
import com.syncbridge.android.core.SyncBridgeClient
import com.syncbridge.android.core.SyncMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Two-way voice link between phone and PC (phone mic -> PC speakers, PC mic -> phone speaker).
 *
 * Limitation: Android does not let normal apps capture the audio of a cellular or
 * WhatsApp call (CAPTURE_AUDIO_OUTPUT is for system apps only). So this streams the
 * phone's microphone, not the other caller's voice. Use speaker-phone in a call, or
 * use it as a wireless mic for the PC.
 */
class CallTransferService(
    private val context: Context,
    private val client: SyncBridgeClient,
    private val scope: CoroutineScope
) {
    private val TAG = "CallTransfer"

    private val SAMPLE_RATE = 16000
    private val BUFFER_SIZE = AudioRecord.getMinBufferSize(
        SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
    ).coerceAtLeast(3200) * 2

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var captureJob: Job? = null
    @Volatile private var active = false

    @SuppressLint("MissingPermission") // checked by SyncBridgeService before calling
    fun startCallTransfer() {
        if (active) return
        try {
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, BUFFER_SIZE
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                Log.e(TAG, "Microphone not available")
                return
            }
            audioRecord = record
            audioTrack = buildTrack()
            active = true
            record.startRecording()
            audioTrack?.play()
        } catch (e: Exception) {
            Log.e(TAG, "Audio start failed: ${e.message}")
            stopCallTransfer()
            return
        }

        scope.launch {
            client.send(SyncMessage(MessageType.CallTransfer, JsonObject().apply {
                addProperty("action", "start")
                addProperty("sampleRate", SAMPLE_RATE)
            }))
        }

        captureJob = scope.launch(Dispatchers.IO) {
            val buffer = ByteArray(BUFFER_SIZE / 2)
            while (active && isActive) {
                val read = audioRecord?.read(buffer, 0, buffer.size) ?: break
                if (read > 0) {
                    client.send(SyncMessage(MessageType.CallTransfer, JsonObject().apply {
                        addProperty("action", "chunk")
                        addProperty("data", Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP))
                        addProperty("sampleRate", SAMPLE_RATE)
                    }))
                }
            }
        }
        Log.d(TAG, "Audio link started")
    }

    private fun buildTrack(): AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        .setAudioFormat(
            AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
        )
        .setBufferSizeInBytes(BUFFER_SIZE)
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()

    /** PCM 16-bit mono 16 kHz from the PC microphone. */
    fun playIncomingChunk(base64Data: String) {
        if (!active || base64Data.isEmpty()) return
        try {
            val pcm = Base64.decode(base64Data, Base64.DEFAULT)
            audioTrack?.write(pcm, 0, pcm.size)
        } catch (e: Exception) {
            Log.w(TAG, "Bad audio chunk: ${e.message}")
        }
    }

    fun stopCallTransfer() {
        val wasActive = active
        active = false
        captureJob?.cancel()
        captureJob = null
        try { audioRecord?.stop() } catch (_: Exception) {}
        audioRecord?.release()
        audioRecord = null
        try { audioTrack?.stop() } catch (_: Exception) {}
        audioTrack?.release()
        audioTrack = null
        if (wasActive) {
            scope.launch {
                client.send(SyncMessage(MessageType.CallTransfer, JsonObject().apply { addProperty("action", "stop") }))
            }
        }
        Log.d(TAG, "Audio link stopped")
    }
}
