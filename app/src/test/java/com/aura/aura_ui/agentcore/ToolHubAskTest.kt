package com.aura.aura_ui.agentcore

import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.serialization.JSONObject
import ai.koog.serialization.kotlinx.toKoogJSONObject
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Step 2 of fix-safety-approvals: a card nobody answered is not a decline. */
class ToolHubAskTest {

    private val calls = mutableListOf<JsonObject>()

    private val phone = object : ToolSource {
        override val id = "phone"
        override suspend fun list() = listOf(
            ToolSpec(
                ToolDescriptor("tap", "Tap.", listOf(ToolParameterDescriptor("som_id", "Element id.", ToolParameterType.Integer)), emptyList()),
                ToolRisk.COMMIT, ToolOrigin.PHONE, ToolHub.SCREEN, Origin.SCREEN,
            ),
        )
        override suspend fun call(name: String, args: JsonObject, turn: TurnState): SourceResult {
            calls += args
            return SourceResult("tapped")
        }
    }

    /** A tap through the hub, with the card answered [answer] (null: nobody answered). */
    private fun tap(answer: String?): ToolOutcome = runBlocking {
        val broker = UserBroker { _, _, _ -> Result.success(answer) }
        val hub = ToolHub(sources = { listOf(phone) }, broker = broker).apply { refresh() }
        @Suppress("UNCHECKED_CAST")
        val tool = hub.registry(TurnState("t", RunMode.FOREGROUND, sink = {})).getTool("tap") as Tool<JSONObject, ToolOutcome>
        tool.execute(buildJsonObject { put("som_id", 3) }.toKoogJSONObject())
    }

    @Test
    fun `no answer tells the model nobody answered and runs nothing`() {
        val out = tap(null)
        assertTrue(out.isError)
        assertEquals(SafetyGate.NO_ANSWER, out.text)
        assertEquals(0, calls.size)
    }

    @Test
    fun `Deny is a decline`() {
        val out = tap(UserBroker.DENY)
        assertEquals(SafetyGate.DECLINED, out.text)
        assertEquals(0, calls.size)
    }

    @Test
    fun `Allow runs the step`() {
        val out = tap(UserBroker.ALLOW)
        assertTrue(out.text, !out.isError && "tapped" in out.text)
        assertEquals(1, calls.size)
    }

    @Test
    fun `UserBroker answer classifiers handle English, Tanglish, and Tamil send, edit, and cancel cleanly`() {
        for (ok in listOf("allow", "Allow.", "approve", "send", "Send", "send it", "yes", "ok", "anuppu", "seri", "அனுப்பு", "சரி", "ஆமா")) {
            assertTrue("expected approval for '$ok'", UserBroker.isApproval(ok))
        }
        for (no in listOf("cancel", "Cancel.", "deny", "don't allow", "don't send", "no", "vendam", "இல்ல", "வேண்டாம்")) {
            assertFalse("must not approve '$no'", UserBroker.isApproval(no))
            assertTrue("expected decline for '$no'", UserBroker.isDecline(no))
        }
        for (ed in listOf("Edit", "edit", "change", "changes", "maathu", "மாத்து")) {
            assertFalse("must not approve '$ed'", UserBroker.isApproval(ed))
            assertTrue("expected edit for '$ed'", UserBroker.isEdit(ed))
        }
    }

    @Test
    fun `propose_action asks with 3 options for AI suggestions, honors lowercase send without double card, and handles Edit and Cancel`() = runBlocking {
        val waCalls = mutableListOf<JsonObject>()
        val waSource = object : ToolSource {
            override val id = "native"
            override suspend fun list() = listOf(
                ToolSpec(
                    ToolDescriptor(
                        "zara_whatsapp_send",
                        "Send WhatsApp.",
                        listOf(
                            ToolParameterDescriptor("recipient", "to", ToolParameterType.String),
                            ToolParameterDescriptor("message", "msg", ToolParameterType.String),
                        ),
                        emptyList(),
                    ),
                    ToolRisk.COMMIT,
                    ToolOrigin.NATIVE,
                    ToolHub.CORE,
                    null,
                ),
            )
            override suspend fun call(name: String, args: JsonObject, turn: TurnState): SourceResult {
                waCalls += args
                return SourceResult("Sent WhatsApp.")
            }
        }

        val prompts = mutableListOf<Pair<String, List<String>>>()
        val answers = ArrayDeque(listOf("send", "Edit", "Be there in 5", "Cancel"))
        val broker = UserBroker { _, q, opts ->
            prompts += q to opts
            Result.success(answers.removeFirstOrNull())
        }
        val hub = ToolHub(
            sources = { listOf(waSource) },
            broker = broker,
            settings = { SafetySettings(mode = ApprovalMode.HANDS_FREE) },
        ).apply { refresh() }
        val turn = TurnState("t-ai", RunMode.FOREGROUND, sink = {})
        val reg = hub.registry(turn)
        @Suppress("UNCHECKED_CAST")
        val propose = reg.getTool(SafetyGate.PROPOSE_ACTION) as Tool<JSONObject, ToolOutcome>
        @Suppress("UNCHECKED_CAST")
        val waSend = reg.getTool("zara_whatsapp_send") as Tool<JSONObject, ToolOutcome>

        // 1. Direct owner-dictated WhatsApp send in HANDS_FREE skips confirmation card completely.
        val directOut = waSend.execute(
            buildJsonObject {
                put("recipient", "Amma")
                put("message", "Coming home now")
            }.toKoogJSONObject(),
        )
        assertTrue(directOut.text, !directOut.isError)
        assertEquals(0, prompts.size)

        // 2. AI-suggested reply shows exact 3 short options [Send, Edit, Cancel] and lowercase "send" approves without a second card.
        val suggestedOut = propose.execute(
            buildJsonObject {
                put("app", "WhatsApp")
                put("to", "Amma")
                put("message", "I will reach by 7 PM")
                put("suggested_by_ai", true)
            }.toKoogJSONObject(),
        )
        assertTrue(suggestedOut.text, !suggestedOut.isError && "Approved" in suggestedOut.text)
        assertEquals(1, prompts.size)
        assertEquals(listOf("Send", "Edit", "Cancel"), prompts[0].second)

        val approvedSendOut = waSend.execute(
            buildJsonObject {
                put("recipient", "Amma")
                put("message", "I will reach by 7 PM")
            }.toKoogJSONObject(),
        )
        assertTrue(approvedSendOut.text, !approvedSendOut.isError)
        assertEquals(1, prompts.size) // Never asks a second time!
        assertEquals(2, waCalls.size)

        // 3. Selecting "Edit" asks follow-up for new message text and grants edited message.
        val editOut = propose.execute(
            buildJsonObject {
                put("app", "WhatsApp")
                put("to", "Amma")
                put("message", "Draft 1")
                put("suggested_by_ai", true)
            }.toKoogJSONObject(),
        )
        assertTrue(editOut.text, !editOut.isError && "Be there in 5" in editOut.text)
        assertEquals(3, prompts.size)
        assertEquals(emptyList<String>(), prompts[2].second)

        // 4. Selecting "Cancel" declines cleanly.
        val cancelOut = propose.execute(
            buildJsonObject {
                put("app", "WhatsApp")
                put("to", "Amma")
                put("message", "Draft 2")
                put("suggested_by_ai", true)
            }.toKoogJSONObject(),
        )
        assertTrue(cancelOut.isError)
        assertEquals(SafetyGate.DECLINED, cancelOut.text)
    }
}
