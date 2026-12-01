package com.jarvis.assistant.security

import android.view.accessibility.AccessibilityNodeInfo

/**
 * ZARA AI — Sensitive Data Filter & Privacy Shield
 * Masks passwords, PINs, OTPs, credit cards, and banking credentials
 * from logs, context dumps, and screen intelligence representations.
 */
object ZaraSensitiveDataFilter {

    private const val REDACTED_OTP = "[REDACTED_OTP]"
    private const val REDACTED_PASSWORD = "[REDACTED_PASSWORD]"
    private const val REDACTED_CARD = "[REDACTED_CARD]"

    // Regex for OTPs (4 to 8 digits) adjacent to OTP/verification keywords
    private val OTP_REGEX = Regex("(?i)\\b(?:otp|code|verification|pin|ரகசிய எண்|kod)[^0-9]{0,8}(\\d{4,8})\\b")

    // Regex for 13 to 19 digit credit/debit card numbers
    private val CARD_REGEX = Regex("\\b(?:4[0-9]{12}(?:[0-9]{3})?|5[1-5][0-9]{14}|6(?:011|5[0-9][0-9])[0-9]{12}|3[47][0-9]{13})\\b")

    fun sanitizeText(input: String): String {
        if (input.isBlank()) return input

        var sanitized = input

        // 1. Redact credit card numbers
        sanitized = CARD_REGEX.replace(sanitized, REDACTED_CARD)

        // 2. Redact OTP patterns
        sanitized = OTP_REGEX.replace(sanitized) { matchResult ->
            matchResult.value.replace(matchResult.groupValues[1], REDACTED_OTP)
        }

        return sanitized
    }

    fun isNodeSecure(node: AccessibilityNodeInfo?): Boolean {
        if (node == null) return false

        // Password fields
        if (node.isPassword) return false

        val viewId = node.viewIdResourceName?.lowercase().orEmpty()
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()

        if (viewId.contains("password") || viewId.contains("pin") || viewId.contains("cvv") || viewId.contains("security_code")) {
            return false
        }

        if (desc.contains("password") || desc.contains("enter pin") || desc.contains("cvv")) {
            return false
        }

        return true
    }
}
