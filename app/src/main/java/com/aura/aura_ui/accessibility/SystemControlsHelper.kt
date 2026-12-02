package com.aura.aura_ui.accessibility

import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.aura.aura_ui.utils.AgentLogger

class SystemControlsHelper(private val context: Context) {

    @Volatile
    private var isFlashlightOn = false

    @Volatile
    private var torchCallbackRegistered = false

    private fun ensureTorchCallback(cameraManager: CameraManager) {
        if (torchCallbackRegistered) return
        torchCallbackRegistered = true
        runCatching {
            cameraManager.registerTorchCallback(
                object : CameraManager.TorchCallback() {
                    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                        isFlashlightOn = enabled
                    }
                },
                Handler(Looper.getMainLooper()),
            )
        }
    }

    private fun ensureCanWriteSettings(): Boolean {
        if (Settings.System.canWrite(context)) return true
        runCatching {
            val intent = Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
        AgentLogger.Auto.w("WRITE_SETTINGS not granted, opening settings")
        return false
    }

    fun toggleWifi(enable: Boolean?): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                AgentLogger.Auto.d("WiFi toggle requested on Android 10+, opening connectivity panel")
                val intent = Intent(Settings.Panel.ACTION_WIFI)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return true
            }

            @Suppress("DEPRECATION")
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val ok = when (enable) {
                true -> wifiManager.setWifiEnabled(true)
                false -> wifiManager.setWifiEnabled(false)
                null -> wifiManager.setWifiEnabled(!wifiManager.isWifiEnabled)
            }
            AgentLogger.Auto.d("WiFi toggled", mapOf("enabled" to (enable?.toString() ?: "toggle"), "ok" to ok))
            ok
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error toggling WiFi", e)
            false
        }
    }

    fun toggleBluetooth(enable: Boolean?): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                AgentLogger.Auto.d("Bluetooth toggle requested on Android 13+, opening bluetooth settings")
                val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return true
            }

            @Suppress("DEPRECATION")
            val bluetoothAdapter = BluetoothAdapter.getDefaultAdapter() ?: return false

            @Suppress("DEPRECATION")
            val ok = when (enable) {
                true -> bluetoothAdapter.enable()
                false -> bluetoothAdapter.disable()
                null -> if (bluetoothAdapter.isEnabled) bluetoothAdapter.disable() else bluetoothAdapter.enable()
            }
            AgentLogger.Auto.d("Bluetooth toggled", mapOf("enabled" to (enable?.toString() ?: "toggle"), "ok" to ok))
            ok
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error toggling Bluetooth", e)
            false
        }
    }

    fun toggleFlashlight(): Boolean {
        return try {
            val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            ensureTorchCallback(cameraManager)
            val cameraId = cameraManager.cameraIdList.firstOrNull() ?: return false
            val nextState = !isFlashlightOn
            cameraManager.setTorchMode(cameraId, nextState)
            isFlashlightOn = nextState
            AgentLogger.Auto.d("Flashlight toggled", mapOf("enabled" to isFlashlightOn))
            true
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error toggling flashlight", e)
            false
        }
    }

    fun adjustVolume(direction: Int): Boolean {
        return try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager.adjustVolume(direction, AudioManager.FLAG_SHOW_UI)
            true
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error adjusting volume", e)
            false
        }
    }

    fun adjustBrightness(increase: Boolean): Boolean {
        return try {
            if (!ensureCanWriteSettings()) return false
            val resolver = context.contentResolver
            val current = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            val delta = if (increase) 32 else -32
            val newValue = (current + delta).coerceIn(10, 255)
            Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, newValue)
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error adjusting brightness", e)
            false
        }
    }

    fun setDoNotDisturb(enable: Boolean): Boolean {
        return try {
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (notificationManager.isNotificationPolicyAccessGranted) {
                val filter = if (enable) {
                    NotificationManager.INTERRUPTION_FILTER_NONE
                } else {
                    NotificationManager.INTERRUPTION_FILTER_ALL
                }
                notificationManager.setInterruptionFilter(filter)
                AgentLogger.Auto.d("Do Not Disturb set", mapOf("enabled" to enable))
                true
            } else {
                val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                AgentLogger.Auto.w("DND access not granted, opening settings")
                false
            }
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error setting Do Not Disturb", e)
            false
        }
    }

    fun toggleDoNotDisturb(): Boolean {
        return try {
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (notificationManager.isNotificationPolicyAccessGranted) {
                val currentFilter = notificationManager.currentInterruptionFilter
                val isCurrentlyEnabled = currentFilter != NotificationManager.INTERRUPTION_FILTER_ALL
                setDoNotDisturb(!isCurrentlyEnabled)
            } else {
                val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                false
            }
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error toggling Do Not Disturb", e)
            false
        }
    }

    fun setAutoRotate(enable: Boolean): Boolean {
        return try {
            if (!ensureCanWriteSettings()) return false
            Settings.System.putInt(
                context.contentResolver,
                Settings.System.ACCELEROMETER_ROTATION,
                if (enable) 1 else 0
            )
            AgentLogger.Auto.d("Auto-rotate set", mapOf("enabled" to enable))
            true
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error setting auto-rotate", e)
            false
        }
    }

    fun toggleAutoRotate(): Boolean {
        return try {
            if (!ensureCanWriteSettings()) return false
            val currentValue = Settings.System.getInt(
                context.contentResolver,
                Settings.System.ACCELEROMETER_ROTATION,
                0
            )
            setAutoRotate(currentValue == 0)
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error toggling auto-rotate", e)
            false
        }
    }

    fun openAirplaneModeSettings() {
        try {
            val intent = Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            AgentLogger.Auto.d("Opened airplane mode settings")
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error opening airplane mode settings", e)
        }
    }

    fun openBatterySaverSettings() {
        try {
            val intent = Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            AgentLogger.Auto.d("Opened battery saver settings")
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error opening battery saver settings", e)
        }
    }

    fun openDisplaySettings() {
        try {
            val intent = Intent(Settings.ACTION_DISPLAY_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            AgentLogger.Auto.d("Opened display settings")
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error opening display settings", e)
        }
    }

    fun openLocationSettings() {
        try {
            val intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            AgentLogger.Auto.d("Opened location settings")
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error opening location settings", e)
        }
    }

    fun openMobileDataSettings() {
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
            } else {
                Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            AgentLogger.Auto.d("Opened mobile data settings")
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error opening mobile data settings", e)
        }
    }

    fun openHotspotSettings() {
        try {
            val intent = Intent(Settings.ACTION_WIRELESS_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            AgentLogger.Auto.d("Opened hotspot settings")
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error opening hotspot settings", e)
        }
    }

    fun openNfcSettings() {
        try {
            val intent = Intent(Settings.ACTION_NFC_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            AgentLogger.Auto.d("Opened NFC settings")
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error opening NFC settings", e)
        }
    }

    fun openSettings() {
        try {
            val intent = Intent(Settings.ACTION_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            AgentLogger.Auto.d("Opened main settings")
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error opening settings", e)
        }
    }

    fun openWifiSettings() {
        try {
            val intent = Intent(Settings.ACTION_WIFI_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            AgentLogger.Auto.d("Opened WiFi settings")
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error opening WiFi settings", e)
        }
    }

    fun openBluetoothSettings() {
        try {
            val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            AgentLogger.Auto.d("Opened Bluetooth settings")
        } catch (e: Exception) {
            AgentLogger.Auto.e("Error opening Bluetooth settings", e)
        }
    }
}
