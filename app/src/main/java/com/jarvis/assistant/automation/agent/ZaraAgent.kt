package com.jarvis.assistant.automation.agent

import android.content.Context
import android.util.Log
import com.jarvis.assistant.accessibility.ZaraAccessibilityService
import com.jarvis.assistant.action.ZaraActionExecutor
import com.jarvis.assistant.keyboard.ZaraKeyboardService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * ZARA AI — Autonomous Task Agent
 * Implements the core agentic loop:
 * UNDERSTAND -> PLAN -> EXECUTE -> VERIFY -> RESPOND
 */
object ZaraAgent {

    private const val TAG = "ZaraAgent"

    data class AgentResult(
        val success: Boolean,
        val messageEnglish: String,
        val messageTamil: String,
        val completedSteps: Int,
        val totalSteps: Int,
        val isVerified: Boolean
    )

    suspend fun executeGoal(context: Context, goal: String): AgentResult = withContext(Dispatchers.IO) {
        val taskId = ZaraTaskStateManager.startNewTask(goal)
        Log.i(TAG, "Agent executing goal: '$goal' (taskId=$taskId)")

        val currentPackage = ZaraAccessibilityService.currentPackage.value
        val plan = ZaraTaskPlanner.planTask(context, goal, currentPackage)

        if (plan.steps.isEmpty()) {
            ZaraTaskStateManager.transitionTo(
                newState = ZaraTaskStateManager.State.FAILED,
                failureReason = "No feasible action plan could be generated."
            )
            return@withContext AgentResult(
                success = false,
                messageEnglish = "I couldn't determine how to perform that task.",
                messageTamil = "அந்த பணியை எவ்வாறு செய்வது என்று என்னால் திட்டமிட முடியவில்லை.",
                completedSteps = 0,
                totalSteps = 0,
                isVerified = false
            )
        }

        var completedSteps = 0
        var allVerified = true

        for ((index, step) in plan.steps.withIndex()) {
            val stepNumber = index + 1
            val totalSteps = plan.steps.size

            if (ZaraTaskStateManager.currentState.value.isEmergencyStopped) {
                Log.w(TAG, "Agent halted at step $stepNumber due to emergency stop")
                return@withContext AgentResult(
                    success = false,
                    messageEnglish = "Task cancelled by emergency stop.",
                    messageTamil = "அவசர நிறுத்தம் காரணமாக பணி ரத்து செய்யப்பட்டது.",
                    completedSteps = completedSteps,
                    totalSteps = totalSteps,
                    isVerified = false
                )
            }

            ZaraTaskStateManager.transitionTo(
                newState = ZaraTaskStateManager.State.EXECUTING,
                stepIndex = stepNumber,
                totalSteps = totalSteps,
                stepDescription = step.description
            )

            val prevPkg = ZaraAccessibilityService.currentPackage.value
            val stepSuccess = executeStep(context, step)

            if (!stepSuccess) {
                Log.w(TAG, "Step $stepNumber failed: ${step.description}. Attempting recovery...")
                // Retry step once with a small delay
                Thread.sleep(600L)
                val retrySuccess = executeStep(context, step)
                if (!retrySuccess) {
                    ZaraTaskStateManager.transitionTo(
                        newState = ZaraTaskStateManager.State.FAILED,
                        stepIndex = stepNumber,
                        totalSteps = totalSteps,
                        failureReason = "Failed to execute step: ${step.description}"
                    )
                    return@withContext AgentResult(
                        success = false,
                        messageEnglish = "Failed while trying to ${step.description}.",
                        messageTamil = "${step.description} செய்யும்போது பிழை ஏற்பட்டது.",
                        completedSteps = completedSteps,
                        totalSteps = totalSteps,
                        isVerified = false
                    )
                }
            }

            // Verification phase
            ZaraTaskStateManager.transitionTo(
                newState = ZaraTaskStateManager.State.VERIFYING,
                stepIndex = stepNumber,
                totalSteps = totalSteps,
                stepDescription = "Verifying: ${step.expectedOutcome}"
            )

            val verification = ZaraActionVerifier.verifyStep(step, prevPkg)
            if (!verification.isVerified) {
                Log.w(TAG, "Step $stepNumber verification warning: ${verification.message}")
                allVerified = false
            }

            completedSteps++
        }

        ZaraTaskStateManager.transitionTo(
            newState = ZaraTaskStateManager.State.COMPLETED,
            stepIndex = completedSteps,
            totalSteps = plan.steps.size,
            stepDescription = "Task completed successfully."
        )

        AgentResult(
            success = true,
            messageEnglish = "Completed task: $goal.",
            messageTamil = "பணி வெற்றிகரமாக முடிக்கப்பட்டது: $goal.",
            completedSteps = completedSteps,
            totalSteps = plan.steps.size,
            isVerified = allVerified
        )
    }

