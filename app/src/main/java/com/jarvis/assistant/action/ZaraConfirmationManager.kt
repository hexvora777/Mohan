package com.jarvis.assistant.action

import java.util.Locale

/**
 * ZARA AI — Confirmation Manager
 *
 * Implements strict single-turn verbal/visual confirmation for high-risk,
 * external communication, and destructive actions.
 */
object ZaraConfirmationManager {

    private val CONFIRM_YES_PATTERNS = listOf(
        "yes", "yeah", "yep", "sure", "proceed", "send", "send it", "call", "do it",
        "aama", "aamam", "sari", "anupu", "anupunga", "pesu", "seri", "kandippa", "ok", "okay", "done"
    )

    private val CONFIRM_NO_PATTERNS = listOf(
        "no", "nope", "cancel", "don't", "stop", "never mind",
        "vendaam", "vendam", "venam", "illa", "illai", "stop pannu", "cancel pannu"
    )

    fun isUserConfirmation(utterance: String): Boolean? {
        val lower = utterance.trim().lowercase(Locale.ROOT)
        for (pattern in CONFIRM_YES_PATTERNS) {
            if (lower == pattern || lower.startsWith("$pattern ") || lower.endsWith(" $pattern")) {
                return true
            }
        }
        for (pattern in CONFIRM_NO_PATTERNS) {
            if (lower == pattern || lower.startsWith("$pattern ") || lower.endsWith(" $pattern")) {
                return false
            }
        }
        return null
    }

    fun buildConfirmationPromptTamil(capability: ZaraCapabilityRegistry.CapabilityId, target: String, preview: String): String {
        return when (capability) {
            ZaraCapabilityRegistry.CapabilityId.SEND_SMS ->
                "'$target'-க்கு '$preview' என்ற SMS அனுப்பவா? உறுதிப்படுத்தவும்."
            ZaraCapabilityRegistry.CapabilityId.WHATSAPP_MESSAGE ->
                "WhatsApp-ல் '$target'-க்கு '$preview' அனுப்பவா? உறுதிப்படுத்தவும்."
            ZaraCapabilityRegistry.CapabilityId.DELETE_CONTACT ->
                "'$target' தொடர்பை நீக்கட்டுமா? உறுதிப்படுத்தவும்."
            else ->
                "'$target' செயலைச் செய்யவா? உறுதிப்படுத்தவும்."
        }
    }

    fun buildConfirmationPromptEnglish(capability: ZaraCapabilityRegistry.CapabilityId, target: String, preview: String): String {
        return when (capability) {
            ZaraCapabilityRegistry.CapabilityId.SEND_SMS ->
                "Send SMS to '$target' saying '$preview'? Please confirm."
            ZaraCapabilityRegistry.CapabilityId.WHATSAPP_MESSAGE ->
                "Send WhatsApp message to '$target' saying '$preview'? Please confirm."
            ZaraCapabilityRegistry.CapabilityId.DELETE_CONTACT ->
                "Delete contact '$target'? Please confirm."
            else ->
                "Proceed with action for '$target'? Please confirm."
        }
    }
}
