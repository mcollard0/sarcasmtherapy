package com.sarcasmtherapy.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sarcasmtherapy.app.audio.ActiveAudioRoute
import com.sarcasmtherapy.app.audio.LiveAudioEngine
import com.sarcasmtherapy.app.data.AppConfig
import com.sarcasmtherapy.app.data.ConfigRepository
import com.sarcasmtherapy.app.data.DiscoveredModelCatalog
import com.sarcasmtherapy.app.data.GeminiLiveClient
import com.sarcasmtherapy.app.data.GeminiLiveSession
import com.sarcasmtherapy.app.data.GeminiModelCatalog
import com.sarcasmtherapy.app.data.LiveServerEvent
import com.sarcasmtherapy.app.domain.CrisisDetector
import com.sarcasmtherapy.app.domain.TherapyMode
import com.sarcasmtherapy.app.domain.TherapyPrompts
import com.sarcasmtherapy.app.domain.TherapySessionEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

enum class MessageKind {
    USER,
    THERAPIST,
    CRISIS,
    SYSTEM_NOTICE
}

enum class LiveVoiceStatus {
    OFF,
    CONNECTING,
    LISTENING,
    THERAPIST_SPEAKING,
    MUTED
}

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val kind: MessageKind,
    val text: String,
    val isStreaming: Boolean = false
)

data class TherapyUiState(
    val messages: List<ChatMessage> = emptyList(),
    val inputText: String = "",
    val isStreaming: Boolean = false,
    val sessionEnded: Boolean = false,
    val config: AppConfig = AppConfig(),
    val apiKey: String = "",
    val errorBanner: String? = null,
    val lastFailedUserInput: String? = null,
    val showSettingsSheet: Boolean = false,
    val showDisclaimerDialog: Boolean = false,
    val liveStatus: LiveVoiceStatus = LiveVoiceStatus.OFF,
    val activeLiveModel: String = AppConfig.DEFAULT_LIVE_MODEL,
    val liveAudioLevel: Float = 0f,
    val activeAudioRoute: ActiveAudioRoute = ActiveAudioRoute(),
    val discoveredCatalog: DiscoveredModelCatalog? = null,
    val isLoadingModels: Boolean = false,
    val modelCatalogMessage: String? = null
) {
    val hasApiKey: Boolean get() = apiKey.isNotBlank()
    val isLiveActive: Boolean get() = liveStatus != LiveVoiceStatus.OFF
}

class TherapyViewModel(application: Application) : AndroidViewModel(application) {

    private val configRepository = ConfigRepository(application.applicationContext)
    private val sessionEngine = TherapySessionEngine()
    private val liveClient = GeminiLiveClient()
    private val modelCatalog = GeminiModelCatalog()
    private val liveAudioEngine = LiveAudioEngine(application.applicationContext)

    private val _uiState = MutableStateFlow(TherapyUiState())
    val uiState: StateFlow<TherapyUiState> = _uiState.asStateFlow()

    private var streamJob: Job? = null
    private var catalogJob: Job? = null
    private var liveSession: GeminiLiveSession? = null

    @Volatile
    private var userInitiatedLiveStop: Boolean = false

    @Volatile
    private var triedFallbackLiveModel: Boolean = false

    @Volatile
    private var activeLiveUserMsgId: String? = null

    @Volatile
    private var activeLiveTherapistMsgId: String? = null

    init {
        val initialConfig = configRepository.loadConfig()
        val initialKey = configRepository.loadApiKey()
        val cachedCatalog = configRepository.loadDiscoveredCatalog()
        _uiState.update {
            it.copy(
                config = initialConfig,
                activeLiveModel = initialConfig.liveModel,
                apiKey = initialKey,
                discoveredCatalog = cachedCatalog,
                modelCatalogMessage = cachedCatalog?.let { cat ->
                    "Auto-detected ${cat.textModels.size} text & ${cat.liveModels.size} live models"
                }
            )
        }
        if (initialKey.isNotBlank()) {
            refreshProviderModels(apiKeyOverride = initialKey, silentOnError = true)
            startNewSession()
        }
    }

    fun onInputChanged(newText: String) {
        _uiState.update { it.copy(inputText = newText) }
    }

    fun setShowSettings(show: Boolean) {
        _uiState.update { it.copy(showSettingsSheet = show) }
    }

