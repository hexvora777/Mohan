package com.aura.aura_ui.overlay

import com.aura.aura_ui.agent.hitl.AskUserBroker
import com.aura.aura_ui.agent.hitl.PendingActionStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pure-JVM regression tests covering movable Voice Waveform Pill positioning, safe system-bar /
 * cutout / IME / composer clamping, rotation & DPI recalculation, swipeable Floating Card
 * thresholds, persistence across restarts, and complete decoupling from voice/AI/confirmation state.
 */
class ZaraOverlayMovableTest {

    private class FakeStore : ZaraOverlayController.KeyValueStore {
        val floats = mutableMapOf<String, Float>()
        val bools = mutableMapOf<String, Boolean>()
        override fun getFloat(key: String, default: Float): Float = floats[key] ?: default
        override fun getBoolean(key: String, default: Boolean): Boolean = bools[key] ?: default
        override fun putFloat(key: String, value: Float) { floats[key] = value }
        override fun putBoolean(key: String, value: Boolean) { bools[key] = value }
    }

    private lateinit var store: FakeStore

    @Before
    fun setUp() {
        store = FakeStore()
        ZaraOverlayController.resetForTest(store)
    }

    @Test
    fun `safe frame clamps all corners and edges strictly inside cutouts and system bars`() {
        val screenW = 1260
        val screenH = 2800
        val insets = ZaraOverlayGeometry.InsetsPx(left = 0, top = 110, right = 0, bottom = 126)
        val viewW = 900
        val viewH = 180
        val margin = 24

        val frame = ZaraOverlayGeometry.computeSafeFrame(screenW, screenH, insets, viewW, viewH, margin)
        assertEquals(24, frame.minX)
        assertEquals(1260 - 24 - 900, frame.maxX)
        assertEquals(110 + 24, frame.minY)
        assertEquals(2800 - 126 - 24 - 180, frame.maxY)

        // Dragging past top-left, top-right, bottom-left, bottom-right clamps safely inside screen
        val tl = ZaraOverlayGeometry.clampDragPosition(400, 500, -1000f, -1000f, frame)
        assertEquals(frame.minX to frame.minY, tl)

        val br = ZaraOverlayGeometry.clampDragPosition(400, 500, 5000f, 5000f, frame)
        assertEquals(frame.maxX to frame.maxY, br)
    }

    @Test
    fun `rotation and display resolution changes recalculate coordinates inside new safe frame`() {
        val portraitInsets = ZaraOverlayGeometry.InsetsPx(top = 100, bottom = 120)
        val portraitFrame = ZaraOverlayGeometry.computeSafeFrame(1260, 2800, portraitInsets, 500, 160, 24)
        // Pin at right-bottom corner (1.0f, 1.0f) in portrait, top-left (0.0f, 0.25f) in landscape
        ZaraOverlayController.setOrientation(false)
        ZaraOverlayController.commitManualPosition(null, 1.0f, 1.0f, landscape = false)

        // Simulate landscape with cutout on left bezel and nav on right
        val landscapeInsets = ZaraOverlayGeometry.InsetsPx(left = 96, top = 0, right = 120, bottom = 32)
        val landscapeFrame = ZaraOverlayGeometry.computeSafeFrame(2800, 1260, landscapeInsets, 500, 160, 24)
        val (nx, ny) = ZaraOverlayGeometry.toNormalized(landscapeFrame.maxX, landscapeFrame.minY, landscapeFrame)
        ZaraOverlayController.commitManualPosition(null, nx, ny, landscape = true)

        ZaraOverlayController.setOrientation(true)
        val uiLand = ZaraOverlayController.state.value
        val resolvedLand = ZaraOverlayGeometry.resolvePillPosition(
            screenW = 2800,
            screenH = 1260,
            systemInsets = landscapeInsets,
            viewW = 500,
            viewH = 160,
            marginPx = 24,
            normX = uiLand.activeNormX,
            normY = uiLand.activeNormY,
        )
        assertEquals(landscapeFrame.maxX, resolvedLand.x)
        assertEquals(landscapeFrame.minY, resolvedLand.y)

        // Display size / resolution scales down (e.g., 1080x2400) in portrait -> still fits safely
        ZaraOverlayController.setOrientation(false)
        val scaledFrame = ZaraOverlayGeometry.computeSafeFrame(1080, 2400, ZaraOverlayGeometry.InsetsPx(top = 80, bottom = 96), 450, 140, 20)
        val scaledResolved = ZaraOverlayGeometry.resolvePillPosition(
            screenW = 1080,
            screenH = 2400,
            systemInsets = ZaraOverlayGeometry.InsetsPx(top = 80, bottom = 96),
            viewW = 450,
            viewH = 140,
            marginPx = 20,
            normX = ZaraOverlayController.state.value.activeNormX,
            normY = ZaraOverlayController.state.value.activeNormY,
        )
        assertEquals(scaledFrame.maxX, scaledResolved.x)
        assertEquals(scaledFrame.maxY, scaledResolved.y)
        assertEquals(portraitFrame.minX, 24)
    }

