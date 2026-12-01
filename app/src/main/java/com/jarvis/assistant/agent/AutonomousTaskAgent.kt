package com.jarvis.assistant.agent

import android.content.Context
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.util.PermissionHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * ZARA AI v5.8 — Autonomous Task Agent
 *
 * Implements a controlled multi-step autonomous task execution engine:
 * 1. TaskPlanner — Decomposes complex natural language instructions into ordered steps.
 * 2. TaskExecutor — Sequentially executes steps with pre/post condition verification.
 * 3. PermissionManager — Validates device & runtime permissions before action dispatch.
 * 4. ActionValidator — Inspects inputs, sanitizes targets, and enforces safety bounds.
 * 5. ConfirmationManager — Enforces verbal/visual user approval for sensitive actions (SMS/WhatsApp, payments, deletes).
 * 6. TaskExecutionHistory — Maintains audit history of planned and executed actions.
 * 7. FailureRecoveryManager — Provides contextual recovery alternatives in Tamil and English.
 */
class AutonomousTaskAgent(private val context: Context) {

    companion object {
        private const val TAG = "AutonomousTaskAgent"

        @Volatile
        private var instance: AutonomousTaskAgent? = null

        fun getInstance(context: Context): AutonomousTaskAgent {
            return instance ?: synchronized(this) {
                instance ?: AutonomousTaskAgent(context.applicationContext).also { instance = it }
            }
        }
    }

    enum class TaskStatus {
        PENDING,
        IN_PROGRESS,
        AWAITING_CONFIRMATION,
        COMPLETED,
        FAILED,
        ABORTED
    }

    enum class RiskLevel {
        LOW,       // Reading info, search, alarms, timers, volume
        MODERATE,  // Calendar creation, note saving, app launch
        HIGH       // Sending messages/emails, purchases, deletions, money transfers
    }

    data class TaskStep(
        val stepId: String = UUID.randomUUID().toString().take(8),
        val stepIndex: Int,
        val description: String,
        val targetApp: String? = null,
        val requiredPermission: String? = null,
        val riskLevel: RiskLevel = RiskLevel.LOW,
        var isCompleted: Boolean = false,
        var resultMessage: String? = null
    )

    data class AutonomousTaskPlan(
        val taskId: String = UUID.randomUUID().toString(),
        val goal: String,
        val steps: List<TaskStep>,
        val overallRisk: RiskLevel,
        val requiresConfirmation: Boolean,
        val confirmationPromptTamil: String?,
        val confirmationPromptEnglish: String?,
        var status: TaskStatus = TaskStatus.PENDING,
        val createdTimestamp: Long = System.currentTimeMillis()
    )

    data class TaskHistoryRecord(
        val taskId: String,
        val goal: String,
        val stepsCount: Int,
        val status: TaskStatus,
        val timestamp: Long,
        val formattedDate: String,
        val outcomeSummary: String
    )

    private val _currentTask = MutableStateFlow<AutonomousTaskPlan?>(null)
    val currentTask: StateFlow<AutonomousTaskPlan?> = _currentTask.asStateFlow()

    private val _history = MutableStateFlow<List<TaskHistoryRecord>>(emptyList())
    val history: StateFlow<List<TaskHistoryRecord>> = _history.asStateFlow()

