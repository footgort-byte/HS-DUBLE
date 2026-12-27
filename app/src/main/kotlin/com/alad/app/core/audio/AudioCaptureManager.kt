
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
import kotlin.math.log10
import kotlin.math.pow

class AudioCaptureManager(private val context: android.content.Context? = null) {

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

            captureThread = Thread({
                Process.setThreadPriority(
                    Process.THREAD_PRIORITY_URGENT_AUDIO
                )

                val buffer = ByteArray(CHUNK_SIZE)

                val denoiser = context?.let { SpeechDenoiser(it) }
                try {
                    while (isRecording) {

                        val read = recorder.read(
                            buffer,
                            0,
                            buffer.size,
                            AudioRecord.READ_BLOCKING
                        )

                        if (read > 0) {

                            val clean = denoiser?.process(buffer, read) ?: buffer.copyOf(read)

                            val processed = processor.process(
                                clean,
                                clean.size
                            )

                            if (isRecording && processed.isNotEmpty()) {
                                try {
                                    onAudioData(processed)
                                } catch (e: Exception) {
                                    Log.e(TAG, "Callback error", e)
                                }
                            }

                        } else if (read < 0) {
                            Log.e(TAG, "Audio read error: $read")
                            break
                        }
                    }
                    denoiser?.release()

                } catch (e: Exception) {
                    Log.e(TAG, "Capture thread error", e)

                } finally {
                    synchronized(this) {
                        isRecording = false
                        if (audioRecord === recorder) {
                            audioRecord = null
                        }
                    }

                    try {
                        recorder.release()
                    } catch (_: Exception) {
                    }

                    Log.d(TAG, "Capture thread finished")
                }

            }, "AudioCaptureThread")

            captureThread?.start()

            Log.d(TAG, "Audio capture started")

        } catch (e: Exception) {
            isRecording = false
            Log.e(TAG, "Start capture error", e)
        }
    }

    @Synchronized
    fun stopCapture() {
        isRecording = false

        val recorder = audioRecord
        audioRecord = null

        try {
            recorder?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Stop error", e)
        }

        try {
            recorder?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Release error", e)
        }

        Log.d(TAG, "Capture stopped")
    }

    fun isCapturing(): Boolean = isRecording

    private class AudioProcessor {

        private var previousInput = 0.0
        private var previousOutput = 0.0

        private var envelope = 0.0

        // Compressor settings
        private val thresholdDb = -24.0  // compression starts above this level
        private val ratio = 3.0          // strength of compression
        private val makeupDb = 18.0      // lift applied to whispers (about 8x)
        private val gateLowDb = -65.0    // below this: no lift (background noise)
        private val gateHighDb = -55.0   // above this: full lift

        private val attack = exp(-1.0 / (0.005 * SAMPLE_RATE))  // 5 ms
        private val release = exp(-1.0 / (0.200 * SAMPLE_RATE)) // 200 ms

        fun reset() {
            previousInput = 0.0
            previousOutput = 0.0
            envelope = 0.0
        }

        private fun gainFor(level: Double): Double {
            val levelDb = 20.0 * log10(level / 32768.0 + 1e-9)
            val lift = makeupDb *
                ((levelDb - gateLowDb) / (gateHighDb - gateLowDb)).coerceIn(0.0, 1.0)
            val reduction = maxOf(0.0, levelDb - thresholdDb) * (1.0 - 1.0 / ratio)
            return 10.0.pow((lift - reduction) / 20.0)
        }

        fun process(
            input: ByteArray,
            length: Int
        ): ByteArray {

            val samples = length / 2

            if (samples <= 0) {
                return ByteArray(0)
            }

            val output = ByteArray(length)
            val filtered = DoubleArray(samples)

            // High-pass / DC blocker
            for (i in 0 until samples) {

                val index = i * 2

                val low = input[index].toInt() and 0xFF
                val high = input[index + 1].toInt()

                val sample = (
                    low or (high shl 8)
                ).toShort().toDouble()

                val y = sample - previousInput +
                    0.995 * previousOutput

                previousInput = sample
                previousOutput = y

                filtered[i] = y
            }

            // Compressor + soft limiting
            for (i in 0 until samples) {

                val magnitude = abs(filtered[i])
                val coefficient = if (magnitude > envelope) attack else release
                envelope = coefficient * envelope + (1.0 - coefficient) * magnitude

                val limited = softLimit(filtered[i] * gainFor(envelope))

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

            if (magnitude <= threshold) {
                return value
            }

            val excess = magnitude - threshold
            val range = maximum - threshold

            val limited = threshold +
                range * (1.0 - exp(-excess / range))

            return if (value < 0) -limited else limited
        }
    }
}
