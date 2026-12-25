package com.alad.app.core.network

import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Cliente da Gemini Live API (tradução em tempo real).
 *
 * - Reconecta sozinho (backoff exponencial) quando a sessão cai ou o servidor envia goAway.
 * - Guarda o handle de retomada de sessão para continuar de onde parou.
 * - Não registra conteúdo (áudio/transcrições) em log.
 */
class ALADWebSocketManager(private val client: OkHttpClient) {

    var onBinaryMessageReceived: ((ByteArray) -> Unit)? = null
    var onTextMessageReceived: ((String) -> Unit)? = null
    var onSourceTextReceived: ((String) -> Unit)? = null
    var onTurnComplete: (() -> Unit)? = null
    var onInterrupted: (() -> Unit)? = null
    var onStatusChanged: ((String) -> Unit)? = null

    companion object {
        private const val TAG = "ALADWebSocketManager"
        private const val GEMINI_WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        // AudioCaptureManager sends 20 ms PCM chunks (16 kHz, mono, PCM16).
        // Keep up to 5 seconds while the socket/setup is not ready, instead of
        // dropping almost every short utterance during connection startup.
        private const val MAX_PENDING_CHUNKS = 250
        private const val MAX_RECONNECT_ATTEMPTS = 8
        private const val MAX_BACKOFF_MS = 15_000L
    }

    private val lock = Any()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private var reconnectTask: ScheduledFuture<*>? = null
    private val pendingAudio = ArrayDeque<String>()

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var socketId = 0
    @Volatile private var isSetupComplete = false
    @Volatile private var wantConnected = false
    @Volatile private var resumptionHandle: String? = null
    @Volatile private var attempt = 0

    private var apiKey = ""
    private var targetLang = ""
    private var voicePersona = "Puck"
    private var targetDialect = ""
    private var japaneseIraqiMode = false

    /** Conexão nova (limpa o handle de sessão anterior). */
    fun connect(
        apiKey: String,
        sourceLang: String,
        targetLang: String,
        voicePersona: String = "Puck",
        dubbingMode: String = "HYBRID",
        targetDialect: String = "",
        japaneseIraqiMode: Boolean = false
    ) {
        synchronized(lock) {
            this.apiKey = apiKey
            this.targetLang = targetLang
            this.voicePersona = voicePersona
            this.targetDialect = targetDialect
            this.japaneseIraqiMode = japaneseIraqiMode
            wantConnected = true
            resumptionHandle = null
            attempt = 0
            pendingAudio.clear()
        }
        openSocket()
    }

