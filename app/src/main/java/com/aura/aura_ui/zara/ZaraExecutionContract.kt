package com.aura.aura_ui.zara

import java.util.Locale

/**
 * Standardized execution & verification lifecycle states shared across ZARA's unified router,
 * executor, diagnostics, and regression verification suite.
 *
 * Truthfulness invariant:
 * - Launching a Settings panel or Dialer UI NEVER emits [COMPLETED] or [VERIFIED].
 * - Opening a WhatsApp or SMS composer with pre-filled text emits [PREFILLED] (`userInteractionRequired = true`).
 * - Opening a target screen or YouTube video without confirmed active playback emits [OPENED].
 * - Toggling hardware/radio states only emits [VERIFIED] after post-action state verification confirms it.
 */
enum class ExecutionStatus {
    PLANNED,
    RUNNING,
    WAITING_FOR_PERMISSION,
    WAITING_FOR_USER,
    OPENED,
    PREFILLED,
    COMPLETED,
    VERIFIED,
    FAILED,
    PARTIALLY_COMPLETED,
}

/** Structured per-action execution and verification report emitted for every executed step. */
data class VerifiedStepResult(
    val actionId: String,
    val requestedOperation: String,
    val selectedTool: String,
    val status: ExecutionStatus,
    val actualResult: String,
    val verificationStatus: String,
    val errorDetails: String? = null,
    val userInteractionRequired: Boolean = false,
)

internal object ZaraExecutionContract {

    /**
     * Aggregate individual [VerifiedStepResult] statuses into a single truthful plan-level [ExecutionStatus].
     * Never masks partial failures, pending user interactions, or missing permissions as [COMPLETED].
     */
    fun aggregateStatus(steps: List<VerifiedStepResult>): ExecutionStatus {
        if (steps.isEmpty()) return ExecutionStatus.COMPLETED
        if (steps.size == 1) return steps[0].status

        val statuses = steps.map { it.status }
        val hasProgress = statuses.any {
            it == ExecutionStatus.VERIFIED ||
                it == ExecutionStatus.COMPLETED ||
                it == ExecutionStatus.PREFILLED ||
                it == ExecutionStatus.OPENED
        }
        val hasFailure = statuses.any { it == ExecutionStatus.FAILED }
        val hasPermWait = statuses.any { it == ExecutionStatus.WAITING_FOR_PERMISSION }
        val hasUserWait = statuses.any { it == ExecutionStatus.WAITING_FOR_USER }
        val hasDeferred = statuses.any { it == ExecutionStatus.PLANNED }

        return when {
            statuses.all { it == ExecutionStatus.FAILED } -> ExecutionStatus.FAILED
            statuses.all { it == ExecutionStatus.WAITING_FOR_PERMISSION } -> ExecutionStatus.WAITING_FOR_PERMISSION
            statuses.all { it == ExecutionStatus.VERIFIED } -> ExecutionStatus.VERIFIED
            statuses.all { it == ExecutionStatus.COMPLETED || it == ExecutionStatus.VERIFIED } -> ExecutionStatus.COMPLETED
            hasFailure || hasPermWait || hasDeferred || (hasUserWait && hasProgress) -> ExecutionStatus.PARTIALLY_COMPLETED
            hasUserWait -> ExecutionStatus.WAITING_FOR_USER
            statuses.any { it == ExecutionStatus.PREFILLED } -> ExecutionStatus.PREFILLED
            statuses.any { it == ExecutionStatus.OPENED } -> ExecutionStatus.OPENED
            else -> ExecutionStatus.PARTIALLY_COMPLETED
        }
    }

    fun responseStatusLabel(status: ExecutionStatus): String = status.name.lowercase(Locale.ROOT)
}
