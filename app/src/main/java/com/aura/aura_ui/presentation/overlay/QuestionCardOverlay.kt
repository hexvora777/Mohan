package com.aura.aura_ui.presentation.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.outlined.UnfoldLess
import androidx.compose.material.icons.outlined.UnfoldMore
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.aura.aura_ui.accessibility.ScreenGeometry
import com.aura.aura_ui.agent.hitl.AskUserBroker
import com.aura.aura_ui.agent.hitl.PendingQuestion
import com.aura.aura_ui.overlay.ZaraOverlayController
import com.aura.aura_ui.overlay.ZaraOverlayDiagnostics
import com.aura.aura_ui.overlay.ZaraOverlayGeometry
import com.aura.aura_ui.ui.theme.Mono

/**
 * The question card at the top of the screen: what AURA (or a connected MCP client) needs to
 * know, with tap-to-answer choices, and Type and Speak for anything else.
 *
 * - Contract: [show] replaces the card; [hide] is idempotent; main thread only. Answers go to
 *   `AskUserBroker.shared` (first answer wins, so a chip and a spoken answer can race safely).
 * - Why its own window and not the status strip: the strip must never take a touch, and this
 *   card exists to be touched. The agent is blocked on the answer, so nothing is driven under it.
 * - Why not focusable: typing happens in the overlay's prompt box ([onType]), the one window that
 *   flips focusable for the keyboard.
 * - Why an accessibility overlay: sensitive Settings pages ("About device") hide every
 *   `TYPE_APPLICATION_OVERLAY` window, so the card was added but never on screen. Hosted by
 *   `AuraAccessibilityService` as `TYPE_ACCESSIBILITY_OVERLAY` it is not hidden, like the status
 *   strip. Falls back to an app overlay when the service is not bound.
 * - Change together: `AuraOverlayService` (shows it from `AskUserBroker.pending`, hides it for
 *   screenshots, and keeps the status strip off while it is up).
 */
