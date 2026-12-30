package com.sarcasmtherapy.app

import android.media.AudioDeviceInfo
import com.sarcasmtherapy.app.audio.AudioRouteKind
import com.sarcasmtherapy.app.audio.CommDeviceCandidate
import com.sarcasmtherapy.app.audio.LiveAudioEngine
import com.sarcasmtherapy.app.data.AppConfig
import com.sarcasmtherapy.app.data.GeminiLiveClient
import com.sarcasmtherapy.app.data.LiveServerEvent
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class GeminiLiveClientTest {

    @Test
    fun `setup payload omits speechConfig for Default voice and includes prebuiltVoiceConfig when named`() {
        val defaultPayload = GeminiLiveClient.buildSetupPayload(
            liveModel = "gemini-live-1",
            liveVoice = "Default",
            temperature = 1.35f,
            systemInstruction = "Be sarcastic."
        )
        val setup1 = defaultPayload.getJSONObject("setup")
        assertEquals("models/gemini-live-1", setup1.getString("model"))
        assertTrue(setup1.has("inputAudioTranscription"))
        assertTrue(setup1.has("outputAudioTranscription"))
        val genCfg1 = setup1.getJSONObject("generationConfig")
        assertEquals("AUDIO", genCfg1.getJSONArray("responseModalities").getString(0))
        assertFalse(genCfg1.has("speechConfig"))

        val namedVoicePayload = GeminiLiveClient.buildSetupPayload(
            liveModel = "models/gemini-4-live",
            liveVoice = "Puck",
            temperature = 1.2f,
            systemInstruction = "Be sarcastic."
        )
        val setup2 = namedVoicePayload.getJSONObject("setup")
        assertEquals("models/gemini-4-live", setup2.getString("model"))
        val voiceName = setup2.getJSONObject("generationConfig")
            .getJSONObject("speechConfig")
            .getJSONObject("voiceConfig")
            .getJSONObject("prebuiltVoiceConfig")
            .getString("voiceName")
        assertEquals("Puck", voiceName)
    }

    @Test
    fun `AppConfig parses live_model and live_voice from config json`() {
        val cfg = AppConfig.fromJson(
            """
            {
                "therapy_mode": "dbt",
                "model": "gemini-2.5-flash",
                "live_model": "gemini-4-live",
                "live_voice": "Kore",
                "temperature": 1.35,
                "top_p": 0.95
            }
            """.trimIndent()
        )
        assertEquals("gemini-4-live", cfg.liveModel)
        assertEquals("Kore", cfg.liveVoice)
    }

    @Test
    fun `LiveAudioEngine computes expected RMS audio levels`() {
        val silence = ByteArray(320) { 0 }
        assertEquals(0f, LiveAudioEngine.computeNormalizedRms(silence), 0.0001f)

        // Loud 16-bit little-endian samples (16384 = 0.5 amplitude)
        val loud = ByteArray(320)
        for (i in loud.indices step 2) {
            loud[i] = 0x00
            loud[i + 1] = 0x40 // 0x4000 = 16384
        }
        assertTrue(LiveAudioEngine.computeNormalizedRms(loud) > 0.8f)
    }

    @Test
    fun `LiveAudioEngine prefers Bluetooth buds over wired headset, speakerphone, and earpiece`() {
        val earpiece = CommDeviceCandidate(1, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, "Earpiece")
        val speaker = CommDeviceCandidate(2, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "Speaker")
        val wired = CommDeviceCandidate(3, AudioDeviceInfo.TYPE_USB_HEADSET, "USB-C Headset")
        val btWatch = CommDeviceCandidate(4, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "Watch", matchesActiveMediaDevice = false)
        val btBuds = CommDeviceCandidate(5, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "Pixel Buds Pro", matchesActiveMediaDevice = true)
        val bleBuds = CommDeviceCandidate(6, AudioDeviceInfo.TYPE_BLE_HEADSET, "LE Buds", matchesActiveMediaDevice = false)

        // 1. Bluetooth buds preferred over everything (and active media buds beat idle BT device)
        val pickedBt = LiveAudioEngine.selectPreferredCandidate(
            listOf(earpiece, speaker, wired, btWatch, btBuds)
        )
        assertEquals(btBuds, pickedBt)
        assertEquals(AudioRouteKind.BLUETOOTH, LiveAudioEngine.classifyRouteKind(pickedBt!!.type))

        // 2. BLE Audio buds beat classic SCO when neither has active media tie-breaker
        val pickedBle = LiveAudioEngine.selectPreferredCandidate(
            listOf(speaker, btWatch, bleBuds)
        )
        assertEquals(bleBuds, pickedBle)

        // 3. Wired headset preferred when Bluetooth is absent
        val pickedWired = LiveAudioEngine.selectPreferredCandidate(
            listOf(earpiece, speaker, wired)
        )
        assertEquals(wired, pickedWired)
        assertEquals(AudioRouteKind.WIRED_HEADSET, LiveAudioEngine.classifyRouteKind(pickedWired!!.type))

        // 4. Speakerphone preferred over earpiece when no private headset/buds are connected
        val pickedSpeaker = LiveAudioEngine.selectPreferredCandidate(
            listOf(earpiece, speaker)
        )
        assertEquals(speaker, pickedSpeaker)

        // 5. Explicit user speaker override selects speaker even when Bluetooth buds are present
        val forcedSpeaker = LiveAudioEngine.selectPreferredCandidate(
            listOf(earpiece, speaker, btBuds),
            forceSpeaker = true
        )
        assertEquals(speaker, forcedSpeaker)
    }

    @Test
    fun `end-to-end WebSocket handshake, audio streaming, binary UTF8 frame parsing, and barge-in`() {
        val server = MockWebServer()
        val serverReceivedMessages = LinkedBlockingQueue<String>()
        val serverSocketReady = CountDownLatch(1)
        val serverSocketClosed = CountDownLatch(1)
        var serverWebSocket: WebSocket? = null

        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    serverWebSocket = webSocket
                    serverSocketReady.countDown()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    serverReceivedMessages.offer(text)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    serverSocketClosed.countDown()
                }
            })
        )
        server.start()

        try {
            val wsUrl = server.url("/").toString().replaceFirst("http://", "ws://")
            val receivedEvents = CopyOnWriteArrayList<LiveServerEvent>()
            val setupLatch = CountDownLatch(1)
            val turnLatch = CountDownLatch(1)

            val client = GeminiLiveClient(wsBaseUrl = wsUrl)
            val session = client.connect(
                apiKey = "live-test-key",
                liveModel = "gemini-live-1",
                liveVoice = "Default",
                temperature = 1.35f,
                systemInstruction = "DBT sarcastic therapist",
                onEvent = { ev ->
                    receivedEvents.add(ev)
                    if (ev is LiveServerEvent.SetupComplete) setupLatch.countDown()
                    if (ev is LiveServerEvent.TurnComplete) turnLatch.countDown()
                }
            )

            assertTrue(serverSocketReady.await(5, TimeUnit.SECONDS))

            // 1. Verify setup frame sent immediately on open
            val firstClientMsg = serverReceivedMessages.poll(5, TimeUnit.SECONDS)!!
            val setupJson = JSONObject(firstClientMsg).getJSONObject("setup")
            assertEquals("models/gemini-live-1", setupJson.getString("model"))

            // 2. Server sends setupComplete as a BINARY UTF-8 frame (matching BidiGenerateContent behavior)
            serverWebSocket!!.send("""{"setupComplete":{}}""".encodeUtf8())
            assertTrue(setupLatch.await(5, TimeUnit.SECONDS))

            // 3. Client sends initial text greeting prompt, 16kHz PCM chunk, and audioStreamEnd
            val samplePcm16k = byteArrayOf(1, 2, 3, 4, 5, 6)
            assertTrue(session.sendRealtimeText("Hello therapist"))
            assertTrue(session.sendRealtimeAudioPcm16k(samplePcm16k))
            assertTrue(session.sendAudioStreamEnd())

            val textFrame = JSONObject(serverReceivedMessages.poll(5, TimeUnit.SECONDS)!!)
            assertEquals("Hello therapist", textFrame.getJSONObject("realtimeInput").getString("text"))

            val audioFrame = JSONObject(serverReceivedMessages.poll(5, TimeUnit.SECONDS)!!)
            val audioObj = audioFrame.getJSONObject("realtimeInput").getJSONObject("audio")
            assertEquals("audio/pcm;rate=16000", audioObj.getString("mimeType"))
            assertArrayEquals(samplePcm16k, Base64.getDecoder().decode(audioObj.getString("data")))

            val streamEndFrame = JSONObject(serverReceivedMessages.poll(5, TimeUnit.SECONDS)!!)
            assertTrue(streamEndFrame.getJSONObject("realtimeInput").getBoolean("audioStreamEnd"))

            // 4. Server sends user transcript, 24kHz audio chunk + output transcript, barge-in, and turnComplete
            val sampleOutPcm24k = byteArrayOf(10, 20, 30, 40)
            val outB64 = Base64.getEncoder().encodeToString(sampleOutPcm24k)
            serverWebSocket!!.send(
                """
                {
                  "serverContent": {
                    "inputTranscription": { "text": "I procrastinated all day" },
                    "modelTurn": {
                      "parts": [
                        { "inlineData": { "mimeType": "audio/pcm;rate=24000", "data": "$outB64" } }
                      ]
                    },
                    "outputTranscription": { "text": "Truly shocking news." },
                    "interrupted": true,
                    "turnComplete": true
                  }
                }
                """.trimIndent()
            )

            assertTrue(turnLatch.await(5, TimeUnit.SECONDS))

            assertTrue(receivedEvents.any { it is LiveServerEvent.Interrupted })
            val inTx = receivedEvents.filterIsInstance<LiveServerEvent.InputTranscript>().first()
            assertEquals("I procrastinated all day", inTx.text)

            val outAudio = receivedEvents.filterIsInstance<LiveServerEvent.AudioOutput>().first()
            assertArrayEquals(sampleOutPcm24k, outAudio.pcm24kBytes)

            val outTx = receivedEvents.filterIsInstance<LiveServerEvent.OutputTranscript>().first()
            assertEquals("Truly shocking news.", outTx.text)

            session.close()
            assertTrue(serverSocketClosed.await(5, TimeUnit.SECONDS))
        } finally {
            server.shutdown()
        }
    }
}
