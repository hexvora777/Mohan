package com.jarvis.assistant.notification

import android.content.Context
import com.jarvis.assistant.JarvisApp
import java.util.Calendar
import java.util.regex.Pattern

/**
 * Privacy and sensitivity filter for ZARA AI's notification intelligence.
 * Strictly excludes OTPs, 2FA tokens, banking transactions, passwords, and respects quiet hours and app exclusions.
 */
object NotificationPrivacyFilter {

    private val SENSITIVE_PATTERNS = listOf(
        Pattern.compile("\\b(\\d{4,8})\\b.*?(?:otp|one time password|verification code|secret code|auth code)\\b", Pattern.CASE_INSENSITIVE),
        Pattern.compile("\\b(?:otp|verification code|security code|passcode|one-time password|login code)[^\\w]{1,5}(\\d{4,8})\\b", Pattern.CASE_INSENSITIVE),
        Pattern.compile("\\b(?:credited|debited|acct|a/c|balance|inr|rs\\.|trans id|atm txn|upi txn|txn id|ref no)\\b", Pattern.CASE_INSENSITIVE),
        Pattern.compile("\\b(?:password|pin code|cvv|expiry date|upi pin|atm pin|secret pin)\\b", Pattern.CASE_INSENSITIVE),
        Pattern.compile("\\b(?:bank|credit card|debit card|hdfc|sbi|icici|axis|kotak|paytm payments|gpay|phonepe)\\b.*?\\b(?:otp|code|pin|rs\\.|credited|debited)\\b", Pattern.CASE_INSENSITIVE)
    )

    private val EXCLUDED_PACKAGES = setOf(
        "com.google.android.apps.authenticator2",
        "com.authy.authy",
        "com.duosecurity.duomobile",
        "com.microsoft.authenticator",
        "com.google.android.apps.walletnfcrel",
        "com.phonepe.app",
        "net.one97.paytm",
        "com.google.android.apps.nbu.paisa.user"
    )

    /**
     * Evaluates whether a notification is safe to announce aloud.
     */
    fun isSafeToAnnounce(packageName: String, title: String, text: String): Boolean =
        isSafeToAnnounce(null, packageName, title, text)

    fun isSafeToAnnounce(context: Context?, packageName: String, title: String, text: String): Boolean {
        val lowerPkg = packageName.lowercase()
        if (EXCLUDED_PACKAGES.contains(lowerPkg)) return false

        // Check user preferences if context is available
        val prefs = (context?.applicationContext as? JarvisApp)?.preferences
            ?: JarvisApp.instance.preferences
        if (!prefs.isNotificationAnnouncementEnabled) return false
        if (prefs.excludedNotificationApps.contains(packageName)) return false

        if (prefs.isQuietHoursEnabled && isQuietHours(prefs.quietHoursStart, prefs.quietHoursEnd)) {
            return false
        }

        val fullContent = "$title $text"
        for (pattern in SENSITIVE_PATTERNS) {
            if (pattern.matcher(fullContent).find()) {
                return false
            }
        }
        return true
    }

    /**
     * Checks if current local time falls into quiet hours.
     */
    fun isQuietHours(startHour: Int = 22, endHour: Int = 7): Boolean {
        val calendar = Calendar.getInstance()
        val currentHour = calendar.get(Calendar.HOUR_OF_DAY)
        return if (startHour > endHour) {
            currentHour >= startHour || currentHour < endHour
        } else {
            currentHour in startHour until endHour
        }
    }
}
