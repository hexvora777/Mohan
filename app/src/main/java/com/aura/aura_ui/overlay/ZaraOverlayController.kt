package com.aura.aura_ui.overlay

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Coordinates the visual UI state, persisted position/preferences, and card dismissal state for
 * ZARA's movable Voice Waveform Pill and swipeable Floating Cards.
 *
 * Strictly decoupled from `VoiceLoop`, Gemini Live WebSocket, microphone capture, TTS playback,
 * `agentRunJob`, `ConversationViewModel`, and `AskUserBroker` task/confirmation lifecycles:
 * mutating visibility, position, compact mode, or card dismissal never restarts or cancels AI work.
 */
object ZaraOverlayController {

    internal interface KeyValueStore {
        fun getFloat(key: String, default: Float): Float
        fun getBoolean(key: String, default: Boolean): Boolean
        fun putFloat(key: String, value: Float)
        fun putBoolean(key: String, value: Boolean)
    }

    private class PrefsStore(private val prefs: SharedPreferences) : KeyValueStore {
        override fun getFloat(key: String, default: Float): Float = prefs.getFloat(key, default)
        override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)
        override fun putFloat(key: String, value: Float) { prefs.edit().putFloat(key, value).apply() }
        override fun putBoolean(key: String, value: Boolean) { prefs.edit().putBoolean(key, value).apply() }
    }

    data class DismissedCardUndo(
        val cardKey: String,
        val label: String,
        val isQuestion: Boolean,
        val dismissedAtMs: Long,
    )

    data class UiState(
        val portraitNormX: Float = ZaraOverlayGeometry.DEFAULT_NORM_X,
        val portraitNormY: Float = ZaraOverlayGeometry.DEFAULT_NORM_Y,
        val landscapeNormX: Float = 0.88f,
        val landscapeNormY: Float = 0.78f,
        val isLandscape: Boolean = false,
        val pillHiddenByUser: Boolean = false,
        val overlayServiceActive: Boolean = false,
        val compactMode: Boolean = false,
        val floatingCardsEnabled: Boolean = true,
        val floatingCardExpanded: Boolean = false,
        val floatingCardAtTop: Boolean = false,
        val smartAvoidanceEnabled: Boolean = true,
        val movablePillEnabled: Boolean = true,
        val swipeCardsEnabled: Boolean = true,
        val dismissedCardKeys: Set<String> = emptySet(),
        val dismissedQuestionId: String? = null,
        val undoCandidate: DismissedCardUndo? = null,
        val imeBottomInsetPx: Int = 0,
        val imeRect: ZaraOverlayGeometry.RectPx? = null,
        val contentObstacles: List<ZaraOverlayGeometry.Obstacle> = emptyList(),
        val foregroundPackage: String? = null,
        val manualPinnedPackage: String? = null,
    ) {
        val activeNormX: Float get() = if (isLandscape) landscapeNormX else portraitNormX
        val activeNormY: Float get() = if (isLandscape) landscapeNormY else portraitNormY
    }

    private const val PREFS_NAME = "aura_overlay_prefs"
    private const val K_PORTRAIT_X = "pill_norm_x_portrait"
    private const val K_PORTRAIT_Y = "pill_norm_y_portrait"
    private const val K_LANDSCAPE_X = "pill_norm_x_landscape"
    private const val K_LANDSCAPE_Y = "pill_norm_y_landscape"
    private const val K_COMPACT = "pill_compact_mode"
    private const val K_CARDS_ENABLED = "floating_cards_enabled"
    private const val K_CARD_EXPANDED = "floating_card_expanded"
    private const val K_CARD_AT_TOP = "floating_card_at_top"
    private const val K_SMART_AVOIDANCE = "pill_smart_avoidance"

    @Volatile
    private var store: KeyValueStore? = null

    @Volatile
    private var hydrated = false

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    fun hydrate(context: Context) {
        if (hydrated) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        hydrateFromStore(PrefsStore(prefs))
    }

    internal fun hydrateFromStore(kv: KeyValueStore, force: Boolean = false) {
        if (hydrated && !force) return
        store = kv
        hydrated = true
        _state.update { cur ->
            cur.copy(
                portraitNormX = kv.getFloat(K_PORTRAIT_X, ZaraOverlayGeometry.DEFAULT_NORM_X).coerceIn(0f, 1f),
                portraitNormY = kv.getFloat(K_PORTRAIT_Y, ZaraOverlayGeometry.DEFAULT_NORM_Y).coerceIn(0f, 1f),
                landscapeNormX = kv.getFloat(K_LANDSCAPE_X, 0.88f).coerceIn(0f, 1f),
                landscapeNormY = kv.getFloat(K_LANDSCAPE_Y, 0.78f).coerceIn(0f, 1f),
                compactMode = kv.getBoolean(K_COMPACT, false),
                floatingCardsEnabled = kv.getBoolean(K_CARDS_ENABLED, true),
                floatingCardExpanded = kv.getBoolean(K_CARD_EXPANDED, false),
                floatingCardAtTop = kv.getBoolean(K_CARD_AT_TOP, false),
                smartAvoidanceEnabled = kv.getBoolean(K_SMART_AVOIDANCE, true),
            )
        }
    }

    internal fun resetForTest(kv: KeyValueStore) {
        _state.value = UiState()
        hydrated = false
        hydrateFromStore(kv, force = true)
    }

    private fun ensureStore(context: Context?) {
        if (!hydrated && context != null) hydrate(context)
    }

    fun setOverlayServiceActive(active: Boolean) {
        _state.update { it.copy(overlayServiceActive = active) }
    }

    fun setOrientation(landscape: Boolean) {
        _state.update { cur ->
            if (cur.isLandscape == landscape) cur else cur.copy(isLandscape = landscape)
        }
    }

    fun setPillHiddenByUser(hidden: Boolean) {
        _state.update { cur ->
            if (cur.pillHiddenByUser == hidden) cur else cur.copy(pillHiddenByUser = hidden)
        }
    }

    fun commitManualPosition(
        context: Context?,
        normX: Float,
        normY: Float,
        landscape: Boolean = _state.value.isLandscape,
    ) {
        ensureStore(context)
        val nx = normX.coerceIn(0f, 1f)
        val ny = normY.coerceIn(0f, 1f)
        if (landscape) {
            store?.putFloat(K_LANDSCAPE_X, nx)
            store?.putFloat(K_LANDSCAPE_Y, ny)
        } else {
            store?.putFloat(K_PORTRAIT_X, nx)
            store?.putFloat(K_PORTRAIT_Y, ny)
        }
        _state.update { cur ->
            if (landscape) {
                cur.copy(
                    landscapeNormX = nx,
                    landscapeNormY = ny,
                    manualPinnedPackage = cur.foregroundPackage ?: cur.manualPinnedPackage,
                )
            } else {
                cur.copy(
                    portraitNormX = nx,
                    portraitNormY = ny,
                    manualPinnedPackage = cur.foregroundPackage ?: cur.manualPinnedPackage,
                )
            }
        }
    }

    fun resetPositions(context: Context?) {
        ensureStore(context)
        store?.putFloat(K_PORTRAIT_X, ZaraOverlayGeometry.DEFAULT_NORM_X)
        store?.putFloat(K_PORTRAIT_Y, ZaraOverlayGeometry.DEFAULT_NORM_Y)
        store?.putFloat(K_LANDSCAPE_X, 0.88f)
        store?.putFloat(K_LANDSCAPE_Y, 0.78f)
        _state.update {
            it.copy(
                portraitNormX = ZaraOverlayGeometry.DEFAULT_NORM_X,
                portraitNormY = ZaraOverlayGeometry.DEFAULT_NORM_Y,
                landscapeNormX = 0.88f,
                landscapeNormY = 0.78f,
                manualPinnedPackage = null,
            )
        }
    }

    fun setCompactMode(context: Context?, compact: Boolean) {
        ensureStore(context)
        store?.putBoolean(K_COMPACT, compact)
        _state.update { it.copy(compactMode = compact) }
    }

    fun setFloatingCardsEnabled(context: Context?, enabled: Boolean) {
        ensureStore(context)
        store?.putBoolean(K_CARDS_ENABLED, enabled)
        _state.update { it.copy(floatingCardsEnabled = enabled) }
    }

    fun setFloatingCardExpanded(context: Context?, expanded: Boolean) {
        ensureStore(context)
        store?.putBoolean(K_CARD_EXPANDED, expanded)
        _state.update { it.copy(floatingCardExpanded = expanded) }
    }

    fun setFloatingCardAtTop(context: Context?, atTop: Boolean) {
        ensureStore(context)
        store?.putBoolean(K_CARD_AT_TOP, atTop)
        _state.update { it.copy(floatingCardAtTop = atTop) }
    }

    fun setSmartAvoidanceEnabled(context: Context?, enabled: Boolean) {
        ensureStore(context)
        store?.putBoolean(K_SMART_AVOIDANCE, enabled)
        _state.update { it.copy(smartAvoidanceEnabled = enabled) }
    }

    fun setMovablePillEnabled(enabled: Boolean) {
        _state.update { it.copy(movablePillEnabled = enabled) }
    }

    fun setSwipeCardsEnabled(enabled: Boolean) {
        _state.update { it.copy(swipeCardsEnabled = enabled) }
    }

    /** Visually dismiss a report/response card without cancelling AI work, history, or tasks. */
    fun dismissFloatingCard(cardKey: String, label: String = "Card", nowMs: Long = System.currentTimeMillis()) {
        _state.update { cur ->
            val updated = (cur.dismissedCardKeys + cardKey).toList().takeLast(32).toSet()
            cur.copy(
                dismissedCardKeys = updated,
                undoCandidate = DismissedCardUndo(
                    cardKey = cardKey,
                    label = label,
                    isQuestion = false,
                    dismissedAtMs = nowMs,
                ),
            )
        }
    }

    /** Visually hide an active HITL/confirmation card WITHOUT calling `AskUserBroker.dismiss`. */
    fun dismissQuestionCardVisually(questionId: String, nowMs: Long = System.currentTimeMillis()) {
        _state.update { cur ->
            cur.copy(
                dismissedQuestionId = questionId,
                undoCandidate = DismissedCardUndo(
                    cardKey = questionId,
                    label = "Pending question",
                    isQuestion = true,
                    dismissedAtMs = nowMs,
                ),
            )
        }
    }

    fun clearQuestionDismissal(questionId: String? = null) {
        _state.update { cur ->
            val keepUndo = cur.undoCandidate?.takeIf { !it.isQuestion }
            if (questionId == null || cur.dismissedQuestionId == questionId) {
                cur.copy(dismissedQuestionId = null, undoCandidate = keepUndo)
            } else {
                cur
            }
        }
    }

    /** Restore the last dismissed card (or open question card) on user Undo/Restore tap. */
    fun restoreLastDismissedCard() {
        _state.update { cur ->
            val undo = cur.undoCandidate ?: return@update cur
            if (undo.isQuestion) {
                cur.copy(dismissedQuestionId = null, undoCandidate = null)
            } else {
                cur.copy(
                    dismissedCardKeys = cur.dismissedCardKeys - undo.cardKey,
                    undoCandidate = null,
                )
            }
        }
    }

    fun restoreFloatingCard(cardKey: String) {
        _state.update { cur ->
            cur.copy(
                dismissedCardKeys = cur.dismissedCardKeys - cardKey,
                undoCandidate = cur.undoCandidate?.takeUnless { !it.isQuestion && it.cardKey == cardKey },
            )
        }
    }

    fun clearUndoCandidate() {
        _state.update { cur ->
            if (cur.undoCandidate == null) cur else cur.copy(undoCandidate = null)
        }
    }

    fun isCardDismissed(cardKey: String): Boolean = cardKey in _state.value.dismissedCardKeys

    fun updateWindowImeInset(imeBottomPx: Int) {
        val clamped = imeBottomPx.coerceAtLeast(0)
        _state.update { cur ->
            if (cur.imeBottomInsetPx == clamped) cur else cur.copy(imeBottomInsetPx = clamped)
        }
    }

    fun updateEnvironment(
        foregroundPackage: String?,
        imeRect: ZaraOverlayGeometry.RectPx?,
        obstacles: List<ZaraOverlayGeometry.Obstacle>,
    ) {
        _state.update { cur ->
            val pkgChanged = foregroundPackage != null && foregroundPackage != cur.foregroundPackage
            cur.copy(
                foregroundPackage = foregroundPackage ?: cur.foregroundPackage,
                manualPinnedPackage = if (pkgChanged) null else cur.manualPinnedPackage,
                imeRect = imeRect,
                contentObstacles = obstacles,
            )
        }
    }
}