    private suspend fun executeStep(context: Context, step: ZaraTaskPlanner.ActionStep): Boolean {
        return try {
            when (step.actionType) {
                ZaraTaskPlanner.ActionType.SYSTEM_INTENT -> {
                    when (step.target) {
                        "call" -> {
                            val target = step.parameters["target"] as? String ?: return false
                            val res = ZaraActionExecutor.executeCall(context, target)
                            res.status == com.jarvis.assistant.action.ZaraCapabilityRegistry.ExecutionStatus.SUCCESS ||
                            res.status == com.jarvis.assistant.action.ZaraCapabilityRegistry.ExecutionStatus.PARTIAL_SUCCESS
                        }
                        "open_app" -> {
                            val appName = step.parameters["app_name"] as? String ?: return false
                            val intent = context.packageManager.getLaunchIntentForPackage(appName)
                                ?: com.jarvis.assistant.util.AppLauncher.getLaunchIntentForAppName(context, appName)
                            if (intent != null) {
                                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                context.startActivity(intent)
                                true
                            } else false
                        }
                        else -> false
                    }
                }

                ZaraTaskPlanner.ActionType.DEEP_LINK -> {
                    val query = step.parameters["query"] as? String ?: ""
                    when (step.target.lowercase()) {
                        "youtube" -> {
                            com.jarvis.assistant.automation.youtube.YouTubeController.searchAndPlay(context, query)
                            true
                        }
                        "spotify" -> {
                            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                                data = android.net.Uri.parse("spotify:search:${android.net.Uri.encode(query)}")
                                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                            true
                        }
                        else -> false
                    }
                }

                ZaraTaskPlanner.ActionType.CONNECTED_SERVICE -> {
                    if (step.target == "whatsapp_send") {
                        val recipient = step.parameters["recipient_name"] as? String ?: ""
                        val message = step.parameters["message"] as? String ?: ""
                        val res = com.jarvis.assistant.util.WhatsAppMessenger.sendMessage(
                            context = context,
                            recipientName = recipient,
                            message = message,
                            confirmed = true
                        )
                        res is com.jarvis.assistant.util.WhatsAppMessenger.SendResult.Success
                    } else false
                }

                ZaraTaskPlanner.ActionType.UI_TAP -> {
                    ZaraAccessibilityService.clickElement(step.target)
                }

                ZaraTaskPlanner.ActionType.UI_TYPE -> {
                    // Try IME keyboard direct injection first, then accessibility fallback
                    if (ZaraKeyboardService.isAvailable()) {
                        ZaraKeyboardService.typeText(step.target)
                    } else {
                        ZaraAccessibilityService.typeTextIntoFocused(step.target)
                    }
                }

                ZaraTaskPlanner.ActionType.UI_SCROLL -> {
                    val dir = step.parameters["direction"] as? ZaraAccessibilityService.ScrollDirection
                        ?: ZaraAccessibilityService.ScrollDirection.DOWN
                    ZaraAccessibilityService.scroll(dir)
                }

                ZaraTaskPlanner.ActionType.GLOBAL_NAV -> {
                    when (step.target) {
                        "back" -> ZaraAccessibilityService.pressBack()
                        "home" -> ZaraAccessibilityService.pressHome()
                        "recents" -> ZaraAccessibilityService.pressRecentApps()
                        else -> false
                    }
                }

                else -> false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error executing step '${step.description}': ${e.message}")
            false
        }
    }
}
