
package com.alad.app.core.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.alad.app.core.audio.AudioCaptureManager
import com.alad.app.core.audio.AudioPlayerManager
import com.alad.app.core.audio.AudioUtils
import com.alad.app.core.network.ALADWebSocketManager
import com.alad.app.data.repository.DubbingSessionRepository
import com.alad.app.data.repository.UserPreferencesRepository
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class AudioDubbingForegroundService : Service() {

    companion object {
        private const val CHANNEL_ID = "alad_dubbing_channel"
        private const val NOTIFICATION_ID = 101

        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_RESULT_DATA = "EXTRA_RESULT_DATA"

        private const val TAG = "DubbingService"

        val isRunning: StateFlow<Boolean>
            get() = DubbingSessionRepository.isDubbingRunning

        val audioAmplitude: StateFlow<Float>
            get() = DubbingSessionRepository.audioAmplitude
    }

    private val coroutineExceptionHandler =
        CoroutineExceptionHandler { _, throwable ->
            Log.e(TAG, "Unhandled service error", throwable)
        }

    private val serviceScope =
        CoroutineScope(
            Dispatchers.IO +
                SupervisorJob() +
                coroutineExceptionHandler
        )

    private var mediaProjection: MediaProjection? = null
    private var audioCaptureManager: AudioCaptureManager? = null
    private var audioPlayerManager: AudioPlayerManager? = null
    private var webSocketManager: ALADWebSocketManager? = null

    private var settingsObservationJob: Job? = null
    private var startupJob: Job? = null
    private var projectionCallback: MediaProjection.Callback? = null

    private val sessionLock = Any()
    private var sessionToken = 0

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        when (intent?.action) {

            ACTION_START -> {
                val notification = createNotification()

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val serviceType =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                        } else {
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                        }

                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        serviceType
                    )
                } else {
                    startForeground(
                        NOTIFICATION_ID,
                        notification
                    )
                }

                val resultCode =
                    intent.getIntExtra(EXTRA_RESULT_CODE, 0)

                val data =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(
                            EXTRA_RESULT_DATA,
                            Intent::class.java
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra<Intent>(
                            EXTRA_RESULT_DATA
                        )
                    }

                if (resultCode != 0 && data != null) {
                    startDubbing(resultCode, data)
                } else {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }

            ACTION_STOP -> {
                stopDubbing()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }

        return START_NOT_STICKY
    }

    private fun startDubbing(
        resultCode: Int,
        data: Intent
    ) {

        stopDubbing()

        val token = synchronized(sessionLock) {
            ++sessionToken
        }

        DubbingSessionRepository.setDubbingRunning(true)
        DubbingSessionRepository.setConnectionStatus("Initializing...")
        DubbingSessionRepository.clearSubtitle()

        val projectionManager =
            getSystemService(
                Context.MEDIA_PROJECTION_SERVICE
            ) as MediaProjectionManager

        val projection =
            projectionManager.getMediaProjection(resultCode, data)

        if (projection == null) {
            Log.e(TAG, "Failed to get MediaProjection")

            DubbingSessionRepository.setConnectionStatus(
                "Capture Denied"
            )

            DubbingSessionRepository.setDubbingRunning(false)
            return
        }

        val callback = object : MediaProjection.Callback() {

            override fun onStop() {
                Log.d(TAG, "MediaProjection stopped")

                serviceScope.launch(Dispatchers.Main) {
                    try {
                        if (token != sessionToken) return@launch

                        stopDubbing()
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()

                    } catch (e: Exception) {
                        Log.e(
                            TAG,
                            "Projection callback error",
                            e
                        )
                    }
                }
            }
        }

        projection.registerCallback(
            callback,
            Handler(Looper.getMainLooper())
        )

        projectionCallback = callback
        mediaProjection = projection

        startupJob = serviceScope.launch {

            try {
                val repository =
                    UserPreferencesRepository(applicationContext)

                val apiKey = repository.apiKeyFlow.first()
                val targetLang = repository.targetLangFlow.first()
                val targetDialect = repository.targetDialectFlow.first()

                val volumeRatio = repository.volumeRatioFlow.first()
                val isDubbingMuted = repository.isDubbingMutedFlow.first()

                val originalVolume =
                    repository.originalVolumeFlow.first()

                val isOriginalMuted =
                    repository.isOriginalMutedFlow.first()

                val voicePersona =
                    repository.voicePersonaFlow.first()

                val dubbingMode =
                    repository.dubbingModeFlow.first()

                val showDualSubtitles =
                    repository.showDualSubtitlesFlow.first()

                DubbingSessionRepository.setDubbingVolume(
                    volumeRatio
                )

                DubbingSessionRepository.setDubbingMuted(
                    isDubbingMuted
                )

                DubbingSessionRepository.setOriginalVolumeRatio(
                    originalVolume
                )

                DubbingSessionRepository.setOriginalMuted(
                    isOriginalMuted
                )

                DubbingSessionRepository.setShowDualSubtitles(
                    showDualSubtitles
                )

                synchronized(sessionLock) {

                    if (
                        token != sessionToken ||
                        !DubbingSessionRepository.isDubbingRunning.value
                    ) {
                        return@launch
                    }

                    val okHttpClient =
                        OkHttpClient.Builder()
                            .pingInterval(15, TimeUnit.SECONDS)
                            .retryOnConnectionFailure(true)
                            .build()

                    webSocketManager =
                        ALADWebSocketManager(okHttpClient)

                    // نشغّل AudioPlayerManager دائماً
                    // حتى يعمل الصوت الأصلي المحسّن
                    // حتى في وضع الترجمة النصية فقط.

                    audioPlayerManager =
                        AudioPlayerManager(applicationContext)

                    audioPlayerManager?.start()

                    audioPlayerManager?.setVoicePersona(
                        voicePersona
                    )

                    audioPlayerManager?.setDubbingAudio(
                        volumeRatio,
                        isDubbingMuted
                    )

                    audioPlayerManager?.setOriginalMediaAudio(
                        originalVolume,
                        isOriginalMuted
                    )

                    // تشغيل النسخة المحسّنة للصوت الأصلي.
                    audioPlayerManager?.setOriginalMonitorAudio(
                        volume = 1.0f,
                        isMuted = false
                    )

                    webSocketManager?.onStatusChanged = { status ->
                        DubbingSessionRepository.setConnectionStatus(
                            status
                        )
                    }

                    webSocketManager?.onTextMessageReceived = {
                        textDelta ->
                        DubbingSessionRepository.appendSubtitleText(
                            textDelta
                        )
                    }

                    webSocketManager?.onSourceTextReceived = {
                        sourceChunk ->
                        DubbingSessionRepository.appendSourceSubtitleText(
                            sourceChunk
                        )
                    }

                    webSocketManager?.onTurnComplete = {
                        DubbingSessionRepository.onTurnComplete()
                    }

                    webSocketManager?.onInterrupted = {
                        audioPlayerManager?.flush()
                    }

                    var activeDubbingMode = dubbingMode

                    // استقبال صوت الترجمة
                    webSocketManager?.onBinaryMessageReceived = {
                        audioChunk ->

                        if (
                            activeDubbingMode !=
                            UserPreferencesRepository.MODE_SUBTITLE_ONLY
                        ) {
                            audioPlayerManager?.playAudioData(
                                audioChunk
                            )
                        }
                    }

                    webSocketManager?.connect(
                        apiKey = apiKey,
                        sourceLang = "",
                        targetLang = targetLang,
                        voicePersona = voicePersona,
                        dubbingMode = dubbingMode,
                        targetDialect = targetDialect
                    )

                    // مراقبة الإعدادات
                    settingsObservationJob?.cancel()

                    settingsObservationJob =
                        serviceScope.launch {

                            // مستوى صوت الترجمة
                            launch {
                                kotlinx.coroutines.flow.combine(
                                    DubbingSessionRepository.dubbingVolume,
                                    DubbingSessionRepository.isDubbingMuted
                                ) { vol, muted ->
                                    Pair(vol, muted)
                                }.collect { (vol, muted) ->

                                    audioPlayerManager?.setDubbingAudio(
                                        vol,
                                        muted
                                    )
                                }
                            }

                            // مستوى صوت الوسائط الأصلية
                            launch {
                                kotlinx.coroutines.flow.combine(
                                    DubbingSessionRepository.originalVolumeRatio,
                                    DubbingSessionRepository.isOriginalMuted
                                ) { ratio, muted ->
                                    Pair(ratio, muted)
                                }.collect { (ratio, muted) ->

                                    audioPlayerManager?.setOriginalMediaAudio(
                                        ratio,
                                        muted
                                    )
                                }
                            }

                            // شخصية صوت الترجمة
                            launch {
                                repository.voicePersonaFlow.collect {
                                    newVoice ->

                                    audioPlayerManager?.setVoicePersona(
                                        newVoice
                                    )
                                }
                            }

                            // وضع الترجمة
                            launch {
                                repository.dubbingModeFlow.collect {
                                    newMode ->

                                    activeDubbingMode = newMode
                                }
                            }

                            // تغيير اللغة واللهجة
                            launch {
                                var activeLang = targetLang
                                var activeDialect = targetDialect

                                kotlinx.coroutines.flow.combine(
                                    repository.targetLangFlow,
                                    repository.targetDialectFlow
                                ) { lang, dialect ->
                                    Pair(lang, dialect)
                                }.collect { (newLang, newDialect) ->

                                    if (
                                        newLang != activeLang ||
                                        newDialect != activeDialect
                                    ) {
                                        activeLang = newLang
                                        activeDialect = newDialect

                                        val currentKey =
                                            repository.apiKeyFlow.first()

                                        val currentVoice =
                                            repository.voicePersonaFlow.first()

                                        val currentMode =
                                            repository.dubbingModeFlow.first()

                                        webSocketManager?.disconnect()

                                        webSocketManager?.connect(
                                            apiKey = currentKey,
                                            sourceLang = "",
                                            targetLang = newLang,
                                            voicePersona = currentVoice,
                                            dubbingMode = currentMode,
                                            targetDialect = newDialect
                                        )
                                    }
                                }
                            }
                        }

                    // بدء التقاط الصوت الأصلي
                    audioCaptureManager =
                        AudioCaptureManager()

                    val appUid = applicationInfo.uid

                    mediaProjection?.let { activeProjection ->

                        audioCaptureManager?.startCapture(
                            activeProjection,
                            appUid
                        ) { pcmData ->

                            // المسار الأول:
                            // تشغيل الصوت الأصلي بعد تحسينه وتضخيمه.
                            audioPlayerManager?.playOriginalAudioData(
                                pcmData
                            )

                            // المسار الثاني:
                            // إرسال الصوت إلى الترجمة.
                            webSocketManager?.sendAudioData(
                                pcmData
                            )

                            // قياس شدة الصوت للواجهة.
                            val currentAmp =
                                DubbingSessionRepository.audioAmplitude.value

                            val newAmp =
                                AudioUtils.processPcmAmplitude(
                                    pcmData,
                                    currentAmp
                                )

                            DubbingSessionRepository.setAudioAmplitude(
                                newAmp
                            )
                        }
                    }
                }

            } catch (e: Exception) {
                Log.e(
                    TAG,
                    "Error during dubbing startup",
                    e
                )

                DubbingSessionRepository.setConnectionStatus(
                    "Error: ${e.message}"
                )
            }
        }
    }

    private fun stopDubbing() {

        synchronized(sessionLock) {

            sessionToken++

            startupJob?.cancel()
            startupJob = null

            DubbingSessionRepository.resetSession()

            audioCaptureManager?.stopCapture()
            audioCaptureManager = null

            audioPlayerManager?.stop()
            audioPlayerManager = null

            webSocketManager?.release()
            webSocketManager = null

            settingsObservationJob?.cancel()
            settingsObservationJob = null

            val projection = mediaProjection
            mediaProjection = null

            projectionCallback?.let { callback ->
                try {
                    projection?.unregisterCallback(callback)
                } catch (_: Exception) {
                }
            }

            projectionCallback = null

            try {
                projection?.stop()
            } catch (_: Exception) {
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

    override fun onDestroy() {
        super.onDestroy()

        stopDubbing()
        serviceScope.cancel()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {

            val name =
                getString(com.alad.app.R.string.notif_channel_name)

            val descriptionText =
                getString(com.alad.app.R.string.notif_channel_desc)

            val importance =
                NotificationManager.IMPORTANCE_LOW

            val channel =
                NotificationChannel(
                    CHANNEL_ID,
                  
