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
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.aura.aura_ui.accessibility.AuraAccessibilityService
import com.aura.aura_ui.accessibility.ScreenGeometry
import com.aura.aura_ui.overlay.ZaraOverlayController
import com.aura.aura_ui.overlay.ZaraOverlayDiagnostics
import com.aura.aura_ui.overlay.ZaraOverlayGeometry
import com.aura.aura_ui.services.OverlayEvasion
import com.aura.aura_ui.services.RemoteRun
import com.aura.aura_ui.services.RemoteRun.Outcome
import com.aura.aura_ui.ui.theme.Mono
import com.aura.aura_ui.presentation.overlay.ReportMarkdown.Block

/** Unified visual payload rendered in [RunReportOverlay] (run reports & AI/prepared-message cards). */
sealed interface FloatingCardPayload {
    val cardKey: String

    data class Report(
        override val cardKey: String,
        val report: RemoteRun.Report,
    ) : FloatingCardPayload

    data class Response(
        override val cardKey: String,
        val title: String,
        val badge: String,
        val message: String,
        val subtitle: String? = null,
    ) : FloatingCardPayload
}

/**
 * Floating Card window (`RunReportOverlay`): renders both task reports (`RemoteRun.Report`) and
 * ZARA's typed/AI response or prepared-message previews cleanly above screen content.
 *
 * - Supports left/right horizontal swipe-to-dismiss without affecting task execution, history,
 *   voice playback, or pending confirmations.
 * - Supports Compact / Expanded scrollable modes, safe system-bar & cutout clearance, IME/keyboard
 *   avoidance, and user-adjustable Top / Bottom placement.
 */
