package com.aura.aura_ui.voice.live

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Looper
import com.aura.aura_ui.agent.conversation.CompanionConfig
import com.aura.aura_ui.agent.conversation.LiveModelResolver
import com.aura.aura_ui.agent.llm.LlmEndpointCatalog
import com.aura.aura_ui.mcp.bridge.ProviderKeyStore
import com.aura.aura_ui.voice.LiveSessionPhase
import com.aura.aura_ui.voice.VoiceIo
import com.aura.aura_ui.voice.VoiceLoop
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveVoiceCoordinatorRoboTest {

    private val ctx: Context = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        LiveModelResolver.invalidate()
        ProviderKeyStore(ctx).clearKey(LlmEndpointCatalog.GEMINI_ID)
        ctx.getSharedPreferences("aura_settings", Context.MODE_PRIVATE).edit().clear().apply()
    }

    @Test
    fun `VoiceLoop with useGeminiLive and missing API key enters ERROR without falling back to LocalVoice`() = runBlocking {
        ProviderKeyStore(ctx).clearKey(LlmEndpointCatalog.GEMINI_ID)
        val companion = CompanionConfig(ctx)
        companion.useGeminiLive = true

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            var localBrainCalled = false
            val failures = CopyOnWriteArrayList<LiveFailure>()
            val loop = VoiceLoop(
                ctx,
                scope,
                brain = { localBrainCalled = true },
                liveCallbacks = object : VoiceLoop.LiveTurnCallbacks {
                    override fun onLiveFailure(failure: LiveFailure) {
                        failures += failure
                    }
                },
            )
            loop.start(greet = false)
            val deadline = System.currentTimeMillis() + 2_000L
            while (loop.livePhase.value != LiveSessionPhase.ERROR && System.currentTimeMillis() < deadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(20L)
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertEquals(LiveSessionPhase.ERROR, loop.livePhase.value)
            assertEquals(VoiceLoop.Phase.OFF, loop.phase.value)
            assertEquals(VoiceLoop.VoiceSessionState.ERROR, loop.sessionState.value)
            assertNotNull(loop.liveFailure.value)
            assertEquals(LiveErrorKind.NO_API_KEY, loop.liveFailure.value!!.kind)
            assertFalse("Must NOT invoke LocalVoice/STT brain on missing Live API key", localBrainCalled)
            assertFalse("Must NOT secretly start non-Live voice", loop.active)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `LiveVoice denies open cleanly when microphone permission is missing`() = runBlocking {
        val app = ctx.applicationContext as Application
        Shadows.shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val phases = CopyOnWriteArrayList<LiveSessionPhase>()
            val failures = CopyOnWriteArrayList<LiveFailure>()
            val live = LiveVoice(
                context = ctx,
                apiKey = "test-api-key",
                voiceName = "Achird",
                vocabulary = { emptyList() },
                scope = scope,
                listener = object : VoiceIo.Listener {
                    override fun onLivePhase(phase: LiveSessionPhase, detail: String) {
                        phases += phase
                    }

                    override fun onLiveFailure(failure: LiveFailure) {
                        failures += failure
                    }
                },
            )
            val opened = live.open()
            assertFalse(opened)
            assertEquals(LiveErrorKind.MIC_PERMISSION_DENIED, failures.single().kind)
            assertTrue(LiveSessionPhase.ERROR in phases)
            live.close()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `LiveVoice executes mock WebSocket setup, toolCall, toolResponse, and transitions state cleanly`() = runBlocking {
        val app = ctx.applicationContext as Application
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)

        val server = MockWebServer()
        val serverToolResponseSeen = CountDownLatch(1)
        val pcmOutB64 = Base64.getEncoder().encodeToString(byteArrayOf(0, 0, 1, 0))

        // First HTTP call: v1beta/models resolution
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body("""{"models":[{"name":"models/gemini-4-live","supportedGenerationMethods":["bidiGenerateContent"]}]}""")
                .build(),
        )
        // Second connection: WebSocket upgrade
        server.enqueue(
            MockResponse.Builder()
                .webSocketUpgrade(
                    object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            when {
                                "\"setup\"" in text -> {
                                    webSocket.send("""{"setupComplete":{}}""")
                                }
                                "\"clientContent\"" in text -> {
                                    webSocket.send("""{"toolCall":{"functionCalls":[{"id":"fc-stat-1","name":"zara_device_status","args":{}}]}}""")
                                }
                                "\"toolResponse\"" in text -> {
                                    serverToolResponseSeen.countDown()
                                    webSocket.send(
                                        """{"serverContent":{"outputTranscription":{"text":"Battery 85%.","finished":true},"generationComplete":true,"turnComplete":true}}""",
                                    )
                                }
                            }
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, reason)
                        }
                    },
                )
                .build(),
        )
        server.start()

        val client = OkHttpClient()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val wsUrl = baseUrl.replaceFirst("http://", "ws://") + "/ws/BidiGenerateContent"
            val phases = CopyOnWriteArrayList<LiveSessionPhase>()
            val toolEvents = CopyOnWriteArrayList<String>()
            val resolved = CopyOnWriteArrayList<String>()
            var lastFailure: LiveFailure? = null

            val live = LiveVoice(
                context = ctx,
                apiKey = "AIza-live-test",
                voiceName = "Achird",
                vocabulary = { listOf("Zara") },
                scope = scope,
                listener = object : VoiceIo.Listener {
                    override fun onLivePhase(phase: LiveSessionPhase, detail: String) {
                        phases += phase
                    }

                    override fun onLiveModelResolved(modelName: String, displayLabel: String) {
                        resolved += modelName
                    }

                    override fun onLiveToolEvent(toolName: String, running: Boolean, ok: Boolean, summary: String) {
                        toolEvents += "$toolName:$running:$ok"
                    }

                    override fun onLiveFailure(failure: LiveFailure) {
                        lastFailure = failure
                    }
                },
                wsEndpoint = wsUrl,
                modelsBaseUrl = baseUrl,
                httpClient = client,
            )

            assertTrue(live.open())
            assertNull(lastFailure)
            assertEquals(listOf("models/gemini-4-live"), resolved)
            assertTrue(LiveSessionPhase.CONNECTING in phases)
            assertTrue(LiveSessionPhase.LIVE_ACTIVE in phases)

            live.sendUserText("Check battery status")
            assertTrue("Expected Gemini Live toolResponse", serverToolResponseSeen.await(5, TimeUnit.SECONDS))
            delay(200L)
            assertTrue(toolEvents.any { it == "zara_device_status:true:true" })
            assertTrue(toolEvents.any { it.startsWith("zara_device_status:false:") })

            live.close()
            assertTrue(LiveSessionPhase.SESSION_ENDED in phases)
            assertEquals(LiveSessionPhase.IDLE, phases.last())
        } finally {
            scope.cancel()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            runCatching { server.close() }
        }
    }
}
