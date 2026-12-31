package com.sarcasmtherapy.app.data

import com.sarcasmtherapy.app.domain.TherapyMode
import org.json.JSONObject

data class AppConfig(
    val therapyMode: TherapyMode = TherapyMode.DBT,
    val model: String = DEFAULT_MODEL,
    val liveModel: String = DEFAULT_LIVE_MODEL,
    val liveVoice: String = DEFAULT_LIVE_VOICE,
    val temperature: Float = DEFAULT_TEMPERATURE,
    val topP: Float = DEFAULT_TOP_P
) {
    companion object {
        const val DEFAULT_MODEL = "gemini-2.5-flash"
        const val DEFAULT_LIVE_MODEL = "gemini-live-1"
        const val FALLBACK_LIVE_MODEL = "gemini-4-live"
        const val DEFAULT_LIVE_VOICE = "Default"
        const val DEFAULT_TEMPERATURE = 1.35f
        const val DEFAULT_TOP_P = 0.95f

        val SUGGESTED_MODELS = listOf(
            "gemini-helium",
            "gemini-4-hydrogen",
            "gemini-2.5-flash",
            "gemini-3.5-flash-lite",
            "gemini-2.5-pro"
        )

        val SUGGESTED_LIVE_MODELS = listOf(
            "gemini-live-1",
            "gemini-4-live",
            "gemini-3.8-live",
            "gemini-2.5-flash-native-audio-preview-12-2025"
        )

        val SUGGESTED_LIVE_VOICES = listOf(
            "Default",
            "Puck",
            "Charon",
            "Kore",
            "Fenrir",
            "Aoede"
        )

        fun fromJson(jsonString: String): AppConfig {
            return try {
                val obj = JSONObject(jsonString)
                val mode = TherapyMode.fromId(obj.optString("therapy_mode", TherapyMode.DBT.id))
                val rawModel = obj.optString("model", DEFAULT_MODEL).trim()
                val model = if (rawModel.isEmpty() || rawModel.startsWith("qwen")) {
                    DEFAULT_MODEL
                } else {
                    rawModel
                }
                val liveModel = obj.optString("live_model", DEFAULT_LIVE_MODEL).trim()
                    .ifEmpty { DEFAULT_LIVE_MODEL }
                val liveVoice = obj.optString("live_voice", DEFAULT_LIVE_VOICE).trim()
                    .ifEmpty { DEFAULT_LIVE_VOICE }
                val temp = obj.optDouble("temperature", DEFAULT_TEMPERATURE.toDouble())
                    .toFloat()
                    .coerceIn(0.0f, 2.0f)
                val topP = obj.optDouble("top_p", DEFAULT_TOP_P.toDouble())
                    .toFloat()
                    .coerceIn(0.0f, 1.0f)
                AppConfig(
                    therapyMode = mode,
                    model = model,
                    liveModel = liveModel,
                    liveVoice = liveVoice,
                    temperature = temp,
                    topP = topP
                )
            } catch (_: Exception) {
                AppConfig()
            }
        }
    }
}
