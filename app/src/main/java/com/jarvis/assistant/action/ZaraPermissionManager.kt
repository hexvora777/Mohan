package com.jarvis.assistant.action

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.jarvis.assistant.util.PermissionHelper

/**
 * ZARA AI — Permission Manager
 *
 * Pre-flight validation of Android permissions and system access gates with
 * plain-language Tamil and English explanations.
 */
object ZaraPermissionManager {

    fun hasPermission(context: Context, permission: String): Boolean {
        if (permission.isBlank()) return true
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    fun hasAllPermissions(context: Context, permissions: List<String>): Boolean {
        for (p in permissions) {
            if (!hasPermission(context, p)) return false
        }
        return true
    }

    fun getPermissionRationaleTamil(permission: String): String {
        return when (permission) {
            "android.permission.CALL_PHONE" -> "நேரடியாக போன் செய்ய 'Call Phone' அனுமதி தேவை."
            "android.permission.READ_CONTACTS" -> "தொடர்புகளைத் தேட 'Contacts' அனுமதி தேவை."
            "android.permission.WRITE_CONTACTS" -> "புதிய தொடர்பைச் சேமிக்க 'Contacts' எழுதும் அனுமதி தேவை."
            "android.permission.SEND_SMS" -> "SMS அனுப்ப 'Send SMS' அனுமதி தேவை."
            "android.permission.CAMERA" -> "ஃப்ளாஷ்லைட்டை இயக்க 'Camera' அனுமதி தேவை."
            "android.permission.RECORD_AUDIO" -> "உங்கள் குரலைக் கேட்க 'Microphone' அனுமதி தேவை."
            "android.permission.POST_NOTIFICATIONS" -> "அறிவிப்புகளைக் காட்ட 'Notification' அனுமதி தேவை."
            "android.permission.READ_CALENDAR", "android.permission.WRITE_CALENDAR" -> "நிகழ்வுகளை நிர்வகிக்க 'Calendar' அனுமதி தேவை."
            else -> "இந்தச் செயலைச் செய்ய அனுமதி தேவைப்படுகிறது."
        }
    }

    fun getPermissionRationaleEnglish(permission: String): String {
        return when (permission) {
            "android.permission.CALL_PHONE" -> "Phone call permission is required to place direct calls."
            "android.permission.READ_CONTACTS" -> "Contacts permission is required to search saved contacts."
            "android.permission.WRITE_CONTACTS" -> "Contacts permission is required to save new contacts."
            "android.permission.SEND_SMS" -> "SMS permission is required to send messages."
            "android.permission.CAMERA" -> "Camera permission is required to control the flashlight."
            "android.permission.RECORD_AUDIO" -> "Microphone permission is required for voice interaction."
            "android.permission.POST_NOTIFICATIONS" -> "Notification permission is required to show status alerts."
            "android.permission.READ_CALENDAR", "android.permission.WRITE_CALENDAR" -> "Calendar permission is required to manage events."
            else -> "Permission is required to execute this action."
        }
    }

    fun isNotificationListenerEnabled(context: Context): Boolean {
        return PermissionHelper.isNotificationListenerEnabled(context)
    }

    fun isAccessibilityEnabled(context: Context): Boolean {
        return PermissionHelper.isAccessibilityServiceEnabled(context)
    }

    fun canWriteSystemSettings(context: Context): Boolean {
        return Settings.System.canWrite(context)
    }
}
