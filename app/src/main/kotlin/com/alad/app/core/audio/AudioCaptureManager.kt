
package com.alad.app.core.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import android.util.Log
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

class AudioCaptureManager {

    companion object {
        private const val TAG = "AudioCaptureManager"

        const val SAMPLE_RATE = 16000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        const val CHUNK_SIZE = 640

        private const val BUFFER_MULTIPLIER = 8
    }

    @Volatile
    private var isRecording = false

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var captureThread: Thread? = null

    private val processor = AudioProcessor()

    @SuppressLint("MissingPermission")
    @Synchronized
    fun startCapture(
        mediaProjection: MediaProjection,
        appUid: Int,
        onAudioData: (ByteArray) -> Unit
    ) {
        if (isRecording) return

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Log.e(TAG, "Android 10+ required")
            return
        }

        try {
            val configBuilder =
                AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)

            // استثناء صوت تطبيقنا حتى لا نلتقط الصوت الذي نشغله نحن.
            if (appUid > 0) {
                configBuilder.excludeUid(appUid)
            }

            val config = configBuilder.build()

            val format = AudioFormat.Builder()
                .setEncoding(AUDIO_FORMAT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(CHANNEL_CONFIG)
                .build()

            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT
            )

            if (minBuffer <= 0) {
                Log.e(TAG, "Invalid buffer size: $minBuffer")
                return
            }

            val bufferSize = maxOf(
                minBuffer,
                CHUNK_SIZE * BUFFER_MULTIPLIER
            )

            val recorder = AudioRecord.Builder()
                .setAudioFormat(format)
                .setAudioPlaybackCaptureConfig(config)
                .setBufferSizeInBytes(bufferSize)
                .build()

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                recorder.release()
                Log.e(TAG, "AudioRecord initialization failed")
                return
            }

            recorder.startRecording()

            if (recorder.recordingState !=
                AudioRecord.RECORDSTATE_RECORDING
            ) {
                recorder.release()
                Log.e(TAG, "Recording failed to start")
                return
            }

            processor.reset()

            audioRecord = recorder
            isRecording = true

            val thread = Thread({
                Process.setThreadPriority(
                    Process.THREAD_PRIORITY_URGENT_AUDIO
                )

                val buffer = ByteArray(CHUNK_SIZE)

                try {
                    while (isRecording && !Thread.currentThread().isInterrupted) {

                        val read = recorder.read(
                            buffer,
                            0,
                            buffer.size,
                            AudioRecord.READ_BLOCKING
                        )

                        if (read > 0) {
                            val processed = processor.process(buffer, read)

                            if (isRecording && processed.isNotEmpty()) {
                                try {
                                    onAudioData(processed)
                                } catch (e: Exception) {
                                    Log.e(TAG, "Callback error", e)
                                }
                            }
                        } else if (read < 0) {
                            if (isRecording) {
                                Log.e(TAG, "Audio read error: $read")
                            }
                            break
                        }
                    }
                } catch (e: Exception) {
                    if (isRecording) {
                        Log.e(TAG, "Capture thread error", e)
                    }
                } finally {
                    // الخيط وحده مسؤول عن تحرير AudioRecord.
                    synchronized(this) {
                        if (audioRecord === recorder) {
                            audioRecord = null
                            isRecording = false
                        }

                        if (captureThread === Thread.currentThread()) {
                            captureThread = null
                        }
                    }

                    try {
                        recorder.release()
                    } catch (e: Exception) {
                        Log.w(TAG, "Recorder release error", e)
                    }

                    Log.d(TAG, "Capture thread finished")
                }
            }, "AudioCaptureThread")

            captureThread = thread
            thread.start()

            Log.d(TAG, "Audio capture started")

        } catch (e: Exception) {
            isRecording = false
            audioRecord = null
            captureThread = null
            Log.e(TAG, "Start capture error", e)
        }
    }

    @Synchronized
    fun stopCapture() {
        isRecording = false

        val recorder = audioRecord
        audioRecord = null

        // لا نستدعي release هنا؛ خيط التسجيل يحرره بنفسه.
        try {
            recorder?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Stop error", e)
        }

        Log.d(TAG, "Capture stop requested")
    }

    fun isCapturing(): Boolean = isRecording

    private class AudioProcessor {

        private var previousInput = 0.0
        private var previousOutput = 0.0
        private var currentGain = 1.0

        private val targetRms = 3000.0
        private val maxGain = 5.0
        private val minGain = 0.7
        private val gainSmoothing = 0.20

        fun reset() {
            previousInput = 0.0
            previousOutput = 0.0
            currentGain = 1.0
        }

        fun process(
            input: ByteArray,
            length: Int
        ): ByteArray {

            val samples = length / 2
            if (samples <= 0) return ByteArray(0)

            val output = ByteArray(length)
            val filtered = DoubleArray(samples)

            var sumSquares = 0.0

            // DC blocker / High-pass filter
            for (i in 0 until samples) {
                val index = i * 2

                val low = input[index].toInt() and 0xFF
                val high = input[index + 1].toInt()

                val sample = (low or (high shl 8))
                    .toShort()
                    .toDouble()

                val y = sample - previousInput +
                    0.995 * previousOutput

                previousInput = sample
                previousOutput = y

                filtered[i] = y
                sumSquares += y * y
            }

            // RMS
            val rms = sqrt(sumSquares / samples)

            // Automatic gain control
            val desiredGain = if (rms > 1.0) {
                (targetRms / rms).coerceIn(minGain, maxGain)
            } else {
                1.0
            }

            currentGain +=
                (desiredGain - currentGain) * gainSmoothing

            // Amplification + soft limiter
            for (i in 0 until samples) {
                val amplified = filtered[i] * currentGain
                val limited = softLimit(amplified)

                val sample = limited.toInt()
                    .coerceIn(-32768, 32767)

                val index = i * 2
                output[index] = sample.toByte()
                output[index + 1] = (sample shr 8).toByte()
            }

            if (length % 2 != 0) {
                output[length - 1] = input[length - 1]
            }

            return output
        }

        private fun softLimit(value: Double): Double {
            val threshold = 28000.0
            val maximum = 32767.0
            val magnitude = abs(value)

            if (magnitude <= threshold) return value

            val excess = magnitude - threshold
            val range = maximum - threshold

            val limited = threshold +
                range * (1.0 - exp(-excess / range))

            return if (value < 0) -limited else limited
        }
    }
}