    fun setShowDisclaimer(show: Boolean) {
        _uiState.update { it.copy(showDisclaimerDialog = show) }
    }

    fun dismissError() {
        _uiState.update { it.copy(errorBanner = null) }
    }

    fun showPermissionError() {
        _uiState.update {
            it.copy(errorBanner = "Microphone permission is required for Gemini Live Voice mode.")
        }
    }

    fun toggleTherapyModeQuick() {
        val current = _uiState.value.config
        val nextMode = if (current.therapyMode == TherapyMode.DBT) {
            TherapyMode.CBT
        } else {
            TherapyMode.DBT
        }
        val updatedConfig = current.copy(therapyMode = nextMode)
        configRepository.saveConfig(updatedConfig)

        val wasLive = _uiState.value.isLiveActive
        val hasUserMessages = _uiState.value.messages.any { it.kind == MessageKind.USER }
        _uiState.update { state ->
            val notice = ChatMessage(
                kind = MessageKind.SYSTEM_NOTICE,
                text = "Switched prompt mode to ${nextMode.label} (${nextMode.fullTitle})."
            )
            state.copy(
                config = updatedConfig,
                messages = if (hasUserMessages || wasLive) state.messages + notice else state.messages
            )
        }

        if (wasLive) {
            // Gemini Live sets systemInstruction at WebSocket setup; reconnect cleanly with new modality
            stopLiveVoiceSession(addNotice = false)
            startLiveVoiceSession()
        } else if (!hasUserMessages && _uiState.value.hasApiKey) {
            startNewSession()
        }
    }

    fun saveSettings(
        newApiKey: String,
        newConfig: AppConfig
    ) {
        val trimmedKey = newApiKey.trim()
        val previousState = _uiState.value
        val modeChanged = previousState.config.therapyMode != newConfig.therapyMode
        val liveSettingsChanged = previousState.config.liveModel != newConfig.liveModel ||
            previousState.config.liveVoice != newConfig.liveVoice ||
            modeChanged
        val keyJustAdded = !previousState.hasApiKey && trimmedKey.isNotEmpty()
        val keyChanged = previousState.apiKey != trimmedKey && trimmedKey.isNotEmpty()

        configRepository.saveApiKey(trimmedKey)
        configRepository.saveConfig(newConfig)

        _uiState.update { state ->
            val updatedMessages = if (modeChanged && state.messages.isNotEmpty()) {
                state.messages + ChatMessage(
                    kind = MessageKind.SYSTEM_NOTICE,
                    text = "Switched prompt mode to ${newConfig.therapyMode.label} (${newConfig.therapyMode.fullTitle})."
                )
            } else {
                state.messages
            }
            state.copy(
                apiKey = trimmedKey,
                config = newConfig,
                activeLiveModel = newConfig.liveModel,
                messages = updatedMessages,
                showSettingsSheet = false,
                errorBanner = null
            )
        }

        if (keyJustAdded || keyChanged) {
            refreshProviderModels(apiKeyOverride = trimmedKey, silentOnError = true)
        }

        if (previousState.isLiveActive && (liveSettingsChanged || keyChanged)) {
            stopLiveVoiceSession(addNotice = false)
            startLiveVoiceSession()
        } else if (keyJustAdded || (keyChanged && _uiState.value.messages.isEmpty())) {
            startNewSession()
        }
    }