class RunReportOverlay(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val savedStateOwner: SavedStateRegistryOwner,
    private val onClose: () -> Unit,
    private val onSwipeDismiss: (cardKey: String, label: String) -> Unit = { _, _ -> },
) {
    private var activeWindowManager: WindowManager? = null
    private var view: ComposeView? = null
    private var activeKey: String? = null
    private var drawnOnScreen: Boolean = false
    private var drawListener: android.view.ViewTreeObserver.OnDrawListener? = null
    var onTop: Boolean = false
        private set

    fun show(report: RemoteRun.Report) {
        val key = "report:${report.outcome.name}:${report.durationMs}:${report.steps}:${report.summary?.hashCode() ?: 0}:${report.markdown?.hashCode() ?: 0}"
        showPayload(FloatingCardPayload.Report(cardKey = key, report = report))
    }

    fun showPayload(payload: FloatingCardPayload) {
        if (activeKey == payload.cardKey && view != null) return
        hide()
        val a11y = AuraAccessibilityService.instance
        val trusted = a11y != null
        if (!trusted && !Settings.canDrawOverlays(context)) {
            ZaraOverlayDiagnostics.overlayError(
                stage = "RunReportOverlay.showPayload",
                detail = "Cannot show floating card — no accessibility service and overlay permission missing",
            )
            return
        }
        ZaraOverlayController.hydrate(context)
        val host: Context = a11y ?: ScreenGeometry.windowHostContext(context)
        val wm = host.getSystemService(WindowManager::class.java) ?: run {
            ZaraOverlayDiagnostics.overlayError("RunReportOverlay.showPayload", "WindowManager unavailable")
            return
        }
        val uiState = ZaraOverlayController.state.value
        val hostType = if (trusted) "TYPE_ACCESSIBILITY_OVERLAY" else "TYPE_APPLICATION_OVERLAY"
        val kindName = when (payload) {
            is FloatingCardPayload.Report -> "report"
            is FloatingCardPayload.Response -> "response"
        }
        ZaraOverlayDiagnostics.cardCreate(
            kind = kindName,
            cardKey = payload.cardKey,
            hostType = hostType,
            atTop = uiState.floatingCardAtTop,
        )
        drawnOnScreen = false
        val compose = ComposeView(host).apply {
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(savedStateOwner)
            setContent {
                FloatingPayloadCard(
                    payload = payload,
                    onClose = {
                        val label = when (payload) {
                            is FloatingCardPayload.Report -> statusOf(payload.report.outcome).title
                            is FloatingCardPayload.Response -> payload.title
                        }
                        ZaraOverlayDiagnostics.cardDismiss(kindName, payload.cardKey, "close_button")
                        onSwipeDismiss(payload.cardKey, label)
                        if (payload is FloatingCardPayload.Report) onClose() else hide()
                    },
                    onSwipeDismiss = {
                        val label = when (payload) {
                            is FloatingCardPayload.Report -> statusOf(payload.report.outcome).title
                            is FloatingCardPayload.Response -> payload.title
                        }
                        ZaraOverlayDiagnostics.cardDismiss(kindName, payload.cardKey, "horizontal_swipe")
                        onSwipeDismiss(payload.cardKey, label)
                        hide()
                    },
                    onTogglePlacement = {
                        val next = !ZaraOverlayController.state.value.floatingCardAtTop
                        ZaraOverlayController.setFloatingCardAtTop(context, next)
                        reposition()
                    },
                )
            }
        }
        val lp = layoutParams(host, trusted = trusted)
        runCatching { wm.addView(compose, lp) }
            .onSuccess {
                view = compose
                activeWindowManager = wm
                activeKey = payload.cardKey
                onTop = trusted
                ZaraOverlayDiagnostics.cardAttach(kindName, payload.cardKey, success = true, hostType = hostType)
                val listener = object : android.view.ViewTreeObserver.OnDrawListener {
                    override fun onDraw() {
                        if (!drawnOnScreen) {
                            drawnOnScreen = true
                            ZaraOverlayDiagnostics.cardDrawn(kindName, payload.cardKey, compose.width, compose.height)
                            val chars = when (payload) {
                                is FloatingCardPayload.Report -> (payload.report.markdown ?: payload.report.summary).orEmpty().length
                                is FloatingCardPayload.Response -> payload.message.length
                            }
                            ZaraOverlayDiagnostics.responseRendered("floating_card_$kindName", payload.cardKey, chars, drawn = true)
                        }
                        compose.post {
                            if (drawListener === this && compose.isAttachedToWindow) {
                                runCatching { compose.viewTreeObserver.removeOnDrawListener(this) }
                                    .onFailure { ZaraOverlayDiagnostics.overlayError("RunReportOverlay.onDraw", "removeOnDrawListener failed", it) }
                                drawListener = null
                            }
                        }
                    }
                }
                drawListener = listener
                compose.viewTreeObserver.addOnDrawListener(listener)
                ZaraOverlayDiagnostics.cardVisibility(kindName, payload.cardKey, visible = true, reason = "attached")
            }
            .onFailure {
                ZaraOverlayDiagnostics.cardAttach(kindName, payload.cardKey, success = false, hostType = hostType, error = it.message)
                ZaraOverlayDiagnostics.overlayError("RunReportOverlay.addView", "WindowManager.addView failed", it)
            }
    }

    /** Re-apply safe placement after orientation, cutout, or IME/keyboard changes without teardown. */
    fun reposition() {
        val v = view ?: return
        val wm = activeWindowManager ?: return
        val hostCtx = v.context ?: context
        runCatching { wm.updateViewLayout(v, layoutParams(hostCtx, trusted = onTop)) }
            .onFailure { ZaraOverlayDiagnostics.overlayError("RunReportOverlay.reposition", "updateViewLayout failed", it) }
    }

    fun isShowing(): Boolean = view != null && view?.visibility == View.VISIBLE

    fun hasDrawnOnScreen(): Boolean = drawnOnScreen && isShowing()

    fun hide() {
        val v = view ?: return
        val wm = activeWindowManager
        val prevKey = activeKey
        drawListener?.let { dl ->
            runCatching { v.viewTreeObserver.removeOnDrawListener(dl) }
                .onFailure { ZaraOverlayDiagnostics.overlayError("RunReportOverlay.hide", "removeOnDrawListener failed", it) }
        }
        drawListener = null
        runCatching { wm?.removeView(v) }
            .onFailure { ZaraOverlayDiagnostics.overlayError("RunReportOverlay.hide", "removeView failed", it) }
        view = null
        activeWindowManager = null
        activeKey = null
        drawnOnScreen = false
        onTop = false
        ZaraOverlayDiagnostics.cardVisibility("floating_card", prevKey, visible = false, reason = "hide")
    }

    /** Where the card is in display pixels, or null when it is not visibly on screen. */
    fun boundsOnScreen(): OverlayEvasion.Bounds? {
        val v = view?.takeIf { it.visibility == View.VISIBLE && it.width > 0 && it.height > 0 } ?: return null
        val at = IntArray(2)
        v.getLocationOnScreen(at)
        return OverlayEvasion.Bounds(left = at[0], top = at[1], right = at[0] + v.width, bottom = at[1] + v.height)
    }

    /** Off the glass while AURA screenshots, like the strip and the controls. */
    fun setHiddenForCapture(hidden: Boolean) {
        view?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
    }

    private fun layoutParams(metricCtx: Context, trusted: Boolean): WindowManager.LayoutParams {
        val density = metricCtx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val insets = ScreenGeometry.safeSystemInsetsPx(metricCtx)
        val (_, screenH) = ScreenGeometry.realSizePx(metricCtx)
        val uiState = ZaraOverlayController.state.value
        val placeAtTop = uiState.floatingCardAtTop
        val imeHeight = maxOf(
            uiState.imeBottomInsetPx,
            uiState.imeRect?.takeIf { it.height > 0 }?.let { (screenH - it.top).coerceAtLeast(0) } ?: 0,
        )
        val extraImeClearancePx = (imeHeight - insets.bottom).coerceAtLeast(0)
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (trusted) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = (if (placeAtTop) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL
            y = if (placeAtTop) dp(TOP_MARGIN_DP) else extraImeClearancePx + dp(BOTTOM_CLEARANCE_DP)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            }
        }
    }

    private companion object {
        const val TAG = "RunReportOverlay"
        const val TOP_MARGIN_DP = 10
        const val BOTTOM_CLEARANCE_DP = 88
    }
}

