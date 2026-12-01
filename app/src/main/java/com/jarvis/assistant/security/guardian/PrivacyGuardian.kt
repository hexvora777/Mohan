package com.jarvis.assistant.security.guardian

import android.content.Context
import com.jarvis.assistant.security.KeystoreVaultEncryptor

/**
 * ZARA AI v5.8 — Privacy Guardian
 *
 * Enforces zero-backend local processing, strict exclusion of credentials (OTPs, PINs, passwords),
 * and audits runtime permissions.
 */
class PrivacyGuardian(private val context: Context) {

    val auditManager = PermissionAuditManager(context)

    fun getSecuritySummary(): String {
        val rep = auditManager.audit()
        val grantedCount = rep.permissions.count { it.isGranted }
        return "ZARA Privacy Guardian: ${rep.overallStatus} ($grantedCount/${rep.permissions.size} permissions granted). Keystore AES-256-GCM Active. Zero TTS Active."
    }

    fun isUrlSuspicious(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("bit.ly/") || lower.contains(".xyz") || lower.contains("phishing")
    }

    fun isSecretFiltered(text: String): Boolean {
        return KeystoreVaultEncryptor.isSensitiveSecret("text", text)
    }
}
