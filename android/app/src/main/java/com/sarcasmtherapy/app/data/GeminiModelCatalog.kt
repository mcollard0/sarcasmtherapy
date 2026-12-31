package com.sarcasmtherapy.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

data class ProviderModel(
    val id: String,
    val displayName: String
)

data class DiscoveredModelCatalog(
    val textModels: List<ProviderModel>,
    val liveModels: List<ProviderModel>,
    val fetchedAtEpochMs: Long = System.currentTimeMillis()
) {
    fun toJsonString(): String {
        val root = JSONObject()
        root.put("fetchedAtEpochMs", fetchedAtEpochMs)
        root.put("textModels", serializeList(textModels))
        root.put("liveModels", serializeList(liveModels))
        return root.toString()
    }

    companion object {
        private fun serializeList(list: List<ProviderModel>): JSONArray {
            val arr = JSONArray()
            for (m in list) {
                arr.put(
                    JSONObject()
                        .put("id", m.id)
                        .put("displayName", m.displayName)
                )
            }
            return arr
        }

        fun fromJsonString(raw: String?): DiscoveredModelCatalog? {
            if (raw.isNullOrBlank()) return null
            return try {
                val root = JSONObject(raw)
                val fetchedAt = root.optLong("fetchedAtEpochMs", 0L)
                val text = deserializeList(root.optJSONArray("textModels"))
                val live = deserializeList(root.optJSONArray("liveModels"))
                if (text.isEmpty() && live.isEmpty()) null
                else DiscoveredModelCatalog(text, live, fetchedAt)
            } catch (_: Exception) {
                null
            }
        }

        private fun deserializeList(arr: JSONArray?): List<ProviderModel> {
            if (arr == null) return emptyList()
            val out = mutableListOf<ProviderModel>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                if (id.isNotEmpty()) {
                    val display = obj.optString("displayName", id).ifBlank { id }
                    out.add(ProviderModel(id = id, displayName = display))
                }
            }
            return out
        }
    }
}

/**
 * Queries GET /v1beta/models directly from the Gemini API provider using the user's API key,
 * separating and ranking conversational Text models (generateContent) and Live Voice models (bidiGenerateContent).
 */
