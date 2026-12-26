
package com.alad.app.core.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

class AudioPlayerManager(private val context: Context) {

    private var audioTrack: AudioTrack? = null
    private var originalAudioTrack: AudioTrack? = null

    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null

    private val playerScope =
        CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val audioChannel =
        Channel<ByteArray>(Channel.UNLIMITED)

    // طابور مستقل للصوت الأصلي المحسّن.
    private val originalAudioChannel =
        Channel<ByteArray>(
            capacity = 8,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )

    private var playbackJob: Job? = null
    private var originalPlaybackJob: Job? = null

    private val pendingBytes = AtomicInteger(0)

    private var currentSpeed = 1.0f

    private var initialMusicVolume = -1
    private var restoreMusicVolume = -1
    private var maxMusicVolume = 15

    @Volatile
    private var currentVolume = 1.0f

    @Volatile
    private var isDubbingMuted = false

    @Volatile
    private var currentVoicePersona = "Puck"

    @Volatile
    private var originalMonitorVolume = 1.0f

    @Volatile
    private var originalMonitorMuted = false

    @Volatile
    private var isStarted = false

    companion object {
        private const val TAG = "AudioPlayerManager"

        // صوت الترجمة
        private const val SAMPLE_RATE = 24000

        // الصوت الأصلي الملتقط
        private const val ORIGINAL_SAMPLE_RATE = 16000

        private const val CHANNEL_CONFIG =
            AudioFormat.CHANNEL_OUT_MONO

        private const val AUDIO_FORMAT =
            AudioFormat.ENCODING_PCM_16BIT

        private const val BYTES_PER_SECOND =
            SAMPLE_RATE * 2
    }

    fun setVoicePersona(persona: String) {
        currentVoicePersona = persona
        Log.d(TAG, "Voice persona: $persona")
    }

