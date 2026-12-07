package com.aura.aura_ui.overlay

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure-JVM coordinate, safe-area, obstacle-avoidance, and gesture math for the
 * movable ZARA Voice Waveform Pill and Floating Cards.
 *
 * All coordinates are expressed in physical display pixels matching
 * `ScreenGeometry.realSizePx` and `AccessibilityNodeInfo.getBoundsInScreen()`.
 */
object ZaraOverlayGeometry {

    data class RectPx(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)

        fun intersectionArea(other: RectPx): Long {
            val l = maxOf(left, other.left)
            val t = maxOf(top, other.top)
            val r = minOf(right, other.right)
            val b = minOf(bottom, other.bottom)
            if (r <= l || b <= t) return 0L
            return (r - l).toLong() * (b - t).toLong()
        }
    }

    data class InsetsPx(
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0,
    )

    enum class ObstacleKind { IME, COMPOSER, ACTION_BUTTON }

    data class Obstacle(
        val rect: RectPx,
        val kind: ObstacleKind,
    )

    data class SafeFrame(
        val minX: Int,
        val maxX: Int,
        val minY: Int,
        val maxY: Int,
    ) {
        val spanX: Int get() = (maxX - minX).coerceAtLeast(0)
        val spanY: Int get() = (maxY - minY).coerceAtLeast(0)
    }

    data class ResolvedPosition(
        val x: Int,
        val y: Int,
        val shiftedForIme: Boolean,
        val shiftedForObstacle: Boolean,
    )

    enum class SwipeDirection { LEFT, RIGHT }

    data class SwipeOutcome(
        val dismiss: Boolean,
        val direction: SwipeDirection? = null,
    )

    /** Default normalized anchor (horizontally centered, bottom-docked clear of navigation bars). */
    const val DEFAULT_NORM_X = 0.5f
    const val DEFAULT_NORM_Y = 0.96f

    /** Compute explicit non-zero window width in pixels for the Voice Waveform Pill. */
    fun resolvePillWindowWidthPx(
        screenW: Int,
        systemInsets: InsetsPx,
        marginPx: Int,
        density: Float,
        compactMode: Boolean,
        hasInlineAuxiliaryCard: Boolean = false,
    ): Int {
        val d = density.coerceAtLeast(1f)
        val avail = (screenW - systemInsets.left - systemInsets.right - marginPx * 2)
            .coerceAtLeast(minOf(screenW, (200f * d).roundToInt()))
        val maxTarget = when {
            compactMode && !hasInlineAuxiliaryCard -> (210f * d).roundToInt()
            hasInlineAuxiliaryCard -> (480f * d).roundToInt()
            else -> (360f * d).roundToInt()
        }
        return minOf(avail, maxTarget).coerceAtLeast(minOf(screenW.coerceAtLeast(1), 160))
    }

    /** Compute usable window-origin `(x, y)` bounds for a window of size `(viewW, viewH)`. */
    fun computeSafeFrame(
        screenW: Int,
        screenH: Int,
        systemInsets: InsetsPx,
        viewW: Int,
        viewH: Int,
        marginPx: Int = 0,
    ): SafeFrame {
        if (screenW <= 0 || screenH <= 0) return SafeFrame(0, 0, 0, 0)
        val minX = (systemInsets.left + marginPx).coerceIn(0, screenW)
        val maxRight = (screenW - systemInsets.right - marginPx).coerceAtLeast(minX)
        val maxX = (maxRight - viewW.coerceAtLeast(0)).coerceAtLeast(minX)

        val minY = (systemInsets.top + marginPx).coerceIn(0, screenH)
        val maxBottom = (screenH - systemInsets.bottom - marginPx).coerceAtLeast(minY)
        val maxY = (maxBottom - viewH.coerceAtLeast(0)).coerceAtLeast(minY)
        return SafeFrame(minX = minX, maxX = maxX, minY = minY, maxY = maxY)
    }

    /** Convert normalized `(normX, normY)` within [SafeFrame] back to clamped top-left pixels. */
    fun fromNormalized(
        normX: Float,
        normY: Float,
        frame: SafeFrame,
    ): Pair<Int, Int> {
        val nx = normX.coerceIn(0f, 1f)
        val ny = normY.coerceIn(0f, 1f)
        val x = (frame.minX + nx * frame.spanX).roundToInt().coerceIn(frame.minX, frame.maxX)
        val y = (frame.minY + ny * frame.spanY).roundToInt().coerceIn(frame.minY, frame.maxY)
        return x to y
    }

    /** Convert current window top-left pixels `(x, y)` to normalized `[0f..1f]` anchor fractions. */
    fun toNormalized(
        x: Int,
        y: Int,
        frame: SafeFrame,
    ): Pair<Float, Float> {
        val nx = if (frame.spanX <= 0) DEFAULT_NORM_X else ((x - frame.minX).toFloat() / frame.spanX).coerceIn(0f, 1f)
        val ny = if (frame.spanY <= 0) DEFAULT_NORM_Y else ((y - frame.minY).toFloat() / frame.spanY).coerceIn(0f, 1f)
        return nx to ny
    }

    /** Compute clamped drag destination directly from display-space raw pointer delta (jitter-free). */
    fun clampDragPosition(
        dragStartWinX: Int,
        dragStartWinY: Int,
        dragDeltaX: Float,
        dragDeltaY: Float,
        frame: SafeFrame,
    ): Pair<Int, Int> {
        val rawX = dragStartWinX + dragDeltaX.roundToInt()
        val rawY = dragStartWinY + dragDeltaY.roundToInt()
        return rawX.coerceIn(frame.minX, frame.maxX) to rawY.coerceIn(frame.minY, frame.maxY)
    }

    /**
     * Resolve safe `(x, y)` for the Voice Waveform Pill given user preference, IME clearance,
     * and visible UI obstacles (message composers / send buttons) without aggressive jumping.
     */
    fun resolvePillPosition(
        screenW: Int,
        screenH: Int,
        systemInsets: InsetsPx,
        viewW: Int,
        viewH: Int,
        marginPx: Int,
        normX: Float,
        normY: Float,
        imeBottomInsetPx: Int = 0,
        imeRect: RectPx? = null,
        obstacles: List<Obstacle> = emptyList(),
        smartAvoidanceEnabled: Boolean = true,
        respectManualPin: Boolean = false,
        clearanceGapPx: Int = marginPx,
    ): ResolvedPosition {
        val safeFrame = computeSafeFrame(screenW, screenH, systemInsets, viewW, viewH, marginPx)
        val (baseX, baseY) = fromNormalized(normX, normY, safeFrame)
        val safeViewW = viewW.coerceAtLeast(1)
        val safeViewH = viewH.coerceAtLeast(1)

        var x = baseX
        var y = baseY
        var shiftedIme = false
        var shiftedObstacle = false

        // 1. Strict IME / keyboard avoidance: whenever keyboard overlaps the pill, lift pill safely above it.
        val imeTopLimit = listOfNotNull(
            if (imeBottomInsetPx > 0) (screenH - imeBottomInsetPx - clearanceGapPx) else null,
            imeRect?.takeIf { it.height > 0 }?.let { it.top - clearanceGapPx },
        ).minOrNull()

        if (imeTopLimit != null) {
            val allowedMaxY = (imeTopLimit - safeViewH).coerceIn(safeFrame.minY, safeFrame.maxY)
            if (y > allowedMaxY) {
                y = allowedMaxY
                shiftedIme = true
            }
        }

        // 2. Conservative content-aware composer/button avoidance: only move gently when an active
        // composer or primary action button sits directly under the pill AND the user did not manually
        // pin the pill over that spot in the current app view.
        if (smartAvoidanceEnabled && !respectManualPin && obstacles.isNotEmpty()) {
            val pillRect = RectPx(x, y, x + safeViewW, y + safeViewH)
            val pillArea = safeViewW.toLong() * safeViewH.toLong()
            val blocking = obstacles.filter { obs ->
                if (obs.kind == ObstacleKind.IME) return@filter false
                val overlap = pillRect.intersectionArea(obs.rect)
                // Require substantial obstruction (>25% of pill or >45% of small button) before nudging
                val obsArea = (obs.rect.width.toLong() * obs.rect.height.toLong()).coerceAtLeast(1L)
                overlap * 4L >= pillArea || overlap * 9L >= obsArea * 4L
            }
            if (blocking.isNotEmpty()) {
                val unionTop = blocking.minOf { it.rect.top }
                val unionBottom = blocking.maxOf { it.rect.bottom }
                val candidateAbove = unionTop - safeViewH - clearanceGapPx
                val maxAllowedY = if (imeTopLimit != null) {
                    (imeTopLimit - safeViewH).coerceIn(safeFrame.minY, safeFrame.maxY)
                } else {
                    safeFrame.maxY
                }
                val candidateBelow = unionBottom + clearanceGapPx
                val nudgedY = when {
                    candidateAbove >= safeFrame.minY -> candidateAbove
                    candidateBelow <= maxAllowedY -> candidateBelow
                    else -> y
                }.coerceIn(safeFrame.minY, maxAllowedY)

                if (abs(nudgedY - y) >= 4) {
                    y = nudgedY
                    shiftedObstacle = true
                }
            }
        }

        return ResolvedPosition(
            x = x.coerceIn(safeFrame.minX, safeFrame.maxX),
            y = y.coerceIn(safeFrame.minY, safeFrame.maxY),
            shiftedForIme = shiftedIme,
            shiftedForObstacle = shiftedObstacle,
        )
    }

    /** Compute available safe height for a floating card above keyboard and system insets. */
    fun maxFloatingCardHeightPx(
        screenH: Int,
        systemInsets: InsetsPx,
        imeBottomInsetPx: Int,
        imeRect: RectPx?,
        marginPx: Int,
        desiredFraction: Float,
    ): Int {
        if (screenH <= 0) return 0
        val effectiveBottom = maxOf(
            systemInsets.bottom,
            imeBottomInsetPx,
            imeRect?.takeIf { it.height > 0 }?.let { (screenH - it.top).coerceAtLeast(0) } ?: 0,
        )
        val avail = (screenH - systemInsets.top - effectiveBottom - marginPx * 2).coerceAtLeast(120)
        val target = (screenH * desiredFraction.coerceIn(0.2f, 0.85f)).roundToInt()
        return minOf(target, avail)
    }

    /**
     * Evaluate whether a horizontal swipe release should dismiss a Floating Card.
     * Enforces minimum displacement even on fast flicks so taps never accidentally dismiss cards.
     */
    fun evaluateHorizontalSwipe(
        offsetXPx: Float,
        velocityXPxPerSec: Float,
        cardWidthPx: Float,
        minFlingDistancePx: Float,
        velocityThresholdPxPerSec: Float = 850f,
        distanceFraction: Float = 0.34f,
    ): SwipeOutcome {
        val safeWidth = cardWidthPx.coerceAtLeast(1f)
        val absOffset = abs(offsetXPx)
        if (absOffset < minFlingDistancePx) {
            return SwipeOutcome(dismiss = false)
        }
        val byDistance = absOffset >= safeWidth * distanceFraction
        val sameDirection = (offsetXPx > 0f && velocityXPxPerSec >= velocityThresholdPxPerSec) ||
            (offsetXPx < 0f && velocityXPxPerSec <= -velocityThresholdPxPerSec)
        if (byDistance || sameDirection) {
            val dir = if (offsetXPx >= 0f) SwipeDirection.RIGHT else SwipeDirection.LEFT
            return SwipeOutcome(dismiss = true, direction = dir)
        }
        return SwipeOutcome(dismiss = false)
    }
}
