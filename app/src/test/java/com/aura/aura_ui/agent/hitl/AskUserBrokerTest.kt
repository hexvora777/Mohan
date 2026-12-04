package com.aura.aura_ui.agent.hitl

import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AskUserBrokerTest {

    private lateinit var broker: AskUserBroker

    @Before fun fresh() { broker = AskUserBroker() }

    @Test fun `ask publishes the pending question for the UI`() = runTest {
        val job = async { broker.ask("Which size?", listOf("128 GB", "256 GB"), timeoutMs = 5_000) }
        val pending = broker.pending.value ?: run {
            // ask() suspends before we observe — give it a tick
            kotlinx.coroutines.yield()
            broker.pending.value
        }
        checkNotNull(pending)
        assertEquals("Which size?", pending.question)
        assertEquals(listOf("128 GB", "256 GB"), pending.options)
        broker.answer(pending.id, "256 GB")
        assertEquals(AskUserAnswer.Answered("256 GB"), job.await())
    }

    @Test fun `answer resolves ask and clears pending`() = runTest {
        val job = async { broker.ask("Color?", listOf("Black", "White"), timeoutMs = 5_000) }
        kotlinx.coroutines.yield()
        val id = broker.pending.value!!.id
        assertTrue(broker.answer(id, "Black"))
        assertEquals(AskUserAnswer.Answered("Black"), job.await())
        assertNull(broker.pending.value)
    }

    @Test fun `a locked phone cannot answer, and the question waits for the unlock`() = runTest {
        var locked = true
        broker.isLocked = { locked }
        val job = async { broker.ask("Send it?", listOf("Allow", "Deny"), timeoutMs = 5_000) }
        kotlinx.coroutines.yield()
        val id = broker.pending.value!!.id
        assertFalse(broker.answer(id, "Allow"))
        locked = false
        assertTrue(broker.answer(id, "Allow"))
        assertEquals(AskUserAnswer.Answered("Allow"), job.await())
    }

    @Test fun `answer with a stale id is rejected`() = runTest {
        val job = async { broker.ask("Color?", emptyList(), timeoutMs = 5_000) }
        kotlinx.coroutines.yield()
        assertFalse(broker.answer("wrong-id", "Black"))
        val id = broker.pending.value!!.id
        broker.answer(id, "White")
        assertEquals(AskUserAnswer.Answered("White"), job.await())
    }

    @Test fun `dismiss resolves ask with Dismissed`() = runTest {
        val job = async { broker.ask("Which one?", listOf("A", "B"), timeoutMs = 5_000) }
        kotlinx.coroutines.yield()
        broker.dismiss(broker.pending.value!!.id)
        assertEquals(AskUserAnswer.Dismissed, job.await())
        assertNull(broker.pending.value)
    }

    @Test fun `ask times out to Timeout and clears pending`() = runTest {
        val result = broker.ask("Anyone there?", emptyList(), timeoutMs = 50)
        assertEquals(AskUserAnswer.Timeout, result)
        assertNull(broker.pending.value)
    }

    @Test fun `a second concurrent ask fails fast instead of clobbering the first`() = runTest {
        val first = async { broker.ask("First?", emptyList(), timeoutMs = 5_000) }
        kotlinx.coroutines.yield()
        val second = broker.ask("Second?", emptyList(), timeoutMs = 5_000)
        assertEquals(AskUserAnswer.Busy, second)
        broker.answer(broker.pending.value!!.id, "ok")
        assertEquals(AskUserAnswer.Answered("ok"), first.await())
    }

    @Test fun `cancelAll resolves pending ask with Dismissed`() = runTest {
        val job = async { broker.ask("Proceed?", listOf("Yes", "No"), timeoutMs = 5_000) }
        kotlinx.coroutines.yield()
        broker.cancelAll()
        assertEquals(AskUserAnswer.Dismissed, job.await())
    }

    @Test fun `QuestionSpeechFormatter speaks one send confirmation question without enumerating button options`() {
        val pending = PendingQuestion(
            id = "q1",
            question = "To Amma in WhatsApp:\n\n“I'll reach in 10 mins”\n\nSend it?",
            options = listOf("Send", "Edit", "Cancel"),
        )
        val tamilSpeech = QuestionSpeechFormatter.format(pending, prefersTamil = true)
        assertTrue(tamilSpeech, tamilSpeech.endsWith("இந்த மெசேஜை அனுப்பவா?"))
        assertFalse(tamilSpeech, tamilSpeech.contains("Edit"))
        assertFalse(tamilSpeech, tamilSpeech.contains("Cancel"))
        assertFalse(tamilSpeech, tamilSpeech.contains("சொல்லுங்கள்"))

        val englishSpeech = QuestionSpeechFormatter.format(pending, prefersTamil = false)
        assertTrue(englishSpeech, englishSpeech.endsWith("Should I send this message?"))
        assertFalse(englishSpeech, englishSpeech.contains("Edit"))
        assertFalse(englishSpeech, englishSpeech.contains("Cancel"))
        assertFalse(englishSpeech, englishSpeech.contains("You can say"))

        val choice = PendingQuestion("q2", "Which Amma?", listOf("Amma Mobile", "Amma Home"))
        val choiceSpeech = QuestionSpeechFormatter.format(choice, prefersTamil = false)
        assertTrue(choiceSpeech, "Amma Mobile" in choiceSpeech && "Amma Home" in choiceSpeech)
    }

    @Test fun `pending action lifecycle tracks confirm, execute, verify, complete and blocks duplicate or expired confirms`() {
        val record = broker.beginAction(
            threadId = "t1",
            actionType = "SEND_MESSAGE",
            recipient = "Monisha sis",
            targetApp = "WhatsApp",
            messageContent = "Happy birthday",
            selectedTool = "zara_whatsapp_send",
            ttlMs = 10_000L,
        )
        assertEquals(PendingActionStatus.PENDING_CONFIRMATION, broker.actionState.value?.status)
        assertNotNull(broker.markActionConfirmed(record.requestId))
        assertEquals(PendingActionStatus.CONFIRMED, broker.actionState.value?.status)
        // Duplicate confirm cannot re-fire already confirmed action
        assertNull(broker.markActionConfirmed(record.requestId))
        assertNotNull(broker.markActionExecuting(record.requestId))
        assertEquals(PendingActionStatus.EXECUTING, broker.actionState.value?.status)
        broker.markActionVerifying(record.requestId)
        assertEquals(PendingActionStatus.VERIFYING, broker.actionState.value?.status)
        broker.markActionCompleted("whatsapp_send_verified_ui", record.requestId)
        assertEquals(PendingActionStatus.COMPLETED, broker.actionState.value?.status)
        assertEquals("whatsapp_send_verified_ui", broker.actionState.value?.verificationResult)

        // Expired and denied paths
        val expired = broker.beginAction("t2", "SEND_MESSAGE", "Amma", "WhatsApp", "Hi", "zara_whatsapp_send", ttlMs = -1L)
        assertNull(broker.markActionConfirmed(expired.requestId))
        assertEquals(PendingActionStatus.EXPIRED, broker.actionState.value?.status)

        val denied = broker.beginAction("t3", "SEND_MESSAGE", "Amma", "WhatsApp", "Hi", "zara_whatsapp_send", ttlMs = 10_000L)
        broker.markActionDenied(denied.requestId)
        assertEquals(PendingActionStatus.DENIED, broker.actionState.value?.status)
    }
}
