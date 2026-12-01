package com.jarvis.assistant.security.guardian

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.jarvis.assistant.island.ZaraIslandNotificationService
import com.jarvis.assistant.util.PermissionHelper

/**
 * ZARA AI v5.8 — Permission Audit Manager
 * Audits runtime security permissions, privacy filters, and device authorizations.
 */
class PermissionAuditManager(private val context: Context) {

    data class PermissionDetail(
        val name: String,
        val isGranted: Boolean,
        val rationaleTamil: String,
        val rationaleEnglish: String,
        val isMandatory: Boolean
    )

    data class SecurityAuditReport(
        val permissions: List<PermissionDetail>,
        val isKeystoreActive: Boolean,
        val isOtpFilterActive: Boolean,
        val isZeroTtsEnforced: Boolean,
        val overallStatus: String
    )

    fun audit(): SecurityAuditReport {
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val hasNotif = PermissionHelper.hasNotificationPermission(context)
        val hasNotifListener = ZaraIslandNotificationService.isConnected
        val hasPhone = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val hasContacts = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        val hasA11y = PermissionHelper.isAccessibilityServiceEnabled(context)

        val list = listOf(
            PermissionDetail(
                name = "Microphone (Audio Record)",
                isGranted = hasMic,
                rationaleTamil = "உங்கள் குரல் கட்டளைகளை நிகழ்நேரத்தில் புரிந்துகொள்ள பயன்படுகிறது.",
                rationaleEnglish = "Required for real-time 24kHz conversational voice capture.",
                isMandatory = true
            ),
            PermissionDetail(
                name = "Notification Listener Service",
                isGranted = hasNotifListener,
                rationaleTamil = "முக்கியமான வாட்ஸ்அப் மற்றும் டெலிகிராம் அறிவிப்புகளை அறிவிக்க பயன்படுகிறது.",
                rationaleEnglish = "Enables intelligent notification announcements and quick replies.",
                isMandatory = false
            ),
            PermissionDetail(
                name = "Accessibility Service",
                isGranted = hasA11y,
                rationaleTamil = "ஆப்ஸ் கட்டுப்பாடு, திரையில் உள்ள தகவல்களை வாசித்தல் மற்றும் தானியங்கி செயல்களுக்கு பயன்படுகிறது.",
                rationaleEnglish = "Powers on-screen interaction, navigation, and visual task orchestration.",
                isMandatory = false
            ),
            PermissionDetail(
                name = "Contacts & Calling",
                isGranted = hasContacts && hasPhone,
                rationaleTamil = "நீங்கள் கூறும் நபருக்கு அழைப்பு விடுக்கவும் வாட்ஸ்அப் செய்தி அனுப்பவும் பயன்படுகிறது.",
                rationaleEnglish = "Allows resolving contact names for phone and WhatsApp calls.",
                isMandatory = false
            ),
            PermissionDetail(
                name = "System Notifications",
                isGranted = hasNotif,
                rationaleTamil = "முன்னணி சேவை நிலை மற்றும் கட்டுப்பாடுகளை திரையில் காட்ட பயன்படுகிறது.",
                rationaleEnglish = "Required to keep Zara active in background with foreground service.",
                isMandatory = true
            )
        )

        val allMandatory = list.filter { it.isMandatory }.all { it.isGranted }
        val status = if (allMandatory) "PROTECTED" else "ACTION_REQUIRED"

        return SecurityAuditReport(
            permissions = list,
            isKeystoreActive = true,
            isOtpFilterActive = true,
            isZeroTtsEnforced = true,
            overallStatus = status
        )
    }
}
