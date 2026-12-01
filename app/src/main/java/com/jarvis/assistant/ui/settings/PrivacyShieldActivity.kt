package com.jarvis.assistant.ui.settings

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.R
import com.jarvis.assistant.databinding.ActivityPrivacyShieldBinding
import com.jarvis.assistant.memory.PersonalMemoryVault
import com.jarvis.assistant.security.guardian.PermissionAuditManager
import com.jarvis.assistant.util.ThemeManager
import kotlinx.coroutines.launch

/**
 * ZARA AI v5.8 — Privacy Guardian & Audit Dashboard
 */
class PrivacyShieldActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPrivacyShieldBinding
    private val auditManager by lazy { PermissionAuditManager(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        binding = ActivityPrivacyShieldBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeManager.applyDynamicBackground(binding.root)

        setupListeners()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionAudit()
    }

    private fun setupListeners() {
        binding.btnBack.setOnClickListener {
            finish()
        }

        binding.btnClearMemoryVault.setOnClickListener {
            confirmClearVault()
        }

        binding.btnOpenSystemSettings.setOnClickListener {
            openAppDetailsSettings()
        }

        binding.btnJoinOfficialTelegram.setOnClickListener {
            openUrl("https://t.me/+sYana61LvHdmZmE1")
        }

        binding.btnJoinTelegram.setOnClickListener {
            openUrl("https://t.me/+DmyO7NFUia01YTVl")
        }

        binding.btnJoinInstagram.setOnClickListener {
            openUrl("https://instagram.com/Hexvora777")
        }

        binding.btnJoinYoutube.setOnClickListener {
            openUrl("https://t.me/Hexvora777")
        }
    }

    private fun refreshPermissionAudit() {
        val report = auditManager.audit()
        val colorGranted = ContextCompat.getColor(this, R.color.status_green)
        val colorMissing = ContextCompat.getColor(this, R.color.status_amber)

        val micGranted = report.permissions.firstOrNull { it.name.contains("Microphone") }?.isGranted == true
        binding.tvMicPermissionStatus.text = if (micGranted) "GRANTED" else "REQUIRED"
        binding.tvMicPermissionStatus.setTextColor(if (micGranted) colorGranted else colorMissing)

        val notifGranted = report.permissions.firstOrNull { it.name.contains("Notification Listener") }?.isGranted == true
        binding.tvNotifPermissionStatus.text = if (notifGranted) "ACTIVE" else "OPTIONAL"
        binding.tvNotifPermissionStatus.setTextColor(if (notifGranted) colorGranted else colorMissing)

        val a11yGranted = report.permissions.firstOrNull { it.name.contains("Accessibility") }?.isGranted == true
        binding.tvA11yPermissionStatus.text = if (a11yGranted) "ACTIVE" else "OPTIONAL"
        binding.tvA11yPermissionStatus.setTextColor(if (a11yGranted) colorGranted else colorMissing)

        val contactsGranted = report.permissions.firstOrNull { it.name.contains("Contacts") }?.isGranted == true
        binding.tvContactsPermissionStatus.text = if (contactsGranted) "GRANTED" else "OPTIONAL"
        binding.tvContactsPermissionStatus.setTextColor(if (contactsGranted) colorGranted else colorMissing)
    }

    private fun confirmClearVault() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Clear Memory Vault?")
            .setMessage("Are you sure you want to permanently erase all memories from the hardware-encrypted Personal Memory Vault? This cannot be undone.")
            .setPositiveButton("CLEAR") { _, _ ->
                lifecycleScope.launch {
                    val success = PersonalMemoryVault.clearAll()
                    if (success) {
                        Toast.makeText(this@PrivacyShieldActivity, "Memory Vault cleared successfully", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@PrivacyShieldActivity, "Failed to clear vault", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun openAppDetailsSettings() {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Could not open settings", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openUrl(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            startActivity(intent)
        } catch (_: Exception) {
        }
    }
}
