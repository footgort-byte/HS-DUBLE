package com.alad.app.core.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.util.Log
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

class AudioCaptureManager {
    private var audioRecord: AudioRecord? = null
    @Volatile private var isRecording = false
    private var smoothGain = 1.0f

    companion object {
        private const val TAG = "AudioCaptureManager"
        const val SAMPLE_RATE = 16000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        val MIN_BUFFER_SIZE = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        // 200ms = 16000 * 0.2 * 2 = 6400 byte
        // 1280 القديم 40ms كان يقتل الهمس والصوت الناصي بالمسلسلات
        const val CHUNK_SIZE = 6400

        const val MAX_GAIN = 8.0f
        const val TARGET_DB = -25.0
    }

    @SuppressLint("MissingPermission")
    fun startCapture(mediaProjection: MediaProjection, appUid: Int, onAudioData: (ByteArray) -> Unit) {
        if (isRecording) return

        try {
            val configBuilder = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .addMatchingUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .addMatchingUsage(AudioAttributes.USAGE_ASSISTANT)

            if (appUid > 0) {
                configBuilder.excludeUid(appUid)
            }

            val config = configBuilder.build()

            val format = AudioFormat.Builder()
                .setEncoding(AUDIO_FORMAT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(CHANNEL_CONFIG)
                .build()

            val bufferSize = maxOf(MIN_BUFFER_SIZE * 2, CHUNK_SIZE * 4)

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
            smoothGain = 1.0f
            Log.d(TAG, "AudioPlaybackCapture started. bufferSize=$bufferSize")

            Thread({
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
                val buffer = ByteArray(CHUNK_SIZE)
                var chunksRead = 0
                while (isRecording) {
                    val read = try {
                        audioRecord?.read(buffer, 0, buffer.size) ?: break
                    } catch (e: Exception) {
                        break
                    }
                    if (read < 0) break
                    if (read > 0) {
                        val boosted = applyLowVolumeBoost(buffer, read)
                        chunksRead++
                        if (chunksRead % 50 == 0) {
                            Log.d(TAG, "chunk $chunksRead gain=$smoothGain")
                        }
                        onAudioData(boosted)
                    }
                }
            }, "AudioCaptureThread").start()
        } catch (e: Exception) {
            Log.e(TAG, "Error starting capture", e)
        }
    }

    private fun applyLowVolumeBoost(input: ByteArray, read: Int): ByteArray {
        if (read < 2) return input.copyOf(read)

        val samplesCount = read / 2
        val samples = ShortArray(samplesCount)
        var sum = 0.0

        for (i in 0 until samplesCount) {
            val low = input[i * 2].toInt() and 0xFF
            val high = input[i * 2 + 1].toInt()
            val s = ((high shl 8) or low).toShort()
            samples[i] = s
            sum += s * s.toDouble()
        }

        val rms = sqrt(sum / samplesCount) / 32768.0
        val db = 20 * log10(rms + 1e-10)

        // اقل من -60 صمت كامل لا تضخم
        // -60 الى -32 همس وصوت ناصي ضخمه
        // اعلى من -32 صوت طبيعي رجع Gain الى 1
        val targetGain = when {
            db < -60 -> 1.0f
            db < -32 -> {
                val needed = 10.0.pow((TARGET_DB - db) / 20.0).toFloat()
                needed.coerceIn(1.0f, MAX_GAIN)
            }
            else -> 1.0f
        }

        // تنعيم حتى ما تصير طقطقة
        smoothGain = if (targetGain > smoothGain) {
            smoothGain * 0.7f + targetGain * 0.3f
        } else {
            smoothGain * 0.95f + targetGain * 0.05f
        }

        if (smoothGain < 1.05f) return input.copyOf(read)

        val out = ByteArray(read)
        for (i in 0 until samplesCount) {
            var amplified = (samples[i] * smoothGain).toInt()
            if (amplified > 32767) amplified = 32767
            if (amplified < -32768) amplified = -32768
            out[i * 2] = (amplified and 0xFF).toByte()
            out[i * 2 + 1] = ((amplified shr 8) and 0xFF).toByte()
        }
        return out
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