class GeminiModelCatalog(
    private val httpClient: OkHttpClient = GeminiApiClient.defaultHttpClient(),
    private val baseUrl: String = GeminiApiClient.DEFAULT_BASE_URL
) {

    suspend fun fetchModels(apiKey: String): DiscoveredModelCatalog = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            throw GeminiApiException("Enter your Gemini API key first to auto-detect models.")
        }

        val rawEntries = mutableListOf<RawModelEntry>()
        var pageToken: String? = null
        var pageCount = 0

        while (pageCount < MAX_PAGES) {
            pageCount++
            val tokenParam = if (!pageToken.isNullOrEmpty()) {
                "&pageToken=${URLEncoder.encode(pageToken, "UTF-8")}"
            } else {
                ""
            }
            val url = "${baseUrl.trimEnd('/')}/v1beta/models?pageSize=200$tokenParam"
            val request = Request.Builder()
                .url(url)
                .addHeader("x-goog-api-key", trimmedKey)
                .addHeader("Accept", "application/json")
                .get()
                .build()

            httpClient.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw GeminiApiException(
                        message = GeminiApiClient.parseErrorMessage(response.code, bodyStr),
                        statusCode = response.code
                    )
                }
                val parsedPage = parseModelsPage(bodyStr)
                rawEntries.addAll(parsedPage.entries)
                pageToken = parsedPage.nextPageToken
            }

            if (pageToken.isNullOrEmpty()) break
        }

        classifyAndRank(rawEntries)
    }

    internal data class RawModelEntry(
        val id: String,
        val displayName: String,
        val methods: Set<String>
    )

    internal data class ParsedPage(
        val entries: List<RawModelEntry>,
        val nextPageToken: String?
    )

    companion object {
        private const val MAX_PAGES = 5

        private val EXCLUDED_TEXT_SUBSTRINGS = listOf(
            "embedding",
            "aqa",
            "imagen",
            "veo",
            "lyria",
            "-tts",
            "tts-",
            "transcribe",
            "translate",
            "native-audio",
            "-live",
            "live-",
            "bisect",
            "robotics",
            "computer-use",
            "decision",
            "nano-banana",
            "bison",
            "gecko",
            "gemini-1.0",
            "vision"
        )

        private val EXCLUDED_LIVE_SUBSTRINGS = listOf(
            "translate",
            "transcribe",
            "-tts",
            "tts-",
            "embedding",
            "imagen",
            "veo",
            "aqa",
            "duplex" // duplex-1 uses Live Interactions WebRTC endpoint rather than BidiGenerateContent
        )

        private val SNAPSHOT_SUFFIX_REGEX = Regex("-(00\\d|\\d{2}-\\d{4}|\\d{4}|exp.*)$")

        internal fun parseModelsPage(jsonString: String): ParsedPage {
            val root = JSONObject(jsonString)
            val arr = root.optJSONArray("models") ?: JSONArray()
            val list = mutableListOf<RawModelEntry>()

            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val rawName = obj.optString("name", "").trim()
                val id = rawName.removePrefix("models/").trim()
                if (id.isEmpty()) continue

                val displayName = obj.optString("displayName", id).trim().ifEmpty { id }
                val methodsArr = obj.optJSONArray("supportedGenerationMethods")
                val methods = mutableSetOf<String>()
                if (methodsArr != null) {
                    for (j in 0 until methodsArr.length()) {
                        val m = methodsArr.optString(j, "").trim().lowercase()
                        if (m.isNotEmpty()) methods.add(m)
                    }
                }
                list.add(RawModelEntry(id = id, displayName = displayName, methods = methods))
            }

            val nextToken = root.optString("nextPageToken", "").trim().takeIf { it.isNotEmpty() }
            return ParsedPage(entries = list, nextPageToken = nextToken)
        }

        internal fun classifyAndRank(entries: List<RawModelEntry>): DiscoveredModelCatalog {
            val distinct = entries.distinctBy { it.id }

            val liveCandidates = distinct.filter { entry ->
                val lowerId = entry.id.lowercase()
                val excluded = EXCLUDED_LIVE_SUBSTRINGS.any { lowerId.contains(it) }
                if (excluded) {
                    false
                } else {
                    "bidigeneratecontent" in entry.methods ||
                        lowerId.contains("live") ||
                        lowerId.contains("native-audio")
                }
            }.sortedWith(
                compareBy<RawModelEntry> { liveModelScore(it.id.lowercase()) }
                    .thenBy { it.id }
            ).map { ProviderModel(id = it.id, displayName = it.displayName) }

            val textCandidates = distinct.filter { entry ->
                val lowerId = entry.id.lowercase()
                val supportsTextGen = "generatecontent" in entry.methods
                val excluded = EXCLUDED_TEXT_SUBSTRINGS.any { lowerId.contains(it) }
                supportsTextGen && !excluded && (lowerId.startsWith("gemini") || lowerId.startsWith("gemma"))
            }.sortedWith(
                compareBy<RawModelEntry> { textModelScore(it.id.lowercase()) }
                    .thenBy { it.id }
            ).map { ProviderModel(id = it.id, displayName = it.displayName) }

            return DiscoveredModelCatalog(
                textModels = textCandidates,
                liveModels = liveCandidates
            )
        }

        private fun liveModelScore(id: String): Int = when {
            id == "gemini-live-1" -> 10
            id == "gemini-4-live" -> 12
            id == "gemini-3.8-live" -> 15
            id.startsWith("gemini-3.8-live") -> 18
            id.startsWith("gemini-4") && id.contains("live") -> 20
            id.startsWith("gemini-3") && id.contains("live") -> 24
            id.contains("2.5-flash") && id.contains("native-audio") && id.contains("latest") -> 30
            id.contains("2.5-flash") && id.contains("native-audio") -> 34
            else -> 50
        }

        private fun textModelScore(id: String): Int {
            val snapshotPenalty = if (SNAPSHOT_SUFFIX_REGEX.containsMatchIn(id)) 3 else 0
            val base = when {
                id == "gemini-helium" -> 10
                id.startsWith("gemini-helium") -> 12
                id == "gemini-4-hydrogen" -> 14
                id.startsWith("gemini-4-hydrogen") -> 15
                id == "gemini-4-neon" -> 16
                id.startsWith("gemini-4-neon") -> 17
                id == "gemini-4-carbon" -> 18
                id.startsWith("gemini-4-carbon") -> 19
                id.startsWith("gemini-3.8-flash") -> 21
                id.startsWith("gemini-3.7-flash") -> 23
                id.startsWith("gemini-3.6-flash") -> 24
                id.startsWith("gemini-3.5-flash") -> 25
                id.startsWith("gemini-3") && id.contains("pro") -> 28
                id == "gemini-2.5-flash" -> 30
                id == "gemini-2.5-flash-lite" -> 32
                id.startsWith("gemini-2.5-flash") -> 34
                id == "gemini-2.5-pro" -> 36
                id.startsWith("gemini-2.5-pro") -> 38
                id.startsWith("gemini-2.0-flash") -> 45
                id.startsWith("gemini-") -> 55
                id.startsWith("gemma-") -> 70
                else -> 85
            }
            return base + snapshotPenalty
        }
    }
}
