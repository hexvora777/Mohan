package com.jarvis.assistant.action

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * ZARA AI — Command Router
 *
 * Central dispatch router coordinating:
 * 1. Spoken voice commands directly recognized from mic audio.
 * 2. Gemini Live tool calls.
 * 3. Autonomous multi-step agent actions.
 */
object ZaraCommandRouter {

    private const val TAG = "ZaraCommandRouter"

    /**
     * Attempts direct high-speed local understanding and execution for spoken utterances.
     * Returns ExecutionResult if handled; returns null if it should be delegated to Gemini Live.
     */
    suspend fun routeSpokenUtterance(context: Context, utterance: String): ZaraCapabilityRegistry.ExecutionResult? {
        val parsed = ZaraCommandUnderstandingEngine.parse(utterance) ?: return null
        Log.i(TAG, "Parsed local command: ${parsed.capability} (confidence=${parsed.confidence}) for query '$utterance'")

        val plan = ZaraActionPlanner.planFromParsedCommand(context, parsed)
        if (plan.steps.isEmpty()) return null

        val firstStep = plan.steps.first()
        return ZaraActionExecutor.execute(context, firstStep.capability, firstStep.payload)
    }

    /**
     * Executes a tool call from Gemini Live WebSocket.
     */
    suspend fun routeToolCall(context: Context, name: String, args: JSONObject): JSONObject {
        val result = JSONObject()
        try {
            when (name) {
                "call_contact", "call_phone_or_contact" -> {
                    val phone = args.optString("phone_number", "").trim()
                    val contact = args.optString("contact_name", "").trim()
                    val target = phone.ifBlank { null } ?: contact.ifBlank { null } ?: args.optString("target", "").trim()
                    val res = ZaraActionExecutor.executeCall(context, target)
                    result.put("success", res.status == ZaraCapabilityRegistry.ExecutionStatus.SUCCESS || res.status == ZaraCapabilityRegistry.ExecutionStatus.PARTIAL_SUCCESS)
                    result.put("verified", res.isVerified)
                    result.put("status", res.status.name)
                    result.put("fallback_dialer", res.fallbackTriggered)
                    result.put("message", res.messageEnglish)
                    result.put("message_tamil", res.messageTamil)
                }

                "manage_contacts" -> {
                    val action = args.optString("action", "save").lowercase()
                    val name = args.optString("name", "Contact").trim()
                    val phone = args.optString("phone_number", "").trim()
                    val email = args.optString("email", "").trim().ifBlank { null }

                    val res = when (action) {
                        "save", "create", "add" -> ZaraActionExecutor.executeSaveContact(context, name, phone, email)
                        "search", "find" -> ZaraActionExecutor.executeSearchContact(context, name)
                        else -> ZaraCapabilityRegistry.ExecutionResult(
                            capabilityId = ZaraCapabilityRegistry.CapabilityId.SAVE_CONTACT,
                            status = ZaraCapabilityRegistry.ExecutionStatus.UNSUPPORTED,
                            isVerified = false,
                            messageTamil = "ஆதரவற்ற செயல்பாடு.",
                            messageEnglish = "Unsupported contact action."
                        )
                    }
                    result.put("success", res.status == ZaraCapabilityRegistry.ExecutionStatus.SUCCESS || res.status == ZaraCapabilityRegistry.ExecutionStatus.PARTIAL_SUCCESS)
                    result.put("verified", res.isVerified)
                    result.put("status", res.status.name)
                    result.put("message", res.messageEnglish)
                    result.put("message_tamil", res.messageTamil)
                    if (res.data.isNotEmpty()) {
                        result.put("data", JSONObject(res.data))
                    }
                }

                "manage_communication" -> {
                    val action = args.optString("action", "send_sms").lowercase()
                    val recipient = args.optString("recipient", "").trim()
                    val message = args.optString("message", "").trim()
                    val subject = args.optString("subject", "").trim().ifBlank { null }
                    val confirmed = args.optBoolean("confirmed", false)

                    val res = ZaraActionExecutor.executeCommunication(context, action, recipient, message, subject, confirmed)
                    result.put("success", res.status == ZaraCapabilityRegistry.ExecutionStatus.SUCCESS || res.status == ZaraCapabilityRegistry.ExecutionStatus.PARTIAL_SUCCESS)
                    result.put("verified", res.isVerified)
                    result.put("status", res.status.name)
                    result.put("message", res.messageEnglish)
                    result.put("message_tamil", res.messageTamil)
                }

                "manage_device_control" -> {
                    val action = args.optString("action", "battery").lowercase()
                    val enabled = if (args.has("enabled")) args.optBoolean("enabled") else null
                    val pct = if (args.has("percentage")) args.optInt("percentage") else null

                    val res = ZaraActionExecutor.executeDeviceControl(context, action, enabled, pct)
                    result.put("success", res.status == ZaraCapabilityRegistry.ExecutionStatus.SUCCESS)
                    result.put("verified", res.isVerified)
                    result.put("status", res.status.name)
                    result.put("message", res.messageEnglish)
                    result.put("message_tamil", res.messageTamil)
                    if (res.data.isNotEmpty()) {
                        result.put("data", JSONObject(res.data))
                    }
                }

                else -> {
                    result.put("success", false)
                    result.put("message", "Unhandled action router: $name")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Tool routing error for $name: ${e.message}", e)
            result.put("success", false)
            result.put("message", "Error executing $name: ${e.message}")
        }
        return result
    }
}
