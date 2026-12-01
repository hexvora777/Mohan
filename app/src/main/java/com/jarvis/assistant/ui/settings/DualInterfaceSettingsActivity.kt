package com.jarvis.assistant.ui.settings

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.jarvis.assistant.databinding.ActivityDualInterfaceSettingsBinding
import com.jarvis.assistant.dualinterface.DeviceCompatibilityManager
import com.jarvis.assistant.dualinterface.InterfaceSettingsManager
import com.jarvis.assistant.dualinterface.ZaraInterfaceStateManager
import com.jarvis.assistant.util.ThemeManager

/**
 * ZARA AI — Vivo Origin Island Settings Activity
 *
 * Provides configuration, hardware compatibility telemetry, and toggles
 * for native Vivo Origin Island integration.
 */
class DualInterfaceSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDualInterfaceSettingsBinding
    private lateinit var settings: InterfaceSettingsManager

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeManager.applyTheme(this)
        super.onCreate(savedInstanceState)
        binding = ActivityDualInterfaceSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ThemeManager.applyDynamicBackground(binding.root)

        settings = InterfaceSettingsManager(this)

        setupUI()
        setupListeners()
    }

    override fun onResume() {
        super.onResume()
        updateSyncSummary()
    }

    private fun setupUI() {
        // Back Button
        binding.btnBack.setOnClickListener { finish() }

        // Origin Island Settings
        binding.switchOriginIsland.isChecked = settings.isOriginIslandEnabled
        binding.switchIslandTaskProgress.isChecked = settings.isIslandShowTaskProgress
        binding.switchIslandMusic.isChecked = settings.isIslandMusicEnabled

        // Hardware Compatibility Inspection
        val report = DeviceCompatibilityManager.inspect(this)
        binding.tvIslandBadge.text = report.islandStatus.label
        binding.tvIslandBadge.setTextColor(report.islandStatus.badgeColor)
        binding.tvIslandDeviceDetails.text = "${report.manufacturer} ${report.model} • Android ${report.androidVersion}"
        binding.tvIslandSubtitle.text = report.detailsEnglish

        updateSyncSummary()
    }

    private fun setupListeners() {
        // Origin Island Master Switch
        binding.switchOriginIsland.setOnCheckedChangeListener { _, isChecked ->
            settings.isOriginIslandEnabled = isChecked
            ZaraInterfaceStateManager.syncInterfaces(this)
            updateSyncSummary()
        }

        binding.switchIslandTaskProgress.setOnCheckedChangeListener { _, isChecked ->
            settings.isIslandShowTaskProgress = isChecked
        }

        binding.switchIslandMusic.setOnCheckedChangeListener { _, isChecked ->
            settings.isIslandMusicEnabled = isChecked
        }

        // Reset Island Button
        binding.btnResetIsland.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Reset Origin Island")
                .setMessage("Reset all Vivo Origin Island settings back to defaults?")
                .setPositiveButton("Reset") { _, _ ->
                    settings.resetIslandSettings()
                    ZaraInterfaceStateManager.syncInterfaces(this)
                    setupUI()
                    Toast.makeText(this, "Origin Island settings reset to defaults.", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun updateSyncSummary() {
        val islandOn = settings.isOriginIslandEnabled
        val summary = if (islandOn) {
            "✓ Vivo Origin Island is Active: Real-time capsule notifications, task progress, and voice status are synchronized with ZARA AI."
        } else {
            "Vivo Origin Island is Disabled. ZARA AI will run in background / in-app only."
        }
        binding.tvDualSyncSummary.text = summary
    }
}
