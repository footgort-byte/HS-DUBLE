package com.alad.app.core.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class AudioCaptureManager {
    private var audioRecord: AudioRecord? = null
    @Volatile private var isRecording = false
    private var gain = 1f

    companion object {
        private const val TAG = "AudioCaptureManager"
        const val SAMPLE_RATE = 16000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        val MIN_BUFFER_SIZE = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        const val CHUNK_SIZE = 1280 // 40ms of 16kHz 16-bit mono PCM for ultra-low latency streaming

        // إعدادات تكبير الصوت الواطي
        private const val TARGET_PEAK = 16000f // المستوى المطلوب (أقصى شي 32767)
        private const val MIN_GAIN = 0.5f      // يخفّض الصراخ العالي للنص
        private const val MAX_GAIN = 10f       // أقصى تكبير
        private const val NOISE_FLOOR = 100    // أقل من هذا يعتبر صمت
    }

    @SuppressLint("MissingPermission")
    fun startCapture(mediaProjection: MediaProjection, appUid: Int, onAudioData: (ByteArray) -> Unit) {
        if (isRecording) return
        gain = 1f

        try {
            val configBuilder = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)

            if (appUid > 0) {
                configBuilder.excludeUid(appUid)
            }

            val config = configBuilder.build()

            val format = AudioFormat.Builder()
                .setEncoding(AUDIO_FORMAT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(CHANNEL_CONFIG)
                .build()

            val bufferSize = maxOf(MIN_BUFFER_SIZE, CHUNK_SIZE * 4)

            audioRecord = AudioRecord.Builder()
                .setAudioFormat(format)
                .setAudioPlaybackCaptureConfig(config)
                .setBufferSizeInBytes(bufferSize)
                .build()

            if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "AudioRecord failed to initialize! State: ${audioRecord?.state}")
                return
            }

            audioRecord?.startRecording()
            isRecording = true
            Log.d(TAG, "AudioPlaybackCapture started successfully. Recording state: ${audioRecord?.recordingState}")

            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                val buffer = ByteArray(CHUNK_SIZE)
                var chunksRead = 0
                while (isRecording) {
                    val read = audioRecord?.read(buffer, 0, buffer.size) ?: break
                    if (read < 0) break // erro/AudioRecord liberado
                    if (read > 0) {
                        chunksRead++
                        if (chunksRead % 100 == 0) {
                            Log.d(TAG, "Captured 100 chunks of size $read ($CHUNK_SIZE expected), gain=$gain")
                        }
                        boost(buffer, read)
                        onAudioData(buffer.copyOf(read))
                    }
                }
            }, "AudioCaptureThread").start()
        } catch (e: Exception) {
            Log.e(TAG, "Error starting capture", e)
        }
    }

    /** يكبّر الصوت الواطي تلقائياً بدون ما يشوّه الصوت العالي */
    private fun boost(buffer: ByteArray, length: Int) {
        val samples = ByteBuffer.wrap(buffer, 0, length)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asShortBuffer()

        var peak = 0
        for (i in 0 until samples.limit()) {
            peak = maxOf(peak, abs(samples.get(i).toInt()))
        }

        val target = if (peak > NOISE_FLOOR) (TARGET_PEAK / peak).coerceIn(MIN_GAIN, MAX_GAIN) else 1f
        // ينزل بسرعة عند الصوت العالي ويصعد بالتدريج عند الواطي
        gain = if (target < gain) target else gain + (target - gain) * 0.1f

        for (i in 0 until samples.limit()) {
            val value = (samples.get(i) * gain).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            samples.put(i, value.toShort())
        }
    }

    fun stopCapture() {
        isRecording = false
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping audioRecord", e)
        }
        audioRecord = null
    }
}