    @Test
    fun `keyboard opening lifts pill safely and closing restores user position`() {
        val insets = ZaraOverlayGeometry.InsetsPx(top = 96, bottom = 120)
        ZaraOverlayController.commitManualPosition(null, 0.5f, 0.95f, landscape = false)
        val userPos = ZaraOverlayGeometry.resolvePillPosition(
            screenW = 1260,
            screenH = 2800,
            systemInsets = insets,
            viewW = 900,
            viewH = 180,
            marginPx = 24,
            normX = 0.5f,
            normY = 0.95f,
            imeBottomInsetPx = 0,
        )
        assertFalse(userPos.shiftedForIme)

        val imeRect = ZaraOverlayGeometry.RectPx(0, 1850, 1260, 2800)
        val withIme = ZaraOverlayGeometry.resolvePillPosition(
            screenW = 1260,
            screenH = 2800,
            systemInsets = insets,
            viewW = 900,
            viewH = 180,
            marginPx = 24,
            normX = 0.5f,
            normY = 0.95f,
            imeBottomInsetPx = 950,
            imeRect = imeRect,
        )
        assertTrue(withIme.shiftedForIme)
        assertTrue("Pill bottom (${withIme.y + 180}) must clear IME top (${imeRect.top})", withIme.y + 180 <= imeRect.top - 24)

        val afterImeClosed = ZaraOverlayGeometry.resolvePillPosition(
            screenW = 1260,
            screenH = 2800,
            systemInsets = insets,
            viewW = 900,
            viewH = 180,
            marginPx = 24,
            normX = 0.5f,
            normY = 0.95f,
            imeBottomInsetPx = 0,
        )
        assertEquals(userPos.x, afterImeClosed.x)
        assertEquals(userPos.y, afterImeClosed.y)
    }

    @Test
    fun `smart avoidance clears WhatsApp composer without jumping when user manually pinned`() {
        val insets = ZaraOverlayGeometry.InsetsPx(top = 96, bottom = 120)
        val waComposer = ZaraOverlayGeometry.Obstacle(
            rect = ZaraOverlayGeometry.RectPx(40, 2400, 1080, 2580),
            kind = ZaraOverlayGeometry.ObstacleKind.COMPOSER,
        )
        val autoAvoided = ZaraOverlayGeometry.resolvePillPosition(
            screenW = 1260,
            screenH = 2800,
            systemInsets = insets,
            viewW = 900,
            viewH = 180,
            marginPx = 24,
            normX = 0.5f,
            normY = 0.92f,
            obstacles = listOf(waComposer),
            smartAvoidanceEnabled = true,
            respectManualPin = false,
        )
        assertTrue(autoAvoided.shiftedForObstacle)
        assertTrue("Pill should nudge cleanly above WhatsApp composer", autoAvoided.y + 180 <= waComposer.rect.top - 24)

        val pinned = ZaraOverlayGeometry.resolvePillPosition(
            screenW = 1260,
            screenH = 2800,
            systemInsets = insets,
            viewW = 900,
            viewH = 180,
            marginPx = 24,
            normX = 0.5f,
            normY = 0.92f,
            obstacles = listOf(waComposer),
            smartAvoidanceEnabled = true,
            respectManualPin = true,
        )
        assertFalse("Must not aggressively jump away when user manually pinned", pinned.shiftedForObstacle)
    }

    @Test
    fun `horizontal swipe thresholds dismiss left or right on flick or distance while ignoring taps`() {
        val cardW = 1000f
        val minDist = 110f

        // Tap / tiny jitter -> do NOT dismiss even with velocity noise
        assertFalse(ZaraOverlayGeometry.evaluateHorizontalSwipe(25f, 1500f, cardW, minDist).dismiss)
        // Partial drag released gently -> spring back
        assertFalse(ZaraOverlayGeometry.evaluateHorizontalSwipe(-220f, -150f, cardW, minDist).dismiss)
        // Left distance dismiss
        val left = ZaraOverlayGeometry.evaluateHorizontalSwipe(-380f, -200f, cardW, minDist)
        assertTrue(left.dismiss)
        assertEquals(ZaraOverlayGeometry.SwipeDirection.LEFT, left.direction)
        // Right velocity flick dismiss
        val right = ZaraOverlayGeometry.evaluateHorizontalSwipe(160f, 1100f, cardW, minDist)
        assertTrue(right.dismiss)
        assertEquals(ZaraOverlayGeometry.SwipeDirection.RIGHT, right.direction)
    }