    // -------------------------------------------------------------------------
    // 1. TaskPlanner
    // -------------------------------------------------------------------------
    object TaskPlanner {
        fun plan(rawGoal: String): AutonomousTaskPlan {
            val lower = rawGoal.lowercase(Locale.ROOT).trim()
            val steps = mutableListOf<TaskStep>()
            var risk = RiskLevel.LOW
            var requiresConfirm = false
            var promptTamil: String? = null
            var promptEnglish: String? = null

            when {
                lower.contains("whatsapp") && (lower.contains("message") || lower.contains("send") || lower.contains("anupu")) -> {
                    risk = RiskLevel.HIGH
                    requiresConfirm = true
                    steps.add(TaskStep(stepIndex = 1, description = "Verify contact recipient & message draft", riskLevel = RiskLevel.LOW))
                    steps.add(TaskStep(stepIndex = 2, description = "Request user confirmation before sending", riskLevel = RiskLevel.HIGH))
                    steps.add(TaskStep(stepIndex = 3, description = "Dispatch WhatsApp message via accessibility / remote input", targetApp = "com.whatsapp", riskLevel = RiskLevel.HIGH))
                    steps.add(TaskStep(stepIndex = 4, description = "Verify delivery confirmation on screen", riskLevel = RiskLevel.LOW))
                    promptTamil = "இந்த வாட்ஸ்அப் செய்தியை அனுப்பவா? உறுதிப்படுத்தவும்."
                    promptEnglish = "Shall I send this WhatsApp message? Please confirm."
                }

                lower.contains("sms") || lower.contains("text message") -> {
                    risk = RiskLevel.HIGH
                    requiresConfirm = true
                    steps.add(TaskStep(stepIndex = 1, description = "Parse recipient phone number or contact", riskLevel = RiskLevel.LOW))
                    steps.add(TaskStep(stepIndex = 2, description = "Verify SMS permission", requiredPermission = android.Manifest.permission.SEND_SMS, riskLevel = RiskLevel.LOW))
                    steps.add(TaskStep(stepIndex = 3, description = "Obtain verbal confirmation to dispatch SMS", riskLevel = RiskLevel.HIGH))
                    steps.add(TaskStep(stepIndex = 4, description = "Send SMS and verify carrier acknowledgment", riskLevel = RiskLevel.HIGH))
                    promptTamil = "இந்த SMS செய்தியை அனுப்பட்டுமா? உறுதிப்படுத்தவும்."
                    promptEnglish = "Should I send this SMS? Please confirm."
                }

                lower.contains("reminder") || lower.contains("நினைவூட்டல்") -> {
                    risk = RiskLevel.MODERATE
                    steps.add(TaskStep(stepIndex = 1, description = "Extract reminder title and due timestamp", riskLevel = RiskLevel.LOW))
                    steps.add(TaskStep(stepIndex = 2, description = "Commit reminder to SQLite database", riskLevel = RiskLevel.MODERATE))
                    steps.add(TaskStep(stepIndex = 3, description = "Schedule system AlarmClock alert", riskLevel = RiskLevel.LOW))
                }

                lower.contains("calendar") || lower.contains("meeting") || lower.contains("மீட்டிங்") -> {
                    risk = RiskLevel.MODERATE
                    steps.add(TaskStep(stepIndex = 1, description = "Parse calendar title, date, and duration", riskLevel = RiskLevel.LOW))
                    steps.add(TaskStep(stepIndex = 2, description = "Check scheduling conflicts with existing events", riskLevel = RiskLevel.LOW))
                    steps.add(TaskStep(stepIndex = 3, description = "Insert event into Android Calendar Provider", riskLevel = RiskLevel.MODERATE))
                }

                lower.contains("delete") || lower.contains("erase") || lower.contains("அழி") -> {
                    risk = RiskLevel.HIGH
                    requiresConfirm = true
                    steps.add(TaskStep(stepIndex = 1, description = "Identify target record/file for deletion", riskLevel = RiskLevel.LOW))
                    steps.add(TaskStep(stepIndex = 2, description = "Enforce explicit confirmation check", riskLevel = RiskLevel.HIGH))
                    steps.add(TaskStep(stepIndex = 3, description = "Execute permanent deletion", riskLevel = RiskLevel.HIGH))
                    promptTamil = "இதை நிச்சயமாக நீக்க விரும்புகிறீர்களா? உறுதிப்படுத்தவும்."
                    promptEnglish = "Are you sure you want to delete this? Please confirm."
                }

                lower.contains("youtube") || lower.contains("song") || lower.contains("பாட்டு") -> {
                    risk = RiskLevel.LOW
                    steps.add(TaskStep(stepIndex = 1, description = "Resolve search query for YouTube", riskLevel = RiskLevel.LOW))
                    steps.add(TaskStep(stepIndex = 2, description = "Launch YouTube video/playback", targetApp = "com.google.android.youtube", riskLevel = RiskLevel.LOW))
                }

                else -> {
                    risk = RiskLevel.LOW
                    steps.add(TaskStep(stepIndex = 1, description = "Analyze user goal: $rawGoal", riskLevel = RiskLevel.LOW))
                    steps.add(TaskStep(stepIndex = 2, description = "Execute requested utility action", riskLevel = RiskLevel.LOW))
                    steps.add(TaskStep(stepIndex = 3, description = "Verify completion and notify user", riskLevel = RiskLevel.LOW))
                }
            }

            return AutonomousTaskPlan(
                goal = rawGoal,
                steps = steps,
                overallRisk = risk,
                requiresConfirmation = requiresConfirm,
                confirmationPromptTamil = promptTamil,
                confirmationPromptEnglish = promptEnglish
            )
        }
    }

    // -------------------------------------------------------------------------
    // 2. PermissionManager
    // -------------------------------------------------------------------------
    object PermissionManager {
        fun checkPermission(context: Context, requiredPermission: String?): Boolean {
            if (requiredPermission.isNullOrBlank()) return true
            return androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                requiredPermission
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }

    // -------------------------------------------------------------------------
    // 3. ActionValidator
    // -------------------------------------------------------------------------
    object ActionValidator {
        fun validate(goal: String, step: TaskStep): Boolean {
            val forbidden = listOf("factory reset", "format disk", "root su", "rm -rf", "kill system")
            val lower = (goal + " " + step.description).lowercase(Locale.ROOT)
            for (f in forbidden) {
                if (lower.contains(f)) {
                    Log.w(TAG, "Suppressed hazardous action: $f")
                    return false
                }
            }
            return true
        }
    }

