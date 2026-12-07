package com.aura.aura_ui.presentation.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aura.aura_ui.agent.hitl.AskUserBroker
import com.aura.aura_ui.conversation.ConversationMessage
import com.aura.aura_ui.conversation.ConversationPhase
import com.aura.aura_ui.overlay.ZaraOverlayDiagnostics
import com.aura.aura_ui.presentation.components.*
import com.aura.aura_ui.presentation.overlay.SwipeableFloatingCard
import com.aura.aura_ui.presentation.utils.AuraHapticType
import com.aura.aura_ui.presentation.utils.rememberHapticFeedback
import com.aura.aura_ui.ui.theme.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.hypot

// ============================================================================
// AURA VOICE ASSISTANT OVERLAY UI
// Premium Apple-Inspired Design with Modern Voice Assistant UX
// ============================================================================

/**
 * The overlay's colours: the app's own glass in the user's light or dark mode ([overlayColors]),
 * never the sky. White glass and ink in light mode, charcoal glass and white in dark.
 */
@Composable
private fun rememberOverlayColors(): OverlayColorScheme {
    val accent by AppearanceStore.accent.collectAsState()
    val dark = rememberOverlayDark()
    return remember(dark, accent) { overlayScheme(overlayColors(dark)) }
}

/**
 * Color scheme interface for overlay
 */
internal data class OverlayColorScheme(
    val scrim: Color,
    val inputBarBackground: Color,
    val responseSheetBackground: Color,
    val surface: Color,
    val surfaceVariant: Color,
    val dragHandle: Color,
    val iconBackground: Color,
    val accentGreen: Color,
    val accentBlue: Color,
    val accentPurple: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val micActiveGlow: Color,
    val micPulseGlow: Color,
    val userBubbleColor: Color,
    val assistantBubbleColor: Color,
    /** The glass rim. */
    val edge: Color,
    /** Text and icons on [accentBlue]. */
    val onAccent: Color,
)

/** The overlay palette from the app's colours [aura]: glass for the prompt box, wells for the round buttons. */
private fun overlayScheme(aura: AuraColors): OverlayColorScheme = OverlayColorScheme(
    scrim = Color.Black.copy(alpha = 0.32f),
    // Near-opaque glass: the prompt box sits over any app, and its text must read on all of them.
    inputBarBackground = aura.surfaceStrong.copy(alpha = 0.94f),
    responseSheetBackground = aura.surfaceStrong.copy(alpha = 0.96f),
    surface = aura.surfaceStrong,
    surfaceVariant = aura.well,
    dragHandle = aura.secondary.copy(alpha = 0.5f),
    iconBackground = aura.well,
    accentGreen = aura.label.copy(alpha = 0.8f),
    accentBlue = aura.accent,
    accentPurple = aura.secondary,
    textPrimary = aura.label,
    textSecondary = aura.secondary,
    textTertiary = aura.tertiary,
    micActiveGlow = aura.label,
    micPulseGlow = aura.secondary,
    userBubbleColor = aura.well,
    assistantBubbleColor = aura.surfaceStrong,
    edge = aura.glassEdge,
    onAccent = aura.onAccent,
)

/**
 * State holder for the Voice Assistant Overlay
 */
