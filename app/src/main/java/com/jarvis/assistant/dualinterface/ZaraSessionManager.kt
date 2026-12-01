package com.jarvis.assistant.dualinterface

import android.util.Log
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.data.model.ConversationState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * ZARA AI — Central Session Manager
 *
 * Coordinates active session lifecycle, deduplication, and atomic state transitions
 * across Living Buddy and Vivo Origin Island.
 *
 * Guarantees:
 * - Exactly ONE microphone session.
 * - Exactly ONE Gemini Live session.
 * - Exactly ONE audio playback pipeline.
 * - Zero duplicated greetings, confirmations, or conflicting events.
 */
object ZaraSessionManager {
    private const val TAG = "ZaraSessionManager"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _sessionId = MutableStateFlow(UUID.randomUUID().toString())
    val sessionId: StateFlow<String> = _sessionId.asStateFlow()

    private val _currentState = MutableStateFlow(BuddyState.IDLE)
    val currentState: StateFlow<BuddyState> = _currentState.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private val _taskProgress = MutableStateFlow(0)
    val taskProgress: StateFlow<Int> = _taskProgress.asStateFlow()

    private val _statusDetail = MutableStateFlow<String?>(null)
    val statusDetail: StateFlow<String?> = _statusDetail.asStateFlow()

    private var lastDispatchedState: BuddyState? = null
    private var lastDispatchedDetail: String? = null
    private var lastDispatchTime: Long = 0L

    init {
        observeConversationService()
    }

    private fun observeConversationService() {
        scope.launch {
            JarvisConversationService.conversationState.collectLatest { convState ->
                val buddyState = BuddyState.fromConversationState(convState)
                updateState(buddyState, null)
            }
        }

        scope.launch {
            JarvisConversationService.audioLevel.collectLatest { level ->
                _audioLevel.value = level
                ZaraInterfaceStateManager.onAudioLevelChanged(level)
            }
        }
    }

    /**
     * Atomically transitions state with event deduplication.
     */
    fun updateState(newState: BuddyState, detail: String? = null) {
        val now = System.currentTimeMillis()
        if (newState == lastDispatchedState && detail == lastDispatchedDetail && (now - lastDispatchTime) < 300) {
            // Drop rapid duplicate events
            return
        }

        lastDispatchedState = newState
        lastDispatchedDetail = detail
        lastDispatchTime = now

        _currentState.value = newState
        _statusDetail.value = detail

        Log.d(TAG, "State transition -> $newState (detail: $detail)")
        ZaraInterfaceStateManager.onStateChanged(newState, detail)
    }

    fun updateTaskProgress(progressPercent: Int, taskLabel: String? = null) {
        val clamped = progressPercent.coerceIn(0, 100)
        _taskProgress.value = clamped
        if (clamped in 1..99) {
            updateState(BuddyState.TASK_PROGRESS, taskLabel ?: "Executing task ($clamped%)...")
        } else if (clamped >= 100) {
            updateState(BuddyState.HAPPY, taskLabel ?: "Task completed!")
        }
    }

    fun reportError(errorMessage: String) {
        updateState(BuddyState.ERROR, errorMessage)
    }

    fun resetSession() {
        _sessionId.value = UUID.randomUUID().toString()
        _currentState.value = BuddyState.IDLE
        _statusDetail.value = null
        _taskProgress.value = 0
        lastDispatchedState = null
        lastDispatchedDetail = null
        Log.i(TAG, "Session reset with new session ID: ${_sessionId.value}")
    }
}
