package com.aura.aura_ui.zara

import android.app.Application
import android.content.Intent
import android.provider.AlarmClock
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * End-to-end execution tests for [VoiceTaskExecutor], [VoiceSessionContext] echo/clarification
 * persistence, honest video search-only fallback when Accessibility is inactive, alarm label
 * hygiene, and security policy gating.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceTaskExecutorTest {

    private val app: Application
        get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        VoiceSessionContext.shared.clear()
        ZaraDiagnosticTracer.clearForTest()
    }

    @Test
    fun `clarification answer 7 AM resolves pending SET_ALARM and executes remainingTasks`() = runBlocking {
        val firstInput = "Set an alarm, and then open Settings"
        val u1 = VoiceIntelligenceEngine.analyze(firstInput, tamilConfigured = false)
        assertEquals(2, u1.subTasks.size)
        assertTrue(u1.clarificationRequired)

        val out1 = VoiceTaskExecutor.execute(
            context = app,
            understanding = u1,
            isActiveConversation = false,
            source = "voice",
        )
        assertTrue(out1.handled)
        assertNotNull(VoiceSessionContext.shared.peekPendingClarification())

        // Follow-up reply "7 AM" without repeating "alarm"
        val u2 = VoiceIntelligenceEngine.analyze("7 AM", contextSnapshot = VoiceSessionContext.shared.snapshot(), tamilConfigured = false)
        val out2 = VoiceTaskExecutor.execute(
            context = app,
            understanding = u2,
            isActiveConversation = true,
            source = "voice",
        )
        assertTrue(out2.handled)
        assertNull(VoiceSessionContext.shared.peekPendingClarification())

        val launched = generateSequence { shadowOf(app).nextStartedActivity }.toList()
        assertTrue("Expected SET_ALARM intent", launched.any { it.action == AlarmClock.ACTION_SET_ALARM })
        assertTrue("Expected remaining Settings task to execute", launched.any { it.action == android.provider.Settings.ACTION_SETTINGS })
    }

    @Test
    fun `SET_ALARM for tomorrow does not leak tomorrow as EXTRA_MESSAGE alarm label`() = runBlocking {
        val u = VoiceIntelligenceEngine.analyze("Set alarm tomorrow 6 AM", tamilConfigured = false)
        val out = VoiceTaskExecutor.execute(app, u, isActiveConversation = false, source = "voice")
        assertTrue(out.handled)
        val alarmIntent = shadowOf(app).nextStartedActivity
        assertNotNull(alarmIntent)
        assertEquals(AlarmClock.ACTION_SET_ALARM, alarmIntent.action)
        assertNull(alarmIntent.getStringExtra(AlarmClock.EXTRA_MESSAGE))
        assertNotEquals("tomorrow", alarmIntent.getStringExtra(AlarmClock.EXTRA_MESSAGE))
    }

    @Test
    fun `YouTube play without Accessibility honestly reports search results rather than claiming playback`() = runBlocking {
        val u = VoiceIntelligenceEngine.analyze("YouTube-la oru Tamil comedy video play pannu.", tamilConfigured = false)
        val out = VoiceTaskExecutor.execute(app, u, isActiveConversation = false, source = "voice")
        assertTrue(out.handled)
        assertTrue(out.toolResultSummary.contains("SEARCH_ONLY") || out.toolResultSummary.contains("FAILED"))
        val snap = VoiceSessionContext.shared.snapshot()
        assertEquals("Tamil comedy video", snap.lastVideoQuery)
    }

    @Test
    fun `Indha video play pannu without screen or history asks clarifying question`() = runBlocking {
        val u = VoiceIntelligenceEngine.analyze("Indha video open panni play pannu.", tamilConfigured = false)
        val out = VoiceTaskExecutor.execute(app, u, isActiveConversation = false, source = "voice")
        assertTrue(out.handled)
        assertNotNull(VoiceSessionContext.shared.peekPendingClarification())
    }

    @Test
    fun `Google Pay open voice command is blocked by SensitivePolicy`() = runBlocking {
        val u = VoiceIntelligenceEngine.analyze("Google Pay open pannu", tamilConfigured = false)
        val out = VoiceTaskExecutor.execute(app, u, isActiveConversation = false, source = "voice")
        assertTrue(out.handled)
        assertTrue(out.replyText.contains("security policy", ignoreCase = true) || out.errors.any { it.startsWith("policy_blocked") })
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun `acoustic echo filter never drops Yes No Tamil confirmations or short clarification answers`() {
        val spoken = "Which song would you like me to play? Say yes or tell me the name."
        assertFalse(VoiceSessionContext.isLikelyEchoContamination("Yes", spoken, hasPendingClarification = false))
        assertFalse(VoiceSessionContext.isLikelyEchoContamination("No", spoken, hasPendingClarification = false))
        assertFalse(VoiceSessionContext.isLikelyEchoContamination("ஆமா", spoken, hasPendingClarification = false))
        assertFalse(VoiceSessionContext.isLikelyEchoContamination("இல்ல", spoken, hasPendingClarification = false))
        assertFalse(VoiceSessionContext.isLikelyEchoContamination("Continue", spoken, hasPendingClarification = false))
        assertFalse(VoiceSessionContext.isLikelyEchoContamination("Seri", spoken, hasPendingClarification = false))
        assertFalse(VoiceSessionContext.isLikelyEchoContamination("7 AM", "What time should I set the alarm for?", hasPendingClarification = true))
        assertTrue(
            VoiceSessionContext.isLikelyEchoContamination(
                "Which song would you like me to play",
                spoken,
                hasPendingClarification = false,
            ),
        )
    }

    @Test
    fun `buildContextAugmentedUserInput enriches both initial and anaphoric conversational turns`() {
        val ctx = VoiceSessionContext(clockMs = { 5_000L })
        ctx.recordUserTurn("Explain gravity")
        ctx.recordAssistantTurn("Gravity pulls objects with mass together.")
        val snap = ctx.snapshot()
        val u = VoiceIntelligenceEngine.analyze("Enakku puriyala explain pannu", contextSnapshot = snap)
        val augmented = VoiceTaskExecutor.buildContextAugmentedUserInput(u.finalTranscript, u, snap)
        assertTrue(augmented.contains("[Active context:"))
        assertTrue(augmented.contains("Gravity pulls objects"))
    }
}
