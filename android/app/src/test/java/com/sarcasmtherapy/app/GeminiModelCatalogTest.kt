package com.sarcasmtherapy.app

import com.sarcasmtherapy.app.data.DiscoveredModelCatalog
import com.sarcasmtherapy.app.data.GeminiModelCatalog
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiModelCatalogTest {

    @Test
    fun `fetches paginated v1beta models, filters non-chat utilities, and ranks Helium and Live models first`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            // Page 1 includes mixed text, embedding, TTS, and legacy models + nextPageToken
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """
                        {
                          "models": [
                            {
                              "name": "models/text-embedding-004",
                              "displayName": "Text Embedding 004",
                              "supportedGenerationMethods": ["embedContent"]
                            },
                            {
                              "name": "models/gemini-2.5-flash",
                              "displayName": "Gemini 2.5 Flash",
                              "supportedGenerationMethods": ["generateContent", "countTokens"]
                            },
                            {
                              "name": "models/gemini-3.8-flash-lite-tts",
                              "displayName": "Gemini TTS",
                              "supportedGenerationMethods": ["generateContent"]
                            },
                            {
                              "name": "models/gemini-4-live",
                              "displayName": "Gemini 4 Live",
                              "supportedGenerationMethods": ["bidiGenerateContent"]
                            },
                            {
                              "name": "models/gemini-4-live-translate",
                              "displayName": "Gemini 4 Live Translate",
                              "supportedGenerationMethods": ["bidiGenerateContent"]
                            }
                          ],
                          "nextPageToken": "page-2-token"
                        }
                        """.trimIndent()
                    )
            )

            // Page 2 includes Helium, Hydrogen, Live 1, Duplex (WebRTC-only), and Transcribe
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody(
                        """
                        {
                          "models": [
                            {
                              "name": "models/gemini-4-hydrogen",
                              "displayName": "Gemini Hydrogen",
                              "supportedGenerationMethods": ["generateContent"]
                            },
                            {
                              "name": "models/gemini-helium",
                              "displayName": "Gemini Helium",
                              "supportedGenerationMethods": ["generateContent"]
                            },
                            {
                              "name": "models/gemini-live-1",
                              "displayName": "Gemini Live 1",
                              "supportedGenerationMethods": ["bidiGenerateContent"]
                            },
                            {
                              "name": "models/gemini-live-duplex-1",
                              "displayName": "Gemini Live Duplex 1",
                              "supportedGenerationMethods": ["bidiGenerateContent"]
                            },
                            {
                              "name": "models/gemini-transcribe-live-1",
                              "displayName": "Gemini Transcribe Live 1",
                              "supportedGenerationMethods": ["bidiGenerateContent"]
                            }
                          ]
                        }
                        """.trimIndent()
                    )
            )

            val catalogClient = GeminiModelCatalog(baseUrl = server.url("/").toString())
            val catalog = catalogClient.fetchModels("test-provider-key")

            val req1 = server.takeRequest()
            assertEquals("test-provider-key", req1.getHeader("x-goog-api-key"))
            assertEquals("/v1beta/models?pageSize=200", req1.path)

            val req2 = server.takeRequest()
            assertTrue(req2.path!!.contains("pageToken=page-2-token"))

            // Text models ranked: Helium -> Hydrogen -> 2.5 Flash; TTS and Embedding excluded
            val textIds = catalog.textModels.map { it.id }
            assertEquals(listOf("gemini-helium", "gemini-4-hydrogen", "gemini-2.5-flash"), textIds)
            assertFalse("gemini-3.8-flash-lite-tts" in textIds)
            assertFalse("text-embedding-004" in textIds)

            // Live models ranked: gemini-live-1 -> gemini-4-live; Translate, Transcribe, Duplex excluded
            val liveIds = catalog.liveModels.map { it.id }
            assertEquals(listOf("gemini-live-1", "gemini-4-live"), liveIds)
            assertFalse("gemini-4-live-translate" in liveIds)
            assertFalse("gemini-transcribe-live-1" in liveIds)
            assertFalse("gemini-live-duplex-1" in liveIds)

            // Round-trip JSON cache check
            val restored = DiscoveredModelCatalog.fromJsonString(catalog.toJsonString())
            assertNotNull(restored)
            assertEquals(textIds, restored!!.textModels.map { it.id })
            assertEquals(liveIds, restored.liveModels.map { it.id })
        } finally {
            server.shutdown()
        }
    }
}
