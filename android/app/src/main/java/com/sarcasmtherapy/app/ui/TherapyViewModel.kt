package com.sarcasmtherapy.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sarcasmtherapy.app.data.AppConfig
import com.sarcasmtherapy.app.data.ConfigRepository
import com.sarcasmtherapy.app.domain.TherapyMode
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
    val showDisclaimerDialog: Boolean = false
) {
    val hasApiKey: Boolean get() = apiKey.isNotBlank()
}

class TherapyViewModel(application: Application) : AndroidViewModel(application) {

    private val configRepository = ConfigRepository(application.applicationContext)
    private val sessionEngine = TherapySessionEngine()

    private val _uiState = MutableStateFlow(TherapyUiState())
    val uiState: StateFlow<TherapyUiState> = _uiState.asStateFlow()

    private var streamJob: Job? = null

    init {
        val initialConfig = configRepository.loadConfig()
        val initialKey = configRepository.loadApiKey()
        _uiState.update {
            it.copy(
                config = initialConfig,
                apiKey = initialKey
            )
        }
        if (initialKey.isNotBlank()) {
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

    fun toggleTherapyModeQuick() {
        val current = _uiState.value.config
        val nextMode = if (current.therapyMode == TherapyMode.DBT) {
            TherapyMode.CBT
        } else {
            TherapyMode.DBT
        }
        val updatedConfig = current.copy(therapyMode = nextMode)
        configRepository.saveConfig(updatedConfig)

        val hasUserMessages = _uiState.value.messages.any { it.kind == MessageKind.USER }
        _uiState.update { state ->
            val notice = ChatMessage(
                kind = MessageKind.SYSTEM_NOTICE,
                text = "Switched prompt mode to ${nextMode.label} (${nextMode.fullTitle})."
            )
            state.copy(
                config = updatedConfig,
                messages = if (hasUserMessages) state.messages + notice else state.messages
            )
        }

        if (!hasUserMessages && _uiState.value.hasApiKey) {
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
                messages = updatedMessages,
                showSettingsSheet = false,
                errorBanner = null
            )
        }

        if (keyJustAdded || (keyChanged && _uiState.value.messages.isEmpty())) {
            startNewSession()
        }
    }

    fun resetConfigDefaults(): AppConfig {
        val defaults = configRepository.resetConfigToDefaults()
        _uiState.update { it.copy(config = defaults) }
        return defaults
    }

    fun startNewSession() {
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
}
