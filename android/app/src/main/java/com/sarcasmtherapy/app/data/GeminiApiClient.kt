package com.sarcasmtherapy.app.data

import com.sarcasmtherapy.app.domain.TherapyPrompts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

enum class TurnRole(val geminiRole: String) {
    USER("user"),
    MODEL("model")
}

data class ConversationTurn(
    val role: TurnRole,
    val text: String
)

class GeminiApiException(
    message: String,
    val statusCode: Int? = null
) : IOException(message)

class GeminiApiClient(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val baseUrl: String = DEFAULT_BASE_URL
) {

    fun streamGenerateContent(
        apiKey: String,
        config: AppConfig,
        systemInstruction: String,
        turns: List<ConversationTurn>
    ): Flow<String> = flow {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            throw GeminiApiException("Gemini API key is missing. Tap Settings to enter your API key.")
        }

        val normalizedModel = config.model.trim()
            .removePrefix("models/")
            .ifEmpty { AppConfig.DEFAULT_MODEL }

        val url = "${baseUrl.trimEnd('/')}/v1beta/models/$normalizedModel:streamGenerateContent?alt=sse"
        val payloadJson = buildRequestPayload(
            systemInstruction = systemInstruction,
            turns = turns,
            temperature = config.temperature,
            topP = config.topP
        )

        val request = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", trimmedKey)
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "text/event-stream")
            .post(payloadJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val errorBody = response.body?.string().orEmpty()
                throw GeminiApiException(
                    message = parseErrorMessage(response.code, errorBody),
                    statusCode = response.code
                )
            }

            val body = response.body
                ?: throw GeminiApiException("Empty response from Gemini API.")

            var emittedAnyText = false
            var blockReason: String? = null

            body.charStream().buffered().use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    currentCoroutineContext().ensureActive()
                    val current = line?.trim().orEmpty()
                    if (!current.startsWith("data:")) continue
                    val jsonChunk = current.removePrefix("data:").trim()
                    if (jsonChunk.isEmpty() || jsonChunk == "[DONE]") continue

                    val parsed = parseSseChunk(jsonChunk)
                    if (parsed.blockReason != null) {
                        blockReason = parsed.blockReason
                    }
                    if (parsed.text.isNotEmpty()) {
                        emittedAnyText = true
                        emit(parsed.text)
                    }
                }
            }

            if (!emittedAnyText && blockReason != null) {
                throw GeminiApiException("Response blocked by safety filter ($blockReason). Try rephrasing.")
            }
        }
    }.flowOn(Dispatchers.IO)

    internal data class ParsedChunk(
        val text: String,
        val blockReason: String? = null
    )

    companion object {
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val SAFETY_CATEGORIES = listOf(
            "HARM_CATEGORY_HARASSMENT",
            "HARM_CATEGORY_HATE_SPEECH",
            "HARM_CATEGORY_SEXUALLY_EXPLICIT",
            "HARM_CATEGORY_DANGEROUS_CONTENT"
        )

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        internal fun normalizeTurns(turns: List<ConversationTurn>): List<ConversationTurn> {
            val nonBlank = turns.filter { it.text.isNotBlank() }
            if (nonBlank.isEmpty()) return emptyList()

            val seeded = if (nonBlank.first().role == TurnRole.MODEL) {
                listOf(
                    ConversationTurn(
                        role = TurnRole.USER,
                        text = TherapyPrompts.SYNTHETIC_SESSION_START_USER_TURN
                    )
                ) + nonBlank
            } else {
                nonBlank
            }

            val merged = mutableListOf<ConversationTurn>()
            for (turn in seeded) {
                val last = merged.lastOrNull()
                if (last != null && last.role == turn.role) {
                    merged[merged.lastIndex] = last.copy(text = "${last.text}\n${turn.text}")
                } else {
                    merged.add(turn)
                }
            }
            return merged
        }

        internal fun buildRequestPayload(
            systemInstruction: String,
            turns: List<ConversationTurn>,
            temperature: Float,
            topP: Float
        ): JSONObject {
            val normalizedTurns = normalizeTurns(turns)
            val contentsArray = JSONArray()
            for (turn in normalizedTurns) {
                val partsArray = JSONArray().put(JSONObject().put("text", turn.text))
                contentsArray.put(
                    JSONObject()
                        .put("role", turn.role.geminiRole)
                        .put("parts", partsArray)
                )
            }

            val systemObj = JSONObject().put(
                "parts",
                JSONArray().put(JSONObject().put("text", systemInstruction))
            )

            val generationConfig = JSONObject()
                .put("temperature", temperature.toDouble())
                .put("topP", topP.toDouble())
                .put("maxOutputTokens", 2048)

            val safetySettings = JSONArray()
            for (category in SAFETY_CATEGORIES) {
                safetySettings.put(
                    JSONObject()
                        .put("category", category)
                        .put("threshold", "BLOCK_ONLY_HIGH")
                )
            }

            return JSONObject()
                .put("system_instruction", systemObj)
                .put("contents", contentsArray)
                .put("generationConfig", generationConfig)
                .put("safetySettings", safetySettings)
        }

        internal fun parseSseChunk(jsonChunk: String): ParsedChunk {
            val root = JSONObject(jsonChunk)
            val promptFeedback = root.optJSONObject("promptFeedback")
            val blockReason = promptFeedback?.optString("blockReason")?.takeIf { it.isNotEmpty() }

            val candidates = root.optJSONArray("candidates") ?: return ParsedChunk("", blockReason)
            if (candidates.length() == 0) return ParsedChunk("", blockReason)

            val firstCandidate = candidates.optJSONObject(0) ?: return ParsedChunk("", blockReason)
            val finishReason = firstCandidate.optString("finishReason")
            val candidateBlock = if (finishReason == "SAFETY" || finishReason == "PROHIBITED_CONTENT") {
                finishReason
            } else {
                blockReason
            }

            val content = firstCandidate.optJSONObject("content") ?: return ParsedChunk("", candidateBlock)
            val parts = content.optJSONArray("parts") ?: return ParsedChunk("", candidateBlock)

            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                // Skip internal reasoning/thought tokens on Gemini 2.5 thinking models
                if (part.optBoolean("thought", false)) continue
                val text = part.optString("text", "")
                if (text.isNotEmpty()) {
                    sb.append(text)
                }
            }
            return ParsedChunk(sb.toString(), candidateBlock)
        }

        internal fun parseErrorMessage(code: Int, rawBody: String): String {
            val apiMsg = try {
                val trimmed = rawBody.trim()
                val obj = if (trimmed.startsWith("[")) {
                    JSONArray(trimmed).optJSONObject(0)
                } else {
                    JSONObject(trimmed)
                }
                obj?.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }

            return when {
                code == 400 && apiMsg?.contains("API key", ignoreCase = true) == true ->
                    "Invalid Gemini API key. Check your key in Settings."
                code == 401 || code == 403 ->
                    "Authentication failed ($code). Verify your Gemini API key in Settings.${apiMsg?.let { " ($it)" }.orEmpty()}"
                code == 404 ->
                    "Model not found (404). Check the Gemini model name in Settings.${apiMsg?.let { " ($it)" }.orEmpty()}"
                code == 429 ->
                    "Gemini API rate limit or quota reached (429). Wait a moment and try again."
                apiMsg != null ->
                    "Gemini API error ($code): $apiMsg"
                else ->
                    "Gemini API request failed with HTTP $code."
            }
        }
    }
}