    fun start() {
        if (isStarted) return

        audioManager =
            context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        try {
            initialMusicVolume =
                audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1

            restoreMusicVolume = initialMusicVolume

            maxMusicVolume =
                audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 15

            if (initialMusicVolume <= 0) {
                initialMusicVolume =
                    (maxMusicVolume * 0.7f).toInt().coerceAtLeast(1)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not query music volume", e)
        }

        val translationAttributes =
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()

        val originalAttributes =
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()

        // Audio focus
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest =
                AudioFocusRequest.Builder(
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
                    .setAudioAttributes(translationAttributes)
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener { }
                    .build()

            audioManager?.requestAudioFocus(focusRequest!!)
        } else {
            @Suppress("DEPRECATION")
            audioManager?.requestAudioFocus(
                { },
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            )
        }

        // مشغّل صوت الترجمة 24kHz
        val translationMinBuffer =
            AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT
            )

        if (translationMinBuffer <= 0) {
            Log.e(TAG, "Invalid translation buffer")
            return
        }

        val translationFormat =
            AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(CHANNEL_CONFIG)
                .setEncoding(AUDIO_FORMAT)
                .build()

        audioTrack =
            AudioTrack.Builder()
                .setAudioAttributes(translationAttributes)
                .setAudioFormat(translationFormat)
                .setBufferSizeInBytes(
                    maxOf(translationMinBuffer, 8192)
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(
                    AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
                )
                .build()

        // مشغّل الصوت الأصلي المحسّن 16kHz
        val originalMinBuffer =
            AudioTrack.getMinBufferSize(
                ORIGINAL_SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT
            )

        if (originalMinBuffer <= 0) {
            Log.e(TAG, "Invalid original audio buffer")
            releaseTracks()
            return
        }

        val originalFormat =
            AudioFormat.Builder()
                .setSampleRate(ORIGINAL_SAMPLE_RATE)
                .setChannelMask(CHANNEL_CONFIG)
                .setEncoding(AUDIO_FORMAT)
                .build()

        originalAudioTrack =
            AudioTrack.Builder()
                .setAudioAttributes(originalAttributes)
                .setAudioFormat(originalFormat)
                .setBufferSizeInBytes(
                    maxOf(originalMinBuffer, 4096 * 2)
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(
                    AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
                )
                .build()

        if (audioTrack?.state != AudioTrack.STATE_INITIALIZED ||
            originalAudioTrack?.state != AudioTrack.STATE_INITIALIZED
        ) {
            Log.e(TAG, "AudioTrack initialization failed")
            releaseTracks()
            return
        }

        try {
            audioTrack?.play()
            originalAudioTrack?.play()
        } catch (e: Exception) {
            Log.e(TAG, "AudioTrack play error", e)
            releaseTracks()
            return
        }

        isStarted = true
        currentSpeed = 1.0f

        // تشغيل صوت الترجمة
        playbackJob = playerScope.launch {
            var prevSample = 0f

            for (chunk in audioChannel) {
                val waiting =
                    pendingBytes.addAndGet(-chunk.size)

                if (isDubbingMuted || currentVolume <= 0.01f) {
                    continue
                }

                try {
                    runCatching { adjustSpeed(waiting) }

                    val gain = currentVolume.coerceIn(0f, 1f)
                    val persona = currentVoicePersona

                    val processedChunk = ByteArray(chunk.size)
                    val numSamples = chunk.size / 2

                    for (i in 0 until numSamples) {
                        val byteIndex = i * 2

                        val low =
                            chunk[byteIndex].toInt() and 0xFF

                        val high =
                            chunk[byteIndex + 1].toInt()

                        val input =
                            ((high shl 8) or low).toShort().toFloat()

                        var sample = input

                        sample = when (persona) {
                            "Charon" -> {
                                val filtered =
                                    (sample * 0.70f) +
                                    (prevSample * 0.30f)
                                filtered * 1.08f
                            }

                            "Puck" -> {
                                val diff = sample - prevSample
                                (sample * 0.85f) + (diff * 0.28f)
                            }

                            "Aoede" -> {
                                (sample * 0.82f) +
                                (prevSample * 0.18f)
                            }

                            "Fenrir" -> {
                                val diff = sample - prevSample
                                (sample * 0.90f) + (diff * 0.18f)
                            }

                            "Kore" -> {
                                (sample * 0.75f) +
                                (prevSample * 0.25f)
                            }

                            else -> sample
                        }

                        prevSample = input

                        val scaled =
                            (sample * gain)
                                .coerceIn(-32768f, 32767f)
                                .toInt()

                        processedChunk[byteIndex] =
                            (scaled and 0xFF).toByte()

                        processedChunk[byteIndex + 1] =
                            ((scaled shr 8) and 0xFF).toByte()
                    }

                    audioTrack?.write(
                        processedChunk,
                        0,
                        processedChunk.size
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Translation playback error", e)
                }
            }
        }

        // تشغيل الصوت الأصلي المحسّن
        originalPlaybackJob = playerScope.launch {
            for (chunk in originalAudioChannel) {
                if (originalMonitorMuted ||
                    originalMonitorVolume <= 0.01f
                ) {
                    continue
                }

                try {
                    val volume =
                        originalMonitorVolume.coerceIn(0f, 1f)

                    val output = ByteArray(chunk.size)
                    val samples = chunk.size / 2

                    for (i in 0 until samples) {
                        val index = i * 2

                        val low =
                            chunk[index].toInt() and 0xFF

                        val high =
                            chunk[index + 1].toInt()

                        val input =
                            ((high shl 8) or low).toShort().toFloat()

                        val scaled =
                            (input * volume)
                                .coerceIn(-32768f, 32767f)
                                .toInt()

                        output[index] =
                            (scaled and 0xFF).toByte()

                        output[index + 1] =
                            ((scaled shr 8) and 0xFF).toByte()
                    }

                    originalAudioTrack?.write(
                        output,
                        0,
                        output.size
                    )
                } catch (e: Exception) {
                    Log.e(TAG, "Original playback error", e)
                }
            }
        }

        Log.d(TAG, "Audio players started")
    }

    private fun adjustSpeed(waiting: Int) {
        val speed = when {
            waiting > BYTES_PER_SECOND * 3 -> 1.25f
            waiting > BYTES_PER_SECOND -> 1.15f
            else -> 1.05f
        }

        if (speed == currentSpeed) return

        try {
            audioTrack?.let {
                it.playbackParams =
                    it.playbackParams.setSpeed(speed)
                currentSpeed = speed
            }
        } catch (e: Exception) {
            Log.w(TAG, "Speed adjustment failed", e)
        }
    }

    // بيانات صوت الترجمة
    fun playAudioData(data: ByteArray) {
        if (!isStarted || data.isEmpty()) return

        pendingBytes.addAndGet(data.size)

        val result = audioChannel.trySend(data.copyOf())

        if (result.isFailure) {
            pendingBytes.addAndGet(-data.size)
        }
    }

    // بيانات الصوت الأصلي المحسّن
    fun playOriginalAudioData(data: ByteArray) {
        if (!isStarted || data.isEmpty()) return

        originalAudioChannel.trySend(data.copyOf())
    }

    // التحكم بصوت النسخة المحسّنة
    fun setOriginalMonitorAudio(
        volume: Float,
        isMuted: Boolean
    ) {
        originalMonitorVolume = volume.coerceIn(0f, 1f)
        originalMonitorMuted = isMuted
    }

    fun flush() {
        while (true) {
            val dropped =
                audioChannel.tryReceive().getOrNull() ?: break

            pendingBytes.addAndGet(-dropped.size)
        }

        try {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        } catch (e: Exception) {
            Log.w(TAG, "Translation flush error", e)
        }
    }

    fun setDubbingAudio(volume: Float, isMuted: Boolean) {
        currentVolume = volume.coerceIn(0f, 1f)
        isDubbingMuted = isMuted

        try {
            audioTrack?.setVolume(
                if (isMuted) 0f else 1f
            )
        } catch (e: Exception) {
            Log.e(TAG, "Dubbing volume error", e)
        }
    }

    // التحكم بمستوى صوت الوسائط الأصلي كما كان سابقاً.
    fun setOriginalMediaAudio(
        volumeRatio: Float,
        isMuted: Boolean
    ) {
        try {
            val baseVol =
                if (initialMusicVolume > 0) {
                    initialMusicVolume
                } else {
                    (maxMusicVolume * 0.7f).toInt()
                }

            val targetVolume =
                if (isMuted) {
                    0
                } else {
                    (baseVol * volumeRatio.coerceIn(0f, 1f))
                        .toInt()
                        .coerceIn(0, maxMusicVolume)
                }

            audioManager?.setStreamVolume(
                AudioManager.STREAM_MUSIC,
                targetVolume,
                0
            )
        } catch (e: Exception) {
            Log.w(TAG, "Original media volume error", e)
        }
    }

    private fun releaseTracks() {
        try {
            audioTrack?.stop()
        } catch (_: Exception) {
        }

        try {
            audioTrack?.release()
        } catch (_: Exception) {
        }

        try {
            originalAudioTrack?.stop()
        } catch (_: Exception) {
        }

        try {
            originalAudioTrack?.release()
        } catch (_: Exception) {
        }

        audioTrack = null
        originalAudioTrack = null
    }

    fun stop() {
        if (!isStarted) return

        isStarted = false

        // استرجاع مستوى صوت النظام
        if (restoreMusicVolume >= 0) {
            try {
                audioManager?.setStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    restoreMusicVolume,
                    0
                )
            } catch (e: Exception) {
                Log.w(TAG, "Volume restore error", e)
            }
        }

        playbackJob?.cancel()
        originalPlaybackJob?.cancel()

        playbackJob = null
        originalPlaybackJob = null

        playerScope.cancel()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let {
                audioManager?.abandonAudioFocusRequest(it)
            }
        } else {
            @Suppress("DEPRECATION")
            audioManager?.abandonAudioFocus { }
        }

        releaseTracks()

        Log.d(TAG, "Audio players stopped")
    }
}
