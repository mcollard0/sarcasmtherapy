package com.sarcasmtherapy.app.data

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

sealed interface LiveServerEvent {
    data object SetupComplete : LiveServerEvent
    data class AudioOutput(val pcm24kBytes: ByteArray) : LiveServerEvent
    data class InputTranscript(val text: String, val isInterim: Boolean) : LiveServerEvent
    data class OutputTranscript(val text: String) : LiveServerEvent
    data object Interrupted : LiveServerEvent
    data object TurnComplete : LiveServerEvent
    data class GoAway(val timeLeft: String?) : LiveServerEvent
    data class Disconnected(
        val code: Int,
        val reason: String,
        val wasSetupComplete: Boolean,
        val errorMessage: String? = null
    ) : LiveServerEvent
}

class GeminiLiveSession internal constructor(
    private val webSocket: WebSocket,
    private val isOpenFlag: AtomicBoolean
) {
    val isOpen: Boolean get() = isOpenFlag.get()

    fun sendRealtimeText(text: String): Boolean {
        if (!isOpenFlag.get()) return false
        val payload = JSONObject().put(
            "realtimeInput",
            JSONObject().put("text", text)
        )
        return webSocket.send(payload.toString())
    }

    fun sendRealtimeAudioPcm16k(pcmBytes: ByteArray): Boolean {
        if (!isOpenFlag.get() || pcmBytes.isEmpty()) return false
        val encoded = Base64.getEncoder().encodeToString(pcmBytes)
        val audioObj = JSONObject()
            .put("data", encoded)
            .put("mimeType", AUDIO_INPUT_MIME_TYPE)
        val payload = JSONObject().put(
            "realtimeInput",
            JSONObject().put("audio", audioObj)
        )
        return webSocket.send(payload.toString())
    }

    fun sendAudioStreamEnd(): Boolean {
        if (!isOpenFlag.get()) return false
        val payload = JSONObject().put(
            "realtimeInput",
            JSONObject().put("audioStreamEnd", true)
        )
        return webSocket.send(payload.toString())
    }

    fun close(reason: String = "Client ended live session") {
        if (isOpenFlag.getAndSet(false)) {
            try {
                webSocket.close(NORMAL_CLOSURE_CODE, reason)
            } catch (_: Exception) {
                webSocket.cancel()
            }
        }
    }

    companion object {
        const val AUDIO_INPUT_MIME_TYPE = "audio/pcm;rate=16000"
        const val NORMAL_CLOSURE_CODE = 1000
    }
}

