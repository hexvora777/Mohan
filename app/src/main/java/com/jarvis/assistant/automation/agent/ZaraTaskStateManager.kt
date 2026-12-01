package com.jarvis.assistant.automation.agent

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * ZARA AI — Task State Manager
 * Finite state machine coordinating autonomous task lifecycle:
 * IDLE -> PLANNING -> EXECUTING -> VERIFYING -> COMPLETED / FAILED / CANCELLED
 */
object ZaraTaskStateManager {

    private const val TAG = "ZaraTaskStateManager"

    enum class State {
        IDLE,
        PLANNING,
        EXECUTING,
        VERIFYING,
        COMPLETED,
        FAILED,
        CANCELLED
    }

    data class TaskState(
        val taskId: String = "",
        val goal: String = "",
        val state: State = State.IDLE,
        val currentStepIndex: Int = 0,
        val totalSteps: Int = 0,
        val currentStepDescription: String = "",
        val maxStepsAllowed: Int = 10,
        val startTimeMs: Long = 0L,
        val lastUpdateTimeMs: Long = 0L,
        val failureReason: String? = null,
        val isEmergencyStopped: Boolean = false
    )

    private val _currentState = MutableStateFlow(TaskState())
    val currentState: StateFlow<TaskState> = _currentState.asStateFlow()

    @Synchronized
    fun startNewTask(goal: String, maxSteps: Int = 10): String {
        val taskId = UUID.randomUUID().toString()
        _currentState.value = TaskState(
            taskId = taskId,
            goal = goal,
            state = State.PLANNING,
            currentStepIndex = 0,
            totalSteps = 0,
            currentStepDescription = "Formulating action plan...",
            maxStepsAllowed = maxSteps,
            startTimeMs = System.currentTimeMillis(),
            lastUpdateTimeMs = System.currentTimeMillis()
        )
        Log.i(TAG, "Started task [$taskId] with goal: '$goal'")
        return taskId
    }

    @Synchronized
    fun transitionTo(
        newState: State,
        stepIndex: Int = _currentState.value.currentStepIndex,
        totalSteps: Int = _currentState.value.totalSteps,
        stepDescription: String = _currentState.value.currentStepDescription,
        failureReason: String? = null
    ) {
        val current = _currentState.value
        if (current.isEmergencyStopped && newState != State.IDLE) {
            Log.w(TAG, "Transition to $newState rejected: Task is under emergency stop.")
            return
        }

        _currentState.value = current.copy(
            state = newState,
            currentStepIndex = stepIndex,
            totalSteps = totalSteps,
            currentStepDescription = stepDescription,
            failureReason = failureReason,
            lastUpdateTimeMs = System.currentTimeMillis()
        )
        Log.i(TAG, "Task [${current.taskId}] transitioned to: $newState (step $stepIndex/$totalSteps: $stepDescription)")
    }

    @Synchronized
    fun emergencyStop(reason: String = "User requested emergency stop") {
        val current = _currentState.value
        Log.w(TAG, "EMERGENCY STOP ACTIVATED on task [${current.taskId}]: $reason")
        _currentState.value = current.copy(
            state = State.CANCELLED,
            isEmergencyStopped = true,
            failureReason = reason,
            lastUpdateTimeMs = System.currentTimeMillis()
        )
    }

    @Synchronized
    fun resetToIdle() {
        _currentState.value = TaskState(state = State.IDLE)
        Log.i(TAG, "Task state reset to IDLE")
    }

    fun isRunning(): Boolean {
        val s = _currentState.value.state
        return s == State.PLANNING || s == State.EXECUTING || s == State.VERIFYING
    }
}
