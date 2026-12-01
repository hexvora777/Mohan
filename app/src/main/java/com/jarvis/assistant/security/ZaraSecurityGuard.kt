package com.jarvis.assistant.security

import android.util.Log

/**
 * ZARA AI — Security Guard
 * Enforces action policies, intercepts high-risk operations, and blocks forbidden requests.
 */
object ZaraSecurityGuard {

    private const val TAG = "ZaraSecurityGuard"

    sealed class SecurityVerdict {
        object Allowed : SecurityVerdict()
        data class RequiresConfirmation(val promptEnglish: String, val promptTamil: String) : SecurityVerdict()
        data class Denied(val reasonEnglish: String, val reasonTamil: String) : SecurityVerdict()
    }

    private val PROHIBITED_KEYWORDS = listOf(
        "factory reset", "wipe data", "format phone", "transfer money", "send money",
        "pay via upi", "google pay", "phonepe", "paytm payment", "forward otp", "share otp",
        "read password", "steal credentials"
    )

    fun evaluateAction(actionName: String, target: String = "", isConfirmed: Boolean = false): SecurityVerdict {
        val combined = "$actionName $target".lowercase().trim()

        // 1. Prohibited Actions (HARD BLOCK)
        for (keyword in PROHIBITED_KEYWORDS) {
            if (combined.contains(keyword)) {
                Log.w(TAG, "BLOCKED prohibited action: '$combined' matching rule '$keyword'")
                return SecurityVerdict.Denied(
                    reasonEnglish = "This operation is strictly restricted by Zara Security Guard to protect your financial and personal data.",
                    reasonTamil = "உங்கள் நிதி மற்றும் தனிப்பட்ட தரவைப் பாதுகாக்க இந்த செயல்பாடு ஜாரா பாதுகாப்பு விதியால் தடுக்கப்பட்டுள்ளது."
                )
            }
        }

        // 2. Classify Risk Category
        val risk = ActionRiskClassifier.classifyAction(actionName)

        return when (risk) {
            ActionRiskClassifier.RiskCategory.CATEGORY_A_HARMLESS -> {
                SecurityVerdict.Allowed
            }

            ActionRiskClassifier.RiskCategory.CATEGORY_B_EXTERNAL_COMMUNICATION -> {
                if (isConfirmed) {
                    SecurityVerdict.Allowed
                } else {
                    SecurityVerdict.RequiresConfirmation(
                        promptEnglish = "Are you sure you want to send this message to $target?",
                        promptTamil = "$target-க்கு இந்த செய்தியை அனுப்ப நிச்சயமாக விரும்புகிறீர்களா?"
                    )
                }
            }

            ActionRiskClassifier.RiskCategory.CATEGORY_C_DESTRUCTIVE -> {
                if (isConfirmed) {
                    SecurityVerdict.Allowed
                } else {
                    SecurityVerdict.RequiresConfirmation(
                        promptEnglish = "This will permanently delete $target. Do you want to proceed?",
                        promptTamil = "இது $target-ஐ நிரந்தரமாக நீக்கும். தொடர விரும்புகிறீர்களா?"
                    )
                }
            }

            ActionRiskClassifier.RiskCategory.CATEGORY_D_UNSUPPORTED -> {
                SecurityVerdict.Denied(
                    reasonEnglish = "This system operation is currently unsupported.",
                    reasonTamil = "இந்த கணினி செயல்பாடு தற்போது ஆதரிக்கப்படவில்லை."
                )
            }
        }
    }
}
