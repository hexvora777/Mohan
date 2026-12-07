package com.aura.aura_ui.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.aura.aura_ui.MainActivity
import com.aura.aura_ui.R
import com.aura.aura_ui.agent.AgentStreamEvent
import com.aura.aura_ui.agent.AuraAgent
import com.aura.aura_ui.agent.ToolVerbs
import com.aura.aura_ui.agent.conversation.progressToolName
import com.aura.aura_ui.agent.hitl.AskUserBroker
import com.aura.aura_ui.agent.hitl.PendingQuestion
import com.aura.aura_ui.agent.ledger.ResumeOffer
import com.aura.aura_ui.agent.ledger.RunLedgerStore
import com.aura.aura_ui.agent.memory.EncryptedJsonStore
import com.aura.aura_ui.agent.llm.LlmEndpointCatalog
import com.aura.aura_ui.voice.LocalVoiceModels
import com.aura.aura_ui.voice.LocalVoices
import com.aura.aura_ui.voice.PiperSpeaker
import com.aura.aura_ui.voice.MoonshineStt
import com.aura.mcp.bridge.McpScope
import com.aura.mcp.server.McpToolScopes
import com.aura.aura_ui.mcp.bridge.ProviderKeyStore
import com.aura.aura_ui.conversation.ConversationPhase
import com.aura.aura_ui.conversation.ConversationViewModel
import com.aura.aura_ui.accessibility.AuraAccessibilityService
import com.aura.aura_ui.accessibility.ScreenCapturePermissionActivity
import com.aura.aura_ui.data.preferences.ThemeManager
import com.aura.aura_ui.presentation.overlay.FloatingCardPayload
import com.aura.aura_ui.presentation.screens.VoiceAssistantCallbacks
import com.aura.aura_ui.presentation.screens.VoiceAssistantOverlay
import com.aura.aura_ui.presentation.screens.VoiceAssistantState
import com.aura.aura_ui.ui.theme.AuraUITheme
import com.aura.aura_ui.voice.ListeningModeController
import com.aura.aura_ui.network.ConnectionManager
import com.aura.aura_ui.network.ConnectionState
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import android.animation.ValueAnimator
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.graphics.Brush
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import com.aura.aura_ui.compat.ForegroundServiceCompat
import com.aura.aura_ui.compat.ForegroundServiceCompat.startForegroundSafely
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
/**
 * AuraOverlayService - System-wide overlay service for AURA voice assistant.
 * 
 * This service displays the voice assistant UI as a system overlay,
 * allowing users to interact with AURA while using other apps.
 * 
 * Key features:
 * - True system overlay (TYPE_APPLICATION_OVERLAY)
 * - Foreground service with persistent notification
 * - Full Compose UI support via ComposeView
 * - Proper lifecycle management for ViewModel
 * - WebSocket connection via VoiceCaptureController
 * - Touch handling for interactive overlay
 * - Back button handling for dismissal
 * - Wake lock management for voice capture
 * 
 * Edge cases handled:
 * - Permission denied: Falls back gracefully
 * - Service killed: Restarts via START_STICKY
 * - Configuration changes: Properly handled
 * - Memory pressure: Cleanup on low memory
 * - Screen rotation: Window params auto-update
 * - Multiple show/hide calls: Singleton pattern
 */
class AuraOverlayService : Service(), LifecycleOwner, SavedStateRegistryOwner {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface AuraServicesEntryPoint {
        fun connectionManager(): ConnectionManager
    }

    companion object {
        private const val TAG = "AuraOverlayService"


        private const val NOTIFICATION_ID = 1001

        /** How long "Speak" on a question listens. */
        private const val ANSWER_WINDOW_MS = 10_000L

        /**
         * Longest the status strip may outlive the run that allowed it, waiting for its
         * last caption to finish.
         *
         * A cap, not a duration — the normal exit is the pacer publishing a null utterance,
         * which happens well inside this. It exists for the speech paths that never retract:
         * `AuraTTSManager.speak` publishes once and is done, so without a ceiling the strip
         * would sit on the user's screen until something else happened to clear it.
         *
         * 4 s covers the Live pacer's worst case — the catch-up running to the end of a long
         * sentence (~800 ms) followed by `CAPTION_DWELL_MS` (1.5 s) — with room to spare.
         */
        private const val STRIP_FAREWELL_MAX_MS = 4_000L
        // OxygenOS/OnePlus Live Alert chips truncate hard past ~15 chars.
        private const val CHIP_MAX_CHARS = 15
        private const val CHANNEL_ID_WORKING = "aura_working_channel" // For Live Alert / Dynamic Island
        private const val CHANNEL_ID_SILENT = "aura_overlay_silent"
        private const val CHANNEL_ID_PILL_HIDDEN = "aura_overlay_pill_hidden"
        private const val ACTION_SHOW = "com.aura.SHOW_OVERLAY"
        const val ACTION_HIDE = "com.aura.HIDE_OVERLAY"
        private const val ACTION_SHOW_AND_LISTEN = "com.aura.SHOW_AND_LISTEN" // For wake word trigger
        private const val ACTION_MINIMIZE = "com.aura.MINIMIZE_OVERLAY"
        private const val ACTION_RESTORE = "com.aura.RESTORE_OVERLAY"
        const val ACTION_RESTORE_PILL = "com.aura.RESTORE_PILL"
        const val ACTION_HIDE_PILL = "com.aura.HIDE_PILL"
        const val ACTION_RESTORE_CARD = "com.aura.RESTORE_CARD"
        const val ACTION_TOGGLE_COMPACT = "com.aura.TOGGLE_COMPACT"
        const val ACTION_CANCEL_TASK = "com.aura.CANCEL_TASK"

        /**
         * Only makes sure this service is alive: a remote MCP run started and needs the status
         * strip, run controls and report card, which live here. Opens nothing.
         */
        const val ACTION_ATTACH_RUN_SURFACE = "com.aura.ATTACH_RUN_SURFACE"

        /**
         * Run a task exactly as if it had been typed into the overlay — pill, THINKING phase,
         * stream events, spoken reply, control-lock handling and all.
         *
         * Added for the eval cockpit, which previously called [AuraAgent.runFromSavedSettings]
         * itself. That measured a code path no user ever takes: none of [executeAgent]'s control
         * handling ran, so a suite could keep issuing tasks straight past a human pause. The
         * caller learns the outcome through [AgentRunBridge].
         */
        const val ACTION_RUN_TASK = "com.aura.RUN_TASK"
        const val EXTRA_TASK_TEXT = "task_text"

        /** A button on [QuestionNotification]: answers [EXTRA_QUESTION_ID] with [EXTRA_ANSWER]. */
        const val ACTION_ANSWER_QUESTION = "com.aura.ANSWER_QUESTION"
        const val EXTRA_QUESTION_ID = "question_id"
        const val EXTRA_ANSWER = "answer"
        const val EXTRA_OPEN_SOURCE = "open_source"
        const val EXTRA_WAKE_COMMAND = "wake_command"

        /** How long a question waits on the card before [QuestionNotification] also shows it. */
        private const val QUESTION_NOTIFY_DELAY_MS = 10_000L

        private var instance: AuraOverlayService? = null

        /**
         * Check if overlay permission is granted
         */
        fun canDrawOverlays(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Settings.canDrawOverlays(context)
            } else {
                true
            }
        }

        /**
         * Refuses to open the assistant while the remote gate blocks (kill switch, blocklist,
         * version floor), and shows the full-screen block page instead.
         *
         * - Why here: every trigger (wake word, volume-button shortcut, assist gesture, app)
         *   funnels through [show]/[showAndListen], so this covers them all before the
         *   foreground service is even started.
         */
        private fun refusedByRemoteGate(context: Context): Boolean {
            if (!com.aura.aura_ui.remote.RemoteGateManager.isBlocked()) return false
            Log.w(TAG, "Overlay refused — remote gate is blocking")
            com.aura.aura_ui.remote.GateEnforcer.openBlockScreen(context)
            return true
        }

        /**
         * Show the overlay
         */
        /** @param source how the user opened AURA, for the `aura_open` analytics event */
        fun show(context: Context, source: String = "app") {
            if (refusedByRemoteGate(context)) return
            com.aura.aura_ui.telemetry.AuraAnalytics.assistantOpened(context, source)
            if (!canDrawOverlays(context)) {
                Log.w(TAG, "Cannot show overlay - permission not granted")
                return
            }
            val intent = Intent(context, AuraOverlayService::class.java).apply {
                action = ACTION_SHOW
            }
            // Android 12+ rejects a background foreground-service start with
            // ForegroundServiceStartNotAllowedException, which would crash the
            // *caller* (wake word, boot receiver, MCP reconnect). Degrade instead.
            if (!ForegroundServiceCompat.startSafely(context, intent)) {
                Log.w(TAG, "Overlay service start refused — app is not foreground-eligible")
            }
        }

        /**
         * Show the overlay and immediately start listening.
         * Called by wake word detection to auto-start voice capture.
         */
        /** @param source how the user opened AURA, for the `aura_open` analytics event */
        fun showAndListen(context: Context, source: String = "app", wakeCommand: String? = null) {
            if (refusedByRemoteGate(context)) return
            com.aura.aura_ui.telemetry.AuraAnalytics.assistantOpened(context, source)
            if (!canDrawOverlays(context)) {
                Log.w(TAG, "Cannot show overlay - permission not granted")
                return
            }
            val intent = Intent(context, AuraOverlayService::class.java).apply {
                action = ACTION_SHOW_AND_LISTEN
                putExtra(EXTRA_OPEN_SOURCE, source)
                if (!wakeCommand.isNullOrBlank()) putExtra(EXTRA_WAKE_COMMAND, wakeCommand)
            }
            if (!ForegroundServiceCompat.startSafely(context, intent)) {
                Log.w(TAG, "Wake-word overlay start refused — app is not foreground-eligible")
            }
        }

        /**
         * Hide the overlay
         */
        fun hide(context: Context) {
            val intent = Intent(context, AuraOverlayService::class.java).apply {
                action = ACTION_HIDE
            }
            context.startService(intent)
        }

        /**
         * Tear down an already-running overlay without starting a new service just to hide it.
         * This is used when AccessibilityService is being disabled by the restricted-app gate.
         */
        fun hideIfRunning() {
            val service = instance ?: return
            if (Looper.myLooper() == Looper.getMainLooper()) {
                service.hideOverlay()
            } else {
                Handler(Looper.getMainLooper()).post {
                    instance?.hideOverlay()
                }
            }
        }

        /**
         * Minimize overlay during automation - hide UI but keep service running.
         * Shows "executing command" notification.
         */
        fun minimize(context: Context) {
            instance?.minimizeOverlay(showExecutingNotification = true)
        }
        
        /**
         * Temporarily hide overlay without showing "executing" notification.
         * Used when opening settings or other non-command activities.
         */
        fun temporarilyHide(context: Context) {
            instance?.minimizeOverlay(showExecutingNotification = false)
        }

        /**
         * Restore overlay after automation completes
         */
        fun restore(context: Context) {
            instance?.restoreOverlay()
        }

        /** True while the overlay is up (shown or minimized) and may own the microphone. */
        fun isVisible(): Boolean = instance?.isOverlayVisible?.value == true

        /** True when the visual Pill has been swiped/hidden while the session remains active. */
        fun isPillHiddenByUser(): Boolean = ZaraOverlayController.state.value.pillHiddenByUser

