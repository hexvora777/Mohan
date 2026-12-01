package com.jarvis.assistant.action

import android.content.Context
import android.util.Log

/**
 * ZARA AI — Action Planner
 *
 * Decomposes user goals (single-step or chained multi-step commands) into
 * validated, ordered action plans.
 */
object ZaraActionPlanner {

    private const val TAG = "ZaraActionPlanner"

    data class ActionStep(
        val stepNumber: Int,
        val capability: ZaraCapabilityRegistry.CapabilityId,
        val descriptionTamil: String,
        val descriptionEnglish: String,
        val target: String = "",
        val payload: Map<String, Any?> = emptyMap(),
        val requiresConfirmation: Boolean = false,
        val requiredPermissions: List<String> = emptyList()
    )

    data class ActionPlan(
        val goal: String,
        val steps: List<ActionStep>,
        val requiresConfirmation: Boolean = false
    )

    fun planFromParsedCommand(context: Context, parsed: ZaraCommandUnderstandingEngine.ParsedCommand): ActionPlan {
        val cap = ZaraCapabilityRegistry.get(parsed.capability)
        val permissions = cap?.requiredPermissions ?: emptyList()
        val confirmation = cap?.requiresConfirmation ?: false

        val step = when (parsed.capability) {
            ZaraCapabilityRegistry.CapabilityId.PHONE_CALL -> {
                val target = parsed.phoneNumber ?: parsed.contactName ?: "Unknown"
                ActionStep(
                    stepNumber = 1,
                    capability = parsed.capability,
                    descriptionTamil = "$target எண்ணிற்கு/தொடர்பிற்கு அழைத்தல்",
                    descriptionEnglish = "Call phone number or contact $target",
                    target = target,
                    payload = mapOf(
                        "phone_number" to parsed.phoneNumber,
                        "contact_name" to parsed.contactName
                    ),
                    requiredPermissions = permissions
                )
            }
            ZaraCapabilityRegistry.CapabilityId.SAVE_CONTACT -> {
                val name = parsed.contactName ?: "Contact"
                val phone = parsed.phoneNumber ?: ""
                ActionStep(
                    stepNumber = 1,
                    capability = parsed.capability,
                    descriptionTamil = "$name என்ற பெயரில் $phone எண்ணைச் சேமித்தல்",
                    descriptionEnglish = "Save contact $name with number $phone",
                    target = name,
                    payload = mapOf("name" to name, "phone" to phone),
                    requiredPermissions = permissions
                )
            }
            ZaraCapabilityRegistry.CapabilityId.SET_ALARM -> {
                ActionStep(
                    stepNumber = 1,
                    capability = parsed.capability,
                    descriptionTamil = if (parsed.isRelativeTime) "${parsed.minutesFromNow} நிமிடங்களுக்குப் பிறகு அலாரம் அமைத்தல்" else "${parsed.hour}:${parsed.minute} மணிக்கு அலாரம் அமைத்தல்",
                    descriptionEnglish = if (parsed.isRelativeTime) "Set alarm in ${parsed.minutesFromNow} minutes" else "Set alarm for ${parsed.hour}:${parsed.minute}",
                    payload = mapOf(
                        "hour" to parsed.hour,
                        "minute" to parsed.minute,
                        "minutes_from_now" to parsed.minutesFromNow,
                        "is_relative" to parsed.isRelativeTime
                    ),
                    requiredPermissions = permissions
                )
            }
            ZaraCapabilityRegistry.CapabilityId.SET_REMINDER -> {
                ActionStep(
                    stepNumber = 1,
                    capability = parsed.capability,
                    descriptionTamil = "'${parsed.messageContent}' நினைவூட்டல் அமைத்தல்",
                    descriptionEnglish = "Set reminder for '${parsed.messageContent}'",
                    payload = mapOf(
                        "title" to (parsed.messageContent ?: "Reminder"),
                        "hour" to parsed.hour,
                        "minute" to parsed.minute
                    ),
                    requiredPermissions = permissions
                )
            }
            ZaraCapabilityRegistry.CapabilityId.WIFI_SETTINGS,
            ZaraCapabilityRegistry.CapabilityId.BLUETOOTH_SETTINGS,
            ZaraCapabilityRegistry.CapabilityId.BATTERY_STATUS,
            ZaraCapabilityRegistry.CapabilityId.FLASHLIGHT,
            ZaraCapabilityRegistry.CapabilityId.STORAGE_INFO -> {
                ActionStep(
                    stepNumber = 1,
                    capability = parsed.capability,
                    descriptionTamil = "சாதனக் கட்டுப்பாட்டை இயக்குதல் (${cap?.displayName})",
                    descriptionEnglish = "Execute device control (${cap?.displayName})",
                    payload = mapOf("toggle_on" to parsed.isToggleOn),
                    requiredPermissions = permissions
                )
            }
            ZaraCapabilityRegistry.CapabilityId.OPEN_APP -> {
                ActionStep(
                    stepNumber = 1,
                    capability = parsed.capability,
                    descriptionTamil = "${parsed.appName} செயலியைத் திறத்தல்",
                    descriptionEnglish = "Open application ${parsed.appName}",
                    target = parsed.appName ?: "",
                    payload = mapOf("app_name" to parsed.appName)
                )
            }
            else -> {
                ActionStep(
                    stepNumber = 1,
                    capability = parsed.capability,
                    descriptionTamil = cap?.displayName ?: "செயல்முறை",
                    descriptionEnglish = cap?.displayName ?: "Action",
                    requiredPermissions = permissions,
                    requiresConfirmation = confirmation
                )
            }
        }

        return ActionPlan(
            goal = parsed.rawQuery,
            steps = listOf(step),
            requiresConfirmation = confirmation
        )
    }

    fun planFromMultiStepGoal(context: Context, goal: String): ActionPlan {
        val lower = goal.lowercase()
        val steps = mutableListOf<ActionStep>()
        var stepIndex = 1

        // Check if user specified alarm + reminder chained (e.g., "tomorrow 7 AM alarm set pannu, then Amma-ku call panna remind pannu")
        if (lower.contains("alarm") && (lower.contains("remind") || lower.contains("reminder"))) {
            val alarmParsed = ZaraCommandUnderstandingEngine.parse(goal)
            steps.add(
                ActionStep(
                    stepNumber = stepIndex++,
                    capability = ZaraCapabilityRegistry.CapabilityId.SET_ALARM,
                    descriptionTamil = "அலாரம் அமைத்தல்",
                    descriptionEnglish = "Create Alarm",
                    payload = mapOf(
                        "hour" to (alarmParsed?.hour ?: 7),
                        "minute" to (alarmParsed?.minute ?: 0)
                    )
                )
            )
            steps.add(
                ActionStep(
                    stepNumber = stepIndex++,
                    capability = ZaraCapabilityRegistry.CapabilityId.SET_REMINDER,
                    descriptionTamil = "நினைவூட்டல் அமைத்தல்",
                    descriptionEnglish = "Create Reminder",
                    payload = mapOf(
                        "title" to (alarmParsed?.contactName?.let { "Call $it" } ?: "Reminder")
                    )
                )
            )
        } else {
            val single = ZaraCommandUnderstandingEngine.parse(goal)
            if (single != null) {
                return planFromParsedCommand(context, single)
            }
        }

        return ActionPlan(
            goal = goal,
            steps = steps
        )
    }
}
