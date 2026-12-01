package com.jarvis.assistant.action

/**
 * ZARA AI — Error Recovery Manager
 *
 * Provides actionable, honest fallback and recovery responses in Tamil and English
 * when an operation encounters an obstacle, missing permission, or OS restriction.
 */
object ZaraErrorRecoveryManager {

    data class RecoveryAdvice(
        val adviceTamil: String,
        val adviceEnglish: String,
        val actionType: String? = null
    )

    fun getAdviceForPermission(permission: String): RecoveryAdvice {
        val tamil = "${ZaraPermissionManager.getPermissionRationaleTamil(permission)} அமைப்புகளில் (Settings) அனுமதி வழங்கவும்."
        val english = "${ZaraPermissionManager.getPermissionRationaleEnglish(permission)} Please grant permission in device settings."
        return RecoveryAdvice(tamil, english, "OPEN_SETTINGS")
    }

    fun getAdviceForDialerFallback(phoneNumber: String): RecoveryAdvice {
        val tamil = "அழைப்பு அனுமதி இல்லாததால் டயலரில் $phoneNumber எண் திறக்கப்பட்டுள்ளது. அழைக்க பச்சை நிற Call பட்டனை அழுத்தவும்."
        val english = "Dialer opened with $phoneNumber. Tap the Call button to connect."
        return RecoveryAdvice(tamil, english, "DIALER_FALLBACK")
    }

    fun getAdviceForRestrictedSetting(settingName: String): RecoveryAdvice {
        val tamil = "Android பாதுகாப்புக் கட்டுப்பாட்டின் காரணமாக $settingName அமைப்புகள் பக்கம் திறக்கப்பட்டுள்ளது. அங்கே நீங்கள் மாற்றிக்கொள்ளலாம்."
        val english = "Android restricts direct control. $settingName settings have been opened for you to adjust."
        return RecoveryAdvice(tamil, english, "OPEN_SETTINGS_PAGE")
    }

    fun getAdviceForContactNotFound(name: String): RecoveryAdvice {
        val tamil = "'$name' என்ற பெயரில் தொடர்பு எதுவும் கிடைக்கவில்லை. புதிய எண்ணாகச் சேமிக்கவா?"
        val english = "Could not find a contact named '$name'. Would you like to save it as a new contact?"
        return RecoveryAdvice(tamil, english, "SAVE_NEW_CONTACT")
    }
}