        /** Restore the visual Pill without interrupting voice capture, Live session, or tasks. */
        fun restorePill(context: Context) {
            val svc = instance
            if (svc != null) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    svc.setPillVisuallyHidden(false)
                } else {
                    Handler(Looper.getMainLooper()).post { instance?.setPillVisuallyHidden(false) }
                }
                return
            }
            show(context, source = "restore_pill")
        }

        /** True only while an overlay voice loop session is actively holding microphone resources. */
        fun isVoiceSessionActive(): Boolean = instance?.voiceOn == true

        /**
         * Get the service instance
         */
        fun getInstance(): AuraOverlayService? = instance
    }

    // Lifecycle management for Compose
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry 
        get() = savedStateRegistryController.savedStateRegistry

    // Service components
    private var windowManager: WindowManager? = null

    private var windowHost: Context? = null
    private fun uiHostContext(): Context =
        windowHost ?: com.aura.aura_ui.accessibility.ScreenGeometry.windowHostContext(this).also {
            windowHost = it
        }

    private class OverlayHostLayout(context: Context) : FrameLayout(context) {
        var latestRawX: Float = 0f
        var latestRawY: Float = 0f

        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            latestRawX = ev.rawX
            latestRawY = ev.rawY
            return super.dispatchTouchEvent(ev)
        }
    }

    /** Watches whether the overlay actually reached the screen; cancelled on teardown. */
    private var visibilityProbe: OverlayVisibilityProbe? = null
    private var overlayView: OverlayHostLayout? = null
    private var overlayComposeView: ComposeView? = null

    @Volatile private var isDraggingPill = false
    private var dragStartRawX = 0f
    private var dragStartRawY = 0f
    private var dragStartWinX = 0
    private var dragStartWinY = 0
    private var lastAppliedPillX = Int.MIN_VALUE
    private var lastAppliedPillY = Int.MIN_VALUE
    private var pillHiddenForCapture = false
    private var displayListener: DisplayManager.DisplayListener? = null

    /** Longest a single agent step may go without a tool event before the guard lapses. */
    private val AGENT_DRIVING_MAX_MS = 90_000L

    /**
     * True from the agent's first tool call until the run finishes.
     *
     * Guards the one rule that matters for a screen-sized overlay: while the agent is
     * driving the device, this window must not take touches. Kept as plain state rather
     * than derived from [_isMinimized] because minimize/restore is a *visual* concern
     * that turned out not to track "is automation running" — restores for HITL, for
     * status, and on finish all un-minimized the overlay mid-run and handed the touch
     * trap straight back.
     */
    private val _agentDrivingState = MutableStateFlow(false)
    private val _externalFloatingCardShowing = MutableStateFlow(false)

    @Volatile
    private var agentDriving = false
        set(value) {
            field = value
            agentDrivingSince = if (value) SystemClock.elapsedRealtime() else 0L
            _agentDrivingState.value = value
        }

    /**
     * When [agentDriving] was last set, for the staleness guard below.
     *
     * A guard whose "off" switch has exactly one caller is a latch waiting to happen —
     * a run that dies without emitting [AgentStreamEvent.Finished] (observed on device:
     * two sessions with `endReason: null`) would otherwise leave the overlay permanently
     * untouchable, which is a worse failure than the freeze this guard exists to prevent.
     */
    @Volatile
    private var agentDrivingSince = 0L

    /**
     * [agentDriving], but false once the claim goes stale. Nothing legitimately drives the
     * device for this long without a tool event, so an older claim means the run died
     * without telling us and the user must get their overlay back.
     */
    private val agentDrivingNow: Boolean
        get() = agentDriving &&
            (SystemClock.elapsedRealtime() - agentDrivingSince) < AGENT_DRIVING_MAX_MS

    /**
     * True only while an `ask_user` card is on screen waiting for the person to answer.
     * The single legitimate reason to be touchable during a run: the run is blocked on
     * that answer, so nothing is being driven underneath.
     */
    @Volatile
    private var hitlAwaitingInput = false

    // Live Alert pill animation state (replaces floating toast overlay)
    private var _workingVerb: String = "Working"
    private var _workingStepCurrent: Int = 0
    private var _workingStepTotal: Int = 0
    private var _workingGoal: String = ""
    private var _taskStartTime: Long = 0L
    private var _dotAnimJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    // State management
    private val _isOverlayVisible = MutableStateFlow(false)
    val isOverlayVisible: StateFlow<Boolean> = _isOverlayVisible.asStateFlow()
    
    private val _isMinimized = MutableStateFlow(false)
    val isMinimized: StateFlow<Boolean> = _isMinimized.asStateFlow()

    // Coroutine scope for service
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** The bottom-centre run controls — Pause for the whole run, Cancel once paused. */
    private val pausePill by lazy {
        com.aura.aura_ui.presentation.overlay.PausePillOverlay(this)
    }

    /** The report/response card shown at a non-blocking spot; see [RemoteRun] and [ZaraOverlayController]. */
    private val reportCard by lazy {
        com.aura.aura_ui.presentation.overlay.RunReportOverlay(
            context = this,
            lifecycleOwner = this,
            savedStateOwner = this,
            onClose = { com.aura.aura_ui.services.RemoteRun.shared.dismissReport() },
            onSwipeDismiss = { cardKey, label ->
                ZaraOverlayController.dismissFloatingCard(cardKey, label)
                scheduleUndoBannerAutoClear()
                renderStatusStrip(
                    runActive = com.aura.aura_ui.services.ControlLockStore.shared.localRunning.value ||
                        com.aura.aura_ui.services.RemoteRun.shared.active.value,
                )
            },
        )
    }

    /** The `ask_user` question card at the top of the screen; see [startHitlObserver]. */
    private val questionCard by lazy {
        com.aura.aura_ui.presentation.overlay.QuestionCardOverlay(
            context = this,
            lifecycleOwner = this,
            savedStateOwner = this,
            onType = { answerByTyping() },
            onSpeak = { answerBySpeaking() },
            onSwipeHide = { questionId ->
                // Visual-only swipe dismissal: confirmation stays alive in AskUserBroker.
                ZaraOverlayController.dismissQuestionCardVisually(questionId)
                updateNotification(_isOverlayVisible.value)
                renderStatusStrip(
                    runActive = com.aura.aura_ui.services.ControlLockStore.shared.localRunning.value ||
                        com.aura.aura_ui.services.RemoteRun.shared.active.value,
                )
            },
        )
    }

    private var floatingCardsJob: Job? = null
    private var undoClearJob: Job? = null

    /** Previous value of the paused flag, so the paused report fires on the edge only. */
    private var pausedWas = false

    /** Previous value of the run flag, so the strip can act on the edge rather than the level. */
    private var runWasActive = false

    /** The status strip under the notch. Shown on every device; see [AgentStatusOverlay]. */
    private val statusStrip by lazy {
        com.aura.aura_ui.presentation.overlay.AgentStatusOverlay(this)
    }

    // MCP device connection state — tracked separately from voice overlay visibility
    private var isMcpDeviceConnected = false

    // HITL: when the agent calls ask_user mid-task the chat is often minimized to
    // the automation pill — restore it so the question card is actually visible.
    private var hitlObserverJob: Job? = null
    private var mcpConnectionObserverJob: Job? = null
    private var edgeGlowSettingJob: Job? = null
    // Debounce: suppress repeated "Connected" chip expansions within 30 s
    private var lastConnectedChipMs = 0L

    /**
     * The voice conversation: authentic Gemini Live API (`LiveVoice` over BidiGenerateContent
     * WebSocket with native audio & function calling) or explicit On-device mode (`LocalVoice`).
     * Never falls back silently when Gemini Live fails.
     */
    @Volatile private var lastLiveUserTranscriptForMirror: String = ""
    @Volatile private var lastLiveModelLabelForDiagnostics: String = "gemini-live"

    private val voiceLoopLazy = lazy {
        com.aura.aura_ui.voice.VoiceLoop(
            applicationContext,
            serviceScope,
            { heard -> onVoiceHeard(heard) },
            liveCallbacks = object : com.aura.aura_ui.voice.VoiceLoop.LiveTurnCallbacks {
                override fun onUserTranscriptFinal(transcript: String) {
                    val stripped = com.aura.aura_ui.zara.ZaraTamilCommandEngine.stripLeadingWakePhrase(transcript)
                    val effectiveText = if (stripped.isNotBlank()) stripped else transcript
                    conversationViewModel.addRecentCommand(effectiveText)
                    if (answerPendingQuestion(effectiveText)) return
                    lastLiveUserTranscriptForMirror = effectiveText
                    conversationViewModel.clearAgentOutputs()
                    conversationViewModel.clearAgentSteps()
                    conversationViewModel.finalizeStreamingUserMessage(effectiveText)
                    conversationViewModel.updatePartialTranscript("")
                    com.aura.aura_ui.zara.VoiceSessionContext.shared.recordUserTurn(
                        effectiveText,
                        intent = "GEMINI_LIVE",
                    )
                }

                override fun onAssistantSpeechPartial(fullText: String) {
                    conversationViewModel.startOrUpdateStreamingAiMessage(fullText)
                    com.aura.aura_ui.services.AgentStatusRegistry.setSpoken(fullText)
                }

                override fun onAssistantTurnCompleted(transcript: String, completed: Boolean) {
                    val clean = transcript.trim()
                    if (clean.isNotEmpty()) {
                        val modelLabel = lastLiveModelLabelForDiagnostics
                        ZaraOverlayDiagnostics.geminiResponseReceived("gemini_live", modelLabel, clean.length, isError = !completed)
                        conversationViewModel.finalizeStreamingAiMessage(clean)
                        ZaraOverlayDiagnostics.responseRendered("conversation_view_model_live", "gemini_live", clean.length, drawn = true)
                        com.aura.aura_ui.services.AgentStatusRegistry.setSpoken(clean)
                        com.aura.aura_ui.zara.VoiceSessionContext.shared.recordAssistantTurn(
                            clean,
                            actionSummary = "GEMINI_LIVE",
                        )
                        val userTurn = lastLiveUserTranscriptForMirror
                        if (userTurn.isNotBlank()) {
                            serviceScope.launch(Dispatchers.IO) {
                                com.aura.aura_ui.agentcore.AgentCore.get(this@AuraOverlayService)
                                    .mirrorSurfaceTurn(userTurn, clean)
                            }
                        }
                    } else if (!completed) {
                        conversationViewModel.cancelStreamingMessages()
                    }
                }

                override fun onToolEvent(toolName: String, running: Boolean, ok: Boolean, summary: String) {
                    if (running) {
                        conversationViewModel.startAgentStep(toolName, toolToVerb(toolName), summary)
                        com.aura.aura_ui.island.OriginIslandController.startThinking(this@AuraOverlayService, toolToVerb(toolName))
                    } else if (ok) {
                        conversationViewModel.completeAgentStep(toolName, summary.take(80))
                    } else {
                        conversationViewModel.failAgentStep(toolName, summary.take(80))
                    }
                }

                override fun onModelResolved(modelName: String, displayLabel: String) {
                    lastLiveModelLabelForDiagnostics = modelName
                    conversationViewModel.updateProcessingContext("Gemini Live · $displayLabel")
                }

                override fun onLiveFailure(failure: com.aura.aura_ui.voice.live.LiveFailure) {
                    val tamil = com.aura.aura_ui.zara.ZaraConfigStore.prefersTamil(this@AuraOverlayService)
                    val localized = failure.localizedMessage(tamil)
                    ZaraOverlayDiagnostics.overlayError("gemini_live.${failure.kind.name}", failure.technicalDetail)
                    conversationViewModel.setError(localized)
                    com.aura.aura_ui.services.AgentStatusRegistry.setSpoken(localized)
                    com.aura.aura_ui.island.OriginIslandController.setStandby(this@AuraOverlayService)
                }
            },
        ).also(::followVoice)
    }
    private val voiceLoop get() = voiceLoopLazy.value

    /** True while a voice conversation is open; a reply is spoken only then. */
    private val voiceOn: Boolean get() = voiceLoopLazy.isInitialized() && voiceLoop.active

    /** Tracks whether this overlay session already played its opening greeting once. */
    @Volatile private var hasGreetedThisSession = false
    @Volatile private var suppressNextPauseVoiceCut = false

    // ViewModel for conversation state (service-scoped)
    private val conversationViewModel = ConversationViewModel()

    // ── Phase 3 slice 1 — on-device agent (typed-text path) ──────────────────
    // AuraAgent is per-call self-contained (each run spins up its own in-process
    // MCP server + bridges and tears them down in finally), so the overlay can
    // own one instance and call runFromSavedSettings() directly — no bridge
    // hoisting needed for correctness. [agentRunJob] tracks the active run so the
    // cancel button can stop a long (maxIterations=50) loop mid-flight.
    private val auraAgent by lazy { AuraAgent(applicationContext) }

    /** Writes each finished overlay conversation into the diary. See [AgentLaneEpisodeWriter]. */
    private val episodeWriter by lazy {
        val memory = com.aura.aura_ui.agent.memory.memoryService(applicationContext)
        val reconciler = com.aura.aura_ui.agent.conversation.brainFactReconciler(applicationContext, memory)
        com.aura.aura_ui.agent.conversation.AgentLaneEpisodeWriter(
            com.aura.aura_ui.agent.conversation.AgentBrainSummarizer(applicationContext),
            memory,
            saveFact = { reconciler.reconcile(it) },
        )
    }

    /**
     * The goal an ACTION_RUN_TASK intent handed us — the eval cockpit and AndroidWorld's only door.
     * A run whose text matches it is a benchmark task, not something the person asked for, so it
     * stays out of memory.
     */
    @Volatile private var harnessTaskText: String? = null
    private val providerKeyStore by lazy { ProviderKeyStore(applicationContext) }
    private var agentRunJob: Job? = null

    // Tap-to-type: the overlay window is FLAG_NOT_FOCUSABLE by default (so it never
    // steals the global input/focus channel), which also blocks the IME. We flip it
    // focusable only while the user is typing. Compose-backed so the input bar
    // recomposes (requests focus / shows keyboard) when this changes.
    private val inputActiveState = mutableStateOf(false)

    /**
     * Toggle the overlay window's input focusability via [WindowManager.updateViewLayout].
     * The overlay is [WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE] by default (see
     * [createWindowParams]) — that's what keeps a screen-sized transparent window from
     * stealing focus from apps beneath it, but it also prevents the soft keyboard from
     * attaching. Clear the flag only while typing, then restore it.
     */
    private fun setOverlayInputFocusable(focusable: Boolean) {
        val view = overlayView ?: return
        val params = view.layoutParams as? WindowManager.LayoutParams ?: return
        val currentlyFocusable =
            (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) == 0
        if (currentlyFocusable == focusable) return
        params.flags = if (focusable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        runCatching { windowManager?.updateViewLayout(view, params) }
            .onFailure { Log.w(TAG, "updateViewLayout(focusable=$focusable) failed: ${it.message}") }
        Log.d(TAG, "Overlay input focusable=$focusable")
    }

    /**
     * Enable or disable pointer delivery to the overlay panel window.
     *
     * NOT_TOUCH_MODAL only lets events land outside the window reach the app behind. The
     * panel itself still consumes anything inside its bounds, and it sits over the bottom
     * of the screen where the agent frequently taps — so automation must make the window
     * explicitly NOT_TOUCHABLE before the underlying app receives any gesture.
     */
    private fun setOverlayTouchable(touchable: Boolean) {
        val view = overlayView ?: return
        val params = view.layoutParams as? WindowManager.LayoutParams ?: return

        // THE INVARIANT: while the agent is driving the device, this window must not
        // take touches — no matter which path asked for them.
        //
        // The old code minimized (and so un-touchabled) only on the first *device*
        // action, which left the window touchable through set_plan / launch_app /
        // perceive_screen, and re-touchable after every restore. Those gaps are the
        // measured freeze. Enforcing it here rather than at each call site means a
        // future caller cannot reopen the hole by accident.
        //
        // HITL is the deliberate exception: ask_user draws option chips the user is
        // required to tap, and the run is blocked waiting on that answer, so nothing
        // is being driven underneath.
        val desired = touchable && (!agentDrivingNow || hitlAwaitingInput)
        if (touchable && !desired) {
            Log.d(TAG, "Overlay touch request refused — agent is driving")
        }

        val currentlyTouchable =
            (params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0
        if (currentlyTouchable == desired) return
        params.flags = if (desired) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        runCatching { windowManager?.updateViewLayout(view, params) }
            .onFailure { Log.w(TAG, "updateViewLayout(touchable=$desired) failed: ${it.message}") }
        Log.d(TAG, "Overlay touchable=$desired (requested=$touchable, agentDriving=$agentDriving)")
    }

    /**
     * User tapped the text field or "Type": make the window focusable so the IME can attach.
     * - Contract: the mic closes (typing replaces talking), and touches on the keyboard never
     *   pause a running task (`ControlLockStore.userWithAura`).
     */
    private fun activateTextInput() {
        if (voiceOn) voiceLoop.quiet(keepStandbyWake = false)
        com.aura.aura_ui.services.ControlLockStore.shared.userWithAura = true
        setOverlayInputFocusable(true)
        inputActiveState.value = true
    }

    /** Typing ended (send / focus loss / dismiss) — restore the non-focusable window. */
    private fun deactivateTextInput() {
        inputActiveState.value = false
        com.aura.aura_ui.services.ControlLockStore.shared.userWithAura = false
        setOverlayInputFocusable(false)
    }


    /** True once any built-in or custom provider has usable credentials (or selected keyless). */
    private fun isAgentConfigured(): Boolean =
        com.aura.aura_ui.agent.conversation.BrainChat.isConfigured(applicationContext)

    /**
     * Route a typed command to the on-device [AuraAgent] instead of the legacy
     * Python `/ws/device` path. Renders the user message + THINKING, runs the
     * agent loop, then shows the final answer (or a friendly error) and returns
     * to IDLE. The run is cancellable via the overlay/notification cancel buttons
     * ([agentRunJob]); only one run is active at a time.
     *
     * Note: this is the always-works *typed* floor (Phase 3 slice 1). Speaking the
     * result (TTS) and spoken input (STT) are the next slices.
     */
    private fun runOnDeviceAgent(text: String, source: String = "text") {
        if (text.isBlank()) return

        if (agentRunJob?.isActive == true) {
            Log.d(TAG, "runOnDeviceAgent: a run is already active — ignoring '$text'")
            return
        }
        agentRunJob = serviceScope.launch { executeAgent(text, source) }
    }


    /**
     * If the agent is suspended on an `ask_user` question, treat [text] as the answer.
     *
     * ### Why this is a chokepoint and not a branch in one caller
     *
     * The typed path had this check and the SPOKEN path did not, so answering out loud started a
     * brand-new run — the agent asked "which Amma?", the user said "Amma", and that became a
     * fresh task while the original run sat waiting for an answer that had already been given.
     * Voice is the default input on this device (Silero → Moonshine → agent), so the lane most
     * people use was the broken one.
     *
     * One rule, stated once: **while a question is pending, the next thing the user says or types
     * is the answer to it.** Every lane routes through here — typed text, transcribed speech, and
     * the Live plane's transcript — so a new input path cannot quietly miss it.
     *
     * Answering is idempotent and first-wins: [AskUserBroker.answer] is synchronized and returns
     * false for a stale id, so a voice answer and a tapped chip racing each other resolve once.
     *
     * @return true when the text was consumed as an answer and must NOT start a run.
     */
    private fun answerPendingQuestion(text: String): Boolean {
        if (text.isBlank()) return false
        val sharedBroker = AskUserBroker.shared
        val pendingQ = sharedBroker.pending.value
        if (pendingQ != null) {
            if (sharedBroker.isLocked()) {
                val unlockMsg = "Please unlock your phone to answer that question."
                conversationViewModel.addAssistantMessage(unlockMsg)
                speak(unlockMsg, com.aura.aura_ui.voice.VoiceLoop.After.ANSWER)
                return true
            }
            val accepted = sharedBroker.answer(pendingQ.id, text.trim())
            if (accepted) {
                Log.i(TAG, "ask_user answered: \"${text.trim()}\"")
                conversationViewModel.addUserMessage(text.trim())
                if (voiceOn) {
                    val localActive = agentRunJob?.isActive == true
                    val remoteActive = com.aura.aura_ui.services.RemoteRun.shared.active.value
                    voiceLoop.setExternalRunActive(localActive || remoteActive)
                    if (!localActive && !remoteActive) {
                        voiceLoop.listen(reason = "hitl_answered")
                    }
                }
            }
            return accepted
        }

        val corePrompt = com.aura.aura_ui.agentcore.AgentCore.get(this).broker.pending.value.firstOrNull() ?: return false
        if (sharedBroker.isLocked()) {
            val unlockMsg = "Please unlock your phone to answer that question."
            conversationViewModel.addAssistantMessage(unlockMsg)
            speak(unlockMsg, com.aura.aura_ui.voice.VoiceLoop.After.ANSWER)
            return true
        }
        com.aura.aura_ui.agentcore.AgentCore.get(this).broker.answer(corePrompt.id, text.trim())
        conversationViewModel.addUserMessage(text.trim())
        return true
    }

    /** @param source `text`, `voice` or `external`, for the `agent_task` analytics event */
    private suspend fun executeAgent(text: String, source: String) {
        // Before anything else, including the control-command parser below: an answer is not a
        // command and must not be reinterpreted as one. See [answerPendingQuestion].
        if (answerPendingQuestion(text)) return

        // Spec 2026-08-02 — control commands are handled HERE, not in runOnDeviceAgent.
        // This function is the funnel BOTH paths reach: the typed path arrives via
        // runOnDeviceAgent, and the voice path calls this directly (see the KDoc above —
        // it bypasses the re-entrancy guard on purpose). The hook lived upstairs, so
        // spoken "pause" only ever worked on typed input, which is exactly the reported
        // "it says paused but it is actually running".
        val lock = com.aura.aura_ui.services.ControlLockStore.shared
        val tamilPrimary = com.aura.aura_ui.zara.ZaraConfigStore.prefersTamil(this@AuraOverlayService)
        val strippedForControl = com.aura.aura_ui.zara.ZaraTamilCommandEngine.stripLeadingWakePhrase(text)
            .ifBlank { text.trim() }
        val isStandbyRequest = lock.activeTask == null &&
            com.aura.aura_ui.zara.ZaraTamilCommandEngine.isStandbyVoiceCommand(
                strippedForControl,
                strippedForControl.lowercase(java.util.Locale.ROOT),
            )
        if (isStandbyRequest) {
            val standbyRes = com.aura.aura_ui.zara.ZaraTamilCommandEngine.tryStandbyCommand(
                strippedForControl,
                strippedForControl.lowercase(java.util.Locale.ROOT),
                tamilPrimary,
            )
            if (standbyRes != null) {
                conversationViewModel.clearAgentOutputs()
                conversationViewModel.clearAgentSteps()
                conversationViewModel.addUserMessage(text)
                conversationViewModel.addAssistantMessage(standbyRes.replyText)
                finishRun(
                    reply = standbyRes.replyText,
                    card = null,
                    after = com.aura.aura_ui.voice.VoiceLoop.After.CLOSE,
                )
                return
            }
        }
        val hasVoiceClarificationPending =
            com.aura.aura_ui.zara.VoiceSessionContext.shared.peekPendingClarification() != null ||
                com.aura.aura_ui.zara.ZaraTamilCommandEngine.hasPendingCall()
        if (!hasVoiceClarificationPending && handleControlUtterance(text)) return

        // Spec 2026-08-02 — refuse new work while the human has the wheel, OUT LOUD.
        val pausedOn = lock.activeTask
        if (lock.isPausedByHuman && pausedOn != null) {
            val refusal = "I'm paused on $pausedOn. Say continue to carry on, or drop it to start something new."
            conversationViewModel.addUserMessage(text)
            conversationViewModel.addAssistantMessage(refusal)
            speak(refusal, com.aura.aura_ui.voice.VoiceLoop.After.FOLLOW_UP)
            return
        }
        if (lock.isPausedByHuman) lock.resume()

        // Gemini-First Gateway Pipeline (Input Normalization + Context Hydration + 16-Point Tracing)
        val turnStartedAt = System.currentTimeMillis()
        val preAudioSnap = com.aura.aura_ui.zara.ZaraDiagnosticTracer.snapshotAudioCapture()
        val sessionSnapshot = com.aura.aura_ui.zara.VoiceSessionContext.shared.snapshot()

        val nluStartAt = System.currentTimeMillis()
        val routeDecision = com.aura.aura_ui.zara.ZaraUnifiedRouter.planTurn(
            rawInput = text,
            contextSnapshot = sessionSnapshot,
            tamilConfigured = tamilPrimary,
            directCommandsEnabled = com.aura.aura_ui.zara.ZaraConfigStore.isDirectCommandsEnabled(this@AuraOverlayService),
            hasBrainConfigured = isAgentConfigured(),
        )
        val understanding = routeDecision.understanding
        val nluLatencyMs = System.currentTimeMillis() - nluStartAt
        val isActiveChat = conversationViewModel.messages.value.isNotEmpty() || !sessionSnapshot.isEmpty()

        val execStartAt = System.currentTimeMillis()
        var streamedAny = false
        val streamTts = source == "voice" && voiceOn &&
            routeDecision.lane == com.aura.aura_ui.zara.ZaraUnifiedRouter.RouteLane.GEMINI_CONVERSATION_STREAM
        var userLogged = false

        val outcome = try {
            val willStreamFastQa = streamTts
            if (source != "voice" || willStreamFastQa) {
                conversationViewModel.clearAgentOutputs()
                conversationViewModel.clearAgentSteps()
                conversationViewModel.addUserMessage(text)
                userLogged = true
                conversationViewModel.updatePhase(ConversationPhase.THINKING)
                com.aura.aura_ui.island.OriginIslandController.startThinking(this@AuraOverlayService, text.take(40))
                com.aura.aura_ui.services.RemoteRun.shared.dismissReport()
            }

            com.aura.aura_ui.zara.ZaraUnifiedRouter.executePlannedTurn(
                context = this@AuraOverlayService,
                rawInput = text,
                source = source,
                isActiveConversation = isActiveChat,
                decision = routeDecision,
                onBeforeCall = { minimizeOverlay(showExecutingNotification = false) },
                onStreamSentence = if (streamTts) {
                    { chunk, isFirst, fullSoFar ->
                        streamedAny = true
                        conversationViewModel.startOrUpdateStreamingAiMessage(fullSoFar)
                        withContext(Dispatchers.Main) {
                            if (isFirst) {
                                com.aura.aura_ui.island.OriginIslandController.startSpeaking(this@AuraOverlayService, "Zara AI")
                            }
                            voiceLoop.replyChunk(chunk, isFirst, fullSoFar, com.aura.aura_ui.voice.VoiceLoop.After.FOLLOW_UP)
                        }
                    }
                } else {
                    null
                },
            )
        } catch (ce: CancellationException) {
            if (streamTts && streamedAny) {
                conversationViewModel.cancelStreamingMessages()
                withContext(NonCancellable + Dispatchers.Main) { voiceLoop.stopSpeaking() }
            }
            withContext(NonCancellable) {
                com.aura.aura_ui.agent.AgentRunBridge.publishCancelled(text)
            }
            throw ce
        } catch (t: Throwable) {
            Log.e(TAG, "Unified voice executor error: ${t.message}", t)
            ZaraOverlayDiagnostics.overlayError("executeAgent.unified", "Unified voice executor threw ${t.javaClass.simpleName}", t)
            if (streamTts && streamedAny) {
                conversationViewModel.cancelStreamingMessages()
                runCatching { voiceLoop.stopSpeaking() }
                    .onFailure { ZaraOverlayDiagnostics.overlayError("executeAgent.stopSpeaking", "Failed stopping TTS", it) }
            }
            val safeError = if (tamilPrimary) {
                "மன்னிக்கவும், அந்த request process பண்ணும் போது error வந்தது. மீண்டும் சொல்லுங்க."
            } else {
                "Sorry, I ran into an unexpected error handling that request. Please try again."
            }
            if (!userLogged) {
                conversationViewModel.clearAgentOutputs()
                conversationViewModel.clearAgentSteps()
                conversationViewModel.addUserMessage(text)
            }
            ZaraOverlayDiagnostics.geminiResponseReceived(source, "native_executor_error", safeError.length, isError = true)
            conversationViewModel.addAssistantMessage(safeError)
            com.aura.aura_ui.services.AgentStatusRegistry.setSpoken(safeError)
            com.aura.aura_ui.zara.ZaraDiagnosticTracer.record(
                applicationContext,
                com.aura.aura_ui.zara.ZaraDiagnosticTrace(
                    captureStatus = preAudioSnap.captureStatus,
                    audioDurationMs = preAudioSnap.audioDurationMs,
                    audioFormat = preAudioSnap.audioFormat,
                    asrPartial = preAudioSnap.asrPartial,
                    originalTranscript = understanding.originalTranscript,
                    finalTranscript = understanding.finalTranscript,
                    detectedLanguage = understanding.language.name,
                    normalizedTranscript = understanding.normalizedText,
                    aiInputSummary = understanding.normalizedText.take(140),
                    contextIds = sessionSnapshot.contextIds,
                    detectedIntent = understanding.intent.name,
                    extractedEntities = understanding.subTasks.firstOrNull()?.entities?.toDiagnosticMap().orEmpty(),
                    multiTaskPlan = understanding.subTasks.map { "${it.order}:${it.action}" },
                    providerModel = "native_executor_error",
                    responseStatus = "error",
                    ttsStatus = preAudioSnap.ttsStatus,
                    errors = listOf(t.message ?: "executor_throwable"),
                    totalLatencyMs = System.currentTimeMillis() - turnStartedAt,
                    sttLatencyMs = preAudioSnap.sttLatencyMs,
                    nluLatencyMs = nluLatencyMs,
                    executionLatencyMs = System.currentTimeMillis() - execStartAt,
                ),
            )
            finishRun(safeError, null)
            return
        }

        if (outcome.handled) {
            val execLatencyMs = System.currentTimeMillis() - execStartAt
            com.aura.aura_ui.telemetry.AuraAnalytics.agentTask(
                this, source, "done", understanding.subTasks.size, outcome.errors.size,
                System.currentTimeMillis() - turnStartedAt,
            )
            ZaraOverlayDiagnostics.geminiResponseReceived(
                source = source,
                model = outcome.providerModel,
                length = outcome.replyText.length,
                isError = outcome.responseStatus == "error",
            )
            if (!userLogged) {
                conversationViewModel.clearAgentOutputs()
                conversationViewModel.clearAgentSteps()
                conversationViewModel.addUserMessage(text)
            }
            conversationViewModel.finalizeStreamingAiMessage(outcome.replyText)
            com.aura.aura_ui.services.AgentStatusRegistry.setSpoken(outcome.replyText)
            com.aura.aura_ui.agent.AgentRunBridge.publish(
                com.aura.aura_ui.agent.AgentRunBridge.Outcome(goal = text, reply = outcome.replyText, error = null),
            )
            val entityDiagMap = buildMap<String, String> {
                understanding.subTasks.forEach { st -> putAll(st.entities.toDiagnosticMap()) }
            }
            com.aura.aura_ui.zara.ZaraDiagnosticTracer.record(
                applicationContext,
                com.aura.aura_ui.zara.ZaraDiagnosticTrace(
                    captureStatus = preAudioSnap.captureStatus,
                    audioDurationMs = preAudioSnap.audioDurationMs,
                    audioFormat = preAudioSnap.audioFormat,
                    asrPartial = preAudioSnap.asrPartial,
                    originalTranscript = understanding.originalTranscript,
                    finalTranscript = understanding.finalTranscript,
                    detectedLanguage = understanding.language.name,
                    normalizedTranscript = understanding.normalizedText,
                    aiInputSummary = outcome.aiInputSummary.ifBlank { understanding.normalizedText.take(140) },
                    contextIds = sessionSnapshot.contextIds,
                    detectedIntent = understanding.intent.name,
                    extractedEntities = entityDiagMap,
                    multiTaskPlan = understanding.subTasks.map { "${it.order}:${it.action}" },
                    providerModel = outcome.providerModel,
                    toolArguments = outcome.toolArguments,
                    toolResult = outcome.toolResultSummary,
                    responseStatus = outcome.responseStatus,
                    ttsStatus = if (outcome.streamedViaTts) "streamed" else preAudioSnap.ttsStatus,
                    errors = outcome.errors,
                    totalLatencyMs = System.currentTimeMillis() - turnStartedAt,
                    sttLatencyMs = preAudioSnap.sttLatencyMs,
                    nluLatencyMs = nluLatencyMs,
                    executionLatencyMs = execLatencyMs,
                ),
            )
            if (streamTts && streamedAny && outcome.streamedViaTts) {
                agentDriving = false
                hitlAwaitingInput = false
                if (_isMinimized.value) restoreOverlay() else setOverlayTouchable(true)
                voiceLoop.finishStreamReply(outcome.replyText, com.aura.aura_ui.voice.VoiceLoop.After.FOLLOW_UP)
            } else {
                if (streamTts && streamedAny) voiceLoop.stopSpeaking()
                if (voiceOn) {
                    com.aura.aura_ui.island.OriginIslandController.startSpeaking(this@AuraOverlayService, outcome.summaryTitle)
                } else {
                    com.aura.aura_ui.island.OriginIslandController.setStandby(this@AuraOverlayService)
                }
                finishRun(
                    reply = outcome.replyText,
                    card = null,
                    after = when {
                        outcome.didPlaceCall -> com.aura.aura_ui.voice.VoiceLoop.After.CALL_HANDOFF
                        outcome.didEnterStandby -> com.aura.aura_ui.voice.VoiceLoop.After.CLOSE
                        else -> com.aura.aura_ui.voice.VoiceLoop.After.FOLLOW_UP
                    },
                    keepOverlayHidden = outcome.didPlaceCall,
                )
            }
            if (source != "external" && harnessTaskText != text) {
                serviceScope.launch(Dispatchers.IO) {
                    com.aura.aura_ui.agentcore.AgentCore.get(this@AuraOverlayService)
                        .mirrorSurfaceTurn(text, outcome.replyText)
                }
            }
            return
        } else if (streamTts && streamedAny) {
            voiceLoop.stopSpeaking()
        }

        // Delegation path: Koog/MCP AgentCore for multi-step screen automation, web search,
        // calendar, reminders, or complex requests needing tools.
        val agentPromptText = outcome.agentPromptOverride ?: text
        lock.noteTaskStarted(text)

        val remember = harnessTaskText != text
        if (!remember) harnessTaskText = null

        if (!userLogged) {
            conversationViewModel.clearAgentOutputs()
            conversationViewModel.clearAgentSteps()
            conversationViewModel.addUserMessage(text)
            conversationViewModel.updatePhase(ConversationPhase.THINKING)
        }
        com.aura.aura_ui.services.StepPill.resetTrail()
        com.aura.aura_ui.services.RemoteRun.shared.dismissReport()
        // Kept so the run's outcome can be reported as an ERROR rather than as a reply that
        // happens to read like an apology — the eval harness must not score a provider outage as
        // the agent failing the task.
        var failure: Throwable? = null
        // Counts only, for the `agent_task` analytics event; the events' text stays here.
        var steps = 0
        var toolFailures = 0
        // Only steps that drove the phone make a report card; an answer alone needs none.
        var phoneActions = 0
        var failedPhoneActions = 0
        val executedTools = mutableListOf<String>()
        val startedAt = System.currentTimeMillis()
        if (voiceOn) voiceLoop.setExternalRunActive(true)
        val reply = try {
            withContext(Dispatchers.IO) {
                val onEvent: (com.aura.aura_ui.agent.AgentStreamEvent) -> Unit = { event ->
                    when (event) {
                        is com.aura.aura_ui.agent.AgentStreamEvent.ToolStarting -> {
                            if (voiceOn) voiceLoop.updateExecutionStage(com.aura.aura_ui.voice.VoiceLoop.VoiceSessionState.EXECUTING, "tool:${event.tool}")
                            steps++
                            executedTools += event.tool
                            if (McpToolScopes.requiredScopeFor(event.tool) == McpScope.WRITE) phoneActions++
                        }
                        is com.aura.aura_ui.agent.AgentStreamEvent.ToolFailed -> {
                            if (voiceOn) voiceLoop.updateExecutionStage(com.aura.aura_ui.voice.VoiceLoop.VoiceSessionState.VERIFYING, "tool_failed:${event.tool}")
                            toolFailures++
                            if (McpToolScopes.requiredScopeFor(event.tool) == McpScope.WRITE) failedPhoneActions++
                        }
                        is com.aura.aura_ui.agent.AgentStreamEvent.Plan -> {
                            if (voiceOn) voiceLoop.updateExecutionStage(com.aura.aura_ui.voice.VoiceLoop.VoiceSessionState.PLANNING, "plan_updated")
                        }
                        is com.aura.aura_ui.agent.AgentStreamEvent.ToolCompleted -> {
                            if (voiceOn) voiceLoop.updateExecutionStage(com.aura.aura_ui.voice.VoiceLoop.VoiceSessionState.VERIFYING, "tool_done:${event.tool}")
                        }
                        else -> Unit
                    }
                    onAgentStreamEvent(event)
                }
                com.aura.aura_ui.agentcore.AgentCore.get(this@AuraOverlayService)
                    .runTaskWithContext(agentPromptText, remember, outcome.agentContextNote, onEvent)
            }
        } catch (ce: CancellationException) {
            com.aura.aura_ui.telemetry.AuraAnalytics.agentTask(
                this, source, "cancelled", steps, toolFailures, System.currentTimeMillis() - startedAt,
            )
            // Structured cancellation (user dismissed) — onDismiss owns the phase
            // reset and stops TTS; don't speak or fall to IDLE here.
            //
            // But a waiter still has to be told, or it waits out its own timeout on a run that is
            // already over — measured 2026-08-26: two eval tasks cancelled at 4.4 s and 7.2 s were
            // both filed as 360-second timeouts. NonCancellable because this scope is already
            // cancelling and a plain emit would go with it.
            withContext(NonCancellable) {
                com.aura.aura_ui.agent.AgentRunBridge.publishCancelled(text)
            }
            throw ce
        } catch (t: Throwable) {
            Log.e(TAG, "On-device agent run failed: ${t.message}", t)
            releaseAgentControl()
            failure = t
            t.message ?: "The on-device agent hit an error. Check Settings → Agent Brain."
        } finally {
            if (voiceOn) voiceLoop.setExternalRunActive(false)
        }
        com.aura.aura_ui.telemetry.AuraAnalytics.agentTask(
            this, source, if (failure == null) "done" else "failed", steps, toolFailures,
            System.currentTimeMillis() - startedAt, failure,
        )
        ZaraOverlayDiagnostics.geminiResponseReceived(
            source = source,
            model = outcome.providerModel,
            length = reply.length,
            isError = failure != null,
        )
        conversationViewModel.finalizeStreamingAiMessage(reply)
        com.aura.aura_ui.services.AgentStatusRegistry.setSpoken(reply)
        com.aura.aura_ui.zara.VoiceSessionContext.shared.recordAssistantTurn(
            text = reply,
            recommendedSong = com.aura.aura_ui.zara.VoiceSessionContext.extractRecommendedSongTitle(reply),
            actionSummary = executedTools.joinToString(",").ifBlank { "agent_core" },
        )
        com.aura.aura_ui.zara.ZaraDiagnosticTracer.record(
            applicationContext,
            com.aura.aura_ui.zara.ZaraDiagnosticTrace(
                captureStatus = preAudioSnap.captureStatus,
                audioDurationMs = preAudioSnap.audioDurationMs,
                audioFormat = preAudioSnap.audioFormat,
                asrPartial = preAudioSnap.asrPartial,
                originalTranscript = understanding.originalTranscript,
                finalTranscript = understanding.finalTranscript,
                detectedLanguage = understanding.language.name,
                normalizedTranscript = understanding.normalizedText,
                aiInputSummary = agentPromptText.take(140),
                contextIds = sessionSnapshot.contextIds,
                detectedIntent = understanding.intent.name,
                extractedEntities = understanding.subTasks.firstOrNull()?.entities?.toDiagnosticMap().orEmpty(),
                multiTaskPlan = understanding.subTasks.map { "${it.order}:${it.action}" },
                providerModel = outcome.providerModel,
                toolArguments = executedTools,
                toolResult = reply.take(160),
                responseStatus = if (failure == null) "ok" else "error",
                ttsStatus = com.aura.aura_ui.zara.ZaraDiagnosticTracer.snapshotAudioCapture().ttsStatus,
                errors = failure?.message?.let { listOf(it) }.orEmpty(),
                totalLatencyMs = System.currentTimeMillis() - turnStartedAt,
                sttLatencyMs = preAudioSnap.sttLatencyMs,
                nluLatencyMs = nluLatencyMs,
                executionLatencyMs = System.currentTimeMillis() - startedAt,
            ),
        )
        // Tell anyone waiting on this run that it finished. startService() is fire-and-forget, so
        // without this the eval cockpit would have no way to know a task it asked for is done.
        // Published before speaking: the waiter should not be held hostage to TTS finishing.
        com.aura.aura_ui.agent.AgentRunBridge.publish(
            com.aura.aura_ui.agent.AgentRunBridge.Outcome(goal = text, reply = reply, error = failure),
        )
        val card = com.aura.aura_ui.agent.OnDeviceReport.forTurn(
            reply = reply,
            failed = failure != null,
            cancelled = false,
            paused = false,
            durationMs = System.currentTimeMillis() - startedAt,
            actions = phoneActions,
            failedActions = failedPhoneActions,
            trail = com.aura.aura_ui.services.StepPill.trail(),
        )
        finishRun(reply, card)
    }

    /**
     * End of a run: show how it went, say it if this is a voice conversation, and stop listening
     * after phone work.
     * - Contract: the prompt box comes back; a run that drove the phone shows its report card on
     *   it, and the mic closes. An answer alone gets a short follow-up window. Typed work is never
     *   spoken.
     * - Why `external` runs too (the chat's hand-off, the eval cockpit, the voice companion): each
     *   leaves the user on whatever screen the agent stopped at, where the overlay is the only
     *   place the answer can be read. The eval cockpit hides the overlay when it comes forward,
     *   and screenshots already hide AURA's windows (`OverlayCaptureGate`).
     */
    private fun finishRun(
        reply: String,
        card: com.aura.aura_ui.services.RemoteRun.Report?,
        after: com.aura.aura_ui.voice.VoiceLoop.After = com.aura.aura_ui.voice.VoiceLoop.After.FOLLOW_UP,
        keepOverlayHidden: Boolean = false,
    ) {
        agentDriving = false
        hitlAwaitingInput = false
        card?.let(com.aura.aura_ui.services.RemoteRun.shared::showOnDeviceReport)
        if (!keepOverlayHidden && !ZaraOverlayController.state.value.pillHiddenByUser) {
            if (_isMinimized.value) {
                restoreOverlay()
            } else {
                setOverlayTouchable(true)
            }
        }
        // Keep continuous hands-free follow-up open unless a Phone Call hand-off closes mic focus.
        speak(reply, after)
    }

    /** Say [text] in an open voice conversation, then do [then] with the mic; silent otherwise. */
    private fun speak(text: String, then: com.aura.aura_ui.voice.VoiceLoop.After) {
        if (voiceOn) {
            voiceLoop.reply(text, then)
        } else {
            conversationViewModel.updatePhase(ConversationPhase.IDLE)
            com.aura.aura_ui.island.OriginIslandController.setStandby(this)
        }
    }

    /**
     * Spec 2026-08-02 — spoken pause / resume / drop.
     *
     * Returns true when the utterance was a control command and must NOT become a task.
     *
     * Every branch speaks. A silent pause or resume leaves the user unable to tell which
     * switch took effect — the "two switches out of sync" complaint — and the confirmation
     * costs one short sentence.
     *
     * @return true if handled as a control command
     */
    private suspend fun handleControlUtterance(text: String): Boolean {
        val lock = com.aura.aura_ui.services.ControlLockStore.shared
        val command = com.aura.aura_ui.services.VoiceControl.parse(text) ?: return false

        var then = com.aura.aura_ui.voice.VoiceLoop.After.CLOSE
        val spoken = when (command) {
            com.aura.aura_ui.services.VoiceControl.Command.PAUSE,
            com.aura.aura_ui.services.VoiceControl.Command.STOP,
            -> {
                suppressNextPauseVoiceCut = true
                lock.pause()
                "Paused. Say continue when you're ready."
            }

            com.aura.aura_ui.services.VoiceControl.Command.RESUME -> {
                // Naming the task is the difference between "continuing" (continuing
                // WHAT?) and knowing the right thing resumed.
                val onTask = lock.activeTask?.let { " with $it" } ?: ""
                lock.resume()
                "Continuing$onTask."
            }

            com.aura.aura_ui.services.VoiceControl.Command.DROP -> {
                lock.dropTask()
                then = com.aura.aura_ui.voice.VoiceLoop.After.FOLLOW_UP
                "Dropped it. What would you like instead?"
            }
        }

        Log.d(TAG, "Voice control: $command (from '$text')")
        conversationViewModel.addUserMessage(text)
        conversationViewModel.addAssistantMessage(spoken)
        speak(spoken, then)
        return true
    }

    // ── Build 3 — resumable runs ─────────────────────────────────────────────
    // A run that died mid-task (app killed, budget, crash) leaves a persisted ledger. On the
    // resting overlay we offer to continue it (never auto-resume — user decision): a chip that
    // routes to AuraAgent.resumeRun, or a Dismiss that abandons the ledger so it stops re-offering.

    /** Query the persisted ledger store off-main and surface a resume chip, if any. */
    private fun refreshResumeOffer() {
        serviceScope.launch {
            val offer = withContext(Dispatchers.IO) {
                runCatching {
                    val store = RunLedgerStore(EncryptedJsonStore(applicationContext, RunLedgerStore.STORE_NAME))
                    ResumeOffer.from(store.latestResumable())
                }.getOrNull()
            }
            conversationViewModel.setResumeOffer(offer)
        }
    }

    /** User tapped the resume chip → continue the interrupted run through the normal agent surface. */
    private fun handleResumeClick() {
        val offer = conversationViewModel.state.value.resumeOffer ?: return
        conversationViewModel.setResumeOffer(null)
        if (agentRunJob?.isActive == true) {
            Log.d(TAG, "handleResumeClick: a run is already active — ignoring")
            return
        }
        agentRunJob = serviceScope.launch { executeResume(offer) }
    }

    /** User dismissed the resume chip → mark the ledger abandoned so it is never re-offered. */
    private fun dismissResumeOffer() {
        val offer = conversationViewModel.state.value.resumeOffer ?: return
        conversationViewModel.setResumeOffer(null)
        serviceScope.launch(Dispatchers.IO) {
            runCatching {
                RunLedgerStore(EncryptedJsonStore(applicationContext, RunLedgerStore.STORE_NAME)).dismiss(offer.ledgerId)
            }
        }
    }

    /** Resume body — mirrors [executeAgent] but continues the ledger via [AuraAgent.resumeRun]. */
    private suspend fun executeResume(offer: ResumeOffer) {
        conversationViewModel.clearAgentOutputs()
        conversationViewModel.clearAgentSteps()
        conversationViewModel.addUserMessage("Resume: ${offer.goal}")
        conversationViewModel.updatePhase(ConversationPhase.THINKING)
        val reply = try {
            withContext(Dispatchers.IO) {
                auraAgent.resumeRun(offer.ledgerId, remember = true, showReportCard = true) { event -> onAgentStreamEvent(event) }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.e(TAG, "Resume run failed: ${t.message}", t)
            releaseAgentControl()
            t.message ?: "Couldn't resume the task. Check Settings → Agent Brain."
        }
        ZaraOverlayDiagnostics.geminiResponseReceived(
            source = "resume",
            model = "agent_core_resume",
            length = reply.length,
            isError = reply.startsWith("Couldn't resume"),
        )
        conversationViewModel.finalizeStreamingAiMessage(reply)
        com.aura.aura_ui.services.AgentStatusRegistry.setSpoken(reply)
        // resumeRun shows its own report card.
        finishRun(reply, card = null)
    }

    /**
     * Map a live [AgentStreamEvent] into the conversation trace. Fires on the agent's
     * IO coroutine; [conversationViewModel] mutates StateFlow values, which is safe
     * from any thread. (B will additionally consume these to minimize on the first
     * WRITE-scoped tool and drive the pill verb; D will restyle the trace.)
     */
    private fun onAgentStreamEvent(event: AgentStreamEvent) {
        when (event) {
            is AgentStreamEvent.ToolStarting -> {
                val verb = toolToVerb(event.tool)
                conversationViewModel.startAgentStep(event.tool, verb, prettifyArgs(event.args))
                // WRITE scope = the tool drives the device → this run is an automation,
                // not a Q&A. Source of truth is McpToolScopes (shared with the server).
                val isDeviceAction =
                    McpToolScopes.requiredScopeFor(event.tool) == McpScope.WRITE
                // HITL: ask_user is a client-side tool that renders a question card
                // in the overlay. It must NEVER minimize — doing so hides the card
                // and leaves the agent stuck waiting for an answer the user can't see.
                val isHitlTool = event.tool == "ask_user"
                // minimize/restore/pushLiveUpdate touch views + notifications → main thread.
                serviceScope.launch {
                    _workingVerb = verb
                    // Mark the run live on the FIRST tool call, not the first device
                    // action. launch_app and perceive_screen already put the target app
                    // on screen, and the old code left the overlay touchable across
                    // exactly that window.
                    agentDriving = true
                    hitlAwaitingInput = isHitlTool
                    // Only cut touches when the panel is also going away (or already gone).
                    // A READ-scope tool (perceive_screen on the very first step, near enough
                    // every run) does not minimize the panel — going untouchable here while
                    // it stays fully drawn and expanded left a chat window on screen that
                    // looked normal but silently passed every tap through to whatever app
                    // sat underneath it. That fallen-through touch landed on the real app,
                    // read as a human grabbing the phone, and paused the run on its own UI.
                    if (!isHitlTool && (isDeviceAction || _isMinimized.value)) {
                        setOverlayTouchable(false)
                    }
                    Log.w(
                        "OVL_TRACE",
                        "ToolStarted tool=${event.tool} isHitl=$isHitlTool " +
                            "isDeviceAction=$isDeviceAction visible=${_isOverlayVisible.value} " +
                            "minimized=${_isMinimized.value}",
                    )
                    when {
                        // HITL: the question card at the top shows it (startHitlObserver).
                        isHitlTool -> Unit
                        // First device-driving action → get the chat out of the way and
                        // let the notch pill narrate the work.
                        isDeviceAction && _isOverlayVisible.value && !_isMinimized.value ->
                            minimizeOverlay()
                        // Already minimized → refresh the pill verb for this step.
                        _isMinimized.value -> pushLiveUpdate("$verb…")
                    }
                }
            }
            is AgentStreamEvent.ToolCompleted ->
                // Keep the args as the step subtitle (pass blank); status flips to DONE.
                conversationViewModel.completeAgentStep(event.tool, "")
            is AgentStreamEvent.ToolFailed ->
                conversationViewModel.failAgentStep(event.tool, event.error)
            is AgentStreamEvent.Narration -> conversationViewModel.addAgentOutput("Zara AI", event.text)
            is AgentStreamEvent.Plan -> conversationViewModel.addAgentOutput(
                "Plan",
                event.steps.mapIndexed { index, step -> (if (index < event.done) "✓ " else "○ ") + step }.joinToString("\n"),
            )
            // Run finished: hand touches back. Whether the chat comes back or the report card
            // shows instead is the caller's call (finishRun).
            is AgentStreamEvent.Finished -> serviceScope.launch {
                agentDriving = false
                hitlAwaitingInput = false
            }
        }
    }

    /**
     * Hands the screen back to the user when a run ends, however it ended.
     *
     * - Contract: main thread only; idempotent, so a path that also saw [AgentStreamEvent.Finished]
     *   may call it again.
     * - Why: the touch guard is cleared BEFORE restoring, or restoreOverlay's
     *   setOverlayTouchable(true) is refused and the panel comes back drawn but passing every tap
     *   through. Cancelled and crashed runs never emit Finished, so they must call this directly.
     */
    private fun releaseAgentControl() {
        agentDriving = false
        hitlAwaitingInput = false
        if (!ZaraOverlayController.state.value.pillHiddenByUser) {
            if (_isMinimized.value) restoreOverlay() else setOverlayTouchable(true)
        }
    }

    /**
     * A paused run hands the person the prompt box, with Resume and Cancel on top of it (the run
     * controls window hides meanwhile, so the two never overlap), so they can type, talk (AURA
     * button) or just carry on; Resume puts it back down.
     * - Why [agentDriving] follows the pause: the touch guard refuses the panel touches while
     *   the agent drives, and a paused agent is not driving.
     */
    private fun onLocalPause(paused: Boolean) {
        runPausedState.value = paused
        if (paused) {
            agentDriving = false
            if (_isMinimized.value) restoreOverlay() else setOverlayTouchable(true)
        } else if (agentRunJob?.isActive == true) {
            deactivateTextInput()
            agentDriving = true
            if (!_isMinimized.value) minimizeOverlay(showExecutingNotification = false)
        }
    }

    /** Silence AURA and close the mic; with [cancelRun], also abort the run in flight. */
    private fun interruptTurn(cancelRun: Boolean) {
        if (cancelRun) agentRunJob?.cancel()
        if (voiceOn) {
            voiceLoop.stopSpeaking()
            voiceLoop.quiet()
        }
    }

    /**
     * Route one finished utterance: the answer to a pending question, a pause/continue/drop, a
     * change to the task that is running, or a new task.
     * - Contract: main thread (VoiceLoop calls back on [serviceScope]).
     */
    private fun onVoiceHeard(text: String) {
        val stripped = com.aura.aura_ui.zara.ZaraTamilCommandEngine.stripLeadingWakePhrase(text)
        val effectiveText = if (stripped.isNotBlank()) stripped else text
        conversationViewModel.addRecentCommand(effectiveText)
        if (answerPendingQuestion(effectiveText)) return
        if (agentRunJob?.isActive != true) {
            // Preserve the raw heard utterance so VoiceIntelligenceEngine records both originalTranscript
            // and wake-stripped normalizedText accurately across Tamil/Tanglish/English speech.
            runOnDeviceAgent(text, source = "voice")
            return
        }
        serviceScope.launch {
            if (handleControlUtterance(effectiveText)) return@launch
            conversationViewModel.addUserMessage(effectiveText)
            // Only ever steers the running turn: a second task must never drive the phone
            // alongside the first.
            val taken = withContext(Dispatchers.IO) {
                com.aura.aura_ui.agentcore.AgentCore.get(this@AuraOverlayService).steerRunning(effectiveText)
            }
            val tamil = com.aura.aura_ui.zara.ZaraConfigStore.prefersTamil(this@AuraOverlayService)
            val ack = if (taken) {
                if (tamil) "சரி, அதையும் சேர்த்துக்கிறேன்." else "Okay, I'll take that into account."
            } else {
                if (tamil) "முந்தைய வேலை இன்னும் நடக்குது. நிறுத்த 'stop' சொல்லுங்க." else "I'm still finishing the last task. Say stop to drop it."
            }
            conversationViewModel.addAssistantMessage(ack)
            if (voiceOn) voiceLoop.reply(ack, com.aura.aura_ui.voice.VoiceLoop.After.FOLLOW_UP)
        }
    }

    /**
     * Mirror the voice conversation onto the panel and the wake word.
     * - Contract: the panel's phase and waveform follow [loop] while it is open; the wake word
     *   listens whenever the mic is closed, so "Hey AURA" can always bring AURA back, and a touch
     *   pause closes the mic until the person calls AURA again.
     */
    private fun followVoice(loop: com.aura.aura_ui.voice.VoiceLoop) {
        serviceScope.launch {
            loop.sessionState.collect { st ->
                val running = agentRunJob?.isActive == true
                conversationViewModel.updatePhase(
                    when (st) {
                        com.aura.aura_ui.voice.VoiceLoop.VoiceSessionState.LISTENING,
                        com.aura.aura_ui.voice.VoiceLoop.VoiceSessionState.WAKE_DETECTED,
                        com.aura.aura_ui.voice.VoiceLoop.VoiceSessionState.INTERRUPTED,
                        -> ConversationPhase.LISTENING
                        com.aura.aura_ui.voice.VoiceLoop.VoiceSessionState.SPEAKING -> ConversationPhase.RESPONDING
                        com.aura.aura_ui.voice.VoiceLoop.VoiceSessionState.PROCESSING,
                        com.aura.aura_ui.voice.VoiceLoop.VoiceSessionState.RECONNECTING,
                        com.aura.aura_ui.voice.VoiceLoop.VoiceSessionState.GEMINI_REASONING,
                        com.aura.aura_ui.voice.VoiceLoop.VoiceSessionState.PLANNING,
                        com.aura.aura_ui.voice.VoiceLoop.VoiceSessionState.EXECUTING,
                        com.aura.aura_ui.voice.VoiceLoop.VoiceSessionState.VERIFYING,
                        -> ConversationPhase.THINKING
                        com.aura.aura_ui.voice.VoiceLoop.VoiceSessionState.ERROR -> ConversationPhase.ERROR
                        com.aura.aura_ui.voice.VoiceLoop.VoiceSessionState.IDLE ->
                            if (running) ConversationPhase.THINKING else ConversationPhase.IDLE
                    },
                )
            }
        }
        serviceScope.launch {
            loop.phase
                .map { it == com.aura.aura_ui.voice.VoiceLoop.Phase.OFF }
                .distinctUntilChanged()
                .collect { loopEnded ->
                    val modes = ListeningModeController.getInstance(this@AuraOverlayService)
                    // While VoiceLoop is active (including IDLE Standby), VoiceLoop owns mic +
                    // StandbyWakeListener; WakeWordListeningService resumes only when VoiceLoop ends.
                    if (loopEnded) modes.transitionToPassive() else modes.transitionToOff()
                }
        }
        serviceScope.launch { loop.level.collect { audioAmplitude.floatValue = it } }
        serviceScope.launch {
            loop.hearing.collect { partial ->
                conversationViewModel.updatePartialTranscript(partial)
                if (loop.usesLive && partial.isNotBlank()) {
                    conversationViewModel.startOrUpdateStreamingUserMessage(partial)
                }
            }
        }
        serviceScope.launch {
            loop.trouble.collect { it?.let(conversationViewModel::addAssistantMessage) }
        }
        serviceScope.launch {
            com.aura.aura_ui.services.ControlLockStore.shared.pausedByHuman.collect { paused ->
                if (paused) {
                    val suppress = suppressNextPauseVoiceCut
                    suppressNextPauseVoiceCut = false
                    if (!suppress && loop.active) {
                        loop.stopSpeaking()
                        loop.quiet()
                    }
                } else {
                    suppressNextPauseVoiceCut = false
                }
            }
        }
    }

    /** Short present-tense verb shown on the notch pill while [tool] runs.
     * Delegates to the shared [ToolVerbs] map so the classic path and the
     * Gemini Live path can never show different verbs for the same tool. */
    private fun toolToVerb(tool: String): String = ToolVerbs.verbFor(tool)

    /**
     * Turn a raw JSON args blob into a compact human subtitle for the step timeline.
     * `{"package_name":"com.android.clock"}` → `package_name: com.android.clock`.
     * Empty/`{}` args → "" (the step shows just its verb).
     */
    private fun prettifyArgs(args: String): String =
        args.trim()
            .removeSurrounding("{", "}")
            .replace("\"", "")
            .replace(":", ": ")
            .replace(",", ", ")
            .trim()
            .take(120)

    // UI State (observable)
    private val audioAmplitude = mutableFloatStateOf(0f)

    /** An on-device run is paused: the prompt box carries Resume and Cancel instead of the run controls window. */
    private val runPausedState = androidx.compose.runtime.mutableStateOf(false)


    override fun onCreate() {
        super.onCreate()
        instance = this
        ZaraOverlayController.hydrate(applicationContext)
        ZaraOverlayController.setOrientation(
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE,
        )
        ZaraOverlayController.setOverlayServiceActive(true)

        // Edge lighting must honour the saved value even when this service starts without
        // MainActivity having run — boot autostart, wake word. The observer's lifetime is
        // the SERVICE, not the panel: the glow can also be up on MCP-connect with no panel
        // ever shown, and the setting has to reach that window too.
        ThemeManager.hydrateEdgeGlow(this)
        observeEdgeGlowSetting()

        // CRITICAL: set transparent theme BEFORE any view is created.
        // ComposeView(context) inherits the context's windowBackground drawable.
        // Without this, the service context uses Theme.Material.Light which draws
        // a white/dark opaque background behind every overlay ComposeView.
        setTheme(R.style.Theme_Aura_Transparent)

        // Initialize lifecycle
        savedStateRegistryController.performAttach()
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED

        val hostCtx = uiHostContext()
        windowManager = hostCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        // Create notification channel
        createNotificationChannel()
        ZaraOverlayDiagnostics.serviceLifecycle("CREATED")

        // ── On-screen run surface: status strip + run controls (2026-09-07) ───
        //
        // Both windows follow the same two facts, combined in one place. Letting the run
        // flag and the pause flag each drive their own show/hide is how you end up with a
        // Resume button offering to resume a run that already ended.
        //
        // A run is either the on-device agent (the lock's local flag) or a remote MCP client
        // (RemoteRun, which ends on end_session, Cancel or idle). Both get the same surface.
        serviceScope.launch {
            val lock = com.aura.aura_ui.services.ControlLockStore.shared
            val remoteRun = com.aura.aura_ui.services.RemoteRun.shared
            kotlinx.coroutines.flow.combine(
                lock.localRunning,
                remoteRun.active,
                lock.pausedByHuman,
                com.aura.aura_ui.services.AgentStatusRegistry.acting,
            ) { local, remote, paused, acting -> RunSignals(local, remote, paused, acting) }
                .collect { (local, remote, paused, acting) ->
                    val running = local || remote
                    // Report progress only for a deliberate Pause: an inferred pause means the
                    // user just grabbed the phone, and a card would land on what they reached for.
                    if (remote && paused && !pausedWas && lock.isPausedExplicitly) remoteRun.notePaused()
                    if (!paused) remoteRun.noteResumed()
                    if (local && paused != pausedWas) onLocalPause(paused)
                    pausedWas = paused
                    // Only while a run drives the phone: an on-device run that is still thinking (a
                    // Live question going to the agent) has nothing to pause. A paused on-device
                    // run's controls are on the prompt box (onLocalPause), so the window hides.
                    pausePill.render(localRunActive = remote || (local && acting && !paused), paused = paused && remote)
                    // On the TRANSITION into a run only — during the run AURA may speak, and
                    // clearing on every emission would swallow that. A USER line is kept: it is
                    // the command that started this run, and it should stay up while AURA works.
                    val registry = com.aura.aura_ui.services.AgentStatusRegistry
                    if (running && !runWasActive) registry.clearStaleLine()
                    if (!running && runWasActive) registry.endRun()
                    if (running && !runWasActive &&
                        registry.speech.value?.speaker != com.aura.aura_ui.services.AgentStatusRegistry.Speaker.USER
                    ) {
                        registry.clearSpeech()
                    }
                    runWasActive = running
                    statusStrip.setRunActive(running)
                    // Controls follow the RUN; the strip follows the CONVERSATION, which is
                    // wider — it stays up while the chat overlay is open so a spoken exchange
                    // is visible even when no tool is being called.
                    renderStatusStrip(runActive = running)
                }
        }

        // The strip reads the registry and nothing else, so the *source* of the status line
        // stays swappable — today the verb the notification already derives, a model-written
        // sentence later — without this file changing.
        serviceScope.launch {
            com.aura.aura_ui.services.AgentStatusRegistry.beat.collect { statusStrip.setBeat(it) }
        }
        serviceScope.launch {
            com.aura.aura_ui.services.AgentStatusRegistry.speech.collect { statusStrip.setSpeech(it) }
        }
        // Questions from any driver, for the service's whole life (remote runs never open the panel).
        val keyguard = getSystemService(android.app.KeyguardManager::class.java)
        AskUserBroker.shared.isLocked = { keyguard?.isDeviceLocked == true }
        startHitlObserver()
        startFloatingCardsObserver()

        // The chat overlay opening or closing changes the strip's answer too — a spoken
        // exchange with no tool call still belongs on screen.
        serviceScope.launch {
            _isOverlayVisible.collect {
                renderStatusStrip(
                    runActive = com.aura.aura_ui.services.ControlLockStore.shared.localRunning.value ||
                        com.aura.aura_ui.services.RemoteRun.shared.active.value,
                )
            }
        }

        // Keep WindowManager layout clamped cleanly when IME, smart-avoidance, or orientation updates arrive.
        serviceScope.launch {
            ZaraOverlayController.state
                .map { Triple(it.imeBottomInsetPx, it.imeRect, it.contentObstacles) to Triple(it.compactMode, it.isLandscape, it.pillHiddenByUser) }
                .distinctUntilChanged()
                .collect {
                    repositionAllOverlaysForEnvironment()
                }
        }

        // AURA's own windows must not appear in AURA's own screenshots. Perception would
        // give a white pill carrying a Cancel button a som_id on every single screen — and
        // the model could then tap it and cancel its own run.
        com.aura.aura_ui.services.OverlayCaptureGate.hook =
            object : com.aura.aura_ui.services.OverlayCaptureGate.Hook {
                override fun hideForCapture() {
                    statusStrip.setHiddenForCapture(true)
                    pausePill.setHiddenForCapture(true)
                    reportCard.setHiddenForCapture(true)
                    questionCard.setHiddenForCapture(true)
                    val pv = overlayView
                    if (pv != null && pv.visibility == View.VISIBLE) {
                        pillHiddenForCapture = true
                        pv.visibility = View.INVISIBLE
                    }
                }

                override fun restoreAfterCapture() {
                    statusStrip.setHiddenForCapture(false)
                    pausePill.setHiddenForCapture(false)
                    reportCard.setHiddenForCapture(false)
                    questionCard.setHiddenForCapture(false)
                    if (pillHiddenForCapture) {
                        pillHiddenForCapture = false
                        val st = ZaraOverlayController.state.value
                        if (_isOverlayVisible.value && !_isMinimized.value && !st.pillHiddenByUser) {
                            overlayView?.visibility = View.VISIBLE
                        }
                    }
                }

                // Only the controls: the status strip cannot swallow a gesture.
                // The report card is touchable too, and its window can outlive the tool call
                // that cleared it by a frame; evasion covers it when the controls are gone.
                override fun controlsBounds() = pausePill.boundsOnScreen() ?: reportCard.boundsOnScreen()
            }

        Log.i(TAG, "AuraOverlayService created")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ZaraOverlayController.setOrientation(newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE)
        // Recalculate safe overlay bounds & reposition directly via updateViewLayout without tearing down VoiceLoop.
        repositionAllOverlaysForEnvironment()
    }

    /**
     * The `foregroundServiceType` this service declares in the manifest.
     * Android 14+ validates the claim against live permissions, so it has to be
     * narrowed at runtime — see [ForegroundServiceCompat.startForegroundSafely].
     */
    private val declaredFgsTypes: Int
        get() = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE

    /**
     * Enter the foreground without ever taking the process down.
     *
     * Android 14+ throws `SecurityException` from `startForeground()` when the
     * `microphone` type is claimed without a live RECORD_AUDIO grant — which is
     * the normal state for a user who declined the mic, or revoked it later.
     * Unguarded, that exception propagated out of `onStartCommand` and the
     * assistant simply never appeared, with no visible error.
     */
    private fun enterForeground(notification: Notification): Boolean =
        startForegroundSafely(NOTIFICATION_ID, notification, declaredFgsTypes)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ZaraOverlayDiagnostics.serviceLifecycle("START_COMMAND", mapOf("action" to (intent?.action ?: "null")))
        // Start as foreground service immediately (never fatally).
        if (!enterForeground(createNotification())) {
            ZaraOverlayDiagnostics.overlayError("onStartCommand.enterForeground", "Could not enter foreground")
            stopSelf()
            return START_NOT_STICKY
        }

        // Do NOT resurrect the floating overlay automatically if the system recreated us with a null intent.
        if (intent == null) {
            Log.i(TAG, "System restarted AuraOverlayService with null intent — staying hidden")
            hideOverlay()
            stopSelf()
            return START_NOT_STICKY
        }

        // Starts that bypass show()/showAndListen() (the pause pill, the run-task action, a
        // sticky restart) must not open the assistant or run a task while the gate blocks.
        val opens = intent.action.let { it == ACTION_SHOW || it == ACTION_SHOW_AND_LISTEN || it == ACTION_RUN_TASK }
        if (opens && com.aura.aura_ui.remote.RemoteGateManager.isBlocked()) {
            Log.w(TAG, "Remote gate blocks AURA — not opening the overlay")
            hideOverlay()
            com.aura.aura_ui.remote.GateEnforcer.openBlockScreen(this)
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent.action) {
            ACTION_SHOW -> showOverlay()
            ACTION_SHOW_AND_LISTEN -> showOverlayAndStartListening(
                openSource = intent.getStringExtra(EXTRA_OPEN_SOURCE),
                wakeCommand = intent.getStringExtra(EXTRA_WAKE_COMMAND),
            )
            ACTION_HIDE -> hideOverlay()
            ACTION_RESTORE_PILL -> {
                if (!_isOverlayVisible.value && overlayView == null) {
                    showOverlay()
                } else {
                    setPillVisuallyHidden(false)
                }
            }
            ACTION_HIDE_PILL -> setPillVisuallyHidden(true)
            ACTION_RESTORE_CARD -> ZaraOverlayController.restoreLastDismissedCard()
            ACTION_TOGGLE_COMPACT -> {
                val cur = ZaraOverlayController.state.value.compactMode
                ZaraOverlayController.setCompactMode(applicationContext, !cur)
            }
            ACTION_RUN_TASK -> {
                val task = intent.getStringExtra(EXTRA_TASK_TEXT)?.trim().orEmpty()
                if (task.isEmpty()) {
                    Log.w(TAG, "ACTION_RUN_TASK with no $EXTRA_TASK_TEXT — nothing to run")
                } else {
                    val isChatHandOff = com.aura.aura_ui.agentcore.AgentCore.get(this).hasPendingHandOff(task)
                    Log.i(TAG, "Run task requested (handOff=$isChatHandOff): \"$task\"")
                    harnessTaskText = if (isChatHandOff) null else task
                    if (!isChatHandOff) episodeWriter.excludeCurrentConversation()
                    // Show the overlay first: the caller asked for the real user experience, and
                    // half of that is being able to watch it and hit pause.
                    showOverlay()
                    runOnDeviceAgent(task, source = if (isChatHandOff) "hand_off" else "external")
                }
            }
            ACTION_ATTACH_RUN_SURFACE -> Unit
            ACTION_ANSWER_QUESTION -> {
                val id = intent.getStringExtra(EXTRA_QUESTION_ID)
                val answer = intent.getStringExtra(EXTRA_ANSWER)
                // Refused while the phone is locked (AskUserBroker.isLocked); the notification stays.
                if (id != null && answer != null && AskUserBroker.shared.answer(id, answer)) {
                    QuestionNotification.cancel(this)
                } else {
                    Log.i(TAG, "Notification answer for $id not taken: the phone is locked or the question ended")
                }
            }
            ACTION_CANCEL_TASK -> {
                val remoteRun = com.aura.aura_ui.services.RemoteRun.shared
                if (remoteRun.active.value) {
                    // A remote client's run: end it, refuse that client until it goes quiet,
                    // and hand the lock back so the next request is not met by a stale pause.
                    Log.i(TAG, "Cancel requested for a remote MCP run")
                    remoteRun.stopByUser()
                    com.aura.aura_ui.services.ControlLockStore.shared.resume()
                    return START_NOT_STICKY
                }
                Log.i(TAG, "Cancel task requested from notification")
                // Stop an in-flight on-device agent loop (maxIterations=50) first.
                interruptTurn(cancelRun = true)
                releaseAgentControl()
                conversationViewModel.resetToIdle()
            }
            else -> {
                // Default explicit action: show overlay
                showOverlay()
            }
        }

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()

        // Cancel any open HITL prompt so waiting runs never hang past service destruction.
        runCatching { AskUserBroker.shared.cancelAll() }

        // Cleanup
        hideOverlay()
        // A window left attached after the service dies leaks and can strand a control the
        // user can no longer act on.
        pausePill.hide()
        reportCard.hide()
        questionCard.hide()
        statusStrip.setEnabled(false)
        com.aura.aura_ui.services.AgentStatusRegistry.clear()
        // Leaving a hook pointing at a dead service would suspend every future capture on
        // windows that no longer exist.
        com.aura.aura_ui.services.OverlayCaptureGate.hook = null
        detachEnvironmentMonitors()
        ZaraOverlayController.setOverlayServiceActive(false)
        ZaraOverlayController.setPillHiddenByUser(false)
        cleanupResources()
        
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        serviceScope.cancel()
        instance = null
        windowHost = null

        ZaraOverlayDiagnostics.serviceLifecycle("DESTROYED")
        Log.i(TAG, "AuraOverlayService destroyed")
    }

    override fun onLowMemory() {
        super.onLowMemory()
        Log.w(TAG, "Low memory - cleaning up non-essential resources")
        releaseWakeLock()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when (level) {
            TRIM_MEMORY_RUNNING_CRITICAL,
            TRIM_MEMORY_RUNNING_LOW -> {
                Log.w(TAG, "Memory pressure (level=$level) - releasing resources")
                releaseWakeLock()
            }
        }
    }

    /**
     * Show the overlay UI
     */
    private fun showOverlay() {
        Log.w(
            "OVL_TRACE",
            "showOverlay() visible=${_isOverlayVisible.value} minimized=${_isMinimized.value} " +
                "attached=${overlayView?.isAttachedToWindow}",
            Throwable("OVL_TRACE caller"),
        )
        // Case 1 — minimized: the window is still attached but the view was animated
        // to GONE (e.g. opening Settings calls temporarilyHide()). A "show" request
        // here means RESTORE, not a no-op. Without this, tapping the Live Alert pill
        // after leaving Settings via Home (which never calls restore()) silently does
        // nothing — the user sees the pill but the overlay never reappears.
        if (_isMinimized.value) {
            ZaraOverlayController.setPillHiddenByUser(false)
            Log.i(TAG, "showOverlay: overlay was minimized — restoring instead of no-op")
            restoreOverlay()
            return
        }

        // Case 2 — genuinely visible: trust the ACTUAL view, not just the flag.
        if (_isOverlayVisible.value && overlayView?.isAttachedToWindow == true) {
            if (ZaraOverlayController.state.value.pillHiddenByUser) {
                setPillVisuallyHidden(false)
            } else {
                repositionAllOverlaysForEnvironment()
                Log.d(TAG, "Overlay already visible")
            }
            return
        }
        if (_isOverlayVisible.value) {
            Log.w(TAG, "showOverlay: flag was visible but view is null/detached — recreating")
            overlayView?.let { v -> runCatching { windowManager?.removeView(v) } }
            overlayView = null
            _isOverlayVisible.value = false
        }

        if (!canDrawOverlays(this)) {
            ZaraOverlayDiagnostics.overlayError("showOverlay", "SYSTEM_ALERT_WINDOW permission not granted")
            stopSelf()
            return
        }

        try {
            ZaraOverlayController.setPillHiddenByUser(false)
            ZaraOverlayController.setOverlayServiceActive(true)
            lifecycleRegistry.currentState = Lifecycle.State.STARTED

            overlayView = createOverlayView()
            val params = createWindowParams()
            val uiStateSnapshot = ZaraOverlayController.state.value
            ZaraOverlayDiagnostics.pillInit(
                widthMode = if (params.width == WindowManager.LayoutParams.WRAP_CONTENT) "WRAP" else "${params.width}px",
                heightMode = "WRAP",
                gravity = params.gravity,
                x = params.x,
                y = params.y,
                windowContextBound = windowHost != null,
            )

            var addViewThrew = false
            try {
                windowManager?.addView(overlayView, params)
                ZaraOverlayDiagnostics.pillAttach(success = true, x = params.x, y = params.y)
                setOverlayTouchable(true)
                showEdgeGlow()
            } catch (e: Exception) {
                addViewThrew = true
                ZaraOverlayDiagnostics.pillAttach(success = false, x = params.x, y = params.y, error = e.message)
                ZaraOverlayDiagnostics.overlayError("showOverlay.addView", "WindowManager.addView failed", e)
            }
            overlayView?.post {
                val v = overlayView ?: return@post
                if (uiStateSnapshot.movablePillEnabled) {
                    if (v.width <= 0 || v.height <= 0 || !v.isAttachedToWindow) {
                        ZaraOverlayDiagnostics.overlayError(
                            "showOverlay.postLayout",
                            "Zero/detached pill layout (${v.width}x${v.height}); applying safe bottom fallback",
                        )
                        applySafeBottomFallbackLayout(v)
                    } else {
                        updatePillWindowPosition()
                    }
                }
                ZaraOverlayDiagnostics.pillLayout(
                    widthPx = v.width,
                    heightPx = v.height,
                    attached = v.isAttachedToWindow,
                    visibility = v.visibility,
                    alpha = v.alpha,
                )
            }

            visibilityProbe?.cancel()
            visibilityProbe = OverlayVisibilityProbe(this).also { probe ->
                probe.watch(overlayView, addViewThrew) { verdict ->
                    Log.w("OVL_TRACE", "probe verdict=$verdict")
                    ZaraOverlayDiagnostics.pillVisibility(
                        state = verdict.name,
                        visible = verdict.isSuccess,
                        minimized = _isMinimized.value,
                        hiddenByUser = ZaraOverlayController.state.value.pillHiddenByUser,
                        reason = "visibility_probe",
                    )
                    if (verdict.isSuccess) {
                        OverlayRecoveryNotifier.clear(this)
                    } else {
                        onOverlayInvisible(verdict)
                    }
                }
            }

            lifecycleRegistry.currentState = Lifecycle.State.RESUMED
            acquireWakeLock()
            preloadLocalVoice()
            startMcpConnectionObserver()
            attachEnvironmentMonitors()

            _isOverlayVisible.value = true
            updateNotification(true)
            ZaraOverlayDiagnostics.pillVisibility(
                state = "SHOWN",
                visible = true,
                minimized = _isMinimized.value,
                hiddenByUser = false,
                reason = if (uiStateSnapshot.movablePillEnabled) "show_movable" else "show_classic",
            )

            com.aura.aura_ui.presentation.utils.HapticUtils.performOverlayChimeHaptic(this)
            Log.i(TAG, "Overlay shown successfully")
        } catch (e: Exception) {
            ZaraOverlayDiagnostics.overlayError("showOverlay", "Failed to show overlay", e)
            hideOverlay()
        }
    }
    
    /**
     * The AURA button or the wake word: show the overlay and talk.
     * - Contract: a new conversation greets first, then listens; one already open just listens,
     *   which is also how the person steers a running task by voice. A run in progress is not
     *   greeted over.
     */
    private fun showOverlayAndStartListening(openSource: String? = null, wakeCommand: String? = null) {
        Log.i(TAG, "Show overlay and listen (source=${openSource ?: "app"}, wakeCmd=${!wakeCommand.isNullOrBlank()})")
        showOverlay()
        if (_isMinimized.value && AskUserBroker.shared.pending.value != null) restoreOverlay()
        if (!wakeCommand.isNullOrBlank()) {
            hasGreetedThisSession = true
            val cfg = com.aura.aura_ui.agent.conversation.CompanionConfig(applicationContext)
            if (cfg.useGeminiLive && !cfg.byokKey().isNullOrBlank()) {
                val stripped = com.aura.aura_ui.zara.ZaraTamilCommandEngine.stripLeadingWakePhrase(wakeCommand)
                val effectiveCmd = stripped.ifBlank { wakeCommand }
                conversationViewModel.addRecentCommand(effectiveCmd)
                conversationViewModel.clearAgentOutputs()
                conversationViewModel.clearAgentSteps()
                conversationViewModel.addUserMessage(effectiveCmd)
                conversationViewModel.updatePhase(ConversationPhase.THINKING)
                lastLiveUserTranscriptForMirror = effectiveCmd
                voiceLoop.start(greet = false, listenOnOpen = true, initialUserTurn = effectiveCmd)
            } else {
                if (!voiceOn) voiceLoop.start(greet = false, listenOnOpen = false)
                onVoiceHeard(wakeCommand)
            }
            return
        }
        val shouldGreet = !hasGreetedThisSession &&
            conversationViewModel.messages.value.isEmpty() &&
            openSource != "wake_word" &&
            !voiceOn &&
            agentRunJob?.isActive != true
        if (shouldGreet) hasGreetedThisSession = true
        voiceLoop.start(greet = shouldGreet)
    }

    /**
     * Hide the overlay UI
     */
    private fun hideOverlay() {
        // OVL_TRACE: distinguishes "window torn down" from "view set GONE by
        // minimizeOverlay". Both look identical on screen.
        Log.w(
            "OVL_TRACE",
            "hideOverlay() visible=${_isOverlayVisible.value} viewNull=${overlayView == null}",
            Throwable("OVL_TRACE caller"),
        )
        if (!_isOverlayVisible.value && overlayView == null) {
            Log.w("OVL_TRACE", "hideOverlay: EARLY RETURN")
            return
        }
        // The overlay going away is where a conversation ends. Before any teardown can suspend.
        runCatching { episodeWriter.onConversationEnded(conversationViewModel.messages.value) }

        try {
            if (!agentDriving && agentRunJob?.isActive == true) {
                agentRunJob?.cancel()
            }
            // Stop the visibility probe FIRST. A deliberate teardown must never
            // let a pending deadline fire and tell a user with a perfectly
            // healthy phone that their manufacturer is blocking AURA.
            visibilityProbe?.cancel()
            visibilityProbe = null

            // Stop MCP connection observer
            mcpConnectionObserverJob?.cancel()
            mcpConnectionObserverJob = null
            isMcpDeviceConnected = false
            floatingCardsJob?.cancel()
            floatingCardsJob = null
            undoClearJob?.cancel()
            undoClearJob = null
            detachEnvironmentMonitors()

            // Remove edge glow if automation was running
            hideEdgeGlow()

            // Remove view from window manager
            overlayView?.let { view ->
                try {
                    windowManager?.removeView(view)
                } catch (e: Exception) {
                    ZaraOverlayDiagnostics.overlayError("hideOverlay.removeView", "Error removing overlay view", e)
                }
            }
            overlayView = null
            overlayComposeView = null

            // A closed overlay ends the voice conversation and frees the mic.
            if (voiceLoopLazy.isInitialized()) voiceLoop.end()

            // Release wake lock
            releaseWakeLock()

            // Move lifecycle back to STARTED
            if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                lifecycleRegistry.currentState = Lifecycle.State.STARTED
            }

            // Update notification after visibility state changes.
            _isOverlayVisible.value = false
            _isMinimized.value = false
            ZaraOverlayController.setOverlayServiceActive(false)
            ZaraOverlayController.setPillHiddenByUser(false)
            updateNotification(false)
            ZaraOverlayDiagnostics.pillVisibility("HIDDEN", visible = false, minimized = false, hiddenByUser = false, reason = "hideOverlay")

            Log.i(TAG, "Overlay hidden")

            // Stop service when hidden
            stopSelf()

        } catch (e: Exception) {
            ZaraOverlayDiagnostics.overlayError("hideOverlay", "Error hiding overlay", e)
        }
    }
    
    /**
     * Minimize the overlay during automation - hide the UI but keep service running
     * @param showExecutingNotification If true, shows "AURA is working..." notification
     */
    fun minimizeOverlay(showExecutingNotification: Boolean = true) {
        // OVL_TRACE: the overlay "appears then vanishes" symptom is this method
        // firing right after show. Log WHO called it — the stack trace is the
        // only way to tell an automation minimize from temporarilyHide().
        Log.w(
            "OVL_TRACE",
            "minimizeOverlay(showExec=$showExecutingNotification) " +
                "visible=${_isOverlayVisible.value} minimized=${_isMinimized.value}",
            Throwable("OVL_TRACE caller"),
        )
        if (!_isOverlayVisible.value || _isMinimized.value) {
            Log.w("OVL_TRACE", "minimizeOverlay: EARLY RETURN (not visible, or already minimized)")
            return
        }

        // Flag immediately to prevent re-entry before animation completes
        _isMinimized.value = true

        try {
            // Do this before starting the 280ms visual animation. NOT_TOUCH_MODAL only
            // passes through touches landing outside the window; inside its bounds the
            // panel still takes them, and would eat taps at the bottom of the screen
            // while the minimize animation runs or gets interrupted.
            setOverlayTouchable(false)

            // Smooth slide-down + fade-out before hiding the view
            overlayView?.let { view ->
                view.animate()
                    .alpha(0f)
                    .translationY(50f)
                    .setDuration(280)
                    .setInterpolator(AccelerateInterpolator(1.5f))
                    .withEndAction {
                        view.visibility = android.view.View.GONE
                        view.alpha = 1f          // reset for next restore
                        view.translationY = 0f
                        // Edge glow + haptic kick once view is fully gone
                        if (showExecutingNotification) {
                            triggerAutomationStartHaptic()
                            showEdgeGlow()
                        } else if (!isMcpDeviceConnected) {
                            // The glow is now also the open panel's rim, so a plain
                            // minimize has to take it down — otherwise it stays on the
                            // user's screen with no panel and no run behind it.
                            hideEdgeGlow()
                        }
                    }
                    .start()
            } ?: run {
                // No view to animate — go straight
                if (showExecutingNotification) {
                    triggerAutomationStartHaptic()
                    showEdgeGlow()
                } else if (!isMcpDeviceConnected) {
                    hideEdgeGlow()
                }
            }

            if (showExecutingNotification) {
                _taskStartTime = System.currentTimeMillis()
                updateNotificationForAutomation(chipText = buildChipText())
                Log.i(TAG, "Overlay minimized for automation (with notification)")
            } else {
                updateNotification(false)
                Log.i(TAG, "Overlay minimized (no execution notification)")
            }

        } catch (e: Exception) {
            Log.e(TAG, "Error minimizing overlay", e)
        }
    }
    
    /**
     * Restore the overlay after automation completes.
     * Ensures execution on main thread since it modifies views.
     */
    /**
     * The user said goodbye and the Live model called `end_conversation`: close the assistant.
     *
     * Deliberately NOT the same as [onDismiss]'s teardown. Dismiss cancels whatever is running,
     * because the user pressed stop. Signing off is different — ending the conversation ends the
     * conversation, not their work — so [agentRunJob] is left untouched and a phone task in flight
     * carries on behind the notification pill. Anything else would throw away real work every time
     * someone politely says goodbye.
     *
     * The Live session itself is already torn down by the caller
     * ([com.aura.aura_ui.agent.conversation.CompanionLiveController]) once the farewell has
     * finished playing; this only handles the UI side.
     */
    fun endVoiceConversation() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { endVoiceConversation() }
            return
        }
        Log.i(TAG, "endVoiceConversation — task still running=${agentRunJob?.isActive == true}")
        if (voiceLoopLazy.isInitialized()) voiceLoop.end()
        conversationViewModel.resetToIdle()
        // Release the global input/focus channel before the window goes away.
        deactivateTextInput()
        // Re-arm the wake word so "Hey AURA" brings the assistant back.
        ListeningModeController.getInstance(this).transitionToPassive()
        hide(this)
    }

    fun restoreOverlay() {
        Log.w("OVL_TRACE", "restoreOverlay() minimized=${_isMinimized.value}", Throwable("OVL_TRACE caller"))
        if (!_isMinimized.value) {
            Log.w("OVL_TRACE", "restoreOverlay: EARLY RETURN (was not minimized)")
            return
        }
        
        // Ensure we're on main thread for view operations
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { restoreOverlay() }
            return
        }
        
        try {
            // Cancel live-notification dot animation and reset state
            _dotAnimJob?.cancel()
            _dotAnimJob = null
            _workingVerb = "Working"
            _workingStepCurrent = 0
            _workingStepTotal = 0
            _workingGoal = ""
            _taskStartTime = 0L

            // Edge glow stays: the panel is coming back on screen and the glow is now
            // the panel's rim as well as automation's. It is torn down in hideOverlay().

            // Cancel any in-flight minimize animation first — its withEndAction
            // callback (sets view.visibility = GONE) would fire *after* the restore
            // and re-hide the overlay. This race caused the HITL ask_user card to
            // flash then vanish when the HITL observer restore raced the 280 ms
            // minimize slide-out.
            overlayView?.animate()?.cancel()

            overlayView?.let { view ->
                if (!ZaraOverlayController.state.value.pillHiddenByUser) {
                    setOverlayTouchable(true)
                    view.alpha = 0f
                    view.translationY = 0f
                    view.visibility = android.view.View.VISIBLE
                    updatePillWindowPosition()
                    view.animate()
                        .alpha(1f)
                        .setDuration(240)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                }
            }

            _isMinimized.value = false
            if (isMcpDeviceConnected) {
                updateNotificationForAutomation(
                    statusText = "Device connected — ready for commands",
                    chipText = "\u25CF Connected"
                )
            } else {
                updateNotification(true)
            }

            Log.i(TAG, "Overlay restored after automation")

        } catch (e: Exception) {
            Log.e(TAG, "Error restoring overlay", e)
        }
    }

    // ── Movable Pill & Smart Environment Positioning ─────────────────────────

    private fun attachEnvironmentMonitors() {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        if (dm != null && displayListener == null) {
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = Unit
                override fun onDisplayRemoved(displayId: Int) = Unit
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId == Display.DEFAULT_DISPLAY) {
                        Handler(Looper.getMainLooper()).post {
                            ZaraOverlayController.setOrientation(
                                resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE,
                            )
                            repositionAllOverlaysForEnvironment()
                        }
                    }
                }
            }
            dm.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
            displayListener = listener
        }
        val a11y = AuraAccessibilityService.instance
        if (a11y != null) {
            a11y.overlayEnvironmentListener = { fgPkg, imeRect, obstacles ->
                ZaraOverlayController.updateEnvironment(fgPkg, imeRect, obstacles)
            }
            a11y.inspectOverlayEnvironmentNow()
        }
    }

    private fun detachEnvironmentMonitors() {
        displayListener?.let { listener ->
            runCatching {
                (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.unregisterDisplayListener(listener)
            }
        }
        displayListener = null
        AuraAccessibilityService.instance?.let { svc ->
            if (svc.overlayEnvironmentListener != null) svc.overlayEnvironmentListener = null
        }
    }

    private fun pillMarginPx(): Int = (10f * resources.displayMetrics.density).toInt()

    private fun measuredOrEstimatedPillSize(): Pair<Int, Int> {
        val uiCtx = uiHostContext()
        val density = uiCtx.resources.displayMetrics.density
        val v = overlayView
        val uiState = ZaraOverlayController.state.value
        val w = v?.width?.takeIf { it > 0 }
            ?: ZaraOverlayGeometry.resolvePillWindowWidthPx(
                screenW = realScreenSize().first,
                systemInsets = com.aura.aura_ui.accessibility.ScreenGeometry.safeSystemInsetsPx(uiCtx),
                marginPx = pillMarginPx(),
                density = density,
                compactMode = uiState.compactMode,
            )
        val h = v?.height?.takeIf { it > 0 }
            ?: ((if (uiState.compactMode) 56f else 110f) * density).toInt()
        return w to h
    }

    private fun currentSafeFrame(withIme: Boolean): ZaraOverlayGeometry.SafeFrame {
        val uiCtx = uiHostContext()
        val (screenW, screenH) = realScreenSize()
        val sysInsets = com.aura.aura_ui.accessibility.ScreenGeometry.safeSystemInsetsPx(uiCtx)
        val uiState = ZaraOverlayController.state.value
        val imeBottom = if (withIme) {
            maxOf(
                uiState.imeBottomInsetPx,
                com.aura.aura_ui.accessibility.ScreenGeometry.imeBottomInsetPx(uiCtx),
                uiState.imeRect?.takeIf { it.height > 0 }?.let { (screenH - it.top).coerceAtLeast(0) } ?: 0,
            )
        } else {
            0
        }
        val effectiveInsets = sysInsets.copy(bottom = maxOf(sysInsets.bottom, imeBottom))
        val (viewW, viewH) = measuredOrEstimatedPillSize()
        return ZaraOverlayGeometry.computeSafeFrame(
            screenW = screenW,
            screenH = screenH,
            systemInsets = effectiveInsets,
            viewW = viewW,
            viewH = viewH,
            marginPx = pillMarginPx(),
        )
    }

    private fun applySafeBottomFallbackLayout(v: OverlayHostLayout) {
        val params = v.layoutParams as? WindowManager.LayoutParams ?: return
        val (screenW, _) = realScreenSize()
        if (screenW <= 0) return
        params.width = screenW
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
        params.gravity = Gravity.BOTTOM or Gravity.START
        params.x = 0
        params.y = 0
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        runCatching { windowManager?.updateViewLayout(v, params) }
            .onFailure { ZaraOverlayDiagnostics.overlayError("applySafeBottomFallback", "updateViewLayout failed", it) }
    }

    private fun updatePillWindowPosition() {
        if (isDraggingPill) return
        val uiState = ZaraOverlayController.state.value
        val v = overlayView ?: return
        val params = v.layoutParams as? WindowManager.LayoutParams ?: return
        val (screenW, screenH) = realScreenSize()
        if (screenW <= 0 || screenH <= 0) return

        if (!uiState.movablePillEnabled) {
            // Classic proven bottom-docked full-width layout (Stage 1)
            val needsClassic = params.width != screenW ||
                params.gravity != (Gravity.BOTTOM or Gravity.START) ||
                params.x != 0 ||
                params.y != 0 ||
                (params.flags and WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS) == 0
            if (needsClassic) {
                applySafeBottomFallbackLayout(v)
            }
            return
        }

        val uiCtx = uiHostContext()
        val sysInsets = com.aura.aura_ui.accessibility.ScreenGeometry.safeSystemInsetsPx(uiCtx)
        val hasInlineCard = runPausedState.value ||
            conversationViewModel.state.value.resumeOffer != null ||
            (com.aura.aura_ui.services.RemoteRun.shared.report.value?.onDevice == true && !uiState.floatingCardsEnabled) ||
            uiState.dismissedQuestionId != null ||
            uiState.undoCandidate != null
        val desiredW = ZaraOverlayGeometry.resolvePillWindowWidthPx(
            screenW = screenW,
            systemInsets = sysInsets,
            marginPx = pillMarginPx(),
            density = uiCtx.resources.displayMetrics.density,
            compactMode = uiState.compactMode,
            hasInlineAuxiliaryCard = hasInlineCard,
        )
        val estH = v.height.takeIf { it > 0 } ?: measuredOrEstimatedPillSize().second
        val windowIme = maxOf(
            uiState.imeBottomInsetPx,
            com.aura.aura_ui.accessibility.ScreenGeometry.imeBottomInsetPx(uiCtx),
        )
        val pinMatch = uiState.foregroundPackage != null && uiState.foregroundPackage == uiState.manualPinnedPackage
        val resolved = ZaraOverlayGeometry.resolvePillPosition(
            screenW = screenW,
            screenH = screenH,
            systemInsets = sysInsets,
            viewW = desiredW,
            viewH = estH,
            marginPx = pillMarginPx(),
            normX = uiState.activeNormX,
            normY = uiState.activeNormY,
            imeBottomInsetPx = windowIme,
            imeRect = uiState.imeRect,
            obstacles = uiState.contentObstacles,
            smartAvoidanceEnabled = uiState.smartAvoidanceEnabled,
            respectManualPin = pinMatch,
        )
        val targetFlags = (params.flags and WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS.inv())
        if (params.width != desiredW ||
            params.gravity != (Gravity.TOP or Gravity.START) ||
            params.x != resolved.x ||
            params.y != resolved.y ||
            params.flags != targetFlags
        ) {
            params.width = desiredW
            params.gravity = Gravity.TOP or Gravity.START
            params.x = resolved.x
            params.y = resolved.y
            params.flags = targetFlags
            lastAppliedPillX = resolved.x
            lastAppliedPillY = resolved.y
            runCatching { windowManager?.updateViewLayout(v, params) }
                .onFailure { ZaraOverlayDiagnostics.overlayError("updatePillWindowPosition", "updateViewLayout failed", it) }
        }
    }

    private fun repositionAllOverlaysForEnvironment() {
        updatePillWindowPosition()
        questionCard.reposition()
        reportCard.reposition()
    }

    private fun startPillDrag() {
        val v = overlayView ?: return
        val params = v.layoutParams as? WindowManager.LayoutParams ?: return
        isDraggingPill = true
        dragStartRawX = v.latestRawX
        dragStartRawY = v.latestRawY
        dragStartWinX = params.x
        dragStartWinY = params.y
        ZaraOverlayDiagnostics.pillDrag("START", params.x, params.y)
    }

    private fun stepPillDrag() {
        if (!isDraggingPill) return
        val v = overlayView ?: return
        val params = v.layoutParams as? WindowManager.LayoutParams ?: return
        val frame = currentSafeFrame(withIme = true)
        val (newX, newY) = ZaraOverlayGeometry.clampDragPosition(
            dragStartWinX = dragStartWinX,
            dragStartWinY = dragStartWinY,
            dragDeltaX = v.latestRawX - dragStartRawX,
            dragDeltaY = v.latestRawY - dragStartRawY,
            frame = frame,
        )
        if (params.x != newX || params.y != newY) {
            params.x = newX
            params.y = newY
            lastAppliedPillX = newX
            lastAppliedPillY = newY
            runCatching { windowManager?.updateViewLayout(v, params) }
                .onFailure { ZaraOverlayDiagnostics.overlayError("stepPillDrag", "updateViewLayout failed", it) }
        }
    }

    private fun endPillDrag() {
        if (!isDraggingPill) return
        isDraggingPill = false
        val v = overlayView ?: return
        val params = v.layoutParams as? WindowManager.LayoutParams ?: return
        val nonImeFrame = currentSafeFrame(withIme = false)
        val (normX, normY) = ZaraOverlayGeometry.toNormalized(params.x, params.y, nonImeFrame)
        ZaraOverlayController.commitManualPosition(applicationContext, normX, normY)
        ZaraOverlayDiagnostics.pillDrag("END", params.x, params.y, normX, normY)
    }

    /**
     * Hide or show the visual Voice Waveform Pill WITHOUT interrupting the microphone,
     * Gemini Live WebSocket, speech recognition, TTS playback, or running tasks.
     */
    fun setPillVisuallyHidden(hidden: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            Handler(Looper.getMainLooper()).post { setPillVisuallyHidden(hidden) }
            return
        }
        ZaraOverlayController.setPillHiddenByUser(hidden)
        val view = overlayView ?: return
        if (hidden) {
            deactivateTextInput()
            setOverlayTouchable(false)
            view.visibility = View.GONE
            if (!isMcpDeviceConnected) updateNotification(true)
        } else {
            _isMinimized.value = false
            view.alpha = 1f
            view.visibility = View.VISIBLE
            updatePillWindowPosition()
            setOverlayTouchable(true)
            if (!isMcpDeviceConnected) updateNotification(true)
        }
        Log.i(TAG, "Pill visual visibility updated: hidden=$hidden (voiceOn=$voiceOn)")
        ZaraOverlayDiagnostics.pillVisibility(
            state = if (hidden) "USER_HIDDEN" else "USER_RESTORED",
            visible = !hidden,
            minimized = _isMinimized.value,
            hiddenByUser = hidden,
            reason = "setPillVisuallyHidden",
        )
    }

    private fun scheduleUndoBannerAutoClear() {
        undoClearJob?.cancel()
        undoClearJob = serviceScope.launch {
            delay(6_500L)
            if (ZaraOverlayController.state.value.undoCandidate?.isQuestion == false) {
                ZaraOverlayController.clearUndoCandidate()
            }
        }
    }

    private fun startFloatingCardsObserver() {
        floatingCardsJob?.cancel()
        com.aura.aura_ui.services.RemoteRun.shared.dismissReport()
        floatingCardsJob = serviceScope.launch {
            val contentFlow = combine(
                com.aura.aura_ui.services.RemoteRun.shared.report,
                AskUserBroker.shared.pending,
                AskUserBroker.shared.actionState,
                conversationViewModel.messages,
                ZaraOverlayController.state.map {
                    Triple(it.floatingCardsEnabled, it.dismissedCardKeys, it.dismissedQuestionId)
                }.distinctUntilChanged(),
            ) { report, pendingQ, actionState, messages, uiFlags ->
                FloatingCardInputs(
                    report = report,
                    pendingQuestion = pendingQ,
                    pendingAction = actionState,
                    messages = messages,
                    cardsEnabled = uiFlags.first,
                    dismissedCardKeys = uiFlags.second,
                    dismissedQuestionId = uiFlags.third,
                )
            }
            val visibilitySignalsFlow = combine(
                _isOverlayVisible,
                _isMinimized,
                _agentDrivingState,
                com.aura.aura_ui.services.ControlLockStore.shared.localRunning,
                com.aura.aura_ui.services.RemoteRun.shared.active,
            ) { visible, minimized, driving, localRun, remoteRun ->
                FloatingVisibilitySignals(visible, minimized, driving, localRun, remoteRun)
            }

            combine(
                contentFlow,
                visibilitySignalsFlow,
                ZaraOverlayController.state.map { it.pillHiddenByUser }.distinctUntilChanged(),
            ) { input, visSignals, pillHidden ->
                Triple(input, visSignals, pillHidden)
            }.collect { (input, visSignals, pillHidden) ->
                val runActive = visSignals.localRun || visSignals.remoteRun
                val drivingNow = visSignals.driving && agentDrivingNow

                val lastMsg = input.messages.lastOrNull()
                ZaraOverlayDiagnostics.responseStateUpdated(
                    totalMessages = input.messages.size,
                    lastIsUser = lastMsg?.isUser,
                    lastLength = lastMsg?.text?.length ?: 0,
                    isStreaming = lastMsg?.isStreaming == true,
                )

                val questionCardVisible = input.pendingQuestion != null &&
                    input.dismissedQuestionId != input.pendingQuestion.id
                if (questionCardVisible || !input.cardsEnabled || drivingNow) {
                    reportCard.hide()
                    _externalFloatingCardShowing.value = false
                    renderStatusStrip(runActive = runActive)
                    return@collect
                }

                val report = input.report
                if (report != null) {
                    val key = "report:${report.outcome.name}:${report.durationMs}:${report.steps}:${report.summary?.hashCode() ?: 0}:${report.markdown?.hashCode() ?: 0}"
                    if (key !in input.dismissedCardKeys) {
                        if (!lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                            lifecycleRegistry.currentState = Lifecycle.State.STARTED
                        }
                        ZaraOverlayDiagnostics.uiObserverReceived(
                            surface = "floating_card_observer",
                            payloadKind = if (report.onDevice) "on_device_report" else "remote_report",
                            key = key,
                            overlayVisible = visSignals.overlayVisible,
                            minimized = visSignals.minimized,
                        )
                        reportCard.show(report)
                        _externalFloatingCardShowing.value = reportCard.isShowing()
                    } else {
                        reportCard.hide()
                        _externalFloatingCardShowing.value = false
                    }
                    renderStatusStrip(runActive = runActive)
                    return@collect
                }

                // Surface active prepared message or completed assistant reply while overlay is alive.
                val activeAction = input.pendingAction?.takeIf {
                    it.status == com.aura.aura_ui.agent.hitl.PendingActionStatus.PENDING_CONFIRMATION ||
                        it.status == com.aura.aura_ui.agent.hitl.PendingActionStatus.VERIFYING ||
                        it.status == com.aura.aura_ui.agent.hitl.PendingActionStatus.COMPLETED
                }
                val lastReply = input.messages.lastOrNull { !it.isUser && !it.isStreaming && it.text.isNotBlank() }
                val payload = when {
                    activeAction != null && activeAction.messageContent.isNotBlank() -> {
                        val key = "action:${activeAction.requestId}:${activeAction.status.name}"
                        FloatingCardPayload.Response(
                            cardKey = key,
                            title = if (activeAction.status == com.aura.aura_ui.agent.hitl.PendingActionStatus.COMPLETED) {
                                "Message Sent"
                            } else {
                                "Prepared ${activeAction.targetApp}"
                            },
                            badge = activeAction.targetApp,
                            subtitle = "To ${activeAction.recipient}",
                            message = buildString {
                                appendLine(activeAction.messageContent)
                                if (lastReply != null) {
                                    appendLine()
                                    append(lastReply.text)
                                }
                            },
                        )
                    }
                    lastReply != null && visSignals.overlayVisible && (!visSignals.minimized || pillHidden) -> {
                        FloatingCardPayload.Response(
                            cardKey = "msg:${lastReply.id}",
                            title = "Zara AI",
                            badge = "Reply",
                            message = lastReply.text,
                        )
                    }
                    else -> null
                }

                if (payload != null && payload.cardKey !in input.dismissedCardKeys) {
                    if (!lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        lifecycleRegistry.currentState = Lifecycle.State.STARTED
                    }
                    ZaraOverlayDiagnostics.uiObserverReceived(
                        surface = "floating_card_observer",
                        payloadKind = "response_card",
                        key = payload.cardKey,
                        overlayVisible = visSignals.overlayVisible,
                        minimized = visSignals.minimized,
                    )
                    reportCard.showPayload(payload)
                    _externalFloatingCardShowing.value = reportCard.isShowing()
                } else {
                    reportCard.hide()
                    _externalFloatingCardShowing.value = false
                }
                renderStatusStrip(runActive = runActive)
            }
        }
    }

    private data class FloatingVisibilitySignals(
        val overlayVisible: Boolean,
        val minimized: Boolean,
        val driving: Boolean,
        val localRun: Boolean,
        val remoteRun: Boolean,
    )

    private data class FloatingCardInputs(
        val report: com.aura.aura_ui.services.RemoteRun.Report?,
        val pendingQuestion: PendingQuestion?,
        val pendingAction: com.aura.aura_ui.agent.hitl.PendingActionRecord?,
        val messages: List<com.aura.aura_ui.conversation.ConversationMessage>,
        val cardsEnabled: Boolean,
        val dismissedCardKeys: Set<String>,
        val dismissedQuestionId: String?,
    )
    
    // ── Live Alert pill animation helpers ──────────────────────────────────────

    /** Map pipeline agent names → short evocative verb for the notch chip text (≤10 chars). */
    private fun agentToShortVerb(agent: String): String = when (agent.trim().uppercase()) {
        "COMMANDER"  -> "Decoding"
        "PLANNER"    -> "Charting"
        "REACTIVE"   -> "Thinking"
        "PERCEIVER"  -> "Seeing"
        "ACTOR"      -> "Tapping"
        "EXECUTOR"   -> "Firing"
        "VERIFIER"   -> "Confirming"
        "RESPONDER"  -> "Crafting"
        "AURA"       -> "Weaving"
        "ZARA"       -> "Weaving"
        else         -> "Working"
    }

    /**
     * Compose the chip text for the notch pill — just the current verb
     * ("Seeing", "Tapping"). The coarse elapsed suffix ("·4s") was removed by
     * request; the ticking timer still lives in the expanded card's chronometer.
     * Capped defensively so a long verb can't overflow the OxygenOS chip.
     */
    private fun buildChipText(): String = _workingVerb.take(CHIP_MAX_CHARS)

    /**
     * Push a single Live Alert chip update.
     * The animation loop has been removed — the chip updates once per agent/step
     * transition instead of every 350 ms, reducing notification churn.
     * Always dispatched on serviceScope so it is safe to call from any thread/coroutine.
     */
    /**
     * Show the status strip whenever AURA is either working or talking.
     *
     * Two triggers, one decision point: the run controls follow the RUN, but the strip also
     * has to be up during a plain conversation, when there is no tool call to drive it. Resolving both here keeps the two collectors from
     * fighting over show/hide.
     */
    private fun renderStatusStrip(runActive: Boolean) {
        val uiState = ZaraOverlayController.state.value
        val activePending = AskUserBroker.shared.pending.value
        val activeQuestionOnScreen = activePending != null &&
            uiState.dismissedQuestionId != activePending.id &&
            questionCard.isShowing()
        // Never kill AgentStatusOverlay unless an active top card is genuinely drawn over the notch band.
        val topReportDrawnOverNotch = reportCard.isShowing() && uiState.floatingCardAtTop && reportCard.hasDrawnOnScreen()
        val allowed = (runActive || _isOverlayVisible.value) && !activeQuestionOnScreen && !topReportDrawnOverNotch
        // A pending farewell is always cancelled first: the strip becoming allowed again
        // mid-goodbye must not be torn down a second later by a job from the last one.
        stripFarewell?.cancel()
        stripFarewell = null
        if (allowed) {
            // Only ALLOWS the strip — the strip itself stays off screen until it has a line
            // to show, so opening the chat no longer paints an empty bar across the top.
            statusStrip.setEnabled(true)
            // "Thinking…" belongs to an on-device RUN that has not acted yet. Seeded here rather
            // than as the view's default so it never appears in a plain conversation, nor for a
            // desktop client's run, where no model on this phone is thinking.
            if (runActive && com.aura.aura_ui.services.ControlLockStore.shared.localRunning.value) {
                com.aura.aura_ui.services.AgentStatusRegistry.seedThinking()
            }
            return
        }
        // Nothing on the glass — go now, and clear on the way OUT rather than the way in, so
        // the strip can never open on the last run's line.
        if (com.aura.aura_ui.services.AgentStatusRegistry.speech.value == null) {
            statusStrip.setEnabled(false)
            com.aura.aura_ui.services.AgentStatusRegistry.clear()
            return
        }
        // A CAPTION IS STILL UP. Disabling here is what cut the last words off.
        //
        // These two calls used to run back to back, and between them is the entire bug the
        // user reported: `setEnabled(false)` detaches the window immediately — no linger, no
        // dwell — and `clear()` then wipes the text that was mid-reveal. The run ending and
        // the caption finishing are different events, and the run reliably wins the race,
        // because the transcript pacer is still catching the text up to audio that stopped a
        // moment ago.
        //
        // So the strip outlives the run by exactly as long as the caption needs. The pacer
        // owns that decision and signals it the one way it already does — publishing a null
        // utterance once its dwell expires — which is what this waits for.
        stripFarewell = serviceScope.launch {
            // Capped, because not every speech path clears itself. The Live pacer does; a
            // plain `AuraTTSManager.speak` publishes once and never retracts, so an
            // uncapped await would leave the strip on screen for the rest of the session.
            kotlinx.coroutines.withTimeoutOrNull(STRIP_FAREWELL_MAX_MS) {
                com.aura.aura_ui.services.AgentStatusRegistry.speech.first { it == null }
            }
            statusStrip.setEnabled(false)
            com.aura.aura_ui.services.AgentStatusRegistry.clear()
        }
    }

    /** In flight while the strip is outliving a finished run to land its last caption. */
    private var stripFarewell: kotlinx.coroutines.Job? = null

    private fun pushLiveUpdate(statusText: String) {
        Log.i(TAG, "pushLiveUpdate: verb='$_workingVerb', status='${statusText.take(60)}'")
        _dotAnimJob?.cancel()
        _dotAnimJob = serviceScope.launch {
            updateNotificationForAutomation(
                statusText = statusText,
                chipText = buildChipText(),
                stepCurrent = _workingStepCurrent,
                stepTotal = _workingStepTotal
            )
        }
    }

    /**
     * Unified Live Alert / Promoted Notification updater.
     *
     * Everything that wants to update the notch pill funnels through here.
     * The [chipText] is what appears in the pill itself (≤15 chars).
     * [stepCurrent]/[stepTotal] drive the progress bar fill inside the pill.
     * [color] lets the completion flash switch to green momentarily.
     */
    private fun updateNotificationForAutomation(
        statusText: String = "Processing your request...",
        chipText: String = "Working...",
        stepCurrent: Int = 0,
        stepTotal: Int = 0,
        color: Int = 0xFFFFFFFF.toInt()  // Monochrome white
    ) {
        val notificationManager = getSystemService(NotificationManager::class.java)
        val openIntent = Intent(this, MainActivity::class.java)
        val openPendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(this, AuraOverlayService::class.java).apply {
            action = ACTION_CANCEL_TASK
        }
        val cancelPendingIntent = PendingIntent.getService(
            this, 99, cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val indeterminate = stepTotal <= 0
        val title = if (_workingGoal.isNotEmpty()) "Zara AI \u2014 $_workingGoal" else "Zara AI"

        // The overlay's automation pill is live \u2014 the AssistantForegroundService
        // status chip yields (ChipVisibilityPolicy) so the notch shows ONE pill.
        com.aura.aura_ui.services.AutomationPillRegistry.set(true)

        // Expanded card: goal + live status + step progress, with a TICKING
        // chronometer in the header (right of the AURA name/logo) anchored to
        // the task start. Chronometer ticks without notify() churn.
        val stepLine = if (stepTotal > 0) "Step $stepCurrent of $stepTotal" else null
        val expanded = listOfNotNull(
            _workingGoal.takeIf { it.isNotBlank() }?.let { "$it" },
            "$_workingVerb \u2014 $statusText",
            stepLine,
        ).joinToString("\n")

        val builder = NotificationCompat.Builder(this, CHANNEL_ID_WORKING)
            .setContentTitle(title)
            .setContentText(statusText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(expanded))
            .setSubText(stepLine)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setProgress(
                if (indeterminate) 0 else stepTotal,
                if (indeterminate) 0 else stepCurrent,
                indeterminate
            )
            .setColor(color)
            .setContentIntent(openPendingIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            // No chronometer: the ticking header timer looked wrong next to the
            // title. Elapsed time lives in the chip text instead ("Tapping·42s",
            // via PillText) — refreshed on every verb/step push.
            .setShowWhen(false)
            .addAction(R.drawable.ic_notification, "Cancel", cancelPendingIntent)

        val promoted = promoteIfSupported(
            builder.build(),
            chipText = chipText,
            max = if (indeterminate) 0 else stepTotal,
            progress = if (indeterminate) 0 else stepCurrent,
            indeterminate = indeterminate
        )
        // Always call startForeground() — notify() alone does not refresh setShortCriticalText
        // on OxygenOS / OnePlus Live Alert chips.
        enterForeground(promoted)
    }
    
    /**
     * Update the Live Alert pill with the current agent pipeline stage.
     *
     * Called from VoiceCaptureController on every `agent_status` WebSocket message.
     * Maps the agent name to a short verb and (re)starts the dot-pulse animation so
     * the notch pill text cycles  "Scanning" → "Scanning·" → "Scanning··" → "Scanning···"
     * at 450 ms intervals, giving it a living, breathing quality with zero extra screen area.
     */
    fun updateLiveNotification(agent: String, output: String) {
        if (_taskStartTime == 0L) _taskStartTime = System.currentTimeMillis()
        // Gemini Live drive_phone reports agent="AURA" with a "running <tool>"
        // stage string — recover the tool and use its real verb, otherwise the
        // pill sits on one verb ("Weaving") for the whole run. Legacy pipeline
        // agents (COMMANDER/PLANNER/…) carry no tool → agent-name verb as before.
        val newVerb = progressToolName(output)?.let { ToolVerbs.verbFor(it) }
            ?: agentToShortVerb(agent)
        if (newVerb != _workingVerb) {
            Log.i(TAG, "Verb changed: '$_workingVerb' → '$newVerb' (agent=$agent)")
            _workingVerb = newVerb
        } else {
            Log.d(TAG, "Verb unchanged: '$_workingVerb' (agent=$agent)")
        }
        pushLiveUpdate("$agent: $output")
    }

    /**
     * Update the Live Alert pill with task step progress.
     *
     * Called from VoiceCaptureController on every `task_progress` WebSocket message.
     * - While running: chip shows "2/5 · Scanning···" and the progress bar fills.
     * - On completion: pill flashes green with "Done ✓" for 2.5 s, then resets.
     */
    fun updateLiveNotificationProgress(goal: String, current: Int, total: Int, isComplete: Boolean, isAborted: Boolean = false) {
        if (isAborted) {
            _dotAnimJob?.cancel()
            _dotAnimJob = null
            // Red flash: "Cancelled" for 2 s then restore overlay and normal notification
            serviceScope.launch {
                updateNotificationForAutomation(
                    statusText = "Task cancelled",
                    chipText = "Cancelled",
                    stepCurrent = current,
                    stepTotal = total.takeIf { it > 0 } ?: 1,
                    color = 0xFFFF5252.toInt()   // Red
                )
                kotlinx.coroutines.delay(2000)
                updateNotification(false)
                // Restore overlay so user can issue a new command
                if (_isMinimized.value) restoreOverlay()
            }
            return
        }
        if (isComplete) {
            _dotAnimJob?.cancel()
            _dotAnimJob = null
            // Green flash: "Done ✓" for 2.5 s then restore the normal notification
            serviceScope.launch {
                updateNotificationForAutomation(
                    statusText = "Task complete!",
                    chipText = "Done \u2713",
                    stepCurrent = total,
                    stepTotal = total,
                    color = 0xFF4CAF50.toInt()   // Material Green
                )
                kotlinx.coroutines.delay(2500)
                updateNotification(false)
            }
            return
        }

        _workingGoal = goal
        _workingStepCurrent = current
        _workingStepTotal = total
        Log.i(TAG, "Progress update: verb='$_workingVerb', step=$current/$total")
        // Push update — chip immediately reflects new step count
        pushLiveUpdate("$_workingVerb: step $current of $total")
    }

    /**
     * On Android 16+ (API 36), build a Live Update notification using direct
     * platform APIs (no reflection). Requires compileSdk=36.
     */
    @Suppress("NewApi")
    private fun promoteIfSupported(
        notification: Notification,
        chipText: String = "Zara AI",
        max: Int = 0,
        progress: Int = 0,
        indeterminate: Boolean = false
    ): Notification {
        if (Build.VERSION.SDK_INT < 36) return notification

        val nm = getSystemService(NotificationManager::class.java)
        val permGranted = checkSelfPermission("android.permission.POST_PROMOTED_NOTIFICATIONS")
        Log.i(TAG, "POST_PROMOTED_NOTIFICATIONS permission: ${if (permGranted == android.content.pm.PackageManager.PERMISSION_GRANTED) "GRANTED" else "DENIED"}")
        Log.i(TAG, "canPostPromotedNotifications(): ${nm.canPostPromotedNotifications()}")

        return try {
            val openIntent = Intent(this, MainActivity::class.java)
            val openPendingIntent = PendingIntent.getActivity(
                this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            // Build ProgressStyle (required to obtain a promoted chip on Android 16+).
            // IMPORTANT: setProgressIndeterminate(true) renders a scrolling animation bar
            // that EXPANDS the Live Alert into a full banner — this causes the expanded
            // notification to appear in PERCEIVER screenshots and block underlying UI.
            // Fix: for indeterminate state, set progress=0 with indeterminate=false so the
            // ProgressStyle is present (enabling promotion) but renders NO visible bar.
            // Only show a real progress fill when we have deterministic step data.
            val progressStyle = Notification.ProgressStyle()
            if (!indeterminate && max > 0) {
                val scaledProgress = ((progress.toFloat() / max) * 100).toInt().coerceIn(0, 100)
                progressStyle.setProgress(scaledProgress)
                Log.i(TAG, "ProgressStyle: determinate progress=$scaledProgress ($progress/$max)")
            } else {
                // No bar — stays compact. The spinner in setShortCriticalText signals activity.
                progressStyle.setProgress(0)
                Log.i(TAG, "ProgressStyle: hidden (indeterminate suppressed to avoid expansion)")
            }
            progressStyle.setStyledByProgress(false)

            // Cancel button for the promoted Live Alert
            val cancelIntentPromoted = Intent(this, AuraOverlayService::class.java).apply {
                action = ACTION_CANCEL_TASK
            }
            val cancelPendingIntentPromoted = PendingIntent.getService(
                this, 99, cancelIntentPromoted,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            // Build notification with direct API calls
            val builder = Notification.Builder(this, CHANNEL_ID_WORKING)
                .setContentTitle(notification.extras.getString(Notification.EXTRA_TITLE) ?: "Zara AI")
                .setContentText(notification.extras.getString(Notification.EXTRA_TEXT) ?: "")
                .setSmallIcon(R.drawable.ic_notification)
                .setOngoing(true)
                // FLAG_ONLY_ALERT_ONCE: prevents the Live Alert pill from re-expanding
                // on every status update — it stays as the collapsed chip and only
                // expands when the user taps it.
                .setOnlyAlertOnce(true)
                .setColor(0xFFFFFFFF.toInt())  // White — glass-like Live Alert border
                .setContentIntent(openPendingIntent)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_DEFAULT)
                .setStyle(progressStyle)
                // Chip text: setShortCriticalText and setUsesChronometer are mutually
                // exclusive for the status-bar chip (docs say "or").  Chronometer
                // was winning, so the verb never updated.  Use shortCriticalText only
                // to show the agent verb; the elapsed timer still appears in the
                // notification body via the compat builder.
                .setShortCriticalText(chipText)
                .addAction(
                    Notification.Action.Builder(
                        null, "Cancel", cancelPendingIntentPromoted
                    ).build()
                )

            // Set EXTRA_REQUEST_PROMOTED_ONGOING via extras (key from AOSP source)
            val promoExtras = android.os.Bundle()
            promoExtras.putBoolean("android.requestPromotedOngoing", true)
            builder.addExtras(promoExtras)

            val result = builder.build()

            // Diagnostic logging
            val hasPromotable = result.hasPromotableCharacteristics()
            val nflags = result.flags
            val isOngoing = (nflags and Notification.FLAG_ONGOING_EVENT) != 0
            val reqPromoted = result.extras.getBoolean("android.requestPromotedOngoing")
            Log.i(TAG, "hasPromotableCharacteristics(): $hasPromotable")
            Log.i(TAG, "  flags=0x${Integer.toHexString(nflags)}, ongoing=$isOngoing, requestPromoted=$reqPromoted")
            Log.i(TAG, "  title=${result.extras.getString(Notification.EXTRA_TITLE)}")
            Log.i(TAG, "  shortCriticalText='$chipText'")
            Log.i(TAG, "  contentView=${result.contentView}, bigContentView=${result.bigContentView}, headsUpContentView=${result.headsUpContentView}")

            result
        } catch (e: Exception) {
            Log.w(TAG, "Live Update build failed: ${e.javaClass.simpleName}: ${e.message}")
            e.printStackTrace()
            notification
        }
    }

    // ── Edge Glow + Haptic ────────────────────────────────────────────────────

    /**
     * The one rim-glow implementation, extracted to [EdgeGlow] so the assistant panel
     * and automation show the identical effect from identical code.
     */
    private val edgeGlow by lazy { EdgeGlow(this) }

    /**
     * Whether AURA's own lifecycle wants the glow up (panel open / automation running /
     * device connected), tracked separately from whether the *user* allows it. Without
     * this the setting could only take effect at the next show/hide, so toggling it off
     * mid-run would do nothing and toggling it back on would leave the screen bare.
     */
    private var edgeGlowWanted = false

    /** Attach the rim glow (non-interactive, non-obscuring). No-op when already up. */
    private fun showEdgeGlow() {
        edgeGlowWanted = true
        if (ThemeManager.enableEdgeGlow.value) edgeGlow.show()
    }

    /** Detach the rim glow. */
    private fun hideEdgeGlow() {
        edgeGlowWanted = false
        edgeGlow.hide()
    }

    /** Apply Settings → Edge lighting the moment it changes, not at the next show(). */
    private fun observeEdgeGlowSetting() {
        edgeGlowSettingJob?.cancel()
        edgeGlowSettingJob = serviceScope.launch {
            ThemeManager.enableEdgeGlow.collect { enabled ->
                if (enabled && edgeGlowWanted) edgeGlow.show() else if (!enabled) edgeGlow.hide()
            }
        }
    }

    /** True physical display pixel dimensions (includes status bar + gesture nav). */
    private fun realScreenSize(): Pair<Int, Int> =
        com.aura.aura_ui.accessibility.ScreenGeometry.realSizePx(uiHostContext())

    private fun windowManagerContext(): Context = uiHostContext()

    /**
     * Single crisp haptic double-tap when automation starts.
     * Feels like a satisfying mechanical "click-clack" — snappy, not buzzy.
     */
    private fun triggerAutomationStartHaptic() {
        try {
            val timings    = longArrayOf(0, 18, 55, 28)
            val amplitudes = intArrayOf(0, 220, 0, 130)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator.vibrate(
                    VibrationEffect.createWaveform(timings, amplitudes, -1)
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                @Suppress("DEPRECATION")
                (getSystemService(VIBRATOR_SERVICE) as Vibrator).vibrate(
                    VibrationEffect.createWaveform(timings, amplitudes, -1)
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Haptic error", e)
        }
    }

    /**
     * Observe [ConnectionManager.state] for the lifetime of the overlay.
     * - Connected  → edge glow on, Live Alert chip "● Connected"
     * - Otherwise  → edge glow off (unless automation is running), normal notification
     */
    private fun startMcpConnectionObserver() {
        mcpConnectionObserverJob?.cancel()
        val cm = try {
            EntryPointAccessors.fromApplication(
                applicationContext, AuraServicesEntryPoint::class.java
            ).connectionManager()
        } catch (e: Exception) {
            Log.e(TAG, "Cannot resolve ConnectionManager: ${e.message}")
            return
        }

        mcpConnectionObserverJob = serviceScope.launch {
            cm.state.collect { state ->
                val wasConnected = isMcpDeviceConnected
                isMcpDeviceConnected = state is ConnectionState.Connected

                if (isMcpDeviceConnected && !wasConnected) {
                    // Just connected — show glow + "● Connected" chip
                    // Debounce: suppress chip expansion within 30 s to avoid animation loop.
                    val now = System.currentTimeMillis()
                    Log.i(TAG, "MCP device connected — activating edge glow")
                    showEdgeGlow()
                    if (!_isMinimized.value && now - lastConnectedChipMs > 30_000L) {
                        lastConnectedChipMs = now
                        updateNotificationForAutomation(
                            statusText = "Device connected — ready for commands",
                            chipText = "\u25CF Connected"
                        )
                    }
                } else if (!isMcpDeviceConnected && wasConnected) {
                    // Just disconnected — remove glow, revert chip
                    Log.i(TAG, "MCP device disconnected — removing edge glow")
                    hideEdgeGlow()
                    if (!_isMinimized.value) {
                        updateNotification(_isOverlayVisible.value)
                    }
                }
            }
        }
    }

    /**
     * Show every `ask_user` question, from AURA's agents and from MCP clients alike, on the
     * question card at the top, and ask it aloud in a voice conversation.
     * - Contract: runs for the service's whole life, so remote runs (which never open the panel)
     *   get the card too. While a question is up the status strip steps aside and the panel may
     *   take touches ([hitlAwaitingInput]), because the agent is waiting, not driving.
     */
    private fun startHitlObserver() {
        hitlObserverJob?.cancel()
        hitlObserverJob = serviceScope.launch {
            var spokenFor: String? = null
            var notifyJob: Job? = null
            combine(
                AskUserBroker.shared.pending,
                ZaraOverlayController.state.map { it.dismissedQuestionId }.distinctUntilChanged(),
            ) { pending, dismissedQId -> pending to dismissedQId }
                .collect { (pending, dismissedQId) ->
                    if (pending == null) {
                        spokenFor = null
                        hitlAwaitingInput = false
                        notifyJob?.cancel()
                        QuestionNotification.cancel(this@AuraOverlayService)
                        ZaraOverlayController.clearQuestionDismissal()
                        questionCard.hide()
                        renderStatusStrip(
                            runActive = com.aura.aura_ui.services.ControlLockStore.shared.localRunning.value ||
                                com.aura.aura_ui.services.RemoteRun.shared.active.value,
                        )
                        return@collect
                    }

                    hitlAwaitingInput = true
                    if (!lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        lifecycleRegistry.currentState = Lifecycle.State.STARTED
                    }

                    val visuallyHidden = dismissedQId == pending.id
                    if (visuallyHidden) {
                        questionCard.hide()
                    } else {
                        statusStrip.setEnabled(false)
                        questionCard.show(pending)
                    }

                    // Speak and arm notification once per question ID — never repeat on card restore/hide.
                    if (spokenFor != pending.id) {
                        spokenFor = pending.id
                        speakQuestion(pending)
                        notifyJob?.cancel()
                        notifyJob = launch {
                            delay(QUESTION_NOTIFY_DELAY_MS)
                            if (AskUserBroker.shared.pending.value?.id == pending.id && questionMayBeUnseen()) {
                                QuestionNotification.show(this@AuraOverlayService, pending)
                            }
                        }
                    }

                    renderStatusStrip(
                        runActive = com.aura.aura_ui.services.ControlLockStore.shared.localRunning.value ||
                            com.aura.aura_ui.services.RemoteRun.shared.active.value,
                    )
                }
        }
    }

    /** Whether the user may not see the question card: it is not on the top layer, or the screen is off or locked. */
    private fun questionMayBeUnseen(): Boolean {
        val screenOn = getSystemService(android.os.PowerManager::class.java)?.isInteractive ?: false
        val locked = getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked ?: true
        return !questionCard.onTop || !screenOn || locked
    }

    /** "Type" on the question card: bring the prompt box up with the keyboard open. */
    private fun answerByTyping() {
        if (!_isOverlayVisible.value) showOverlay()
        if (_isMinimized.value) restoreOverlay() else setOverlayTouchable(true)
        activateTextInput()
    }

    /** "Speak" on the question card: listen for the answer, opening a voice conversation if needed. */
    private fun answerBySpeaking() {
        if (voiceOn) voiceLoop.listen(ANSWER_WINDOW_MS) else voiceLoop.start(greet = false)
    }

    /**
     * Ask an `ask_user` question aloud in a voice conversation, then listen for the answer.
     * - Contract: the options are read as a short list and the person is told they may say
     *   something else; the card stays on screen either way, and a typed answer works too.
     */
    private fun speakQuestion(pending: PendingQuestion) {
        val prefersTamil = pending.question.any { it in '\u0B80'..'\u0BFF' } ||
            com.aura.aura_ui.zara.ZaraConfigStore.prefersTamil(this)
        val spoken = com.aura.aura_ui.agent.hitl.QuestionSpeechFormatter.format(pending, prefersTamil)
        // Only in a voice conversation; a typed task's question waits on screen, silently.
        if (!voiceOn) return
        Log.i(TAG, "ask_user speaking: \"$spoken\"")
        voiceLoop.reply(spoken, com.aura.aura_ui.voice.VoiceLoop.After.ANSWER)
    }

    /**
     * Create the tight WRAP_CONTENT container holding ComposeView, raw display touch tracking,
     * IME inset updates, and automatic re-clamping whenever Pill size changes.
     */
    private fun createOverlayView(): OverlayHostLayout {
        val uiCtx = uiHostContext()
        val host = OverlayHostLayout(uiCtx)
        val compose = ComposeView(uiCtx).apply {
            setViewTreeLifecycleOwner(this@AuraOverlayService)
            setViewTreeSavedStateRegistryOwner(this@AuraOverlayService)
            setContent {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.Transparent),
                ) {
                    AuraUITheme(darkTheme = com.aura.aura_ui.ui.theme.rememberOverlayDark()) {
                        OverlayContent()
                    }
                }
            }
        }
        overlayComposeView = compose
        host.addView(
            compose,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        ViewCompat.setOnApplyWindowInsetsListener(host) { _, insets ->
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            ZaraOverlayController.updateWindowImeInset(imeBottom)
            insets
        }
        host.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (ZaraOverlayController.state.value.movablePillEnabled &&
                ((r - l) != (or - ol) || (b - t) != (ob - ot))
            ) {
                host.post { updatePillWindowPosition() }
            }
        }
        return host
    }

    /**
     * Compose content for the overlay
     */
    @Composable
    private fun OverlayContent() {
        val conversationState by conversationViewModel.state.collectAsState()
        val conversationMessages by conversationViewModel.messages.collectAsState()
        val agentOutputs by conversationViewModel.agentOutputs.collectAsState()
        val latestAgentOutput by conversationViewModel.latestAgentOutput.collectAsState()
        val taskProgress by conversationViewModel.taskProgress.collectAsState()
        val agentSteps by conversationViewModel.agentSteps.collectAsState()
        val onDeviceReport = com.aura.aura_ui.services.RemoteRun.shared.report.collectAsState().value
            ?.takeIf { it.onDevice }
        val screenCaptureEnabled by ThemeManager.enableScreenCapture.collectAsState()
        // "Sharing" = the pref is on AND a live MediaProjection session is held.
        val isSharingScreen = screenCaptureEnabled &&
            (AuraAccessibilityService.instance?.isMediaProjectionAvailable() == true)

        // DO NOT auto-request screen capture from here.
        //
        // This used to launch ScreenCapturePermissionActivity the instant the
        // overlay composed, to save the user a manual step. It cost the overlay
        // itself: SystemUI's MediaProjection consent is a system permission
        // dialog, and Android hides EVERY non-system overlay window while one is
        // showing (tapjacking protection). So the overlay drew, then vanished
        // ~3 ms later — with nothing in AURA's own logs, because the system did
        // the hiding, not us. Measured on a Redmi (2026-08-06):
        //
        //   13:44:11.530  overlay post-layout 1080x2400 VISIBLE, probe=VISIBLE
        //   13:44:11.533  START ScreenCapturePermissionActivity
        //   13:44:11.661  START MediaProjectionPermissionActivity  → overlay gone
        //
        // It only looked fine on devices where MediaProjection was ALREADY
        // granted, because then this branch never ran — which is exactly why it
        // survived on the primary test device and broke on a fresh install.
        //
        // Screen capture is requested from the app UI instead (MainActivity's
        // onRequestScreenCapture / the Home permission row), where no overlay is
        // on screen to be destroyed.

        val overlayUiState by ZaraOverlayController.state.collectAsState()
        val pendingQuestion by AskUserBroker.shared.pending.collectAsState()
        val externalCardShowing by _externalFloatingCardShowing.collectAsState()

        // Create overlay state
        val overlayState = VoiceAssistantState(
            isVisible = true,
            isListening = conversationState.conversationState == ConversationPhase.LISTENING,
            isProcessing = conversationState.conversationState == ConversationPhase.THINKING,
            isResponding = conversationState.conversationState == ConversationPhase.RESPONDING,
            partialTranscript = conversationState.partialTranscript,
            messages = conversationMessages,
            serverConnected = conversationState.isServerConnected,
            audioAmplitude = audioAmplitude.floatValue,
            processingContext = conversationState.processingContext,
            suggestedCommands = conversationState.suggestedCommands,
            recentCommands = conversationState.recentCommands,
            agentOutputs = agentOutputs,
            latestAgentOutput = latestAgentOutput,
            taskProgress = taskProgress,
            isGeminiLiveSession = voiceOn && voiceLoop.usesLive,
            inputActive = inputActiveState.value,
            agentSteps = agentSteps,
            resumeOffer = conversationState.resumeOffer,
            isScreenSharing = isSharingScreen,
            runPaused = runPausedState.value,
            report = onDeviceReport,
            compactPillMode = overlayUiState.compactMode,
            movablePillMode = overlayUiState.movablePillEnabled,
            swipeCardsEnabled = overlayUiState.swipeCardsEnabled,
            floatingCardsEnabled = overlayUiState.floatingCardsEnabled,
            externalFloatingCardShowing = externalCardShowing,
            hiddenQuestionPending = pendingQuestion != null && overlayUiState.dismissedQuestionId == pendingQuestion?.id,
            undoCardLabel = overlayUiState.undoCandidate?.takeUnless { it.isQuestion }?.label,
        )

        // Build 3: when the overlay is at rest (no messages, idle), check for an interrupted run
        // to offer. Keyed so it re-queries after a run finishes and the chat is cleared.
        LaunchedEffect(conversationState.conversationState, conversationMessages.isEmpty()) {
            if (conversationMessages.isEmpty() && conversationState.conversationState == ConversationPhase.IDLE) {
                refreshResumeOffer()
            }
        }

        // Create callbacks
        val overlayCallbacks = VoiceAssistantCallbacks(
            onDismiss = {
                Log.i(TAG, "onDismiss phase=${conversationState.conversationState}")
                // Closing AURA stops what it is doing: the run, the voice and the mic.
                interruptTurn(cancelRun = true)
                if (voiceOn) voiceLoop.end()
                hasGreetedThisSession = false
                conversationViewModel.resetToIdle()
                // Restore the non-focusable window so the dismissed overlay never holds the
                // global input/focus channel.
                deactivateTextInput()
                ListeningModeController.getInstance(this@AuraOverlayService).transitionToPassive()
                hide(this@AuraOverlayService)
            },
            onHidePill = { setPillVisuallyHidden(true) },
            onToggleCompact = {
                ZaraOverlayController.setCompactMode(
                    applicationContext,
                    !ZaraOverlayController.state.value.compactMode,
                )
            },
            onPillDragStart = { startPillDrag() },
            onPillDragStep = { stepPillDrag() },
            onPillDragEnd = { endPillDrag() },
            onRestoreHiddenCard = { ZaraOverlayController.restoreLastDismissedCard() },
            onDismissUndoHint = { ZaraOverlayController.clearUndoCandidate() },
            onMicClick = {
                // The Zara AI button: starts listening when off/idle, interrupts speech to listen
                // immediately when speaking, or pauses mic capture cleanly into Standby when already listening.
                conversationViewModel.clearError()
                when {
                    !voiceOn -> {
                        val greet = !hasGreetedThisSession &&
                            conversationViewModel.messages.value.isEmpty() &&
                            agentRunJob?.isActive != true
                        if (greet) hasGreetedThisSession = true
                        voiceLoop.start(greet = greet)
                    }
                    voiceLoop.isSpeaking -> {
                        voiceLoop.stopSpeaking()
                        voiceLoop.listen(reason = "manual_mic_tap")
                    }
                    voiceLoop.isIdle -> voiceLoop.listen()
                    else -> {
                        voiceLoop.stopSpeaking()
                        voiceLoop.quiet()
                    }
                }
            },
            onSettingsClick = {
                // Open main activity for settings
                val intent = Intent(this@AuraOverlayService, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra("NAVIGATE_TO_SETTINGS", true)
                }
                startActivity(intent)
            },
            onTextSubmit = { text ->
                // HITL first: if the agent is suspended on an ask_user question, a typed line is
                // that question's free-text answer (the card's "Other…" chip routes the user
                // here) — resolve it, don't start a new run. Shared with the spoken path, which
                // reaches the same helper via executeAgent.
                if (!answerPendingQuestion(text)) {
                    conversationViewModel.addRecentCommand(text)
                    // Typing is a different way of talking: whatever AURA was saying stops, and
                    // the reply to typed words is not spoken.
                    if (voiceOn) {
                        voiceLoop.stopSpeaking()
                        voiceLoop.end()
                    }
                    if (agentRunJob?.isActive == true) onVoiceHeard(text) else runOnDeviceAgent(text)
                }
            },
            onMessageCopy = { text ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val clip = android.content.ClipData.newPlainText("Zara AI Message", text)
                clipboard.setPrimaryClip(clip)
            },
            onMessageRetry = { message ->
                if (agentRunJob?.isActive != true) {
                    if (voiceOn) {
                        voiceLoop.stopSpeaking()
                        voiceLoop.end()
                    }
                    runOnDeviceAgent(message.text)
                }
            },
            onMessageShare = { text ->
                val shareIntent = Intent().apply {
                    action = Intent.ACTION_SEND
                    putExtra(Intent.EXTRA_TEXT, text)
                    type = "text/plain"
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(Intent.createChooser(shareIntent, "Share via").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            },
            onMessageDelete = { messageId ->
                conversationViewModel.deleteMessage(messageId)
            },
            onSuggestionClick = { suggestion ->
                if (agentRunJob?.isActive != true) {
                    conversationViewModel.addRecentCommand(suggestion)
                    if (voiceOn) {
                        voiceLoop.stopSpeaking()
                        voiceLoop.end()
                    }
                    runOnDeviceAgent(suggestion)
                }
            },
            onClearChat = {
                runCatching { episodeWriter.onConversationEnded(conversationViewModel.messages.value) }
                conversationViewModel.clearAllMessages()
                com.aura.aura_ui.zara.VoiceSessionContext.shared.clear()
            },
            onInputActivate = { activateTextInput() },
            onRunResume = { com.aura.aura_ui.services.ControlLockStore.shared.resume() },
            onRunCancel = {
                startService(Intent(this@AuraOverlayService, AuraOverlayService::class.java).apply { action = ACTION_CANCEL_TASK })
            },
            onInputDeactivate = { deactivateTextInput() },
            onResumeClick = { handleResumeClick() },
            onResumeDismiss = { dismissResumeOffer() },
            onScreenShareToggle = {
                val sharing = ThemeManager.enableScreenCapture.value &&
                    (AuraAccessibilityService.instance?.isMediaProjectionAvailable() == true)
                if (sharing) {
                    ThemeManager.updateScreenCapture(false)
                } else {
                    ThemeManager.updateScreenCapture(true)
                    if (AuraAccessibilityService.instance?.isMediaProjectionAvailable() != true) {
                        runCatching {
                            startActivity(ScreenCapturePermissionActivity.createIntent(this@AuraOverlayService))
                        }
                    }
                }
            },
            onMessageLike = { msg -> Log.i(TAG, "like ${msg.id}") },
            onMessageDislike = { msg -> Log.i(TAG, "dislike ${msg.id}") },
            onReportClose = { com.aura.aura_ui.services.RemoteRun.shared.dismissReport() },
        )

        VoiceAssistantOverlay(
            state = overlayState,
            callbacks = overlayCallbacks,
        )
    }

    /**
     * The overlay was created but never reached the screen.
     *
     * This is silent by design on the OEMs that cause it — no exception, no
     * system log, `isAttachedToWindow == true`. Without this hook the user sees
     * "I said Hey AURA and nothing happened" and has no way to learn why.
     * Surface it as a tappable prompt that routes to the vendor screen.
     */
    private fun onOverlayInvisible(verdict: OverlayVerdict) {
        Log.e(TAG, "Overlay did not reach the screen: $verdict")
        OverlayRecoveryNotifier.notify(this, verdict)
    }

    /**
     * Create WindowManager.LayoutParams for the Voice Waveform Pill.
     *
     * Always sets a positive finite width (classic `screenW` at bottom when [ZaraOverlayController.UiState.movablePillEnabled]
     * is false, or `resolvePillWindowWidthPx` when movable) so WindowManager + Compose never
     * suffer 0px WRAP_CONTENT collapse or OEM window stretching.
     */
    private fun createWindowParams(): WindowManager.LayoutParams {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }

        val uiCtx = uiHostContext()
        val (screenW, screenH) = realScreenSize()
        val uiState = ZaraOverlayController.state.value

        if (!uiState.movablePillEnabled) {
            return WindowManager.LayoutParams(
                screenW,
                WindowManager.LayoutParams.WRAP_CONTENT,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                x = 0
                y = 0
                lastAppliedPillX = 0
                lastAppliedPillY = 0
                @Suppress("DEPRECATION")
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    flags = flags or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
                }
            }
        }

        val sysInsets = com.aura.aura_ui.accessibility.ScreenGeometry.safeSystemInsetsPx(uiCtx)
        val hasInlineCard = runPausedState.value ||
            conversationViewModel.state.value.resumeOffer != null ||
            (com.aura.aura_ui.services.RemoteRun.shared.report.value?.onDevice == true && !uiState.floatingCardsEnabled) ||
            uiState.dismissedQuestionId != null ||
            uiState.undoCandidate != null
        val windowW = ZaraOverlayGeometry.resolvePillWindowWidthPx(
            screenW = screenW,
            systemInsets = sysInsets,
            marginPx = pillMarginPx(),
            density = uiCtx.resources.displayMetrics.density,
            compactMode = uiState.compactMode,
            hasInlineAuxiliaryCard = hasInlineCard,
        )
        val (_, estH) = measuredOrEstimatedPillSize()
        val pinMatch = uiState.foregroundPackage != null && uiState.foregroundPackage == uiState.manualPinnedPackage
        val resolved = ZaraOverlayGeometry.resolvePillPosition(
            screenW = screenW,
            screenH = screenH,
            systemInsets = sysInsets,
            viewW = windowW,
            viewH = estH,
            marginPx = pillMarginPx(),
            normX = uiState.activeNormX,
            normY = uiState.activeNormY,
            imeBottomInsetPx = maxOf(
                uiState.imeBottomInsetPx,
                com.aura.aura_ui.accessibility.ScreenGeometry.imeBottomInsetPx(uiCtx),
            ),
            imeRect = uiState.imeRect,
            obstacles = uiState.contentObstacles,
            smartAvoidanceEnabled = uiState.smartAvoidanceEnabled,
            respectManualPin = pinMatch,
        )

        return WindowManager.LayoutParams(
            windowW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = resolved.x
            y = resolved.y
            lastAppliedPillX = resolved.x
            lastAppliedPillY = resolved.y
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            @Suppress("DEPRECATION")
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                flags = flags or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            }
        }
    }

    /** Load the selected voice and Moonshine in the background so the first turn doesn't pay the model load. */
    private fun preloadLocalVoice() {
        serviceScope.launch(Dispatchers.IO) { LocalVoiceModels.deleteRetired(applicationContext) }
        val voiceId = getSharedPreferences("aura_voice_settings", Context.MODE_PRIVATE).getString("selected_voice_id", null)
        PiperSpeaker.preload(applicationContext, LocalVoices.byId(voiceId))
        serviceScope.launch(Dispatchers.Default) { MoonshineStt.preload(applicationContext) }
    }


    /**
     * Create notification channel for foreground service
     * 
     * OnePlus Live Alerts Requirements:
     * - Channel importance must be DEFAULT or higher
     * - Notification must be ongoing
     * - App must appear in Live Alerts settings
     */
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // High priority channel for active commands / Live Alert pill
            val workingChannel = NotificationChannel(
                CHANNEL_ID_WORKING,
                "Zara AI Active",
                NotificationManager.IMPORTANCE_HIGH  // HIGH for Live Alert pill appearance
            ).apply {
                description = "Shows in Live Alert pill when Zara AI is working"
                setShowBadge(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                // Disable sound/vibration but keep high importance for Live Alert
                setSound(null, null)
                enableVibration(false)
            }

            // IMPORTANCE_MIN — invisible-by-default placeholder for the idle FGS notification.
            // Without IMPORTANCE_MIN the shade would show "Zara AI — Listening • Tap to toggle"
            // even when nothing is happening, cluttering the user's notification list and
            // competing with the AssistantForegroundService Promoted Ongoing chip.
            val silentChannel = NotificationChannel(
                CHANNEL_ID_SILENT,
                "Zara AI Overlay (silent)",
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                description = "Invisible placeholder for the floating overlay's foreground-service requirement"
                setShowBadge(false)
                enableVibration(false)
                enableLights(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }

            val hiddenPillChannel = NotificationChannel(
                CHANNEL_ID_PILL_HIDDEN,
                "Zara AI Active (Pill hidden)",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Quick control to restore the hidden Zara Voice Pill without stopping ZARA"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager?.createNotificationChannel(workingChannel)
            notificationManager?.createNotificationChannel(silentChannel)
            notificationManager?.createNotificationChannel(hiddenPillChannel)
        }
    }

    private fun createNotification(): Notification {
        val uiState = ZaraOverlayController.state.value
        val hiddenQuestion = uiState.dismissedQuestionId != null && AskUserBroker.shared.pending.value != null
        if (uiState.pillHiddenByUser || hiddenQuestion) {
            val restoreIntent = Intent(this, AuraOverlayService::class.java).apply { action = ACTION_RESTORE_PILL }
            val restorePending = PendingIntent.getService(
                this, 201, restoreIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val stopIntent = Intent(this, AuraOverlayService::class.java).apply { action = ACTION_HIDE }
            val stopPending = PendingIntent.getService(
                this, 202, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val cardIntent = Intent(this, AuraOverlayService::class.java).apply { action = ACTION_RESTORE_CARD }
            val cardPending = PendingIntent.getService(
                this, 203, cardIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = NotificationCompat.Builder(this, CHANNEL_ID_PILL_HIDDEN)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(
                    if (uiState.pillHiddenByUser) "Zara AI running · Voice Pill hidden" else "Zara AI confirmation hidden",
                )
                .setContentText(
                    if (uiState.pillHiddenByUser) "Tap to restore the Voice Pill anytime" else "Tap to show pending confirmation",
                )
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(if (uiState.pillHiddenByUser) restorePending else cardPending)
                .addAction(
                    R.drawable.ic_notification,
                    if (uiState.pillHiddenByUser) "Show Pill" else "Show Card",
                    if (uiState.pillHiddenByUser) restorePending else cardPending,
                )
                .addAction(R.drawable.ic_notification, "Stop Zara", stopPending)
            return builder.build()
        }

        return NotificationCompat.Builder(this, CHANNEL_ID_SILENT)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .build()
    }

    /**
     * Update the notification based on overlay state.
     * isVisible=true  → pin/refresh the quiet DEFAULT-channel foreground notification.
     * isVisible=false → stop any dot animation, demote the foreground service (removes
     *                   the Live Alert / promoted pill), then re-pin a quiet DEFAULT
     *                   notification only if the overlay is still alive.
     */
    private fun updateNotification(isVisible: Boolean) {
        // Either branch means the automation pill is gone — let the status chip return.
        com.aura.aura_ui.services.AutomationPillRegistry.set(false)
        if (isVisible) {
            enterForeground(createNotification())
        } else {
            // Cancel live-update animation loop
            _dotAnimJob?.cancel()
            _dotAnimJob = null
            // Remove the foreground status + its notification (cancels Live Alert pill)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            // Re-pin with a quiet DEFAULT-channel notification only while the overlay
            // is still running (avoids the "no notification for foreground service" crash).
            if (_isOverlayVisible.value) {
                enterForeground(createNotification())
            }
        }
    }

    /**
     * Acquire wake lock for voice capture
     */
    private fun acquireWakeLock() {
        if (wakeLock == null) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "aura:overlay_wake_lock"
            ).apply {
                setReferenceCounted(false)
            }
        }
        wakeLock?.acquire(10 * 60 * 1000L) // 10 minutes max
        Log.d(TAG, "Wake lock acquired")
    }

    /**
     * Release wake lock
     */
    private fun releaseWakeLock() {
        wakeLock?.let { lock ->
            if (lock.isHeld) {
                lock.release()
                Log.d(TAG, "Wake lock released")
            }
        }
    }

    /**
     * Cleanup all resources
     */
    private fun cleanupResources() {
        if (voiceLoopLazy.isInitialized()) voiceLoop.end()
        releaseWakeLock()
        overlayView = null
    }
}

/** What the run controls depend on, read together so they never disagree. */
private data class RunSignals(val local: Boolean, val remote: Boolean, val paused: Boolean, val acting: Boolean)
