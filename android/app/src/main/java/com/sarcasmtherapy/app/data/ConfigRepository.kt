package com.sarcasmtherapy.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.sarcasmtherapy.app.BuildConfig
import com.sarcasmtherapy.app.domain.TherapyMode

class ConfigRepository(private val context: Context) {

    private val assetDefaultConfig: AppConfig by lazy {
        try {
            val json = context.assets.open("config.json").bufferedReader().use { it.readText() }
            AppConfig.fromJson(json)
        } catch (_: Exception) {
            AppConfig()
        }
    }

    private val configPrefs: SharedPreferences by lazy {
        context.getSharedPreferences(PREFS_CONFIG, Context.MODE_PRIVATE)
    }

    private val secretPrefs: SharedPreferences by lazy {
        try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                PREFS_SECRETS,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            context.getSharedPreferences(PREFS_SECRETS_FALLBACK, Context.MODE_PRIVATE)
        }
    }

    fun loadConfig(): AppConfig {
        val def = assetDefaultConfig
        val modeStr = configPrefs.getString(KEY_THERAPY_MODE, def.therapyMode.id)
        val model = configPrefs.getString(KEY_MODEL, def.model)?.trim().orEmpty()
            .ifEmpty { def.model }
        val liveModel = configPrefs.getString(KEY_LIVE_MODEL, def.liveModel)?.trim().orEmpty()
            .ifEmpty { def.liveModel }
        val liveVoice = configPrefs.getString(KEY_LIVE_VOICE, def.liveVoice)?.trim().orEmpty()
            .ifEmpty { def.liveVoice }
        val temperature = configPrefs.getFloat(KEY_TEMPERATURE, def.temperature)
            .coerceIn(0.0f, 2.0f)
        val topP = configPrefs.getFloat(KEY_TOP_P, def.topP)
            .coerceIn(0.0f, 1.0f)

        return AppConfig(
            therapyMode = TherapyMode.fromId(modeStr),
            model = model,
            liveModel = liveModel,
            liveVoice = liveVoice,
            temperature = temperature,
            topP = topP
        )
    }

    fun saveConfig(config: AppConfig) {
        configPrefs.edit()
            .putString(KEY_THERAPY_MODE, config.therapyMode.id)
            .putString(KEY_MODEL, config.model.trim().ifEmpty { AppConfig.DEFAULT_MODEL })
            .putString(KEY_LIVE_MODEL, config.liveModel.trim().ifEmpty { AppConfig.DEFAULT_LIVE_MODEL })
            .putString(KEY_LIVE_VOICE, config.liveVoice.trim().ifEmpty { AppConfig.DEFAULT_LIVE_VOICE })
            .putFloat(KEY_TEMPERATURE, config.temperature.coerceIn(0.0f, 2.0f))
            .putFloat(KEY_TOP_P, config.topP.coerceIn(0.0f, 1.0f))
            .apply()
    }

    fun resetConfigToDefaults(): AppConfig {
        configPrefs.edit()
            .remove(KEY_THERAPY_MODE)
            .remove(KEY_MODEL)
            .remove(KEY_LIVE_MODEL)
            .remove(KEY_LIVE_VOICE)
            .remove(KEY_TEMPERATURE)
            .remove(KEY_TOP_P)
            .apply()
        return assetDefaultConfig
    }

    fun loadDiscoveredCatalog(): DiscoveredModelCatalog? {
        val raw = configPrefs.getString(KEY_DISCOVERED_CATALOG, null)
        return DiscoveredModelCatalog.fromJsonString(raw)
    }

    fun saveDiscoveredCatalog(catalog: DiscoveredModelCatalog) {
        configPrefs.edit()
            .putString(KEY_DISCOVERED_CATALOG, catalog.toJsonString())
            .apply()
    }

    fun loadApiKey(): String {
        val stored = secretPrefs.getString(KEY_GEMINI_API_KEY, null)?.trim().orEmpty()
        if (stored.isNotEmpty()) return stored
        return BuildConfig.DEFAULT_GEMINI_API_KEY.trim()
    }

    fun saveApiKey(apiKey: String) {
        secretPrefs.edit()
            .putString(KEY_GEMINI_API_KEY, apiKey.trim())
            .apply()
    }

    companion object {
        private const val PREFS_CONFIG = "sarcasm_therapy_config"
        private const val PREFS_SECRETS = "sarcasm_therapy_secrets"
        private const val PREFS_SECRETS_FALLBACK = "sarcasm_therapy_secrets_fallback"

        private const val KEY_THERAPY_MODE = "therapy_mode"
        private const val KEY_MODEL = "model"
        private const val KEY_LIVE_MODEL = "live_model"
        private const val KEY_LIVE_VOICE = "live_voice"
        private const val KEY_TEMPERATURE = "temperature"
        private const val KEY_TOP_P = "top_p"
        private const val KEY_DISCOVERED_CATALOG = "discovered_model_catalog_v1"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
    }
}