data class VoiceAssistantState(
    val isVisible: Boolean = true,
    val isListening: Boolean = false,
    val isProcessing: Boolean = false,
    val isResponding: Boolean = false,
    val partialTranscript: String = "",
    val messages: List<ConversationMessage> = emptyList(),
    val serverConnected: Boolean = false,
    val audioAmplitude: Float = 0f,
    val processingContext: String = "", // "Executing action...", "Analyzing screen...", etc.
    val suggestedCommands: List<String> = emptyList(),
    val recentCommands: List<String> = emptyList(),
    // Agent outputs for thinking trace
    val agentOutputs: List<com.aura.aura_ui.conversation.AgentOutput> = emptyList(),
    val latestAgentOutput: com.aura.aura_ui.conversation.AgentOutput? = null,
    // Task progress skeleton steps
    val taskProgress: com.aura.aura_ui.conversation.TaskProgress? = null,
    // True when a Gemini Live bidirectional session is active (session persists across turns)
    val isGeminiLiveSession: Boolean = false,
    // True while the user is actively typing. The host overlay window is
    // FLAG_NOT_FOCUSABLE by default (so it doesn't steal global focus), which also
    // blocks the IME — so the service flips it focusable on input activation. Drives
    // the tap-to-activate scrim + focus request in the input bar.
    val inputActive: Boolean = false,
    // On-device agent step timeline (tool calls grouped with their outcome). When
    // non-empty, the chat shows the redesigned AgentProcessTrace instead of the
    // legacy LiveThinkingSection.
    val agentSteps: List<com.aura.aura_ui.conversation.AgentStep> = emptyList(),
    // Build 3 (resumable runs): a persisted interrupted run worth continuing. When non-null,
    // the resting (empty) overlay shows a "Resume: <goal> (step k/n)" chip. Never auto-resumes.
    val resumeOffer: com.aura.aura_ui.agent.ledger.ResumeOffer? = null,
    // Screen-share (MediaProjection) is currently held — AURA can see the screen. Drives the
    // brand-tinted screen-share toggle in the input pill.
    val isScreenSharing: Boolean = false,
    /** An on-device run is paused: Resume and Cancel sit on the prompt box (the run controls window hides). */
    val runPaused: Boolean = false,
    /** How AURA's last task went, shown inline when [externalFloatingCardShowing] is false. */
    val report: com.aura.aura_ui.services.RemoteRun.Report? = null,
    /** Sleek compact footprint mode for the movable Voice Waveform Pill. */
    val compactPillMode: Boolean = false,
    /** Enables movable long-press drag + visual hide (Stage 2). When false, keeps classic bottom-docked layout. */
    val movablePillMode: Boolean = false,
    /** Enables horizontal swipe dismissal on floating/resume chips (Stage 2). */
    val swipeCardsEnabled: Boolean = false,
    /** Whether floating response/report cards are enabled globally. */
    val floatingCardsEnabled: Boolean = true,
    /** True when the external RunReportOverlay window is currently showing the active report/reply. */
    val externalFloatingCardShowing: Boolean = false,
    /** True when an active ask_user confirmation card is visually hidden and waiting to be reopened. */
    val hiddenQuestionPending: Boolean = false,
    /** Non-null briefly after user swipes away a response/report card so Undo can restore it. */
    val undoCardLabel: String? = null,
)

/**
 * Callbacks for Voice Assistant interactions
 */
data class VoiceAssistantCallbacks(
    val onDismiss: () -> Unit = {},
    val onHidePill: () -> Unit = {},
    val onToggleCompact: () -> Unit = {},
    val onPillDragStart: () -> Unit = {},
    val onPillDragStep: () -> Unit = {},
    val onPillDragEnd: () -> Unit = {},
    val onRestoreHiddenCard: () -> Unit = {},
    val onDismissUndoHint: () -> Unit = {},
    val onMicClick: () -> Unit = {},
    val onSettingsClick: () -> Unit = {},
    val onTextSubmit: (String) -> Unit = {},
    val onMessageCopy: (String) -> Unit = {},
    val onMessageRetry: (ConversationMessage) -> Unit = {},
    val onMessageShare: (String) -> Unit = {},
    val onMessageDelete: (String) -> Unit = {},
    val onSuggestionClick: (String) -> Unit = {},
    val onClearChat: () -> Unit = {},
    // Text-input focus lifecycle. The host service toggles the overlay window's
    // FLAG_NOT_FOCUSABLE so the soft keyboard can attach (see
    // AuraOverlayService.setOverlayInputFocusable).
    val onInputActivate: () -> Unit = {},
    val onInputDeactivate: () -> Unit = {},
    // Build 3: tap the resume chip to continue the interrupted run; dismiss to abandon it.
    val onResumeClick: () -> Unit = {},
    val onResumeDismiss: () -> Unit = {},
    // Toggle the MediaProjection screen-share session on/off (auto-requests permission when on).
    val onScreenShareToggle: () -> Unit = {},
    // Per-message feedback on an AI reply.
    val onMessageLike: (ConversationMessage) -> Unit = {},
    val onMessageDislike: (ConversationMessage) -> Unit = {},
    val onReportClose: () -> Unit = {},
    val onRunResume: () -> Unit = {},
    val onRunCancel: () -> Unit = {},
)

/**
 * Main Voice Assistant Overlay Composable.
 * Renders the movable, compact-capable Voice Waveform Pill and auxiliary restore/resume chips
 * inside a tight WRAP_CONTENT WindowManager host so underlying apps remain unobstructed.
 */