class GeminiLiveClient(
    private val httpClient: OkHttpClient = defaultLiveHttpClient(),
    private val wsBaseUrl: String = DEFAULT_WS_BASE_URL
) {

    fun connect(
        apiKey: String,
        liveModel: String,
        liveVoice: String,
        temperature: Float,
        systemInstruction: String,
        onEvent: (LiveServerEvent) -> Unit
    ): GeminiLiveSession {
        val trimmedKey = apiKey.trim()
        require(trimmedKey.isNotEmpty()) { "Gemini API key is missing." }

        val encodedKey = URLEncoder.encode(trimmedKey, "UTF-8")
        val base = wsBaseUrl.trimEnd('/')
        val url = "$base/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$encodedKey"

        val setupJson = buildSetupPayload(
            liveModel = liveModel,
            liveVoice = liveVoice,
            temperature = temperature,
            systemInstruction = systemInstruction
        )

        val isOpen = AtomicBoolean(false)
        val setupCompleted = AtomicBoolean(false)
        val disconnectDispatched = AtomicBoolean(false)

        val request = Request.Builder()
            .url(url)
            .build()

        val ws = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    isOpen.set(true)
                    webSocket.send(setupJson.toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleRawServerMessage(text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    handleRawServerMessage(bytes.utf8())
                }

                private fun handleRawServerMessage(rawJson: String) {
                    val events = try {
                        parseServerEvents(rawJson)
                    } catch (_: Exception) {
                        emptyList()
                    }
                    for (ev in events) {
                        if (ev is LiveServerEvent.SetupComplete) {
                            setupCompleted.set(true)
                        }
                        onEvent(ev)
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    isOpen.set(false)
                    try {
                        webSocket.close(code, reason)
                    } catch (_: Exception) {
                    }
                    if (disconnectDispatched.compareAndSet(false, true)) {
                        onEvent(
                            LiveServerEvent.Disconnected(
                                code = code,
                                reason = reason,
                                wasSetupComplete = setupCompleted.get(),
                                errorMessage = formatCloseError(code, reason)
                            )
                        )
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    isOpen.set(false)
                    if (disconnectDispatched.compareAndSet(false, true)) {
                        onEvent(
                            LiveServerEvent.Disconnected(
                                code = code,
                                reason = reason,
                                wasSetupComplete = setupCompleted.get(),
                                errorMessage = formatCloseError(code, reason)
                            )
                        )
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    isOpen.set(false)
                    if (disconnectDispatched.compareAndSet(false, true)) {
                        val httpCode = response?.code ?: -1
                        val errMsg = when {
                            httpCode == 401 || httpCode == 403 ->
                                "Live API authentication failed ($httpCode). Check your Gemini API key."
                            httpCode == 404 ->
                                "Live model '$liveModel' not found (404). Try 'gemini-live-1' or 'gemini-4-live' in Settings."
                            else ->
                                t.message?.takeIf { it.isNotBlank() }
                                    ?: "Live WebSocket connection failed."
                        }
                        onEvent(
                            LiveServerEvent.Disconnected(
                                code = httpCode,
                                reason = t.message.orEmpty(),
                                wasSetupComplete = setupCompleted.get(),
                                errorMessage = errMsg
                            )
                        )
                    }
                }
            }
        )

        return GeminiLiveSession(ws, isOpen)
    }

    companion object {
        const val DEFAULT_WS_BASE_URL = "wss://generativelanguage.googleapis.com"

        fun defaultLiveHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // Keep open indefinitely for streaming WebSocket
            .pingInterval(20, TimeUnit.SECONDS)
            .build()

        internal fun buildSetupPayload(
            liveModel: String,
            liveVoice: String,
            temperature: Float,
            systemInstruction: String
        ): JSONObject {
            val cleanModel = liveModel.trim()
                .removePrefix("models/")
                .ifEmpty { AppConfig.DEFAULT_LIVE_MODEL }

            val generationConfig = JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("temperature", temperature.toDouble())

            val voiceTrimmed = liveVoice.trim()
            if (voiceTrimmed.isNotEmpty() && !voiceTrimmed.equals("Default", ignoreCase = true)) {
                val speechConfig = JSONObject().put(
                    "voiceConfig",
                    JSONObject().put(
                        "prebuiltVoiceConfig",
                        JSONObject().put("voiceName", voiceTrimmed)
                    )
                )
                generationConfig.put("speechConfig", speechConfig)
            }

            val systemObj = JSONObject().put(
                "parts",
                JSONArray().put(JSONObject().put("text", systemInstruction))
            )

            val setupObj = JSONObject()
                .put("model", "models/$cleanModel")
                .put("generationConfig", generationConfig)
                .put("inputAudioTranscription", JSONObject())
                .put("outputAudioTranscription", JSONObject())
                .put("systemInstruction", systemObj)

            return JSONObject().put("setup", setupObj)
        }

        internal fun parseServerEvents(rawJson: String): List<LiveServerEvent> {
            val root = JSONObject(rawJson)
            val events = mutableListOf<LiveServerEvent>()

            if (root.has("setupComplete")) {
                events.add(LiveServerEvent.SetupComplete)
            }

            if (root.has("goAway")) {
                val goAway = root.optJSONObject("goAway")
                events.add(LiveServerEvent.GoAway(goAway?.optString("timeLeft")))
            }

            val serverContent = root.optJSONObject("serverContent") ?: return events

            // 1. Interruption / barge-in check first so audio queue flushes immediately
            if (serverContent.optBoolean("interrupted", false)) {
                events.add(LiveServerEvent.Interrupted)
            }

            // 2. User speech transcriptions
            val interimInput = serverContent.optJSONObject("interimInputTranscription")
                ?.optString("text", "")
                .orEmpty()
            if (interimInput.isNotEmpty()) {
                events.add(LiveServerEvent.InputTranscript(interimInput, isInterim = true))
            }

            val finalInput = serverContent.optJSONObject("inputTranscription")
                ?.optString("text", "")
                .orEmpty()
            if (finalInput.isNotEmpty()) {
                events.add(LiveServerEvent.InputTranscript(finalInput, isInterim = false))
            }

            // 3. Model audio output chunks (and fallback text parts if outputTranscription absent)
            val hasExplicitOutputTranscript = serverContent.has("outputTranscription")
            val modelTurn = serverContent.optJSONObject("modelTurn")
            val parts = modelTurn?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inlineData = part.optJSONObject("inlineData")
                    if (inlineData != null) {
                        val mimeType = inlineData.optString("mimeType", "")
                        val b64 = inlineData.optString("data", "")
                        if (b64.isNotEmpty() && (mimeType.isEmpty() || mimeType.startsWith("audio/pcm"))) {
                            val pcmBytes = Base64.getDecoder().decode(b64)
                            if (pcmBytes.isNotEmpty()) {
                                events.add(LiveServerEvent.AudioOutput(pcmBytes))
                            }
                        }
                    } else if (!hasExplicitOutputTranscript && !part.optBoolean("thought", false)) {
                        val partText = part.optString("text", "")
                        if (partText.isNotEmpty()) {
                            events.add(LiveServerEvent.OutputTranscript(partText))
                        }
                    }
                }
            }

            // 4. Synchronized output audio transcription
            val outputTranscript = serverContent.optJSONObject("outputTranscription")
                ?.optString("text", "")
                .orEmpty()
            if (outputTranscript.isNotEmpty()) {
                events.add(LiveServerEvent.OutputTranscript(outputTranscript))
            }

            // 5. Turn completion
            if (serverContent.optBoolean("turnComplete", false)) {
                events.add(LiveServerEvent.TurnComplete)
            }

            return events
        }

        private fun formatCloseError(code: Int, reason: String): String? {
            if (code == GeminiLiveSession.NORMAL_CLOSURE_CODE) return null
            val detail = reason.trim().ifEmpty { "code $code" }
            return "Live session closed ($detail)."
        }
    }
}