    fun refreshProviderModels(
        apiKeyOverride: String? = null,
        silentOnError: Boolean = false
    ) {
        val keyToUse = (apiKeyOverride ?: _uiState.value.apiKey).trim()
        if (keyToUse.isEmpty()) {
            if (!silentOnError) {
                _uiState.update {
                    it.copy(modelCatalogMessage = "Paste your Gemini API key above first to detect models.")
                }
            }
            return
        }

        catalogJob?.cancel()
        _uiState.update {
            it.copy(
                isLoadingModels = true,
                modelCatalogMessage = "Detecting available models from Gemini API..."
            )
        }

        catalogJob = viewModelScope.launch {
            try {
                val catalog = modelCatalog.fetchModels(keyToUse)
                configRepository.saveDiscoveredCatalog(catalog)

                val currentCfg = _uiState.value.config
                val discoveredTextIds = catalog.textModels.map { it.id }.toSet()
                val discoveredLiveIds = catalog.liveModels.map { it.id }.toSet()

                val resolvedTextModel = if (discoveredTextIds.isNotEmpty() && currentCfg.model !in discoveredTextIds) {
                    catalog.textModels.first().id
                } else {
                    currentCfg.model
                }
                val resolvedLiveModel = if (discoveredLiveIds.isNotEmpty() && currentCfg.liveModel !in discoveredLiveIds) {
                    catalog.liveModels.first().id
                } else {
                    currentCfg.liveModel
                }

                val updatedCfg = if (resolvedTextModel != currentCfg.model || resolvedLiveModel != currentCfg.liveModel) {
                    currentCfg.copy(model = resolvedTextModel, liveModel = resolvedLiveModel).also {
                        configRepository.saveConfig(it)
                    }
                } else {
                    currentCfg
                }

                _uiState.update { state ->
                    state.copy(
                        config = updatedCfg,
                        activeLiveModel = if (state.isLiveActive) state.activeLiveModel else updatedCfg.liveModel,
                        discoveredCatalog = catalog,
                        isLoadingModels = false,
                        modelCatalogMessage = "Auto-detected ${catalog.textModels.size} text & ${catalog.liveModels.size} live models"
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                _uiState.update { state ->
                    state.copy(
                        isLoadingModels = false,
                        modelCatalogMessage = if (silentOnError) {
                            state.discoveredCatalog?.let { cat ->
                                "Cached: ${cat.textModels.size} text & ${cat.liveModels.size} live models"
                            }
                        } else {
                            e.message ?: "Could not fetch model list from provider."
                        }
                    )
                }
            }
        }
    }

    fun resetConfigDefaults(): AppConfig {
        val defaults = configRepository.resetConfigToDefaults()
        _uiState.update {
            it.copy(
                config = defaults,
                activeLiveModel = defaults.liveModel
            )
        }
        return defaults
    }

    fun startLiveVoiceSession(overrideLiveModel: String? = null) {
        val state = _uiState.value
        if (!state.hasApiKey) {
            _uiState.update {
                it.copy(
                    showSettingsSheet = true,
                    errorBanner = "Enter your Gemini API key in Settings first."
                )
            }
            return
        }

        // Cancel any in-flight text stream and reset prior live resources
        streamJob?.cancel()
        if (overrideLiveModel == null) {
            triedFallbackLiveModel = false
        }
        teardownLiveResources()

        val targetLiveModel = overrideLiveModel ?: state.config.liveModel
        userInitiatedLiveStop = false
        activeLiveUserMsgId = null
        activeLiveTherapistMsgId = null

        _uiState.update {
            it.copy(
                isStreaming = false,
                sessionEnded = false,
                errorBanner = null,
                liveStatus = LiveVoiceStatus.CONNECTING,
                activeLiveModel = targetLiveModel,
                liveAudioLevel = 0f,
                messages = if (overrideLiveModel == null) {
                    it.messages + ChatMessage(
                        kind = MessageKind.SYSTEM_NOTICE,
                        text = "Connecting Gemini Live Voice (${state.config.therapyMode.label} · $targetLiveModel)..."
                    )
                } else {
                    it.messages
                }
            )
        }

        try {
            val session = liveClient.connect(
                apiKey = state.apiKey,
                liveModel = targetLiveModel,
                liveVoice = state.config.liveVoice,
                temperature = state.config.temperature,
                systemInstruction = TherapyPrompts.systemInstructionWithAntiDrift(state.config.therapyMode),
                onEvent = { event -> handleLiveServerEvent(event, targetLiveModel) }
            )
            liveSession = session
        } catch (e: Exception) {
            teardownLiveResources()
            _uiState.update {
                it.copy(
                    liveStatus = LiveVoiceStatus.OFF,
                    liveAudioLevel = 0f,
                    errorBanner = e.message ?: "Failed to start Gemini Live Voice."
                )
            }
        }
    }

    private fun handleLiveServerEvent(event: LiveServerEvent, connectedModel: String) {
        viewModelScope.launch {
            if (userInitiatedLiveStop && event !is LiveServerEvent.Disconnected) return@launch

            when (event) {
                is LiveServerEvent.SetupComplete -> {
                    liveAudioEngine.setMuted(false)
                    liveAudioEngine.start(
                        onMicChunkPcm16k = { pcm16k ->
                            liveSession?.sendRealtimeAudioPcm16k(pcm16k)
                        },
                        onAudioLevel = { level ->
                            _uiState.update { state ->
                                if (state.isLiveActive) state.copy(liveAudioLevel = level) else state
                            }
                        },
                        onPlaybackActiveChanged = { playing ->
                            _uiState.update { state ->
                                if (!state.isLiveActive) {
                                    state
                                } else if (playing) {
                                    state.copy(liveStatus = LiveVoiceStatus.THERAPIST_SPEAKING)
                                } else if (state.liveStatus == LiveVoiceStatus.THERAPIST_SPEAKING) {
                                    state.copy(liveStatus = LiveVoiceStatus.LISTENING)
                                } else {
                                    state
                                }
                            }
                        },
                        onRouteChanged = { route ->
                            _uiState.update { state ->
                                state.copy(activeAudioRoute = route)
                            }
                        },
                        onReady = {
                            _uiState.update { state ->
                                if (state.isLiveActive && state.liveStatus == LiveVoiceStatus.CONNECTING) {
                                    state.copy(liveStatus = LiveVoiceStatus.LISTENING, errorBanner = null)
                                } else {
                                    state
                                }
                            }
                            // Send greeting prompt once Bluetooth/audio link is active so opening words aren't clipped
                            liveSession?.sendRealtimeText(TherapyPrompts.INITIAL_GREETING_PROMPT)
                        },
                        onError = { audioErr ->
                            viewModelScope.launch {
                                stopLiveVoiceSession(addNotice = false)
                                _uiState.update { it.copy(errorBanner = audioErr) }
                            }
                        }
                    )
                }

                is LiveServerEvent.AudioOutput -> {
                    liveAudioEngine.enqueueOutputPcm24k(event.pcm24kBytes)
                }

                is LiveServerEvent.Interrupted -> {
                    liveAudioEngine.flushPlayback()
                    finalizeActiveLiveTherapistBubble(interrupted = true)
                    _uiState.update { state ->
                        if (state.isLiveActive && state.liveStatus != LiveVoiceStatus.MUTED) {
                            state.copy(liveStatus = LiveVoiceStatus.LISTENING, liveAudioLevel = 0f)
                        } else {
                            state
                        }
                    }
                }

                is LiveServerEvent.InputTranscript -> {
                    appendOrUpdateLiveUserTranscript(event.text, event.isInterim)
                }

                is LiveServerEvent.OutputTranscript -> {
                    // Once model starts answering, lock the previous user speech bubble
                    activeLiveUserMsgId?.let { uid ->
                        markMessageStreamingDone(uid)
                        activeLiveUserMsgId = null
                    }
                    appendLiveTherapistTranscript(event.text)
                }

                is LiveServerEvent.TurnComplete -> {
                    activeLiveUserMsgId?.let { uid ->
                        markMessageStreamingDone(uid)
                        activeLiveUserMsgId = null
                    }
                    finalizeActiveLiveTherapistBubble(interrupted = false)
                }

                is LiveServerEvent.GoAway -> {
                    _uiState.update { state ->
                        state.copy(
                            messages = state.messages + ChatMessage(
                                kind = MessageKind.SYSTEM_NOTICE,
                                text = "Live session time limit approaching; reconnect anytime to continue."
                            )
                        )
                    }
                }

                is LiveServerEvent.Disconnected -> {
                    if (userInitiatedLiveStop) return@launch

                    // Automatic fallback from gemini-live-1 to gemini-4-live if setup failed (e.g. Free-tier AI Studio key)
                    if (!event.wasSetupComplete &&
                        !triedFallbackLiveModel &&
                        connectedModel == AppConfig.DEFAULT_LIVE_MODEL &&
                        _uiState.value.config.liveModel == AppConfig.DEFAULT_LIVE_MODEL
                    ) {
                        triedFallbackLiveModel = true
                        _uiState.update { state ->
                            state.copy(
                                messages = state.messages + ChatMessage(
                                    kind = MessageKind.SYSTEM_NOTICE,
                                    text = "'${AppConfig.DEFAULT_LIVE_MODEL}' unavailable for this key; switching to '${AppConfig.FALLBACK_LIVE_MODEL}'..."
                                )
                            )
                        }
                        startLiveVoiceSession(overrideLiveModel = AppConfig.FALLBACK_LIVE_MODEL)
                        return@launch
                    }

                    teardownLiveResources()
                    finalizeActiveLiveTherapistBubble(interrupted = false)
                    activeLiveUserMsgId = null

                    _uiState.update { state ->
                        state.copy(
                            liveStatus = LiveVoiceStatus.OFF,
                            liveAudioLevel = 0f,
                            errorBanner = event.errorMessage
                        )
                    }
                }
            }
        }
    }

    private fun appendOrUpdateLiveUserTranscript(chunk: String, isInterim: Boolean) {
        val cleanChunk = chunk.trim('\r', '\n')
        if (cleanChunk.isBlank()) return

        val existingId = activeLiveUserMsgId
        val updatedFullText: String

        if (existingId == null) {
            val newId = UUID.randomUUID().toString()
            activeLiveUserMsgId = newId
            updatedFullText = cleanChunk.trim()
            _uiState.update { state ->
                state.copy(
                    messages = state.messages + ChatMessage(
                        id = newId,
                        kind = MessageKind.USER,
                        text = updatedFullText,
                        isStreaming = true
                    )
                )
            }
        } else {
            val currentMsg = _uiState.value.messages.firstOrNull { it.id == existingId }
            updatedFullText = if (isInterim) {
                cleanChunk.trim()
            } else {
                joinTranscriptPieces(currentMsg?.text.orEmpty(), cleanChunk)
            }
            updateMessageText(existingId, updatedFullText, isStreaming = true)
        }

        // Enforce local Crisis Detection on spoken user input immediately
        val crisis = CrisisDetector.checkCrisis(updatedFullText)
        if (crisis != null) {
            activeLiveUserMsgId?.let { markMessageStreamingDone(it) }
            activeLiveUserMsgId = null
            stopLiveVoiceSession(addNotice = false)
            _uiState.update { state ->
                state.copy(
                    messages = state.messages + ChatMessage(
                        kind = MessageKind.CRISIS,
                        text = crisis
                    )
                )
            }
            return
        }

        if (!isInterim && TherapyPrompts.isExitCommand(updatedFullText)) {
            activeLiveUserMsgId?.let { markMessageStreamingDone(it) }
            activeLiveUserMsgId = null
            stopLiveVoiceSession(addNotice = true)
        }
    }

    private fun appendLiveTherapistTranscript(chunk: String) {
        if (chunk.isEmpty()) return
        val existingId = activeLiveTherapistMsgId
        if (existingId == null) {
            val newId = UUID.randomUUID().toString()
            activeLiveTherapistMsgId = newId
            _uiState.update { state ->
                state.copy(
                    messages = state.messages + ChatMessage(
                        id = newId,
                        kind = MessageKind.THERAPIST,
                        text = chunk.trimStart(),
                        isStreaming = true
                    )
                )
            }
        } else {
            val currentMsg = _uiState.value.messages.firstOrNull { it.id == existingId }
            val merged = joinTranscriptPieces(currentMsg?.text.orEmpty(), chunk)
            updateMessageText(existingId, merged, isStreaming = true)
        }
    }

    private fun finalizeActiveLiveTherapistBubble(interrupted: Boolean) {
        val id = activeLiveTherapistMsgId ?: return
        activeLiveTherapistMsgId = null
        val current = _uiState.value.messages.firstOrNull { it.id == id } ?: return
        val trimmed = current.text.trim()
        if (trimmed.isEmpty()) {
            removeMessage(id)
        } else {
            val finalTxt = if (interrupted && !trimmed.endsWith("—")) "$trimmed —" else trimmed
            updateMessageText(id, finalTxt, isStreaming = false)
        }
    }

    private fun joinTranscriptPieces(existing: String, incoming: String): String {
        if (existing.isEmpty()) return incoming.trimStart()
        val needsSpace = !existing.endsWith(" ") &&
            !incoming.startsWith(" ") &&
            incoming.firstOrNull()?.let { it.isLetterOrDigit() } == true &&
            existing.lastOrNull()?.let { it.isLetterOrDigit() || it in listOf('.', ',', '!', '?', ';', ':') } == true
        return if (needsSpace) "$existing $incoming" else "$existing$incoming"
    }

    fun toggleAudioRouteSpeaker() {
        if (!_uiState.value.isLiveActive) return
        liveAudioEngine.toggleSpeakerOverride()
    }

    fun toggleLiveMute() {
        val state = _uiState.value
        if (!state.isLiveActive || state.liveStatus == LiveVoiceStatus.CONNECTING) return
        val willMute = state.liveStatus != LiveVoiceStatus.MUTED
        liveAudioEngine.setMuted(willMute)
        if (willMute) {
            // Hybrid VAD: notify server immediately that mic stream paused
            liveSession?.sendAudioStreamEnd()
            _uiState.update { it.copy(liveStatus = LiveVoiceStatus.MUTED, liveAudioLevel = 0f) }
        } else {
            _uiState.update { it.copy(liveStatus = LiveVoiceStatus.LISTENING) }
        }
    }

    fun stopLiveVoiceSession(addNotice: Boolean = true) {
        userInitiatedLiveStop = true
        teardownLiveResources()
        finalizeActiveLiveTherapistBubble(interrupted = false)
        activeLiveUserMsgId?.let { markMessageStreamingDone(it) }
        activeLiveUserMsgId = null

        _uiState.update { state ->
            val updatedMessages = if (addNotice && state.isLiveActive) {
                state.messages + ChatMessage(
                    kind = MessageKind.SYSTEM_NOTICE,
                    text = "Live Voice ended. Switched back to Text Mode."
                )
            } else {
                state.messages
            }
            state.copy(
                liveStatus = LiveVoiceStatus.OFF,
                liveAudioLevel = 0f,
                messages = updatedMessages
            )
        }
    }

    private fun teardownLiveResources() {
        liveAudioEngine.stop()
        liveSession?.close()
        liveSession = null
    }

    fun startNewSession() {
        val wasLive = _uiState.value.isLiveActive
        if (wasLive) {
            stopLiveVoiceSession(addNotice = false)
        }
        streamJob?.cancel()
        sessionEngine.clearSession()

        val state = _uiState.value
        if (!state.hasApiKey) {
            _uiState.update {
                it.copy(
                    messages = emptyList(),
                    isStreaming = false,
                    sessionEnded = false,
                    errorBanner = null,
                    lastFailedUserInput = null
                )
            }
            return
        }

        if (wasLive) {
            _uiState.update { it.copy(messages = emptyList()) }
            startLiveVoiceSession()
            return
        }

        val greetingMsgId = UUID.randomUUID().toString()
        _uiState.update {
            it.copy(
                messages = listOf(
                    ChatMessage(
                        id = greetingMsgId,
                        kind = MessageKind.THERAPIST,
                        text = "",
                        isStreaming = true
                    )
                ),
                isStreaming = true,
                sessionEnded = false,
                errorBanner = null,
                lastFailedUserInput = null
            )
        }

        streamJob = viewModelScope.launch {
            try {
                val builder = StringBuilder()
                sessionEngine.initialGreetingStream(
                    apiKey = state.apiKey,
                    config = _uiState.value.config
                ).collect { chunk ->
                    builder.append(chunk)
                    updateMessageText(greetingMsgId, builder.toString(), isStreaming = true)
                }
                val finalGreeting = builder.toString().trim()
                if (finalGreeting.isEmpty()) {
                    removeMessage(greetingMsgId)
                } else {
                    updateMessageText(greetingMsgId, finalGreeting, isStreaming = false)
                }
                _uiState.update { it.copy(isStreaming = false) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                removeMessage(greetingMsgId)
                _uiState.update {
                    it.copy(
                        isStreaming = false,
                        errorBanner = e.message ?: "Failed to connect to Gemini API."
                    )
                }
            }
        }
    }

    fun sendUserMessage(overrideText: String? = null) {
        val state = _uiState.value
        if (state.isStreaming || state.sessionEnded) return

        val textToSend = (overrideText ?: state.inputText).trim()
        if (textToSend.isEmpty()) return

        if (!state.hasApiKey) {
            _uiState.update {
                it.copy(
                    showSettingsSheet = true,
                    errorBanner = "Enter your Gemini API key in Settings first."
                )
            }
            return
        }

        // If Live Voice is active, allow sending text directly into the live audio session too
        if (state.isLiveActive) {
            val crisis = CrisisDetector.checkCrisis(textToSend)
            _uiState.update {
                it.copy(
                    messages = it.messages + ChatMessage(kind = MessageKind.USER, text = textToSend),
                    inputText = ""
                )
            }
            if (crisis != null) {
                stopLiveVoiceSession(addNotice = false)
                _uiState.update {
                    it.copy(messages = it.messages + ChatMessage(kind = MessageKind.CRISIS, text = crisis))
                }
                return
            }
            if (TherapyPrompts.isExitCommand(textToSend)) {
                stopLiveVoiceSession(addNotice = true)
                return
            }
            liveAudioEngine.flushPlayback()
            liveSession?.sendRealtimeText(textToSend)
            return
        }

        val userMsg = ChatMessage(
            kind = MessageKind.USER,
            text = textToSend
        )

        _uiState.update {
            it.copy(
                messages = if (overrideText == null) it.messages + userMsg else it.messages,
                inputText = if (overrideText == null) "" else it.inputText,
                errorBanner = null,
                lastFailedUserInput = null
            )
        }

        when (
            val outcome = sessionEngine.submitUserMessage(
                userInput = textToSend,
                apiKey = state.apiKey,
                config = state.config
            )
        ) {
            is TherapySessionEngine.ChatStreamOutcome.ExitSession -> {
                _uiState.update {
                    it.copy(
                        sessionEnded = true,
                        messages = it.messages + ChatMessage(
                            kind = MessageKind.SYSTEM_NOTICE,
                            text = "Session ended. Bye! Tap 'New Session' whenever you're ready for more unsolicited wisdom."
                        )
                    )
                }
            }

            is TherapySessionEngine.ChatStreamOutcome.Crisis -> {
                _uiState.update {
                    it.copy(
                        messages = it.messages + ChatMessage(
                            kind = MessageKind.CRISIS,
                            text = outcome.resourceMessage
                        )
                    )
                }
            }

            is TherapySessionEngine.ChatStreamOutcome.AiStream -> {
                val replyId = UUID.randomUUID().toString()
                _uiState.update {
                    it.copy(
                        isStreaming = true,
                        messages = it.messages + ChatMessage(
                            id = replyId,
                            kind = MessageKind.THERAPIST,
                            text = "",
                            isStreaming = true
                        )
                    )
                }

                streamJob = viewModelScope.launch {
                    try {
                        val builder = StringBuilder()
                        outcome.stream.collect { chunk ->
                            builder.append(chunk)
                            updateMessageText(replyId, builder.toString(), isStreaming = true)
                        }
                        val finalReply = builder.toString().trim()
                        if (finalReply.isEmpty()) {
                            removeMessage(replyId)
                        } else {
                            updateMessageText(replyId, finalReply, isStreaming = false)
                        }
                        _uiState.update { it.copy(isStreaming = false) }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        removeMessage(replyId)
                        _uiState.update {
                            it.copy(
                                isStreaming = false,
                                errorBanner = e.message ?: "Request failed.",
                                lastFailedUserInput = textToSend
                            )
                        }
                    }
                }
            }
        }
    }

    fun retryLastFailed() {
        val failedInput = _uiState.value.lastFailedUserInput
        if (failedInput != null) {
            sendUserMessage(overrideText = failedInput)
        } else if (_uiState.value.messages.isEmpty()) {
            startNewSession()
        }
    }

    private fun markMessageStreamingDone(id: String) {
        _uiState.update { state ->
            state.copy(
                messages = state.messages.map { msg ->
                    if (msg.id == id) msg.copy(isStreaming = false) else msg
                }
            )
        }
    }

    private fun updateMessageText(id: String, newText: String, isStreaming: Boolean) {
        _uiState.update { state ->
            state.copy(
                messages = state.messages.map { msg ->
                    if (msg.id == id) msg.copy(text = newText, isStreaming = isStreaming) else msg
                }
            )
        }
    }

    private fun removeMessage(id: String) {
        _uiState.update { state ->
            state.copy(messages = state.messages.filterNot { it.id == id })
        }
    }

    override fun onCleared() {
        teardownLiveResources()
        super.onCleared()
    }
}