    @Test
    fun `visual configuration persists cleanly across simulated app restart`() {
        ZaraOverlayController.commitManualPosition(null, 0.18f, 0.27f, landscape = false)
        ZaraOverlayController.commitManualPosition(null, 0.84f, 0.62f, landscape = true)
        ZaraOverlayController.setCompactMode(null, true)
        ZaraOverlayController.setFloatingCardsEnabled(null, false)
        ZaraOverlayController.setFloatingCardExpanded(null, true)
        ZaraOverlayController.setFloatingCardAtTop(null, false)
        ZaraOverlayController.setSmartAvoidanceEnabled(null, false)

        // Simulate cold process restart keeping the same backing SharedPreferences store
        ZaraOverlayController.hydrateFromStore(store, force = true)
        val restored = ZaraOverlayController.state.value
        assertEquals(0.18f, restored.portraitNormX, 0.001f)
        assertEquals(0.27f, restored.portraitNormY, 0.001f)
        assertEquals(0.84f, restored.landscapeNormX, 0.001f)
        assertEquals(0.62f, restored.landscapeNormY, 0.001f)
        assertTrue(restored.compactMode)
        assertFalse(restored.floatingCardsEnabled)
        assertTrue(restored.floatingCardExpanded)
        assertFalse(restored.floatingCardAtTop)
        assertFalse(restored.smartAvoidanceEnabled)
    }

    @Test
    fun `hiding pill or swiping cards never cancels pending confirmation or AI state`() = runBlocking {
        val broker = AskUserBroker.shared
        broker.beginAction(
            threadId = "t1",
            actionType = "WHATSAPP_SEND",
            recipient = "Monisha",
            targetApp = "WhatsApp",
            messageContent = "Naan evening 6 manikku varren",
            selectedTool = "zara_whatsapp_send",
        )
        val askDeferred = CompletableDeferred<Boolean>()
        val waiter = launch {
            broker.ask("Send message to Monisha?", listOf("Send", "Cancel"), timeoutMs = 5_000L)
            askDeferred.complete(true)
        }
        // Wait briefly for pending question to publish
        delay(50L)
        val pending = broker.pending.value
        assertNotNull(pending)

        // Visually swipe away both QuestionCard and a response card + hide Pill + enable Compact
        ZaraOverlayController.setPillHiddenByUser(true)
        ZaraOverlayController.setCompactMode(null, true)
        ZaraOverlayController.dismissQuestionCardVisually(pending!!.id)
        ZaraOverlayController.dismissFloatingCard("msg:42", "Prepared WhatsApp")

        assertTrue(ZaraOverlayController.isCardDismissed("msg:42"))
        assertEquals(pending.id, ZaraOverlayController.state.value.dismissedQuestionId)
        assertNotNull("Pending confirmation MUST stay intact after card swipe", broker.pending.value)
        assertFalse("AskUserBroker must NOT resolve as Dismissed on visual swipe", askDeferred.isCompleted)
        assertEquals(PendingActionStatus.PENDING_CONFIRMATION, broker.actionState.value?.status)

        // Restore card via Undo/Show
        ZaraOverlayController.restoreLastDismissedCard()
        assertFalse(ZaraOverlayController.isCardDismissed("msg:42"))

        // Clean up broker waiter
        broker.answer(pending.id, "Send")
        waiter.join()
        assertNull(broker.pending.value)
    }

    @Test
    fun `overlay recovery defaults enable safe movable pill swipe cards and non-top card dock`() {
        val defaults = ZaraOverlayController.UiState()
        assertTrue(defaults.movablePillEnabled)
        assertTrue(defaults.swipeCardsEnabled)
        assertFalse("Top dock default risks Vivo notch/statusStrip collision", defaults.floatingCardAtTop)
        assertEquals(ZaraOverlayGeometry.DEFAULT_NORM_Y, defaults.portraitNormY, 0.001f)
        assertTrue(defaults.portraitNormY >= 0.90f)
    }

    @Test
    fun `resolvePillWindowWidthPx bounds width safely across compact normal and inline fallback modes`() {
        val insets = ZaraOverlayGeometry.InsetsPx()
        val compact = ZaraOverlayGeometry.resolvePillWindowWidthPx(
            screenW = 1080,
            systemInsets = insets,
            marginPx = 18,
            density = 3f,
            compactMode = true,
            hasInlineAuxiliaryCard = false,
        )
        assertEquals(630, compact)

        val expanded = ZaraOverlayGeometry.resolvePillWindowWidthPx(
            screenW = 1080,
            systemInsets = insets,
            marginPx = 18,
            density = 3f,
            compactMode = false,
            hasInlineAuxiliaryCard = false,
        )
        assertEquals(1044, expanded)

        val fallbackCard = ZaraOverlayGeometry.resolvePillWindowWidthPx(
            screenW = 1440,
            systemInsets = insets,
            marginPx = 18,
            density = 3f,
            compactMode = true,
            hasInlineAuxiliaryCard = true,
        )
        assertEquals(1404, fallbackCard)
    }
}