@Composable
fun VoiceAssistantOverlay(
    state: VoiceAssistantState,
    callbacks: VoiceAssistantCallbacks,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val colors = rememberOverlayColors()

    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val rise by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.62f, stiffness = 260f),
        label = "overlayRise",
    )
    val fade by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(durationMillis = 300, easing = LinearOutSlowInEasing),
        label = "overlayFade",
    )
    val riseTranslation = with(density) { (1f - rise) * if (state.movablePillMode) 36.dp.toPx() else 72.dp.toPx() }
    val openScale = 0.90f + 0.10f * rise

    val latestAssistantReply = remember(state.messages) {
        state.messages.lastOrNull { !it.isUser && it.text.isNotBlank() }
    }
    LaunchedEffect(latestAssistantReply?.id, latestAssistantReply?.text?.length, state.report) {
        latestAssistantReply?.let { msg ->
            ZaraOverlayDiagnostics.responseRendered(
                surface = "voice_assistant_overlay_state",
                key = msg.id,
                chars = msg.text.length,
                drawn = state.isVisible,
            )
        }
    }

    AnimatedVisibility(
        visible = state.isVisible,
        enter = fadeIn(animationSpec = tween(220)),
        exit = fadeOut(animationSpec = tween(220)),
        modifier = modifier,
    ) {
        val rootBoxModifier = if (state.movablePillMode) {
            Modifier.fillMaxWidth()
        } else {
            Modifier.fillMaxWidth().imePadding()
        }
        Box(modifier = rootBoxModifier) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        alpha = fade
                        translationY = riseTranslation
                        scaleX = openScale
                        scaleY = openScale
                        transformOrigin = if (state.movablePillMode) TransformOrigin(0.5f, 0.5f) else TransformOrigin(0.5f, 1f)
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = if (state.movablePillMode) Arrangement.spacedBy(6.dp) else Arrangement.Bottom,
            ) {
                val pendingQuestion by AskUserBroker.shared.pending.collectAsState()

                if (state.hiddenQuestionPending) {
                    RestorePillChip(
                        label = "Confirmation hidden",
                        actionLabel = "Show",
                        colors = colors,
                        onAction = callbacks.onRestoreHiddenCard,
                        onDismiss = null,
                    )
                } else if (!state.undoCardLabel.isNullOrBlank()) {
                    RestorePillChip(
                        label = "${state.undoCardLabel} dismissed",
                        actionLabel = "Undo",
                        colors = colors,
                        onAction = callbacks.onRestoreHiddenCard,
                        onDismiss = callbacks.onDismissUndoHint,
                    )
                }

                // Inline report fallback: preserves classic prompt-box report whenever RunReportOverlay
                // is disabled, not showing, or superseded.
                if (state.report != null && (!state.floatingCardsEnabled || !state.externalFloatingCardShowing)) {
                    com.aura.aura_ui.presentation.overlay.RunReportCard(state.report, callbacks.onReportClose)
                    Spacer(modifier = Modifier.height(4.dp))
                }

                // Resume chip — swipe left/right when enabled or tap X to dismiss without stopping anything else.
                state.resumeOffer?.let { offer ->
                    SwipeableFloatingCard(
                        cardKey = "resume:${offer.ledgerId}",
                        enabled = state.swipeCardsEnabled,
                        onSwipeDismiss = { callbacks.onResumeDismiss() },
                    ) {
                        ResumeChip(
                            offer = offer,
                            colors = colors,
                            onResumeClick = callbacks.onResumeClick,
                            onResumeDismiss = callbacks.onResumeDismiss,
                            modifier = if (state.movablePillMode) {
                                Modifier.fillMaxWidth().padding(horizontal = 4.dp)
                            } else {
                                Modifier.padding(horizontal = 20.dp)
                            },
                        )
                    }
                }

                if (state.runPaused) {
                    PausedRunControls(onResume = callbacks.onRunResume, onCancel = callbacks.onRunCancel)
                }

                val wave = showsWave(state, pendingQuestion != null)
                val orbEnabled by com.aura.aura_ui.zara.ZaraConfigStore.orbEnabled.collectAsState()
                if (orbEnabled && wave && !(state.movablePillMode && state.compactPillMode)) {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        com.aura.aura_ui.zara.ZaraOrbVisualizer(
                            phase = when {
                                state.isResponding -> ConversationPhase.RESPONDING
                                state.isProcessing -> ConversationPhase.THINKING
                                state.isListening -> ConversationPhase.LISTENING
                                else -> ConversationPhase.IDLE
                            },
                            amplitude = state.audioAmplitude,
                            modifier = Modifier.size(if (state.movablePillMode) 56.dp else 64.dp).clip(CircleShape),
                        )
                    }
                }
                if (!(state.movablePillMode && state.compactPillMode)) {
                    AuraButtonTip(
                        text = if (wave) "Tap to type" else "Tap to talk",
                        key = wave,
                        centered = state.movablePillMode,
                    )
                }

                if (!state.movablePillMode) {
                    Spacer(modifier = Modifier.height(8.dp))
                }

                var pillDragDy by remember { mutableFloatStateOf(0f) }
                val dismissThresholdPx = with(density) { 72.dp.toPx() }
                val barModifier = if (state.movablePillMode) {
                    Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                } else {
                    Modifier
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .pointerInput(Unit) {
                            detectVerticalDragGestures(
                                onDragStart = { pillDragDy = 0f },
                                onDragCancel = { pillDragDy = 0f },
                                onDragEnd = {
                                    if (pillDragDy > dismissThresholdPx) callbacks.onDismiss()
                                    pillDragDy = 0f
                                },
                            ) { _, dragAmount -> pillDragDy += dragAmount }
                        }
                }

                InputBar(
                    state = state,
                    colors = colors,
                    onMicClick = callbacks.onMicClick,
                    onTextSubmit = callbacks.onTextSubmit,
                    onDismiss = callbacks.onDismiss,
                    onHidePill = callbacks.onHidePill,
                    onToggleCompact = callbacks.onToggleCompact,
                    onPillDragStart = callbacks.onPillDragStart,
                    onPillDragStep = callbacks.onPillDragStep,
                    onPillDragEnd = callbacks.onPillDragEnd,
                    onSettingsClick = callbacks.onSettingsClick,
                    onInputActivate = callbacks.onInputActivate,
                    onInputDeactivate = callbacks.onInputDeactivate,
                    questionPending = pendingQuestion != null,
                    modifier = barModifier,
                )
            }
        }
    }
}

