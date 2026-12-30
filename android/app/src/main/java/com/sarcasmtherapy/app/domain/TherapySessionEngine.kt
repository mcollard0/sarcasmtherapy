package com.sarcasmtherapy.app.domain

import com.sarcasmtherapy.app.data.AppConfig
import com.sarcasmtherapy.app.data.ConversationTurn
import com.sarcasmtherapy.app.data.GeminiApiClient
import com.sarcasmtherapy.app.data.TurnRole
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach

class TherapySessionEngine(
    private val apiClient: GeminiApiClient = GeminiApiClient()
) {
    private val history = mutableListOf<ConversationTurn>()

    fun clearSession() {
        history.clear()
    }

    fun historySnapshot(): List<ConversationTurn> = history.toList()

    fun initialGreetingStream(
        apiKey: String,
        config: AppConfig
    ): Flow<String> {
        history.clear()
        val fullResponse = StringBuilder()
        val greetingTurns = listOf(
            ConversationTurn(
                role = TurnRole.USER,
                text = TherapyPrompts.INITIAL_GREETING_PROMPT
            )
        )
        return apiClient.streamGenerateContent(
            apiKey = apiKey,
            config = config,
            systemInstruction = TherapyPrompts.forMode(config.therapyMode),
            turns = greetingTurns
        ).onEach { chunk ->
            fullResponse.append(chunk)
        }.onCompletion { cause ->
            if (cause == null && fullResponse.isNotBlank()) {
                history.add(ConversationTurn(role = TurnRole.MODEL, text = fullResponse.toString()))
            }
        }
    }

    sealed interface ChatStreamOutcome {
        data class Crisis(val resourceMessage: String) : ChatStreamOutcome
        data object ExitSession : ChatStreamOutcome
        data class AiStream(val stream: Flow<String>) : ChatStreamOutcome
    }

    fun submitUserMessage(
        userInput: String,
        apiKey: String,
        config: AppConfig
    ): ChatStreamOutcome {
        val trimmed = userInput.trim()
        if (TherapyPrompts.isExitCommand(trimmed)) {
            return ChatStreamOutcome.ExitSession
        }

        val crisis = CrisisDetector.checkCrisis(trimmed)
        if (crisis != null) {
            return ChatStreamOutcome.Crisis(crisis)
        }

        val userTurn = ConversationTurn(role = TurnRole.USER, text = trimmed)
        history.add(userTurn)

        // Match src/llm.py sliding window: retain latest 6 messages plus system instruction + anti-drift reminder
        val activeWindow = history.takeLast(MAX_WINDOW_MESSAGES)
        val fullResponse = StringBuilder()

        val stream = flow {
            apiClient.streamGenerateContent(
                apiKey = apiKey,
                config = config,
                systemInstruction = TherapyPrompts.systemInstructionWithAntiDrift(config.therapyMode),
                turns = activeWindow
            ).collect { chunk ->
                fullResponse.append(chunk)
                emit(chunk)
            }
        }.onCompletion { cause ->
            if (cause == null && fullResponse.isNotBlank()) {
                history.add(ConversationTurn(role = TurnRole.MODEL, text = fullResponse.toString()))
            } else if (cause != null) {
                // Roll back the failed user turn so retries don't duplicate history
                if (history.lastOrNull() === userTurn || history.lastOrNull() == userTurn) {
                    history.removeAt(history.lastIndex)
                }
            }
        }

        return ChatStreamOutcome.AiStream(stream)
    }

    companion object {
        const val MAX_WINDOW_MESSAGES = 6
    }
}
