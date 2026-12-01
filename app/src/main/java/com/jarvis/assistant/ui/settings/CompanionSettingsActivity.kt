package com.jarvis.assistant.ui.settings

import android.os.Bundle
import android.widget.TimePicker
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.data.preferences.AppPreferences
import com.jarvis.assistant.databinding.ActivityCompanionSettingsBinding
import com.jarvis.assistant.util.ThemeManager
import java.util.Locale

class CompanionSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCompanionSettingsBinding
    private lateinit var preferences: AppPreferences

    companion object {
        private const val PKG_WHATSAPP = "com.whatsapp"
        private const val PKG_TELEGRAM = "org.telegram.messenger"
        private const val PKG_SMS = "com.google.android.apps.messaging"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        binding = ActivityCompanionSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeManager.applyDynamicBackground(binding.root)

        preferences = (application as? JarvisApp)?.preferences ?: JarvisApp.instance.preferences

        setupViews()
        setupListeners()
    }

    private fun setupViews() {
        // Welcome Greeting
        binding.switchWelcomeGreeting.isChecked = preferences.isGreetingEnabled

        // Notification Announcements
        binding.switchNotificationAnnounce.isChecked = preferences.isNotificationAnnouncementEnabled

        // App Inclusions
        val excluded = preferences.excludedNotificationApps
        binding.switchAppWhatsApp.isChecked = !excluded.contains(PKG_WHATSAPP)
        binding.switchAppTelegram.isChecked = !excluded.contains(PKG_TELEGRAM)
        binding.switchAppSMS.isChecked = !excluded.contains(PKG_SMS)

        // Quiet Hours
        binding.switchQuietHours.isChecked = preferences.isQuietHoursEnabled
        updateQuietHoursText()

        // Daily Briefing
        binding.switchDailyBriefing.isChecked = preferences.isDailyBriefingEnabled
        binding.switchAutoMorningBriefing.isChecked = preferences.autoMorningBriefing

        // Predictive AI & Barge-In
        binding.switchPredictiveAssistant.isChecked = preferences.isPredictiveAssistantEnabled
        binding.switchSmartBargeIn.isChecked = preferences.isSmartBargeInEnabled
    }

    private fun setupListeners() {
        binding.btnBack.setOnClickListener {
            finish()
        }

        binding.switchWelcomeGreeting.setOnCheckedChangeListener { _, isChecked ->
            preferences.isGreetingEnabled = isChecked
        }

        binding.switchNotificationAnnounce.setOnCheckedChangeListener { _, isChecked ->
            preferences.isNotificationAnnouncementEnabled = isChecked
        }

        binding.switchAppWhatsApp.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                // Remove from excluded
                val current = preferences.excludedNotificationApps.toMutableSet()
                current.remove(PKG_WHATSAPP)
                preferences.excludedNotificationApps = current
            } else {
                val current = preferences.excludedNotificationApps.toMutableSet()
                current.add(PKG_WHATSAPP)
                preferences.excludedNotificationApps = current
            }
        }

        binding.switchAppTelegram.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                val current = preferences.excludedNotificationApps.toMutableSet()
                current.remove(PKG_TELEGRAM)
                preferences.excludedNotificationApps = current
            } else {
                val current = preferences.excludedNotificationApps.toMutableSet()
                current.add(PKG_TELEGRAM)
                preferences.excludedNotificationApps = current
            }
        }

        binding.switchAppSMS.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                val current = preferences.excludedNotificationApps.toMutableSet()
                current.remove(PKG_SMS)
                preferences.excludedNotificationApps = current
            } else {
                val current = preferences.excludedNotificationApps.toMutableSet()
                current.add(PKG_SMS)
                preferences.excludedNotificationApps = current
            }
        }

        binding.switchQuietHours.setOnCheckedChangeListener { _, isChecked ->
            preferences.isQuietHoursEnabled = isChecked
        }

        binding.tvQuietHoursRange.setOnClickListener {
            showQuietHoursDialog()
        }

        binding.switchDailyBriefing.setOnCheckedChangeListener { _, isChecked ->
            preferences.isDailyBriefingEnabled = isChecked
        }

        binding.switchAutoMorningBriefing.setOnCheckedChangeListener { _, isChecked ->
            preferences.autoMorningBriefing = isChecked
        }

        binding.switchPredictiveAssistant.setOnCheckedChangeListener { _, isChecked ->
            preferences.isPredictiveAssistantEnabled = isChecked
        }

        binding.switchSmartBargeIn.setOnCheckedChangeListener { _, isChecked ->
            preferences.isSmartBargeInEnabled = isChecked
        }
    }

    private fun updateQuietHoursText() {
        val startHour = preferences.quietHoursStart
        val endHour = preferences.quietHoursEnd
        val startFormatted = formatHour(startHour)
        val endFormatted = formatHour(endHour)
        binding.tvQuietHoursRange.text = "$startFormatted – $endFormatted (Tap to configure)"
    }

    private fun formatHour(hour: Int): String {
        val h = hour % 24
        val amPm = if (h < 12) "AM" else "PM"
        val displayHour = when (h) {
            0 -> 12
            in 1..12 -> h
            else -> h - 12
        }
        return String.format(Locale.getDefault(), "%d:00 %s", displayHour, amPm)
    }

    private fun showQuietHoursDialog() {
        val hours = (0..23).map { formatHour(it) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Quiet Hours Start Time")
            .setSingleChoiceItems(hours, preferences.quietHoursStart) { dialog, which ->
                preferences.quietHoursStart = which
                dialog.dismiss()
                showQuietHoursEndDialog()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showQuietHoursEndDialog() {
        val hours = (0..23).map { formatHour(it) }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Quiet Hours End Time")
            .setSingleChoiceItems(hours, preferences.quietHoursEnd) { dialog, which ->
                preferences.quietHoursEnd = which
                updateQuietHoursText()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