@Composable
private fun RestorePillChip(
    label: String,
    actionLabel: String,
    colors: OverlayColorScheme,
    onAction: () -> Unit,
    onDismiss: (() -> Unit)?,
) {
    Surface(
        shape = Mono.ShapePill,
        color = colors.surface.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, colors.edge),
        shadowElevation = 6.dp,
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Surface(
                onClick = onAction,
                shape = Mono.ShapePill,
                color = colors.accentBlue,
            ) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.onAccent,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
            if (onDismiss != null) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(24.dp)) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Dismiss notice",
                        tint = colors.textSecondary,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}

/**
 * Resume-an-interrupted-run chip, floating just above the input pill.
 * Reuses the persisted [ResumeOffer]; never auto-resumes.
 */
@Composable
private fun ResumeChip(
    offer: com.aura.aura_ui.agent.ledger.ResumeOffer,
    colors: OverlayColorScheme,
    onResumeClick: () -> Unit,
    onResumeDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = colors.surface.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, colors.textTertiary.copy(alpha = 0.25f)),
        shadowElevation = 10.dp,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Default.Refresh,
                contentDescription = null,
                tint = colors.textSecondary,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = offer.chipLabel(),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Surface(
                onClick = onResumeClick,
                shape = Mono.ShapePill,
                color = Mono.Ink,
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                ) {
                    Text(
                        text = "Resume",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = Mono.TextOnInk,
                    )
                }
            }
            IconButton(onClick = onResumeDismiss, modifier = Modifier.size(32.dp)) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Dismiss",
                    tint = colors.textSecondary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}









/** The pill shows the voice ribbon instead of the text field. A pending question always gets the field. */
private fun showsWave(state: VoiceAssistantState, questionPending: Boolean): Boolean =
    !questionPending && (state.isListening || (state.isGeminiLiveSession && (state.isProcessing || state.isResponding)))

/**
 * Resume and Cancel for a paused on-device run, centred on top of the prompt box.
 * - Why here and not in the run controls window: that window floats at a fixed spot and covered
 *   the prompt box once it came up on pause.
 */
@Composable
private fun PausedRunControls(onResume: () -> Unit, onCancel: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RunControlButton(Icons.Default.PlayArrow, "Resume", Mono.Ink, onResume)
        Spacer(modifier = Modifier.width(16.dp))
        RunControlButton(Icons.Default.Close, "Cancel run", Color(0xFFA31621), onCancel)
    }
}

@Composable
private fun RunControlButton(icon: ImageVector, label: String, fill: Color, onClick: () -> Unit) {
    val haptic = rememberHapticFeedback()
    Box(
        modifier = Modifier
            .size(56.dp)
            .clip(CircleShape)
            .background(fill)
            .border(1.dp, Color.White.copy(alpha = 0.2f), CircleShape)
            .clickable(onClickLabel = label) {
                haptic(AuraHapticType.MEDIUM)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = label, tint = Color.White, modifier = Modifier.size(26.dp))
    }
}