// ── Card ───────────────────────────────────────────────────────────────────

/** The card's colours: the user's light or dark mode, as in the rest of the overlay. */
private val Ui: com.aura.aura_ui.ui.theme.MonoScheme
    @Composable get() = Mono.scheme(dark = com.aura.aura_ui.ui.theme.rememberOverlayDark())
private val Amber = Color(0xFFE0A43A)

/** [dot] null means the theme's neutral ink, resolved where it is drawn. */
private data class Status(val title: String, val badge: String, val dot: Color?)

private fun statusOf(outcome: Outcome): Status = when (outcome) {
    Outcome.DONE -> Status("Task complete", "Done", Mono.ToggleGreen)
    Outcome.PARTIAL -> Status("Partly done", "Partial", Amber)
    Outcome.FAILED -> Status("Couldn't finish", "Failed", Mono.Blood)
    Outcome.STOPPED -> Status("Stopped", "Stopped", Mono.Blood)
    Outcome.PAUSED -> Status("Paused", "Paused", Amber)
    Outcome.WENT_QUIET -> Status("Run ended", "Ended", null)
}

@Composable
private fun FloatingPayloadCard(
    payload: FloatingCardPayload,
    onClose: () -> Unit,
    onSwipeDismiss: () -> Unit,
    onTogglePlacement: () -> Unit,
) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val uiState by ZaraOverlayController.state.collectAsState()
    val expanded = uiState.floatingCardExpanded
    val metricCtx = remember(ctx) { ScreenGeometry.windowHostContext(ctx) }
    val (_, screenH) = remember(metricCtx, uiState.isLandscape) { ScreenGeometry.realSizePx(metricCtx) }
    val sysInsets = remember(metricCtx, uiState.isLandscape) { ScreenGeometry.safeSystemInsetsPx(metricCtx) }
    val desiredFraction = if (expanded) 0.56f else 0.29f
    val maxCardHeightPx = remember(screenH, sysInsets, uiState.imeBottomInsetPx, uiState.imeRect, expanded) {
        ZaraOverlayGeometry.maxFloatingCardHeightPx(
            screenH = screenH,
            systemInsets = sysInsets,
            imeBottomInsetPx = uiState.imeBottomInsetPx,
            imeRect = uiState.imeRect,
            marginPx = with(density) { 24.dp.roundToPx() },
            desiredFraction = desiredFraction,
        )
    }
    val maxHeight = with(density) { maxCardHeightPx.toDp() }.coerceAtLeast(136.dp)

    val enter = remember(payload.cardKey) { MutableTransitionState(false).apply { targetState = true } }
    AnimatedVisibility(
        visibleState = enter,
        enter = fadeIn() + slideInVertically { if (uiState.floatingCardAtTop) -it / 3 else it / 3 },
    ) {
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            SwipeableFloatingCard(
                cardKey = payload.cardKey,
                enabled = uiState.swipeCardsEnabled,
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .widthIn(max = 520.dp)
                    .fillMaxWidth(),
                onSwipeDismiss = { onSwipeDismiss() },
            ) {
                when (payload) {
                    is FloatingCardPayload.Report -> {
                        val report = payload.report
                        val status = statusOf(report.outcome)
                        val blocks = remember(report.markdown) { report.markdown?.let(ReportMarkdown::parse).orEmpty() }
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = maxHeight)
                                .shadow(18.dp, Mono.ShapeCard)
                                .clip(Mono.ShapeCard)
                                .background(Ui.card)
                                .border(1.dp, Ui.outline, Mono.ShapeCard),
                        ) {
                            Header(
                                status = status,
                                expanded = expanded,
                                onToggleExpand = { ZaraOverlayController.setFloatingCardExpanded(ctx, !expanded) },
                                onTogglePlacement = onTogglePlacement,
                                onClose = onClose,
                            )
                            MetaRow(report)
                            Column(
                                Modifier
                                    .weight(1f, fill = false)
                                    .verticalScroll(rememberScrollState())
                                    .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 18.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                report.summary?.let { Paragraph(it, lead = true) }
                                if (blocks.isNotEmpty()) {
                                    blocks.forEach { BlockView(it) }
                                } else if (report.recent.isNotEmpty()) {
                                    Heading(if (report.outcome == Outcome.PAUSED) "So far" else "What happened", level = 3)
                                    report.recent.forEach { Bullet("•", it) }
                                }
                                footnoteFor(report)?.let {
                                    Text(it, color = Ui.textSecondary, fontSize = 12.sp, lineHeight = 16.sp)
                                }
                            }
                        }
                    }

                    is FloatingCardPayload.Response -> {
                        val blocks = remember(payload.message) { ReportMarkdown.parse(payload.message) }
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = maxHeight)
                                .shadow(18.dp, Mono.ShapeCard)
                                .clip(Mono.ShapeCard)
                                .background(Ui.card)
                                .border(1.dp, Ui.outline, Mono.ShapeCard),
                        ) {
                            Header(
                                status = Status(title = payload.title, badge = payload.badge, dot = Mono.ToggleGreen),
                                expanded = expanded,
                                onToggleExpand = { ZaraOverlayController.setFloatingCardExpanded(ctx, !expanded) },
                                onTogglePlacement = onTogglePlacement,
                                onClose = onClose,
                            )
                            if (!payload.subtitle.isNullOrBlank()) {
                                Text(
                                    payload.subtitle,
                                    color = Ui.textSecondary,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 4.dp),
                                )
                            } else {
                                Spacer(Modifier.size(6.dp))
                            }
                            Column(
                                Modifier
                                    .weight(1f, fill = false)
                                    .verticalScroll(rememberScrollState())
                                    .padding(start = 20.dp, end = 20.dp, top = 2.dp, bottom = 18.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (blocks.isNotEmpty()) {
                                    blocks.forEach { BlockView(it) }
                                } else {
                                    Paragraph(payload.message, lead = true)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun RunReportCard(report: RemoteRun.Report, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val uiState by ZaraOverlayController.state.collectAsState()
    val key = remember(report) { "inline:${report.outcome.name}:${report.durationMs}:${report.steps}:${report.summary?.hashCode() ?: 0}" }
    SwipeableFloatingCard(cardKey = key, enabled = uiState.swipeCardsEnabled, onSwipeDismiss = { onClose() }) {
        val status = statusOf(report.outcome)
        val blocks = remember(report.markdown) { report.markdown?.let(ReportMarkdown::parse).orEmpty() }
        val maxHeight = 260.dp
        Column(
            Modifier
                .padding(horizontal = 12.dp)
                .fillMaxWidth()
                .heightIn(max = maxHeight)
                .shadow(18.dp, Mono.ShapeCard)
                .clip(Mono.ShapeCard)
                .background(Ui.card)
                .border(1.dp, Ui.outline, Mono.ShapeCard),
        ) {
            Header(
                status = status,
                expanded = true,
                onToggleExpand = null,
                onTogglePlacement = { ZaraOverlayController.setFloatingCardAtTop(ctx, !ZaraOverlayController.state.value.floatingCardAtTop) },
                onClose = onClose,
            )
            MetaRow(report)
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                report.summary?.let { Paragraph(it, lead = true) }
                if (blocks.isNotEmpty()) {
                    blocks.forEach { BlockView(it) }
                } else if (report.recent.isNotEmpty()) {
                    Heading(if (report.outcome == Outcome.PAUSED) "So far" else "What happened", level = 3)
                    report.recent.forEach { Bullet("•", it) }
                }
                footnoteFor(report)?.let {
                    Text(it, color = Ui.textSecondary, fontSize = 12.sp, lineHeight = 16.sp)
                }
            }
        }
    }
}

/** Only for remote runs: each line describes a client, or the controls of a run still open. */
internal fun footnoteFor(report: RemoteRun.Report): String? = when {
    report.onDevice -> null
    report.outcome == Outcome.PAUSED -> "Resume or cancel with the buttons below."
    report.outcome == Outcome.STOPPED -> "This client is refused until it stops calling."
    report.outcome == Outcome.WENT_QUIET -> "The client stopped sending commands without finishing."
    else -> null
}

/**
 * The card as plain text, for the session log.
 * - Change together: [RunReportCard], which draws the same parts in the same order.
 */
internal fun reportText(report: RemoteRun.Report): String = listOfNotNull(
    (listOf(statusOf(report.outcome).title) + metaParts(report)).joinToString(" · "),
    report.summary,
    report.markdown ?: report.recent.takeIf { it.isNotEmpty() }?.joinToString("\n") { "- $it" },
).joinToString("\n\n")

private fun metaParts(report: RemoteRun.Report): List<String> = listOfNotNull(
    report.client,
    formatDuration(report.durationMs),
    report.steps.takeIf { it > 0 }?.let { if (it == 1) "1 step" else "$it steps" },
)

@Composable
private fun Header(
    status: Status,
    expanded: Boolean,
    onToggleExpand: (() -> Unit)?,
    onTogglePlacement: () -> Unit,
    onClose: () -> Unit,
) {
    Row(
        Modifier.padding(start = 18.dp, end = 12.dp, top = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .clip(Mono.ShapePill)
                .background(Ui.chip)
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(status.dot ?: Ui.textSecondary))
            Spacer(Modifier.width(6.dp))
            Text(status.badge, color = Ui.textPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
        Spacer(Modifier.width(10.dp))
        Text(
            status.title,
            color = Ui.textPrimary,
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(Ui.chip)
                .clickable(onClick = onTogglePlacement)
                .semantics { contentDescription = "Move card top or bottom" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.SwapVert, contentDescription = null, tint = Ui.textSecondary, modifier = Modifier.size(16.dp))
        }
        if (onToggleExpand != null) {
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(Ui.chip)
                    .clickable(onClick = onToggleExpand)
                    .semantics { contentDescription = if (expanded) "Compact card" else "Expand card" },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (expanded) Icons.Outlined.UnfoldLess else Icons.Outlined.UnfoldMore,
                    contentDescription = null,
                    tint = Ui.textSecondary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        Spacer(Modifier.width(6.dp))
        Box(
            Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(Ui.chip)
                .clickable(onClick = onClose)
                .semantics { contentDescription = "Close report" },
            contentAlignment = Alignment.Center,
        ) {
            Text("✕", color = Ui.textSecondary, fontSize = 14.sp)
        }
    }
}

@Composable
private fun MetaRow(report: RemoteRun.Report) {
    Text(
        metaParts(report).joinToString("  ·  "),
        color = Ui.textSecondary,
        fontSize = 12.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 8.dp),
    )
}

internal fun formatDuration(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s < 60) "${s}s" else "${s / 60}m ${s % 60}s"
}

// ── Markdown blocks ────────────────────────────────────────────────────────

@Composable
private fun BlockView(block: Block) = when (block) {
    is Block.Heading -> Heading(block.text, block.level)
    is Block.Bullet -> Bullet(block.marker, block.text)
    is Block.Paragraph -> Paragraph(block.text)
    is Block.Table -> Table(block)
}

@Composable
private fun Heading(text: String, level: Int) {
    Text(
        inline(text),
        color = Ui.textPrimary,
        fontWeight = FontWeight.SemiBold,
        fontSize = when (level) { 1 -> 19.sp; 2 -> 16.sp; else -> 14.sp },
        modifier = Modifier.padding(top = 6.dp),
    )
}

@Composable
private fun Paragraph(text: String, lead: Boolean = false) {
    Text(
        inline(text),
        color = Ui.textPrimary,
        fontSize = if (lead) 15.sp else 14.sp,
        lineHeight = if (lead) 21.sp else 20.sp,
    )
}

@Composable
private fun Bullet(marker: String, text: String) {
    Row {
        Text(marker, color = Ui.textSecondary, fontSize = 14.sp, modifier = Modifier.width(22.dp))
        Text(inline(text), color = Ui.textPrimary, fontSize = 14.sp, lineHeight = 20.sp)
    }
}

/**
 * Up to three columns share the card's width; wider tables scroll sideways at a fixed column
 * width, because squeezing four columns into a phone card wraps every cell into a word stack.
 */
@Composable
private fun Table(table: Block.Table) {
    val cols = (table.header.takeIf { it.isNotEmpty() } ?: table.rows.firstOrNull()).orEmpty().size
    if (cols == 0) return
    val fixed = cols > 3
    val shape = RoundedCornerShape(14.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .border(1.dp, Ui.outline, shape)
            .then(if (fixed) Modifier.horizontalScroll(rememberScrollState()) else Modifier),
    ) {
        Column {
            if (table.header.isNotEmpty()) TableRow(table.header, fixed, header = true, shaded = false)
            table.rows.forEachIndexed { i, row -> TableRow(row, fixed, header = false, shaded = i % 2 == 1) }
        }
    }
}

@Composable
private fun TableRow(cells: List<String>, fixed: Boolean, header: Boolean, shaded: Boolean) {
    val bg = when {
        header -> Ui.chip
        shaded -> Ui.chip.copy(alpha = 0.35f)
        else -> Color.Transparent
    }
    Row(Modifier.background(bg).then(if (fixed) Modifier else Modifier.fillMaxWidth())) {
        cells.forEachIndexed { i, cell ->
            val width = if (fixed) {
                Modifier.width(if (i == 0) 150.dp else 120.dp)
            } else {
                Modifier.weight(if (i == 0) 1.4f else 1f)
            }
            Text(
                inline(cell),
                color = if (header) Ui.textSecondary else Ui.textPrimary,
                fontSize = if (header) 12.sp else 13.sp,
                lineHeight = 18.sp,
                fontWeight = if (header || i == 0) FontWeight.SemiBold else FontWeight.Normal,
                modifier = width.padding(horizontal = 10.dp, vertical = 9.dp),
            )
        }
    }
}

@Composable
private fun inline(text: String): AnnotatedString = buildAnnotatedString {
    ReportMarkdown.spans(text).forEach { span ->
        when {
            span.bold -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(span.text) }
            span.code -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = Ui.chip)) {
                append(span.text)
            }
            else -> append(span.text)
        }
    }
}
