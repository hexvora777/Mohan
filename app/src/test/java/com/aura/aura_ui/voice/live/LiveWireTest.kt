package com.aura.aura_ui.voice.live

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class LiveWireTest {

    private fun setupJson(s: LiveWire.Setup) =
        Json.parseToJsonElement(LiveWire.setup(s)).jsonObject["setup"]!!.jsonObject

    @Test
    fun `setup includes genuine conversational instruction with no SAY relay`() {
        val setup = setupJson(
            LiveWire.Setup(
                voice = "Achird",
                vocabulary = listOf("Zara", "WhatsApp", "Amma"),
                model = "models/gemini-4-live",
                thinkingLevel = "low",
            ),
        )
        assertEquals("models/gemini-4-live", setup["model"]?.jsonPrimitive?.contentOrNull)
        val gen = setup["generationConfig"]!!.jsonObject
        assertEquals("AUDIO", gen["responseModalities"]!!.jsonArray.single().jsonPrimitive.content)
        val voiceName = gen["speechConfig"]!!.jsonObject["voiceConfig"]!!
            .jsonObject["prebuiltVoiceConfig"]!!.jsonObject["voiceName"]!!.jsonPrimitive.content
        assertEquals("Achird", voiceName)
        assertEquals("low", gen["thinkingConfig"]?.jsonObject?.get("thinkingLevel")?.jsonPrimitive?.contentOrNull)

        val sysText = setup["systemInstruction"]!!.jsonObject["parts"]!!.jsonArray.single()
            .jsonObject["text"]!!.jsonPrimitive.content
        assertFalse("Must NOT contain legacy SAY: relay instruction", sysText.contains("Repeat verbatim everything after 'SAY:'"))
        assertFalse("Must NOT contain SAY: marker", sysText.contains("SAY:"))
        assertTrue(sysText.contains("WhatsApp"))
        assertTrue(setup.containsKey("inputAudioTranscription"))
        assertTrue(setup.containsKey("outputAudioTranscription"))
        assertTrue(setup.containsKey("contextWindowCompression"))
        assertTrue(setup.containsKey("realtimeInputConfig"))
    }

    @Test
    fun `setup omits thinkingConfig when null and preserves resumption handle`() {
        val fresh = setupJson(LiveWire.Setup("Kore", model = "gemini-2.5-flash-native-audio-latest", thinkingLevel = null))
        assertEquals("models/gemini-2.5-flash-native-audio-latest", fresh["model"]?.jsonPrimitive?.contentOrNull)
        assertNull(fresh["generationConfig"]!!.jsonObject["thinkingConfig"])
        assertEquals(0, fresh["sessionResumption"]!!.jsonObject.size)

        val resumed = setupJson(LiveWire.Setup("Kore", resumeHandle = "resume-tok-42"))
        assertEquals("resume-tok-42", resumed["sessionResumption"]!!.jsonObject["handle"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `setup serializes functionDeclarations and NON_BLOCKING behavior cleanly`() {
        val tool = LiveWire.LiveToolDeclaration(
            descriptor = ToolDescriptor(
                name = "search_download_sources",
                description = "Find direct downloadable PDF links.",
                requiredParameters = listOf(
                    ToolParameterDescriptor("query", "Document search query", ToolParameterType.String),
                ),
                optionalParameters = listOf(
                    ToolParameterDescriptor("mode", "Lookup mode", ToolParameterType.Enum(arrayOf("fast", "deep"))),
                ),
            ),
            nonBlocking = true,
        )
        val setup = setupJson(
            LiveWire.Setup(
                voice = "Aoede",
                tools = listOf(tool),
                supportsNonBlockingTools = true,
            ),
        )
        val decl = setup["tools"]!!.jsonArray.single()
            .jsonObject["functionDeclarations"]!!.jsonArray.single().jsonObject
        assertEquals("search_download_sources", decl["name"]?.jsonPrimitive?.contentOrNull)
        assertEquals("NON_BLOCKING", decl["behavior"]?.jsonPrimitive?.contentOrNull)
        val params = decl["parameters"]!!.jsonObject
        assertEquals("OBJECT", params["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals(listOf("query"), params["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("STRING", params["properties"]!!.jsonObject["query"]!!.jsonObject["type"]?.jsonPrimitive?.contentOrNull)
        assertEquals(
            listOf("fast", "deep"),
            params["properties"]!!.jsonObject["mode"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `toolResponse and textTurn and historySeed match BidiGenerateContent schema`() {
        val trJson = Json.parseToJsonElement(
            LiveWire.toolResponse(
                listOf(
                    LiveWire.LiveFunctionResponse(
                        id = "call_123",
                        name = "zara_flashlight",
                        response = buildJsonObject {
                            put("ok", true)
                            put("result", "Torch turned on")
                        },
                        scheduling = LiveWire.SCHEDULING_WHEN_IDLE,
                    ),
                ),
            ),
        ).jsonObject
        val fr = trJson["toolResponse"]!!.jsonObject["functionResponses"]!!.jsonArray.single().jsonObject
        assertEquals("call_123", fr["id"]?.jsonPrimitive?.contentOrNull)
        assertEquals("zara_flashlight", fr["name"]?.jsonPrimitive?.contentOrNull)
        assertEquals("WHEN_IDLE", fr["scheduling"]?.jsonPrimitive?.contentOrNull)
        assertEquals(true, fr["response"]!!.jsonObject["ok"]?.jsonPrimitive?.booleanOrNull)

        val turn = Json.parseToJsonElement(LiveWire.textTurn("Chrome poi NEET pdf download pannu"))
            .jsonObject["clientContent"]!!.jsonObject
        assertTrue(turn["turnComplete"]!!.jsonPrimitive.booleanOrNull == true)
        assertEquals(
            "Chrome poi NEET pdf download pannu",
            turn["turns"]!!.jsonArray.single().jsonObject["parts"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content,
        )

        val seed = LiveWire.historySeed(listOf("user" to "Hi", "assistant" to "Vanakkam!"))
        assertNotNull(seed)
        val seedObj = Json.parseToJsonElement(seed!!).jsonObject["clientContent"]!!.jsonObject
        assertEquals(false, seedObj["turnComplete"]!!.jsonPrimitive.booleanOrNull)
        assertEquals("model", seedObj["turns"]!!.jsonArray[1].jsonObject["role"]!!.jsonPrimitive.content)
    }

    @Test
    fun `parse extracts audio, transcripts, toolCall, toolCallCancellation, interactionStatus, and errors`() {
        val pcmB64 = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4))
        val multiFrame = """
            {
              "serverContent": {
                "modelTurn": {
                  "parts": [
                    {"inlineData": {"mimeType": "audio/pcm;rate=24000", "data": "$pcmB64"}},
                    {"inlineData": {"mimeType": "audio/pcm;rate=24000", "data": "$pcmB64"}}
                  ]
                },
                "inputTranscription": {"text": "open spotify", "finished": true},
                "outputTranscription": {"text": "Opening Spotify.", "finished": false},
                "turnComplete": true
              },
              "usageMetadata": {"totalTokenCount": 512}
            }
        """.trimIndent()
        val parsed = LiveWire.parse(multiFrame)
        assertEquals(2, parsed.count { it is LiveEvent.Audio })
        assertTrue(parsed.any { it is LiveEvent.Heard && it.text == "open spotify" && it.finished })
        assertTrue(parsed.any { it is LiveEvent.Spoken && it.text == "Opening Spotify." })
        assertTrue(parsed.contains(LiveEvent.TurnComplete))
        assertTrue(parsed.any { it is LiveEvent.Usage && it.totalTokens == 512 })

        val toolCallFrame = """
            {
              "toolCall": {
                "functionCalls": [
                  {
                    "id": "fc_99",
                    "name": "zara_whatsapp_send",
                    "args": {"recipient": "Amma", "message": "I am home"}
                  }
                ]
              },
              "interactionStatus": "IN_PROGRESS"
            }
        """.trimIndent()
        val toolEvents = LiveWire.parse(toolCallFrame)
        val tc = toolEvents.filterIsInstance<LiveEvent.ToolCalls>().single()
        assertEquals("fc_99", tc.calls.single().id)
        assertEquals("zara_whatsapp_send", tc.calls.single().name)
        assertEquals("Amma", tc.calls.single().args["recipient"]?.jsonPrimitive?.contentOrNull)
        assertTrue(toolEvents.any { it is LiveEvent.InteractionStatus && it.status == "IN_PROGRESS" })

        val cancelEvents = LiveWire.parse("""{"toolCallCancellation":{"ids":["fc_99","fc_100"]}}""")
        val cc = cancelEvents.filterIsInstance<LiveEvent.ToolCallCancellation>().single()
        assertEquals(listOf("fc_99", "fc_100"), cc.ids)

        val errEvents = LiveWire.parse(
            """{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","message":"Quota exceeded"}}""",
        )
        val err = errEvents.filterIsInstance<LiveEvent.ApiError>().single()
        assertEquals(429, err.code)
        assertEquals("RESOURCE_EXHAUSTED", err.status)
        assertEquals("Quota exceeded", err.message)

        assertEquals(listOf(LiveEvent.HeardPartial("open sp")), LiveWire.parse("""{"serverContent":{"interimInputTranscription":{"text":"open sp"}}}"""))
        assertEquals(listOf(LiveEvent.UserActivity(started = false)), LiveWire.parse("""{"voiceActivity":{"voiceActivityType":"ACTIVITY_END"}}"""))
        assertEquals(listOf(LiveEvent.GoAway(9500)), LiveWire.parse("""{"goAway":{"timeLeft":"9.5s"}}"""))
        assertTrue(LiveWire.parse("not json").single() is LiveEvent.Unknown)
        assertTrue(LiveWire.parse("{}").single() is LiveEvent.Unknown)
    }
}