@Composable
private fun AuraButtonTip(text: String, key: Any, centered: Boolean = false) {
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(key) {
        shown = true
        kotlinx.coroutines.delay(TIP_MS)
        shown = false
    }
    AnimatedVisibility(
        visible = shown,
        enter = fadeIn(tween(220)),
        exit = fadeOut(tween(220)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.End,
            modifier = Modifier.fillMaxWidth().let { if (centered) it else it.padding(end = 16.dp) },
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                color = Color.White,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF0B0B0C))
                    .padding(horizontal = 12.dp, vertical = 7.dp),
            )
            Box(
                modifier = Modifier
                    .let { if (centered) it else it.padding(end = (10 + 24 - 6).dp) }
                    .offset(y = (-5).dp)
                    .size(10.dp)
                    .graphicsLayer { rotationZ = 45f }
                    .background(Color(0xFF0B0B0C)),
            )
        }
    }
}

private const val TIP_MS = 3_500L

/**
 * Bottom Input Bar (Floating Voice Waveform Pill)
 */
@Composable
private fun InputBar(
    state: VoiceAssistantState,
    colors: OverlayColorScheme,
    onMicClick: () -> Unit,
    onTextSubmit: (String) -> Unit,
    onDismiss: () -> Unit,
    onHidePill: () -> Unit,
    onToggleCompact: () -> Unit,
    onPillDragStart: () -> Unit,
    onPillDragStep: () -> Unit,
    onPillDragEnd: () -> Unit,
    onSettingsClick: () -> Unit,
    onInputActivate: () -> Unit = {},
    onInputDeactivate: () -> Unit = {},
    /**
     * True while the agent is suspended on an `ask_user` question. Forces the pill into TEXT mode
     * — see [showWave] below for why the waveform must lose this fight.
     */
    questionPending: Boolean = false,
    modifier: Modifier = Modifier,
) {
    var textInput by remember { mutableStateOf("") }
    val hapticFeedback = rememberHapticFeedback()
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val swipeOffsetX = remember { Animatable(0f) }
    val swipeOffsetY = remember { Animatable(0f) }
    var isDraggingWindow by remember { mutableStateOf(false) }
    var pillWidthPx by remember { mutableFloatStateOf(0f) }

    val dragStartLatest by rememberUpdatedState(onPillDragStart)
    val dragStepLatest by rememberUpdatedState(onPillDragStep)
    val dragEndLatest by rememberUpdatedState(onPillDragEnd)
    val hidePillLatest by rememberUpdatedState(onHidePill)

    val swipeThresholdPx = with(density) { 68.dp.toPx() }
    val velocityThresholdPx = 850f

    val showWave = showsWave(state, questionPending)
    val rimColor by animateColorAsState(
        targetValue = if (isDraggingWindow) colors.accentBlue else colors.edge,
        label = "pillRimColor",
    )

    val pillGestureModifier = if (!state.movablePillMode) {
        Modifier
    } else {
        Modifier
            .onSizeChanged { if (it.width > 0) pillWidthPx = it.width.toFloat() }
            .graphicsLayer {
                translationX = swipeOffsetX.value
                translationY = swipeOffsetY.value
                val dist = hypot(swipeOffsetX.value, swipeOffsetY.value)
                val norm = (pillWidthPx.coerceAtLeast(320f) * 0.9f)
                alpha = if (isDraggingWindow) 0.96f else (1f - dist / norm).coerceIn(0.30f, 1f)
            }
            .pointerInput(state.inputActive, state.compactPillMode, state.movablePillMode) {
                val touchSlop = viewConfiguration.touchSlop
                val longPressMs = viewConfiguration.longPressTimeoutMillis
                val snapSpring = spring<Float>(dampingRatio = 0.78f, stiffness = 460f)
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var draggingWindow = false
                    var swiping = false
                    var dx = 0f
                    var dy = 0f
                    var activeId = down.id
                    val tracker = VelocityTracker()
                    tracker.addPosition(down.uptimeMillis, down.position)

                    try {
                        while (true) {
                            val remainingMs = (longPressMs - (android.os.SystemClock.uptimeMillis() - down.uptimeMillis))
                                .coerceAtLeast(1L)
                            val event = if (!draggingWindow && !swiping) {
                                withTimeoutOrNull(remainingMs) { awaitPointerEvent() }
                            } else {
                                awaitPointerEvent()
                            }

                            if (event == null) {
                                // Long-press timeout while finger held steady -> start window drag!
                                draggingWindow = true
                                isDraggingWindow = true
                                hapticFeedback(AuraHapticType.MEDIUM)
                                dragStartLatest()
                                continue
                            }

                            val change = event.changes.firstOrNull { it.id == activeId }
                                ?: event.changes.firstOrNull()
                                ?: break
                            activeId = change.id

                            if (!change.pressed) {
                                // Pointer lifted: quick tap exits immediately WITHOUT consuming child clicks.
                                if (draggingWindow || swiping) {
                                    change.consume()
                                }
                                if (swiping) {
                                    val v = tracker.calculateVelocity()
                                    val hideHoriz = abs(dx) >= swipeThresholdPx ||
                                        (abs(dx) >= touchSlop * 2.5f && abs(v.x) >= velocityThresholdPx)
                                    val hideDown = dy >= swipeThresholdPx ||
                                        (dy >= touchSlop * 2.5f && v.y >= velocityThresholdPx)
                                    if (hideHoriz || hideDown) {
                                        val targetX = if (hideHoriz && abs(dx) >= abs(dy)) {
                                            if (dx >= 0f) pillWidthPx.coerceAtLeast(420f) else -pillWidthPx.coerceAtLeast(420f)
                                        } else {
                                            dx
                                        }
                                        val targetY = if (hideDown && abs(dy) > abs(dx)) swipeThresholdPx * 2.4f else dy
                                        scope.launch {
                                            launch { swipeOffsetX.animateTo(targetX, tween(140)) }
                                            launch { swipeOffsetY.animateTo(targetY, tween(140)) }
                                        }.invokeOnCompletion {
                                            hidePillLatest()
                                            scope.launch {
                                                swipeOffsetX.snapTo(0f)
                                                swipeOffsetY.snapTo(0f)
                                            }
                                        }
                                    } else {
                                        scope.launch {
                                            launch { swipeOffsetX.animateTo(0f, snapSpring) }
                                            launch { swipeOffsetY.animateTo(0f, snapSpring) }
                                        }
                                    }
                                }
                                break
                            }

                            val step = change.positionChange()
                            dx += step.x
                            dy += step.y

                            if (draggingWindow) {
                                change.consume()
                                if (step != Offset.Zero) {
                                    dragStepLatest()
                                }
                            } else if (swiping) {
                                change.consume()
                                tracker.addPosition(change.uptimeMillis, change.position)
                                val snapX = dx
                                val snapY = dy.coerceAtLeast(0f)
                                scope.launch {
                                    swipeOffsetX.snapTo(snapX)
                                    swipeOffsetY.snapTo(snapY)
                                }
                            } else if (hypot(dx, dy) > touchSlop * 1.6f) {
                                if (!state.inputActive && (abs(dx) >= abs(dy) || dy > touchSlop)) {
                                    swiping = true
                                    change.consume()
                                    tracker.addPosition(change.uptimeMillis, change.position)
                                } else {
                                    break
                                }
                            }
                        }
                    } finally {
                        if (draggingWindow) {
                            isDraggingWindow = false
                            dragEndLatest()
                        }
                    }
                }
            }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(pillGestureModifier),
        shape = RoundedCornerShape(percent = 50),
        color = colors.inputBarBackground,
        border = BorderStroke(if (isDraggingWindow) 1.6.dp else 1.dp, rimColor),
        shadowElevation = if (isDraggingWindow) 14.dp else 8.dp,
    ) {
        if (state.movablePillMode && state.compactPillMode) {
            Row(
                modifier = Modifier.padding(start = 8.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Default.DragIndicator,
                    contentDescription = "Long press and drag to move pill",
                    tint = colors.textTertiary,
                    modifier = Modifier.size(16.dp),
                )
                Box(
                    modifier = Modifier
                        .width(56.dp)
                        .height(30.dp)
                        .clickable {
                            hapticFeedback(AuraHapticType.LIGHT)
                            onToggleCompact()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (showWave) {
                        VoiceWaveformVisualizer(
                            amplitude = if (state.isListening) state.audioAmplitude else 0f,
                            ink = colors.textPrimary,
                            modifier = Modifier.fillMaxWidth().height(28.dp),
                        )
                    } else {
                        Text(
                            text = when {
                                state.isProcessing -> "Thinking"
                                state.isResponding -> "Speaking"
                                else -> "Zara"
                            },
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                            color = colors.textSecondary,
                            maxLines = 1,
                        )
                    }
                }
                IconButton(
                    onClick = {
                        hapticFeedback(AuraHapticType.LIGHT)
                        onToggleCompact()
                    },
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(colors.iconBackground)
                        .semantics { contentDescription = "Expand voice pill" },
                ) {
                    Icon(
                        imageVector = Icons.Outlined.OpenInFull,
                        contentDescription = null,
                        tint = colors.textSecondary,
                        modifier = Modifier.size(15.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF0B0B0C))
                        .border(1.5.dp, Color.White.copy(alpha = if (state.isListening) 0.9f else 0.35f), CircleShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            if (state.isGeminiLiveSession || state.isListening) {
                                hapticFeedback(AuraHapticType.RECORDING_STOP)
                            } else {
                                hapticFeedback(AuraHapticType.RECORDING_START)
                            }
                            onMicClick()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    AuraLogoAvatar(size = 28.dp)
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = if (state.movablePillMode) 8.dp else 10.dp, vertical = if (state.movablePillMode) 7.dp else 8.dp),
                horizontalArrangement = Arrangement.spacedBy(if (state.movablePillMode) 6.dp else 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state.movablePillMode) {
                    Icon(
                        imageVector = Icons.Default.DragIndicator,
                        contentDescription = "Long press and drag to move pill",
                        tint = colors.textTertiary,
                        modifier = Modifier.size(15.dp),
                    )
                }
                IconButton(
                    onClick = {
                        hapticFeedback(AuraHapticType.LIGHT)
                        onDismiss()
                    },
                    modifier = Modifier
                        .size(if (state.movablePillMode) 34.dp else 40.dp)
                        .clip(CircleShape)
                        .background(colors.iconBackground),
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close chat",
                        tint = colors.textSecondary,
                        modifier = Modifier.size(if (state.movablePillMode) 17.dp else 20.dp),
                    )
                }

                // Voice waveform or text input field
                if (showWave) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.Center,
                    ) {
                        VoiceWaveformVisualizer(
                            amplitude = if (state.isListening) state.audioAmplitude else 0f,
                            ink = colors.textPrimary,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        val overlayCtx = LocalContext.current
                        val tamilUi = remember(overlayCtx) {
                            com.aura.aura_ui.zara.ZaraConfigStore.isTamilPrimary(overlayCtx)
                        }
                        val phaseLabel = when {
                            state.isListening && state.partialTranscript.isNotBlank() ->
                                state.partialTranscript
                            state.isListening -> ""
                            state.isProcessing -> "Thinking…"
                            state.isResponding -> "Speaking..."
                            else -> if (tamilUi) "Standby — \"Hey Zara\" சொல்லுங்கள்" else "Standby — Say \"Hey Zara\""
                        }
                        if (phaseLabel.isNotBlank()) {
                            Text(
                                text = phaseLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (state.isListening && state.partialTranscript.isNotBlank()) {
                                    colors.textPrimary
                                } else {
                                    colors.textSecondary
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                            )
                        }
                    }
                } else {
                    val focusRequester = remember { FocusRequester() }
                    val keyboard = LocalSoftwareKeyboardController.current
                    LaunchedEffect(state.inputActive) {
                        if (state.inputActive) {
                            runCatching { focusRequester.requestFocus() }
                            keyboard?.show()
                        }
                    }
                    Box(modifier = Modifier.weight(1f)) {
                        TextField(
                            value = textInput,
                            onValueChange = { textInput = it },
                            placeholder = {
                                Text(
                                    text = "Ask anything",
                                    color = colors.textSecondary,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester)
                                .onFocusChanged { if (!it.isFocused && state.inputActive) onInputDeactivate() },
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent,
                                unfocusedContainerColor = Color.Transparent,
                                disabledContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent,
                                cursorColor = colors.accentBlue,
                                focusedTextColor = colors.textPrimary,
                                unfocusedTextColor = colors.textPrimary,
                            ),
                            textStyle = MaterialTheme.typography.bodyMedium,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                            keyboardActions = KeyboardActions(
                                onSend = {
                                    if (textInput.isNotBlank()) {
                                        onTextSubmit(textInput)
                                        textInput = ""
                                    }
                                    onInputDeactivate()
                                },
                            ),
                        )
                        if (!state.inputActive) {
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                    ) { onInputActivate() },
                            )
                        }
                    }
                }

                // Compact button (only shown when movable Pill mode is active)
                if (state.movablePillMode) {
                    IconButton(
                        onClick = {
                            hapticFeedback(AuraHapticType.LIGHT)
                            onToggleCompact()
                        },
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(colors.iconBackground)
                            .semantics { contentDescription = "Compact voice pill" },
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.CloseFullscreen,
                            contentDescription = null,
                            tint = colors.textSecondary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                // The AURA button
                val micSize = if (state.movablePillMode) 44.dp else 48.dp
                val logoSize = if (state.movablePillMode) 31.dp else 34.dp
                Box(
                    modifier = Modifier
                        .size(micSize)
                        .clip(CircleShape)
                        .background(Color(0xFF0B0B0C))
                        .border(1.5.dp, Color.White.copy(alpha = if (state.isListening) 0.9f else 0.35f), CircleShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            if (state.isGeminiLiveSession || state.isListening) {
                                hapticFeedback(AuraHapticType.RECORDING_STOP)
                            } else {
                                hapticFeedback(AuraHapticType.RECORDING_START)
                            }
                            onMicClick()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    AuraLogoAvatar(size = logoSize)
                }

                // Send button (shown when text is entered)
                AnimatedVisibility(visible = textInput.isNotBlank()) {
                    IconButton(
                        onClick = {
                            hapticFeedback(AuraHapticType.MEDIUM)
                            onTextSubmit(textInput)
                            textInput = ""
                            onInputDeactivate()
                        },
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(colors.accentBlue),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = "Send",
                            tint = colors.onAccent,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

// ============================================================================
// NEW COMPONENTS
// ============================================================================

/**
 * The voice as a ribbon in [ink]: three sine strands that breathe with the mic level and drift
 * sideways, tapering to nothing at both ends. Calm and nearly flat in silence.
 *
 * - Contract: [amplitude] is linear RMS as a fraction of full scale (0..1), the scale every
 *   capture path reports. Pass 0 when not listening.
 * - Why dB: speech RMS sits around 0.01..0.2 of full scale, so a linear height would barely move.
 *   [waveLevel] maps [WAVE_FLOOR_DB]..[WAVE_CEIL_DB] onto 0..1, and the floor keeps room noise still.
 * - Why the level is smoothed: raw mic levels jump every 40 ms; a spring makes the ribbon swell
 *   and settle like a voice instead of flickering.
 */
@Composable
private fun VoiceWaveformVisualizer(
    amplitude: Float,
    ink: Color,
    modifier: Modifier = Modifier,
) {
    val level by animateFloatAsState(
        targetValue = waveLevel(amplitude),
        animationSpec = spring(dampingRatio = 0.7f, stiffness = 120f),
        label = "waveLevel",
    )
    val drift = rememberInfiniteTransition(label = "waveDrift")
    val phase by drift.animateFloat(
        initialValue = 0f,
        targetValue = (2 * Math.PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(WAVE_PERIOD_MS, easing = LinearEasing)),
        label = "wavePhase",
    )
    Canvas(
        modifier = modifier
            .height(48.dp)
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
    ) {
        val midY = size.height / 2f
        val maxA = size.height * 0.42f
        val baseA = size.height * 0.04f
        WAVE_STRANDS.forEach { (freq, speed, alpha) ->
            val path = Path()
            val a = baseA + maxA * level
            var x = 0f
            while (x <= size.width) {
                val t = x / size.width
                val taper = kotlin.math.sin(Math.PI * t).toFloat()
                val y = midY + a * taper * kotlin.math.sin(t * freq * 2 * Math.PI + phase * speed).toFloat()
                if (x == 0f) path.moveTo(x, y) else path.lineTo(x, y)
                x += 3f
            }
            drawPath(path, ink.copy(alpha = alpha), style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
        }
    }
}

/** Linear RMS (0..1 of full scale) → 0..1 on a dB scale; 0 below the noise floor. */
private fun waveLevel(rms: Float): Float {
    if (rms <= 0f) return 0f
    val db = 20f * kotlin.math.log10(rms)
    return ((db - WAVE_FLOOR_DB) / (WAVE_CEIL_DB - WAVE_FLOOR_DB)).coerceIn(0f, 1f)
}

/** Each strand: cycles across the width, drift speed, opacity. */
private val WAVE_STRANDS = listOf(Triple(1.5f, 1f, 0.95f), Triple(2.2f, -1.4f, 0.5f), Triple(3.1f, 2f, 0.28f))
private const val WAVE_PERIOD_MS = 2_400

/** Below this the mic is treated as silence. Raise it if room noise moves the ribbon. */
private const val WAVE_FLOOR_DB = -48f

/** Full height. Lower it if normal speech never reaches the top. */
private const val WAVE_CEIL_DB = -12f








// ============================================================================
// PREVIEW
// ============================================================================



