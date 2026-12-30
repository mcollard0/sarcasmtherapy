package com.sarcasmtherapy.app

import com.sarcasmtherapy.app.data.AppConfig
import com.sarcasmtherapy.app.data.GeminiApiClient
import com.sarcasmtherapy.app.domain.CrisisDetector
import com.sarcasmtherapy.app.domain.TherapyMode
import com.sarcasmtherapy.app.domain.TherapyPrompts
import com.sarcasmtherapy.app.domain.TherapySessionEngine
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TherapyMvpTest {

    @Test
    fun `config parses dbt default and cbt override`() {
        val dbtConfig = AppConfig.fromJson(
            """{"therapy_mode":"dbt","model":"gemini-2.5-flash","temperature":1.35,"top_p":0.95}"""
        )
        assertEquals(TherapyMode.DBT, dbtConfig.therapyMode)
        assertEquals("gemini-2.5-flash", dbtConfig.model)
        assertEquals(1.35f, dbtConfig.temperature, 0.001f)

        val cbtConfig = AppConfig.fromJson(
            """{"therapy_mode":"cbt","model":"qwen2.5:3b","temperature":1.45,"top_p":0.95}"""
        )
        assertEquals(TherapyMode.CBT, cbtConfig.therapyMode)
        // Python ollama model name falls back cleanly to Gemini default on Android
        assertEquals(AppConfig.DEFAULT_MODEL, cbtConfig.model)
    }

    @Test
    fun `prompts switch cleanly between DBT and CBT`() {
        val dbtPrompt = TherapyPrompts.forMode(TherapyMode.DBT)
        val cbtPrompt = TherapyPrompts.forMode(TherapyMode.CBT)

        assertTrue(dbtPrompt.contains("dialectical behavior therapy (DBT)"))
        assertTrue(dbtPrompt.contains("radical acceptance"))
        assertTrue(cbtPrompt.contains("cognitive behavioral therapy (CBT)"))
        assertTrue(cbtPrompt.contains("CBT reframing"))
    }

    @Test
    fun `crisis detector intercepts crisis keywords and passes normal text`() {
        val triggers = listOf(
            "I want to die today",
            "thinking about suicide",
            "might hurt myself",
            "going to end my life",
            "self-harm thoughts",
            "I might KILL MYSELF"
        )
        for (phrase in triggers) {
            val res = CrisisDetector.checkCrisis(phrase)
            assertNotNull("Expected crisis match for: $phrase", res)
            assertTrue(res!!.contains("988"))
        }

        assertNull(CrisisDetector.checkCrisis("I had a terrible day and procrastinated for six hours."))
        assertNull(CrisisDetector.checkCrisis("My inbox is killing my productivity."))
    }

    @Test
    fun `exit commands match python cli behavior`() {
        assertTrue(TherapyPrompts.isExitCommand("exit"))
        assertTrue(TherapyPrompts.isExitCommand("Quit!"))
        assertTrue(TherapyPrompts.isExitCommand("  goodbye... "))
        assertTrue(TherapyPrompts.isExitCommand("STOP"))
        assertFalse(TherapyPrompts.isExitCommand("please stop procrastinating"))
    }

    @Test
    fun `session engine streams SSE chunks, skips thought parts, normalizes roles, and intercepts crisis`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            // 1. Enqueue initial greeting SSE stream (including a Gemini 2.5 thought part that must be skipped)
            val greetingSse = """
                data: {"candidates":[{"content":{"role":"model","parts":[{"text":"Internal thinking...","thought":true}]}}]}

                data: {"candidates":[{"content":{"role":"model","parts":[{"text":"Look who finally "}]}}]}

                data: {"candidates":[{"content":{"role":"model","parts":[{"text":"dragged themselves in."}]},"finishReason":"STOP"}]}

            """.trimIndent()
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(greetingSse)
            )

            val client = GeminiApiClient(baseUrl = server.url("/").toString())
            val engine = TherapySessionEngine(apiClient = client)
            val config = AppConfig(therapyMode = TherapyMode.DBT, model = "gemini-2.5-flash")

            val greetingChunks = engine.initialGreetingStream("test-api-key", config).toList()
            assertEquals("Look who finally dragged themselves in.", greetingChunks.joinToString(""))

            val req1 = server.takeRequest()
            assertEquals("test-api-key", req1.getHeader("x-goog-api-key"))
            assertTrue(req1.path!!.contains("/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"))

            // 2. Crisis input must NOT make a network call
            val crisisOutcome = engine.submitUserMessage("I want to hurt myself", "test-api-key", config)
            assertTrue(crisisOutcome is TherapySessionEngine.ChatStreamOutcome.Crisis)
            assertEquals(1, server.requestCount)

            // 3. Normal user message streams response and prepends synthetic user turn before initial model greeting
            val replySse = """
                data: {"candidates":[{"content":{"role":"model","parts":[{"text":"Bold strategy, blaming Monday. "} ]}}]}

                data: {"candidates":[{"content":{"role":"model","parts":[{"text":"What does wise mind say?"}]},"finishReason":"STOP"}]}

            """.trimIndent()
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/event-stream")
                    .setBody(replySse)
            )

            val chatOutcome = engine.submitUserMessage("Everything is ruined forever!", "test-api-key", config)
            assertTrue(chatOutcome is TherapySessionEngine.ChatStreamOutcome.AiStream)
            val replyText = (chatOutcome as TherapySessionEngine.ChatStreamOutcome.AiStream)
                .stream.toList().joinToString("")
            assertEquals("Bold strategy, blaming Monday. What does wise mind say?", replyText)

            val req2 = server.takeRequest()
            val bodyJson = JSONObject(req2.body.readUtf8())
            val sysText = bodyJson.getJSONObject("system_instruction")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
            assertTrue(sysText.contains("dialectical behavior therapy (DBT)"))
            assertTrue(sysText.contains("signature playfully sarcastic"))

            val contents = bodyJson.getJSONArray("contents")
            // Synthetic user start -> model greeting -> user message (strictly alternating starting with user)
            assertEquals(3, contents.length())
            assertEquals("user", contents.getJSONObject(0).getString("role"))
            assertEquals("model", contents.getJSONObject(1).getString("role"))
            assertEquals("user", contents.getJSONObject(2).getString("role"))
        } finally {
            server.shutdown()
        }
    }
}