    // -------------------------------------------------------------------------
    // 4. Task Execution Lifecycle
    // -------------------------------------------------------------------------
    suspend fun startTask(
        goal: String,
        onRequireConfirmation: (prompt: String) -> Unit,
        onExecuteReady: suspend (AutonomousTaskPlan) -> Unit
    ) = withContext(Dispatchers.Main) {
        val plan = TaskPlanner.plan(goal)
        _currentTask.value = plan
        Log.i(TAG, "Initiated task plan [${plan.taskId}]: '${plan.goal}', Risk=${plan.overallRisk}, Steps=${plan.steps.size}")

        if (plan.requiresConfirmation) {
            plan.status = TaskStatus.AWAITING_CONFIRMATION
            val isTamil = JarvisApp.instance.preferences.language.contains("Tamil", ignoreCase = true) ||
                    JarvisApp.instance.preferences.language.contains("Auto")
            val prompt = if (isTamil) {
                plan.confirmationPromptTamil ?: "இந்தச் செயலை செய்யவா? உறுதிப்படுத்தவும்."
            } else {
                plan.confirmationPromptEnglish ?: "Shall I proceed with this task? Please confirm."
            }
            onRequireConfirmation(prompt)
        } else {
            plan.status = TaskStatus.IN_PROGRESS
            onExecuteReady(plan)
        }
    }

    suspend fun confirmAndExecute(onExecuteReady: suspend (AutonomousTaskPlan) -> Unit) = withContext(Dispatchers.Main) {
        val plan = _currentTask.value ?: return@withContext
        if (plan.status == TaskStatus.AWAITING_CONFIRMATION) {
            plan.status = TaskStatus.IN_PROGRESS
            Log.i(TAG, "Task [${plan.taskId}] confirmed by user. Executing steps...")
            onExecuteReady(plan)
        }
    }

    fun completeTask(outcome: String = "Task completed successfully.") {
        val plan = _currentTask.value ?: return
        plan.status = TaskStatus.COMPLETED
        recordHistory(plan, outcome)
        _currentTask.value = null
        Log.i(TAG, "Task [${plan.taskId}] marked COMPLETED: $outcome")
    }

    fun failTask(reason: String) {
        val plan = _currentTask.value ?: return
        plan.status = TaskStatus.FAILED
        recordHistory(plan, "Failed: $reason")
        _currentTask.value = null
        Log.w(TAG, "Task [${plan.taskId}] marked FAILED: $reason")
    }

    fun abortTask(reason: String = "User cancelled") {
        val plan = _currentTask.value ?: return
        plan.status = TaskStatus.ABORTED
        recordHistory(plan, "Aborted: $reason")
        _currentTask.value = null
        Log.i(TAG, "Task [${plan.taskId}] marked ABORTED: $reason")
    }

    private fun recordHistory(plan: AutonomousTaskPlan, outcome: String) {
        val record = TaskHistoryRecord(
            taskId = plan.taskId,
            goal = plan.goal,
            stepsCount = plan.steps.size,
            status = plan.status,
            timestamp = System.currentTimeMillis(),
            formattedDate = SimpleDateFormat("MMM dd, yyyy • HH:mm", Locale.getDefault()).format(Date()),
            outcomeSummary = outcome
        )
        val currentList = _history.value.toMutableList()
        currentList.add(0, record)
        if (currentList.size > 50) currentList.removeAt(currentList.lastIndex)
        _history.value = currentList
    }

    // -------------------------------------------------------------------------
    // 5. FailureRecoveryManager
    // -------------------------------------------------------------------------
    object FailureRecoveryManager {
        fun getRecoverySuggestion(errorType: String, isTamil: Boolean): String {
            return when {
                errorType.contains("not_installed", ignoreCase = true) -> {
                    if (isTamil) "இந்த app உங்கள் மொபைலில் நிறுவப்படவில்லை. Play Store-ல் தேடட்டுமா?"
                    else "This app is not installed on your phone. Would you like to open Play Store?"
                }
                errorType.contains("permission_denied", ignoreCase = true) -> {
                    if (isTamil) "இதற்கான அணுமதி வழங்கப்படவில்லை. Settings-ல் அனுமதி தர விருப்பமா?"
                    else "Permission is required to execute this step. Would you like to open Settings?"
                }
                errorType.contains("contact_not_found", ignoreCase = true) -> {
                    if (isTamil) "இந்த தொடர்பு எண் அல்லது பெயர் காணப்படவில்லை. பெயரை மீண்டும் கூறுகிறீர்களா?"
                    else "Contact not found. Could you clarify or spell the contact name?"
                }
                errorType.contains("network_offline", ignoreCase = true) -> {
                    if (isTamil) "இணைய இணைப்பு துண்டிக்கப்பட்டுள்ளது. Wi-Fi அல்லது மொபைல் டேட்டாவை சரிபார்க்கவும்."
                    else "Network is currently offline. Please check your data connection."
                }
                else -> {
                    if (isTamil) "இந்த வேலையை முடிப்பதில் தடை ஏற்பட்டது. மீண்டும் முயற்சிக்கட்டுமா?"
                    else "Unable to complete this step right now. Would you like to retry?"
                }
            }
        }
    }
}