    private fun openSocket() {
        val id: Int
        val request: Request
        synchronized(lock) {
            if (!wantConnected) return
            id = ++socketId
            isSetupComplete = false
            request = Request.Builder().url("$GEMINI_WS_URL?key=$apiKey").build()
        }

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            private fun current() = id == socketId

            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!current()) return
                onStatusChanged?.invoke("Connected")
                sendGeminiSetup(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!current()) return
                handleMessage(id, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!current()) return
                handleMessage(id, bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!current()) return
                Log.d(TAG, "Closing: $code")
                try { webSocket.close(1000, null) } catch (_: Exception) {}
                scheduleReconnect(id, fatal = false, message = "Disconnected: $reason")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!current()) return
                Log.e(TAG, "WebSocket error", t)
                val code = response?.code ?: 0
                // 4xx = chave inválida/modelo inexistente etc.: reconectar não adianta.
                val fatal = code in 400..499
                scheduleReconnect(id, fatal, "Error: ${t.message ?: "connection failed"}")
            }
        })
    }

    private fun handleMessage(id: Int, text: String) {
        try {
            val json = JSONObject(text)

            json.optJSONObject("error")?.let {
                val msg = it.optString("message", "Unknown error")
                Log.e(TAG, "API error: $msg")
                scheduleReconnect(id, fatal = true, message = "Error: $msg")
                return
            }

            if (json.has("setupComplete") || json.has("setup_complete")) {
                synchronized(lock) {
                    isSetupComplete = true
                    attempt = 0
                    onStatusChanged?.invoke("Gemini Ready")
                    while (pendingAudio.isNotEmpty()) sendAudioNow(pendingAudio.removeFirst())
                }
            }

            (json.optJSONObject("sessionResumptionUpdate") ?: json.optJSONObject("session_resumption_update"))
                ?.let { update ->
                    val resumable = update.optBoolean("resumable", false)
                    val handle = update.optString("newHandle", update.optString("new_handle", ""))
                    if (resumable && handle.isNotEmpty()) resumptionHandle = handle
                }

            if (json.has("goAway") || json.has("go_away")) {
                Log.d(TAG, "goAway received; reconnecting with resumption handle")
                scheduleReconnect(id, fatal = false, message = "Reconnecting...", immediate = true)
                return
            }

            val serverContent = json.optJSONObject("serverContent") ?: json.optJSONObject("server_content")
            if (serverContent != null) handleServerContent(serverContent)
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing message", e)
        }
    }

    private fun handleServerContent(serverContent: JSONObject) {
        (serverContent.optJSONObject("outputTranscription") ?: serverContent.optJSONObject("output_transcription"))
            ?.optString("text", "")?.takeIf { it.isNotEmpty() }
            ?.let { onTextMessageReceived?.invoke(it) }

        (serverContent.optJSONObject("inputTranscription") ?: serverContent.optJSONObject("input_transcription"))
            ?.optString("text", "")?.takeIf { it.isNotEmpty() }
            ?.let { onSourceTextReceived?.invoke(it) }

        val modelTurn = serverContent.optJSONObject("modelTurn") ?: serverContent.optJSONObject("model_turn")
        val parts = modelTurn?.optJSONArray("parts")
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                if (part.has("text")) {
                    part.optString("text", "").takeIf { it.isNotEmpty() }
                        ?.let { onTextMessageReceived?.invoke(it) }
                }
                val inlineData = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                val data = inlineData?.optString("data", "").orEmpty()
                if (data.isNotEmpty()) {
                    onBinaryMessageReceived?.invoke(Base64.decode(data, Base64.DEFAULT))
                }
            }
        }

        if (serverContent.optBoolean("interrupted", false)) onInterrupted?.invoke()

        if (serverContent.optBoolean("turnComplete", false) || serverContent.optBoolean("turn_complete", false)) {
            onTurnComplete?.invoke()
        }
    }

    private fun scheduleReconnect(fromId: Int, fatal: Boolean, message: String, immediate: Boolean = false) {
        val delayMs: Long
        synchronized(lock) {
            if (fromId != socketId) return
            socketId++ // invalida callbacks do socket antigo
            isSetupComplete = false
            val old = webSocket
            webSocket = null
            try { old?.cancel() } catch (_: Exception) {}

            if (!wantConnected) return
            if (fatal || attempt >= MAX_RECONNECT_ATTEMPTS) {
                wantConnected = false
                onStatusChanged?.invoke(if (fatal) message else "Error: connection lost")
                return
            }
            delayMs = if (immediate) 0L else minOf(1000L shl attempt, MAX_BACKOFF_MS)
            attempt++
            onStatusChanged?.invoke("Reconnecting...")
            reconnectTask?.cancel(false)
            reconnectTask = try {
                scheduler.schedule({ openSocket() }, delayMs, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun sendGeminiSetup(ws: WebSocket) {
        val targetLangCode = targetLang.split("-")[0]

        val dialectInstruction = if (japaneseIraqiMode) {
            "Translate spoken Japanese into natural Iraqi Arabic (Iraqi dialect, colloquial Iraqi vocabulary). " +
                "Preserve the original meaning, tone, intent, names, short phrases, single words, slang, and profanity faithfully. " +
                "Do not summarize, censor, soften, omit, or add explanations. Translate even brief utterances. " +
                "Output only the Iraqi Arabic translation as spoken audio, with a clear natural female voice."
        } else com.alad.app.presentation.main.supportedDialects[targetLangCode]
            ?.find { it.code.equals(targetDialect, ignoreCase = true) }
            ?.promptInstruction
            ?: if (targetDialect.isNotEmpty()) "Speak and translate in $targetDialect dialect" else ""

        val setupPayload = JSONObject().apply {
            put("setup", JSONObject().apply {
                put("model", "models/gemini-4-live-translate")
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().apply {
                                put("voiceName", voicePersona)
                            })
                        })
                    })
                    put("translationConfig", JSONObject().apply {
                        put("targetLanguageCode", targetLangCode)
                        put("echoTargetLanguage", true)
                    })
                })
                // More sensitive start detection helps capture quiet, one-word
                // utterances. A 700 ms silence window avoids ending turns too
                // quickly between short words while keeping response delay modest.
                put("realtimeInputConfig", JSONObject().apply {
                    put("automaticActivityDetection", JSONObject().apply {
                        put("disabled", false)
                        put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                        put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                        put("prefixPaddingMs", 30)
                        put("silenceDurationMs", 700)
                    })
                })

                val emotionInstruction = "Preserve the speaker's emotional expression. " +
                    "When the original audio has sighs, gasps, 'ah', 'oh', 'uff', laughter or crying, " +
                    "reproduce them in the same place with a matching tone, using natural interjections " +
                    "of the target language and dialect. Do not skip them, and do not add any that are not in the original."+
                " Also translate short, mumbled or whispered words spoken between sighs and breaths. Never invent words you did not hear."
                val baseInstruction = when {
                    japaneseIraqiMode -> dialectInstruction
                    dialectInstruction.isNotEmpty() -> "You are an expert real-time AI live audio dubber. $dialectInstruction. Maintain natural pacing and high clarity."
                    else -> "You are an expert real-time AI live audio dubber. Maintain natural pacing and high clarity."
                }
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().apply {
                        put("text", "$baseInstruction $emotionInstruction")
                    }))
                })

                put("inputAudioTranscription", JSONObject())
                put("outputAudioTranscription", JSONObject())
                put("sessionResumption", JSONObject().apply {
                    resumptionHandle?.let { put("handle", it) }
                })
            })
        }
        ws.send(setupPayload.toString())
    }

    private var inputGain = 1f

    // Raises whispers and quiet speech (16-bit little-endian PCM) without clipping loud parts.
    private fun boostQuietAudio(pcm: ByteArray): ByteArray {
        val samples = ShortArray(pcm.size / 2) { i ->
            ((pcm[2 * i].toInt() and 0xFF) or (pcm[2 * i + 1].toInt() shl 8)).toShort()
        }
        val peak = samples.maxOfOrNull { kotlin.math.abs(it.toInt()) } ?: 0
        if (peak < 75) return pcm // near silence: do not amplify noise

        val wanted = (20000f / peak).coerceIn(1f, 8.8f)
        // Drop the gain at once for loud audio, raise it gradually for quiet audio.
        inputGain = if (wanted < inputGain) wanted else inputGain + (wanted - inputGain) * 0.3f

        val out = pcm.copyOf()
        for (i in samples.indices) {
            val v = (samples[i] * inputGain).toInt().coerceIn(-32768, 32767)
            out[2 * i] = v.toByte()
            out[2 * i + 1] = (v shr 8).toByte()
        }
        return out
    }

    fun sendAudioData(pcmData: ByteArray) {
        if (pcmData.isEmpty()) return
        val base64Audio = Base64.encodeToString(boostQuietAudio(pcmData), Base64.NO_WRAP)
        synchronized(lock) {
            if (!isSetupComplete) {
                pendingAudio.addLast(base64Audio)
                while (pendingAudio.size > MAX_PENDING_CHUNKS) pendingAudio.removeFirst()
                return
            }
            sendAudioNow(base64Audio)
        }
    }

    private fun sendAudioNow(base64Audio: String) {
        val inputPayload = JSONObject().apply {
            put("realtimeInput", JSONObject().apply {
                put("audio", JSONObject().apply {
                    put("mimeType", "audio/pcm;rate=16000")
                    put("data", base64Audio)
                })
            })
        }
        webSocket?.send(inputPayload.toString())
    }

    fun disconnect() {
        val old: WebSocket?
        synchronized(lock) {
            wantConnected = false
            isSetupComplete = false
            socketId++
            reconnectTask?.cancel(false)
            reconnectTask = null
            pendingAudio.clear()
            old = webSocket
            webSocket = null
        }
        try { old?.close(1000, "User requested stop") } catch (_: Exception) {}
        onStatusChanged?.invoke("Disconnected")
    }

    /** Libera a thread de agendamento; chame ao encerrar a sessão de vez. */
    fun release() {
        disconnect()
        scheduler.shutdownNow()
    }
}
