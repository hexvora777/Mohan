package com.aura.aura_ui.presentation.overlay

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.aura.aura_ui.overlay.ZaraOverlayGeometry
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Shared left/right horizontal swipe-to-dismiss container for ZARA's Floating Cards
 * ([QuestionCardOverlay], [RunReportOverlay], and resume chips).
 *
 * - Uses horizontal drag only so vertical scrolling inside long cards and inner button taps
 *   never accidentally dismiss the card.
 * - Uses distance + velocity evaluation with spring snapback on gesture cancel.
 * - Visual dismissal only: callers hide the visual card without cancelling AI runs, voice
 *   playback, conversation history, or pending confirmations.
 */
@Composable
internal fun SwipeableFloatingCard(
    cardKey: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onSwipeDismiss: (ZaraOverlayGeometry.SwipeDirection) -> Unit,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val minFlingDistPx = with(density) { 40.dp.toPx() }
    val onDismissLatest by rememberUpdatedState(onSwipeDismiss)

    val offsetX = remember(cardKey) { Animatable(0f) }
    var cardWidthPx by remember(cardKey) { mutableFloatStateOf(0f) }
    var dismissed by remember(cardKey) { mutableStateOf(false) }

    LaunchedEffect(cardKey) {
        dismissed = false
        offsetX.snapTo(0f)
    }

    Box(
        modifier = modifier
            .onSizeChanged { sz ->
                if (sz.width > 0) cardWidthPx = sz.width.toFloat()
            }
            .graphicsLayer {
                val width = cardWidthPx.coerceAtLeast(1f)
                val x = offsetX.value
                translationX = x
                rotationZ = (x / width).coerceIn(-1f, 1f) * 3.5f
                alpha = (1f - (abs(x) / (width * 1.15f))).coerceIn(0.22f, 1f)
            }
            .pointerInput(cardKey, enabled) {
                if (!enabled) return@pointerInput
                val tracker = VelocityTracker()
                var dragAccum = 0f
                val snapSpring = spring<Float>(dampingRatio = 0.78f, stiffness = 460f)
                detectHorizontalDragGestures(
                    onDragStart = {
                        tracker.resetTracking()
                        dragAccum = offsetX.value
                    },
                    onDragCancel = {
                        if (!dismissed) {
                            dragAccum = 0f
                            scope.launch { offsetX.animateTo(0f, animationSpec = snapSpring) }
                        }
                    },
                    onDragEnd = {
                        if (dismissed) return@detectHorizontalDragGestures
                        val vx = tracker.calculateVelocity().x
                        val outcome = ZaraOverlayGeometry.evaluateHorizontalSwipe(
                            offsetXPx = dragAccum,
                            velocityXPxPerSec = vx,
                            cardWidthPx = cardWidthPx,
                            minFlingDistancePx = minFlingDistPx,
                        )
                        if (outcome.dismiss && outcome.direction != null) {
                            dismissed = true
                            val target = if (outcome.direction == ZaraOverlayGeometry.SwipeDirection.RIGHT) {
                                cardWidthPx.coerceAtLeast(600f) * 1.25f
                            } else {
                                -cardWidthPx.coerceAtLeast(600f) * 1.25f
                            }
                            scope.launch {
                                offsetX.animateTo(target, animationSpec = tween(durationMillis = 160))
                                onDismissLatest(outcome.direction)
                            }
                        } else {
                            dragAccum = 0f
                            scope.launch { offsetX.animateTo(0f, animationSpec = snapSpring) }
                        }
                    },
                ) { change, dragAmount ->
                    if (dismissed) return@detectHorizontalDragGestures
                    change.consume()
                    tracker.addPosition(change.uptimeMillis, change.position)
                    val delta = dragAmount.takeIf { it != 0f } ?: change.positionChange().x
                    dragAccum += delta
                    val snapshot = dragAccum
                    scope.launch { offsetX.snapTo(snapshot) }
                }
            },
    ) {
        content()
    }
}
