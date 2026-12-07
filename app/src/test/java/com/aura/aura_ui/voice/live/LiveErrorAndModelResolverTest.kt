package com.aura.aura_ui.voice.live

import com.aura.aura_ui.agent.conversation.LiveModelResolver
import com.aura.aura_ui.voice.LiveSessionPhase
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.UnknownHostException

class LiveErrorAndModelResolverTest {

    private val client = OkHttpClient()

    @After
    fun clearCache() {
        LiveModelResolver.invalidate()
    }

    @Test
    fun `rankLiveModels prioritizes current Gemini Live models cleanly`() {
        val ranked = LiveModelResolver.rankLiveModels(
            listOf(
                "models/gemini-2.5-flash-native-audio-preview-09-2025",
                "models/gemini-3.8-live",
                "models/gemini-4-live",
                "models/gemini-3.8-live-extended-thinking",
            ),
            preferExtendedThinking = false,
        )
        assertEquals("models/gemini-4-live", ranked.first().modelName)
        assertTrue(ranked.first().supportsThinking)
        assertTrue(ranked.first().supportsNonBlockingTools)

        val no4 = LiveModelResolver.rankLiveModels(
            listOf(
                "models/gemini-2.5-flash-native-audio-latest",
                "models/gemini-3.8-live-extended-thinking",
                "models/gemini-3.8-live",
            ),
            preferExtendedThinking = true,
        )
        assertEquals("models/gemini-3.8-live-extended-thinking", no4.first().modelName)
        assertEquals("models/gemini-2.5-flash-native-audio-latest", no4.last().modelName)
        assertFalse(no4.last().supportsNonBlockingTools)
    }

    @Test
    fun `resolveLiveModel queries bidiGenerateContent and classifies auth, quota, and unsupported errors explicitly`() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body(
                    """
                    {
                      "models": [
                        {"name": "models/gemini-2.5-flash", "supportedGenerationMethods": ["generateContent"]},
                        {"name": "models/gemini-3.8-live", "supportedGenerationMethods": ["bidiGenerateContent"]},
                        {"name": "models/gemini-2.5-flash-native-audio-latest", "supportedGenerationMethods": ["bidiGenerateContent"]}
                      ]
                    }
                    """.trimIndent(),
                )
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(403)
                .body("""{"error":{"code":403,"status":"PERMISSION_DENIED","message":"API key not valid"}}""")
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(429)
                .body("""{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","message":"Quota exceeded"}}""")
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body("""{"models":[{"name":"models/gemini-2.5-flash","supportedGenerationMethods":["generateContent"]}]}""")
                .build(),
        )
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val ok = LiveModelResolver.resolveLiveModel("test-key-ok", client = client, forceRefresh = true, baseUrl = baseUrl)
            assertTrue(ok is LiveModelResolver.LiveModelResolution.Success)
            val success = ok as LiveModelResolver.LiveModelResolution.Success
            assertEquals("models/gemini-3.8-live", success.selected.modelName)
            assertEquals(2, success.supportedModels.size)

            val authErr = LiveModelResolver.resolveLiveModel("test-key-bad", client = client, forceRefresh = true, baseUrl = baseUrl)
            assertEquals(LiveErrorKind.AUTH_FAILED, (authErr as LiveModelResolver.LiveModelResolution.Failure).failure.kind)

            val quotaErr = LiveModelResolver.resolveLiveModel("test-key-quota", client = client, forceRefresh = true, baseUrl = baseUrl)
            assertEquals(LiveErrorKind.QUOTA_EXHAUSTED, (quotaErr as LiveModelResolver.LiveModelResolution.Failure).failure.kind)

            val unsupported = LiveModelResolver.resolveLiveModel("test-key-no-live", client = client, forceRefresh = true, baseUrl = baseUrl)
            assertEquals(LiveErrorKind.MODEL_UNSUPPORTED, (unsupported as LiveModelResolver.LiveModelResolution.Failure).failure.kind)
        } finally {
            server.close()
        }
    }

    @Test
    fun `error classifier distinguishes offline, mic, quota, auth, model, expiry, and websocket states`() {
        assertEquals(
            LiveErrorKind.OFFLINE_OR_UNREACHABLE,
            LiveErrorClassifier.classifyThrowable(UnknownHostException("generativelanguage.googleapis.com")).kind,
        )
        assertEquals(LiveErrorKind.NO_API_KEY, LiveErrorClassifier.noApiKey().kind)
        assertEquals(LiveErrorKind.MIC_PERMISSION_DENIED, LiveErrorClassifier.micPermissionDenied().kind)
        assertEquals(
            LiveErrorKind.SESSION_EXPIRED,
            LiveErrorClassifier.classifyApiError(400, "FAILED_PRECONDITION", "Session expired").kind,
        )
        assertEquals(
            LiveErrorKind.MODEL_UNSUPPORTED,
            LiveErrorClassifier.classifyApiError(404, "NOT_FOUND", "Model models/bad-live not found").kind,
        )
    }

    @Test
    fun `LiveSessionPhase covers required authoritative lifecycle states and clean system prompt`() {
        val phases = LiveSessionPhase.entries.map { it.name }.toSet()
        assertTrue(
            setOf(
                "IDLE",
                "WAKE_WORD_DETECTED",
                "CONNECTING",
                "LIVE_ACTIVE",
                "USER_SPEAKING",
                "GEMINI_SPEAKING",
                "TOOL_EXECUTING",
                "INTERRUPTED",
                "RECONNECTING",
                "SESSION_ENDED",
                "ERROR",
            ).all { it in phases },
        )

        val prompt = LiveSystemPrompt.build(ownerName = "Mohanraj", prefersTamil = true, vocabulary = listOf("WhatsApp", "Chrome"))
        assertTrue(prompt.contains("Mohanraj"))
        assertTrue(prompt.contains("Tamil"))
        assertTrue(prompt.contains("Tanglish"))
        assertTrue(prompt.contains("search_download_sources"))
        assertFalse(prompt.contains("SAY:"))
    }
}