class QuestionCardOverlay(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val savedStateOwner: SavedStateRegistryOwner,
    private val onType: () -> Unit,
    private val onSpeak: () -> Unit,
    private val onSwipeHide: (questionId: String) -> Unit = {},
) {
    private var windowManager: WindowManager? = null
    private var view: ComposeView? = null
    private var currentAtTop: Boolean = true

    /**
     * True while the card is up as an accessibility overlay, the top window layer: nothing the app
     * in front or the system draws can cover it.
     */
    var onTop: Boolean = false
        private set

    fun show(question: PendingQuestion) {
        hide()
        val a11y = com.aura.aura_ui.accessibility.AuraAccessibilityService.instance
        if (a11y == null && !Settings.canDrawOverlays(context)) {
            ZaraOverlayDiagnostics.overlayError(
                stage = "QuestionCardOverlay.show",
                detail = "Cannot show question — no accessibility service and no overlay permission",
            )
            return
        }
        ZaraOverlayController.hydrate(context)
        currentAtTop = ZaraOverlayController.state.value.floatingCardAtTop
        val trusted = a11y != null
        val host: Context = a11y ?: ScreenGeometry.windowHostContext(context)
        val wm = host.getSystemService(WindowManager::class.java) ?: return
        val hostType = if (trusted) "TYPE_ACCESSIBILITY_OVERLAY" else "TYPE_APPLICATION_OVERLAY"
        ZaraOverlayDiagnostics.cardCreate("question", question.id, hostType, currentAtTop)
        val compose = ComposeView(host).apply {
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(savedStateOwner)
            setContent {
                QuestionCard(
                    question = question,
                    onType = onType,
                    onSpeak = onSpeak,
                    onSwipeDismiss = {
                        // Visual-only dismissal: never resolves or cancels AskUserBroker question.
                        ZaraOverlayDiagnostics.cardDismiss("question", question.id, "horizontal_swipe")
                        onSwipeHide(question.id)
                        hide()
                    },
                    onTogglePlacement = {
                        val nextAtTop = !currentAtTop
                        currentAtTop = nextAtTop
                        ZaraOverlayController.setFloatingCardAtTop(context, nextAtTop)
                        reposition(host, trusted = onTop)
                    },
                )
            }
        }
        runCatching { wm.addView(compose, layoutParams(host, trusted = trusted)) }
            .onSuccess {
                view = compose
                windowManager = wm
                onTop = trusted
                ZaraOverlayDiagnostics.cardAttach("question", question.id, success = true, hostType = hostType)
                ZaraOverlayDiagnostics.cardVisibility("question", question.id, visible = true, reason = "attached")
            }
            .onFailure {
                ZaraOverlayDiagnostics.cardAttach("question", question.id, success = false, hostType = hostType, error = it.message)
                ZaraOverlayDiagnostics.overlayError("QuestionCardOverlay.addView", "WindowManager.addView failed", it)
            }
    }

    /** Re-apply safe placement on configuration, rotation, or IME changes without destroying view. */
    fun reposition(metricCtx: Context = view?.context ?: context, trusted: Boolean = onTop) {
        val v = view ?: return
        val wm = windowManager ?: return
        currentAtTop = ZaraOverlayController.state.value.floatingCardAtTop
        runCatching { wm.updateViewLayout(v, layoutParams(metricCtx, trusted)) }
            .onFailure { ZaraOverlayDiagnostics.overlayError("QuestionCardOverlay.reposition", "updateViewLayout failed", it) }
    }

    fun isShowing(): Boolean = view != null && view?.visibility == View.VISIBLE

    fun hide() {
        val hadView = view != null
        view?.let { v ->
            runCatching { windowManager?.removeView(v) }
                .onFailure { ZaraOverlayDiagnostics.overlayError("QuestionCardOverlay.hide", "removeView failed", it) }
        }
        view = null
        windowManager = null
        onTop = false
        if (hadView) ZaraOverlayDiagnostics.cardVisibility("question", null, visible = false, reason = "hide")
    }

    /** Off the glass while AURA screenshots, like the strip and the controls. */
    fun setHiddenForCapture(hidden: Boolean) {
        view?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
    }

    private fun layoutParams(metricCtx: Context, trusted: Boolean): WindowManager.LayoutParams {
        val density = metricCtx.resources.displayMetrics.density
        val insets = ScreenGeometry.safeSystemInsetsPx(metricCtx)
        val (_, screenH) = ScreenGeometry.realSizePx(metricCtx)
        val uiState = ZaraOverlayController.state.value
        val imeHeight = maxOf(
            uiState.imeBottomInsetPx,
            uiState.imeRect?.takeIf { it.height > 0 }?.let { (screenH - it.top).coerceAtLeast(0) } ?: 0,
        )
        val placeAtTop = currentAtTop
        val marginPx = (TOP_MARGIN_DP * density).toInt()
        // Window uses standard layout frame (outside status bar/cutout/nav bar), so only add
        // extra bottom clearance when an open IME rises above the navigation bar inset.
        val extraImeClearancePx = (imeHeight - insets.bottom).coerceAtLeast(0)
        val yOffset = if (placeAtTop) marginPx else extraImeClearancePx + dpClearancePx(density)
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (trusted) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = (if (placeAtTop) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL
            y = yOffset
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            }
        }
    }

    private fun dpClearancePx(density: Float): Int = (88 * density).toInt()

    private companion object {
        const val TAG = "QuestionCardOverlay"
        const val TOP_MARGIN_DP = 8
    }
}

