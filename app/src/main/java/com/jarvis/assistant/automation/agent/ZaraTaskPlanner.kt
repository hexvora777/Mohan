package com.jarvis.assistant.automation.agent

import android.content.Context
import android.util.Log
import java.util.Locale
import java.util.UUID

/**
 * ZARA AI — Task Planner
 * Decomposes natural language goals into concrete, executable multi-tier steps.
 */
object ZaraTaskPlanner {

    private const val TAG = "ZaraTaskPlanner"

    enum class ActionType {
        SYSTEM_INTENT,
        MEDIA_CONTROL,
        DEEP_LINK,
        CONNECTED_SERVICE,
        UI_TAP,
        UI_TYPE,
        UI_SCROLL,
        GLOBAL_NAV
    }

    data class ActionStep(
        val stepId: String = UUID.randomUUID().toString(),
        val actionType: ActionType,
        val target: String,
        val parameters: Map<String, Any> = emptyMap(),
        val expectedOutcome: String,
        val description: String
    )

    data class ExecutionPlan(
        val planId: String = UUID.randomUUID().toString(),
        val goal: String,
        val steps: List<ActionStep>
    )

    fun planTask(context: Context, goal: String, currentPackage: String = ""): ExecutionPlan {
        val cleanGoal = goal.trim()
        val lower = cleanGoal.lowercase(Locale.ROOT)
        val steps = mutableListOf<ActionStep>()

        Log.i(TAG, "Planning task for goal: '$goal' (currentPkg='$currentPackage')")

        when {
            // Pattern 1: YouTube Search & Play
            lower.contains("youtube") && (lower.contains("play") || lower.contains("search") || lower.contains("பாடு") || lower.contains("போடு")) -> {
                val query = extractQuery(lower, listOf("play", "youtube", "search", "song", "video", "on", "in", "போடு", "பாடு"))
                steps.add(
                    ActionStep(
                        actionType = ActionType.DEEP_LINK,
                        target = "youtube",
                        parameters = mapOf("query" to query, "action" to "play"),
                        expectedOutcome = "YouTube opens and plays query",
                        description = "Play '$query' on YouTube"
                    )
                )
            }

            // Pattern 2: Spotify Play
            lower.contains("spotify") -> {
                val query = extractQuery(lower, listOf("play", "spotify", "song", "track", "on", "in", "போடு", "பாடு"))
                steps.add(
                    ActionStep(
                        actionType = ActionType.DEEP_LINK,
                        target = "spotify",
                        parameters = mapOf("query" to query),
                        expectedOutcome = "Spotify opens to query",
                        description = "Play '$query' on Spotify"
                    )
                )
            }

            // Pattern 3: WhatsApp Send Message
            lower.contains("whatsapp") && (lower.contains("message") || lower.contains("send") || lower.contains("அனுப்பு") || lower.contains("சொல்லு")) -> {
                val contact = extractWhatsAppContact(lower)
                val msg = extractWhatsAppMessage(lower)
                steps.add(
                    ActionStep(
                        actionType = ActionType.CONNECTED_SERVICE,
                        target = "whatsapp_send",
                        parameters = mapOf("recipient_name" to contact, "message" to msg),
                        expectedOutcome = "WhatsApp message dispatched to $contact",
                        description = "Send message to $contact on WhatsApp"
                    )
                )
            }

            // Pattern 4: Direct Phone Call
            lower.startsWith("call ") || lower.contains(" call ") || lower.contains("phone pannu") || lower.contains("call pannu") -> {
                val target = lower.replace(Regex("(?i)^(call|phone|ring)\\s+"), "")
                    .replace(Regex("(?i)\\s+(call|phone)\\s+(pannu|panu)$"), "")
                    .replace(Regex("(?i)-ku call pannu$"), "")
                    .replace(Regex("(?i)-ku phone pannu$"), "")
                    .trim()
                steps.add(
                    ActionStep(
                        actionType = ActionType.SYSTEM_INTENT,
                        target = "call",
                        parameters = mapOf("target" to target),
                        expectedOutcome = "Phone call placed to $target",
                        description = "Call $target"
                    )
                )
            }

            // Pattern 5: System Navigation (Back, Home, Recents, Notifications)
            lower == "go back" || lower == "back" || lower == "பின்னால் செல்" -> {
                steps.add(ActionStep(actionType = ActionType.GLOBAL_NAV, target = "back", expectedOutcome = "Navigated back", description = "Press Back button"))
            }
            lower == "go home" || lower == "home" || lower == "முகப்பு" -> {
                steps.add(ActionStep(actionType = ActionType.GLOBAL_NAV, target = "home", expectedOutcome = "Navigated home", description = "Press Home button"))
            }

            // Pattern 6: Generic UI Tap / Click
            lower.startsWith("click ") || lower.startsWith("tap ") || lower.startsWith("press ") || lower.contains(" தொடு") || lower.contains(" கிளிக் பண்ணு") -> {
                val targetText = cleanGoal.replace(Regex("(?i)^(click|tap|press)\\s+"), "")
                    .replace(Regex("(?i)\\s+(clik|click|tap)\\s+(pannu|panu)$"), "")
                    .replace(Regex("(?i)\\s+தொடு$"), "")
                    .trim()
                steps.add(
                    ActionStep(
                        actionType = ActionType.UI_TAP,
                        target = targetText,
                        expectedOutcome = "Element '$targetText' clicked on screen",
                        description = "Tap on '$targetText'"
                    )
                )
            }

            // Pattern 7: Generic UI Typing
            lower.startsWith("type ") || lower.startsWith("enter ") || lower.contains(" தட்டச்சு செய்") -> {
                val textToType = cleanGoal.replace(Regex("(?i)^(type|enter)\\s+"), "")
                    .replace(Regex("(?i)\\s+தட்டச்சு செய்$"), "")
                    .trim()
                steps.add(
                    ActionStep(
                        actionType = ActionType.UI_TYPE,
                        target = textToType,
                        expectedOutcome = "Text '$textToType' entered into focused input",
                        description = "Type '$textToType'"
                    )
                )
            }

            // Fallback: Open app or route via general action
            else -> {
                steps.add(
                    ActionStep(
                        actionType = ActionType.SYSTEM_INTENT,
                        target = "open_app",
                        parameters = mapOf("app_name" to goal),
                        expectedOutcome = "App '$goal' opened",
                        description = "Open '$goal'"
                    )
                )
            }
        }

        return ExecutionPlan(goal = goal, steps = steps)
    }

    private fun extractQuery(text: String, stopWords: List<String>): String {
        var result = text
        for (w in stopWords) {
            result = result.replace(Regex("(?i)\\b${Regex.escape(w)}\\b"), " ")
        }
        return result.replace(Regex("\\s+"), " ").trim().ifBlank { "trending" }
    }

    private fun extractWhatsAppContact(text: String): String {
        val toMatch = Regex("(?i)(?:to|for|-ku)\\s+([a-zA-Z0-9]+)").find(text)
        return toMatch?.groupValues?.get(1) ?: "Mom"
    }

    private fun extractWhatsAppMessage(text: String): String {
        val msgMatch = Regex("(?i)(?:that|message|msg)\\s+[\"']?([^\"']+)[\"']?").find(text)
        return msgMatch?.groupValues?.get(1) ?: "Hello"
    }
}
