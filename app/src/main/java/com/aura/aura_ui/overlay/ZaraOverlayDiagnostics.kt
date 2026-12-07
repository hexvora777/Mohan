package com.aura.aura_ui.overlay

import android.util.Log
import com.aura.aura_ui.utils.AgentLogger

/**
 * Structured, privacy-safe diagnostics for ZARA AI's overlay, Voice Waveform Pill,
 * Floating Cards, and Gemini response UI pipeline.
 *
 * Strictly avoids logging API keys, OTPs, passwords, or private message text.
 */
object ZaraOverlayDiagnostics {

    private const val TAG = "ZaraOverlayDiag"

    fun serviceLifecycle(event: String, details: Map<String, Any> = emptyMap()) {
        AgentLogger.UI.i("service $event", details)
    }

    fun pillInit(widthMode: String, heightMode: String, gravity: Int, x: Int, y: Int, windowContextBound: Boolean) {
        AgentLogger.UI.i(
            "pill INIT",
            mapOf(
                "width" to widthMode,
                "height" to heightMode,
                "gravity" to gravity,
                "x" to x,
                "y" to y,
                "window_ctx" to windowContextBound,
            ),
        )
    }

    fun pillAttach(success: Boolean, x: Int, y: Int, error: String? = null) {
        val fields = mutableMapOf<String, Any>(
            "success" to success,
            "x" to x,
            "y" to y,
        )
        if (!error.isNullOrBlank()) fields["error"] = error
        if (success) AgentLogger.UI.i("pill ATTACHED", fields) else AgentLogger.UI.e("pill ATTACH_FAILED", null, fields)
    }

    fun pillLayout(widthPx: Int, heightPx: Int, attached: Boolean, visibility: Int, alpha: Float) {
        val valid = widthPx > 0 && heightPx > 0 && attached
        val fields = mapOf(
            "w" to widthPx,
            "h" to heightPx,
            "attached" to attached,
            "vis" to visibility,
            "alpha" to alpha,
        )
        if (valid) {
            AgentLogger.UI.i("pill LAYOUT", fields)
        } else {
            AgentLogger.UI.w("pill LAYOUT_DEGRADED", fields)
        }
    }

    fun pillVisibility(state: String, visible: Boolean, minimized: Boolean, hiddenByUser: Boolean, reason: String) {
        AgentLogger.UI.i(
            "pill VISIBILITY",
            mapOf(
                "state" to state,
                "visible" to visible,
                "minimized" to minimized,
                "hidden_by_user" to hiddenByUser,
                "reason" to reason,
            ),
        )
    }

    fun pillDrag(phase: String, x: Int, y: Int, normX: Float? = null, normY: Float? = null) {
        val fields = mutableMapOf<String, Any>("phase" to phase, "x" to x, "y" to y)
        if (normX != null) fields["nx"] = normX
        if (normY != null) fields["ny"] = normY
        AgentLogger.UI.i("pill DRAG", fields)
    }

    fun cardCreate(kind: String, cardKey: String, hostType: String, atTop: Boolean) {
        AgentLogger.UI.i(
            "card CREATE",
            mapOf(
                "kind" to kind,
                "key" to cardKey,
                "host" to hostType,
                "at_top" to atTop,
            ),
        )
    }

    fun cardAttach(kind: String, cardKey: String, success: Boolean, hostType: String, error: String? = null) {
        val fields = mutableMapOf<String, Any>(
            "kind" to kind,
            "key" to cardKey,
            "success" to success,
            "host" to hostType,
        )
        if (!error.isNullOrBlank()) fields["error"] = error
        if (success) AgentLogger.UI.i("card ATTACHED", fields) else AgentLogger.UI.e("card ATTACH_FAILED", null, fields)
    }

    fun cardDrawn(kind: String, cardKey: String, widthPx: Int, heightPx: Int) {
        AgentLogger.UI.i(
            "card DRAWN",
            mapOf("kind" to kind, "key" to cardKey, "w" to widthPx, "h" to heightPx),
        )
    }

    fun cardVisibility(kind: String, cardKey: String?, visible: Boolean, reason: String) {
        AgentLogger.UI.i(
            "card VISIBILITY",
            mapOf(
                "kind" to kind,
                "key" to (cardKey ?: "none"),
                "visible" to visible,
                "reason" to reason,
            ),
        )
    }

    fun cardDismiss(kind: String, cardKey: String, directionOrReason: String) {
        AgentLogger.UI.i(
            "card DISMISS",
            mapOf("kind" to kind, "key" to cardKey, "reason" to directionOrReason),
        )
    }

    fun geminiResponseReceived(source: String, model: String, length: Int, isError: Boolean) {
        AgentLogger.UI.i(
            "pipeline GEMINI_RESPONSE_RECEIVED",
            mapOf("source" to source, "model" to model, "chars" to length, "is_error" to isError),
        )
    }

    fun responseStateUpdated(totalMessages: Int, lastIsUser: Boolean?, lastLength: Int, isStreaming: Boolean) {
        AgentLogger.UI.i(
            "pipeline RESPONSE_STATE_UPDATED",
            mapOf(
                "messages" to totalMessages,
                "last_is_user" to (lastIsUser?.toString() ?: "none"),
                "chars" to lastLength,
                "streaming" to isStreaming,
            ),
        )
    }

    fun uiObserverReceived(surface: String, payloadKind: String, key: String, overlayVisible: Boolean, minimized: Boolean) {
        AgentLogger.UI.i(
            "pipeline UI_OBSERVER_RECEIVED",
            mapOf(
                "surface" to surface,
                "payload" to payloadKind,
                "key" to key,
                "overlay_visible" to overlayVisible,
                "minimized" to minimized,
            ),
        )
    }

    fun responseRendered(surface: String, key: String, chars: Int, drawn: Boolean) {
        AgentLogger.UI.i(
            "pipeline RESPONSE_RENDERED",
            mapOf("surface" to surface, "key" to key, "chars" to chars, "drawn" to drawn),
        )
    }

    fun overlayError(stage: String, detail: String, throwable: Throwable? = null) {
        AgentLogger.UI.e("overlay ERROR [$stage]: $detail", throwable, mapOf("stage" to stage))
        if (throwable != null) {
            Log.e(TAG, "[$stage] $detail", throwable)
        } else {
            Log.w(TAG, "[$stage] $detail")
        }
    }
}