/** The card's colours: the user's light or dark mode, as in the rest of the overlay. */
private val Ui: com.aura.aura_ui.ui.theme.MonoScheme
    @Composable get() = Mono.scheme(dark = com.aura.aura_ui.ui.theme.rememberOverlayDark())

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuestionCard(
    question: PendingQuestion,
    onType: () -> Unit,
    onSpeak: () -> Unit,
    onSwipeDismiss: () -> Unit,
    onTogglePlacement: () -> Unit,
) {
    val broker = AskUserBroker.shared
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val uiState by ZaraOverlayController.state.collectAsState()
    var compact by remember(question.id) { mutableStateOf(false) }

    val metricCtx = remember(ctx) { ScreenGeometry.windowHostContext(ctx) }
    val (_, screenH) = remember(metricCtx, uiState.isLandscape) { ScreenGeometry.realSizePx(metricCtx) }
    val sysInsets = remember(metricCtx, uiState.isLandscape) { ScreenGeometry.safeSystemInsetsPx(metricCtx) }
    val desiredFraction = if (compact) 0.28f else 0.56f
    val maxCardHeightPx = remember(screenH, sysInsets, uiState.imeBottomInsetPx, uiState.imeRect, compact) {
        ZaraOverlayGeometry.maxFloatingCardHeightPx(
            screenH = screenH,
            systemInsets = sysInsets,
            imeBottomInsetPx = uiState.imeBottomInsetPx,
            imeRect = uiState.imeRect,
            marginPx = with(density) { 24.dp.roundToPx() },
            desiredFraction = desiredFraction,
        )
    }
    val maxCardHeightDp = with(density) { maxCardHeightPx.toDp() }.coerceAtLeast(140.dp)

    val enter = remember(question.id) { MutableTransitionState(false).apply { targetState = true } }
    AnimatedVisibility(visibleState = enter, enter = fadeIn() + slideInVertically { -it / 3 }) {
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            SwipeableFloatingCard(
                cardKey = question.id,
                enabled = uiState.swipeCardsEnabled,
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .widthIn(max = 520.dp)
                    .fillMaxWidth(),
                onSwipeDismiss = { onSwipeDismiss() },
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = maxCardHeightDp)
                        .shadow(18.dp, Mono.ShapeCard)
                        .clip(Mono.ShapeCard)
                        .background(Ui.card)
                        .border(1.dp, Ui.outline, Mono.ShapeCard)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (uiState.swipeCardsEnabled) "Zara AI needs to know · swipe to hide" else "Zara AI needs to know",
                            color = Ui.textSecondary,
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            imageVector = Icons.Outlined.SwapVert,
                            contentDescription = "Move card top or bottom",
                            tint = Ui.textSecondary,
                            modifier = Modifier
                                .size(24.dp)
                                .clickable(onClick = onTogglePlacement)
                                .padding(3.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            imageVector = if (compact) Icons.Outlined.UnfoldMore else Icons.Outlined.UnfoldLess,
                            contentDescription = if (compact) "Expand card" else "Compact card",
                            tint = Ui.textSecondary,
                            modifier = Modifier
                                .size(24.dp)
                                .clickable { compact = !compact }
                                .padding(3.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "Skip",
                            color = Ui.textSecondary,
                            fontSize = 12.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { broker.dismiss(question.id) }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            question.question,
                            color = Ui.textPrimary,
                            fontSize = if (compact) 15.sp else 17.sp,
                            lineHeight = if (compact) 21.sp else 23.sp,
                            maxLines = if (compact) 3 else Int.MAX_VALUE,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.Medium,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            question.options.forEach { option ->
                                val isPrimary = option.equals("Send", ignoreCase = true) ||
                                    option.equals("Allow", ignoreCase = true) ||
                                    option.equals("Approve", ignoreCase = true) ||
                                    question.options.none { it.equals("Send", ignoreCase = true) || it.equals("Allow", ignoreCase = true) }
                                Chip(option, filled = isPrimary) { broker.answer(question.id, option) }
                            }
                            Chip("Type", filled = false, onClick = onType)
                            Chip("Speak", filled = false, onClick = onSpeak)
                        }
                    }
                }
            }
        }
    }
}

/**
 * One answer bubble. A [filled] chip is an answer: ink on the card's opposite colour, so it reads as
 * a button on both the white light card and the near-black dark one. An outlined chip is a way to
 * answer (Type, Speak).
 *
 * - Why theme colours and not white: a white chip on the light theme's white card is invisible, and
 *   the options read as plain text.
 * - Why the press scale: the overlay has no ripple theme, so without it a tap gives no feedback
 *   before the card closes.
 */
@Composable
private fun Chip(label: String, filled: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(percent = 50)
    val ui = Ui
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.95f else 1f, label = "chipPress")
    Text(
        text = label,
        color = if (filled) ui.card else ui.textPrimary,
        fontSize = 14.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(shape)
            .background(if (filled) ui.textPrimary else ui.chip)
            .border(1.dp, if (filled) Color.Transparent else ui.textSecondary.copy(alpha = 0.35f), shape)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 11.dp),
    )
}
