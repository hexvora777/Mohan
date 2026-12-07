package com.aura.aura_ui.voice.live

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LiveWebSocketRoundTripTest {

    @Test
    fun `bidirectional BidiGenerateContent WebSocket handles setup, audio, toolCall, toolResponse, transcription, and native audio`() {
        val server = MockWebServer()
        val serverSeenMessages = CopyOnWriteArrayList<String>()
        val toolRoundTripLatch = CountDownLatch(1)
        val serverClosedLatch = CountDownLatch(1)
        val pcmOut = byteArrayOf(10, 20, 30, 40, 50, 60)
        val pcmOutB64 = Base64.getEncoder().encodeToString(pcmOut)

        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            serverSeenMessages += text
                            val root = Json.parseToJsonElement(text).jsonObject
                            when {
                                root.containsKey("setup") -> {
                                    webSocket.send("""{"setupComplete":{},"sessionResumptionUpdate":{"newHandle":"h-live-1","resumable":true}}""")
                                }
                                root.containsKey("realtimeInput") -> {
                                    val ri = root["realtimeInput"]!!.jsonObject
                                    if (ri.containsKey("audioStreamEnd")) {
                                        webSocket.send("""{"serverContent":{"inputTranscription":{"text":"NEET question paper download pannu","finished":true}}}""")
                                        webSocket.send(
                                            """{"toolCall":{"functionCalls":[{"id":"call-dl-1","name":"search_download_sources","args":{"query":"NEET question paper pdf"}}]}}""",
                                        )
                                    }
                                }
                                root.containsKey("toolResponse") -> {
                                    webSocket.send(
                                        """
                                        {
                                          "serverContent": {
                                            "modelTurn": {
                                              "parts": [
                                                {"inlineData": {"mimeType": "audio/pcm;rate=24000", "data": "$pcmOutB64"}}
                                              ]
                                            },
                                            "outputTranscription": {"text": "NEET question paper download aayiduchu.", "finished": true},
                                            "generationComplete": true,
                                            "turnComplete": true
                                          }
                                        }
                                        """.trimIndent(),
                                    )
                                    toolRoundTripLatch.countDown()
                                }
                            }
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            serverClosedLatch.countDown()
                        }
                    },
                )
                .build(),
        )
        server.start()

        val client = OkHttpClient()
        try {
            val wsUrl = server.url("/ws/BidiGenerateContent?key=test").toString().replaceFirst("http://", "ws://")
            val setupDone = CountDownLatch(1)
            val turnDone = CountDownLatch(1)
            val parsedEvents = CopyOnWriteArrayList<LiveEvent>()

            val setupJson = LiveWire.setup(
                LiveWire.Setup(
                    voice = "Aoede",
                    model = "models/gemini-4-live",
                    tools = listOf(
                        LiveWire.LiveToolDeclaration(
                            descriptor = ToolDescriptor(
                                name = "search_download_sources",
                                description = "Search direct PDF download URLs.",
                                requiredParameters = listOf(ToolParameterDescriptor("query", "Query", ToolParameterType.String)),
                                optionalParameters = emptyList(),
                            ),
                            nonBlocking = true,
                        ),
                    ),
                    supportsNonBlockingTools = true,
                ),
            )

            lateinit var clientSocket: WebSocket
            clientSocket = client.newWebSocket(
                Request.Builder().url(wsUrl).build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send(setupJson)
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val events = LiveWire.parse(text)
                        parsedEvents += events
                        if (events.any { it === LiveEvent.SetupComplete }) setupDone.countDown()
                        events.filterIsInstance<LiveEvent.ToolCalls>().forEach { tc ->
                            val call = tc.calls.single()
                            webSocket.send(
                                LiveWire.toolResponse(
                                    listOf(
                                        LiveWire.LiveFunctionResponse(
                                            id = call.id,
                                            name = call.name,
                                            response = buildJsonObject {
                                                put("ok", true)
                                                put("result", "Downloaded NEET_2024_QP.pdf to Downloads/")
                                            },
                                            scheduling = LiveWire.SCHEDULING_WHEN_IDLE,
                                        ),
                                    ),
                                ),
                            )
                        }
                        if (events.any { it === LiveEvent.TurnComplete }) turnDone.countDown()
                    }
                },
            )

            assertTrue("SetupComplete timeout", setupDone.await(5, TimeUnit.SECONDS))
            clientSocket.send(LiveWire.audio(Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4))))
            clientSocket.send(LiveWire.audioStreamEnd())

            assertTrue("Tool round-trip timeout", toolRoundTripLatch.await(5, TimeUnit.SECONDS))
            assertTrue("TurnComplete timeout", turnDone.await(5, TimeUnit.SECONDS))
            clientSocket.close(1000, "done")
            assertTrue("Server socket close timeout", serverClosedLatch.await(5, TimeUnit.SECONDS))

            assertTrue(parsedEvents.any { it is LiveEvent.Resumption && it.handle == "h-live-1" })
            assertTrue(parsedEvents.any { it is LiveEvent.Heard && it.text.contains("NEET question paper") })
            assertTrue(parsedEvents.any { it is LiveEvent.ToolCalls && it.calls.single().id == "call-dl-1" })
            val audioEvent = parsedEvents.filterIsInstance<LiveEvent.Audio>().single()
            assertEquals(pcmOut.toList(), audioEvent.pcm24k.toList())
            assertTrue(parsedEvents.any { it is LiveEvent.Spoken && it.text.contains("NEET question paper download aayiduchu") })

            val trMsg = serverSeenMessages.first { Json.parseToJsonElement(it).jsonObject.containsKey("toolResponse") }
            val fr = Json.parseToJsonElement(trMsg).jsonObject["toolResponse"]!!.jsonObject["functionResponses"]!!.jsonArray.single().jsonObject
            assertEquals("call-dl-1", fr["id"]?.jsonPrimitive?.contentOrNull)
            assertEquals("WHEN_IDLE", fr["scheduling"]?.jsonPrimitive?.contentOrNull)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            runCatching { server.close() }
        }
    }

    @Test
    fun `LiveErrorClassifier maps server quota error frame cleanly`() {
        val events = LiveWire.parse(
            """{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","message":"Resource exhausted"}}""",
        )
        val err = events.filterIsInstance<LiveEvent.ApiError>().single()
        val failure = LiveErrorClassifier.classifyApiError(err.code, err.status, err.message)
        assertEquals(LiveErrorKind.QUOTA_EXHAUSTED, failure.kind)
        assertTrue(failure.userMessageEn.contains("quota", ignoreCase = true))
        assertTrue(failure.userMessageTa.contains("quota", ignoreCase = true))
    }
}
