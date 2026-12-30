package com.sarcasmtherapy.app.data

import com.sarcasmtherapy.app.domain.TherapyMode
import org.json.JSONObject

data class AppConfig(
    val therapyMode: TherapyMode = TherapyMode.DBT,
    val model: String = DEFAULT_MODEL,
    val temperature: Float = DEFAULT_TEMPERATURE,
    val topP: Float = DEFAULT_TOP_P
) {
    companion object {
        const val DEFAULT_MODEL = "gemini-2.5-flash"
        const val DEFAULT_TEMPERATURE = 1.35f
        const val DEFAULT_TOP_P = 0.95f

        val SUGGESTED_MODELS = listOf(
            "gemini-2.5-flash",
            "gemini-2.5-flash-lite",
            "gemini-2.5-pro"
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
                val temp = obj.optDouble("temperature", DEFAULT_TEMPERATURE.toDouble())
                    .toFloat()
                    .coerceIn(0.0f, 2.0f)
                val topP = obj.optDouble("top_p", DEFAULT_TOP_P.toDouble())
                    .toFloat()
                    .coerceIn(0.0f, 1.0f)
                AppConfig(
                    therapyMode = mode,
                    model = model,
                    temperature = temp,
                    topP = topP
                )
            } catch (_: Exception) {
                AppConfig()
            }
        }
    }
}
