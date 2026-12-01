package com.jarvis.assistant.dualinterface

import android.content.Context
import android.os.Build
import android.util.Log
import com.jarvis.assistant.island.NativeIslandDetector
import com.jarvis.assistant.island.NativeIslandPlatform

/**
 * ZARA AI — Device Compatibility Manager
 *
 * Performs runtime inspection of hardware, OEM firmware, and system features to classify
 * Island and Living Buddy support levels honestly without false claims or undocumented hacks.
 */
object DeviceCompatibilityManager {
    private const val TAG = "DeviceCompatManager"

    enum class IslandCompatibilityStatus(val label: String, val badgeColor: Int) {
        NATIVE_SUPPORTED("NATIVE SUPPORTED", 0xFF10B981.toInt()),              // Emerald Green
        ANDROID_FALLBACK_SUPPORTED("ANDROID FALLBACK", 0xFF3B82F6.toInt()),     // Blue
        IN_APP_ONLY("IN-APP ONLY", 0xFFF59E0B.toInt()),                        // Amber
        UNSUPPORTED("UNSUPPORTED", 0xFFEF4444.toInt()),                        // Red
        UNKNOWN("UNKNOWN", 0xFF6B7280.toInt())                                 // Gray
    }

    data class CompatibilityReport(
        val islandStatus: IslandCompatibilityStatus,
        val buddySupported: Boolean,
        val manufacturer: String,
        val brand: String,
        val model: String,
        val androidVersion: Int,
        val osVersion: String,
        val detailsEnglish: String,
        val detailsTamil: String
    )

    @Volatile
    private var cachedReport: CompatibilityReport? = null

    fun inspect(context: Context): CompatibilityReport {
        cachedReport?.let { return it }

        val islandInfo = NativeIslandDetector.detect(context)
        val mfr = Build.MANUFACTURER.orEmpty()
        val brand = Build.BRAND.orEmpty()
        val model = Build.MODEL.orEmpty()
        val sdkInt = Build.VERSION.SDK_INT

        val islandStatus = when {
            islandInfo.isSupported && islandInfo.platform == NativeIslandPlatform.VIVO_ORIGIN_ISLAND -> {
                IslandCompatibilityStatus.NATIVE_SUPPORTED
            }
            islandInfo.isSupported -> {
                IslandCompatibilityStatus.ANDROID_FALLBACK_SUPPORTED
            }
            sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                // Android 14+ supports promoted ongoing notifications fallback
                IslandCompatibilityStatus.ANDROID_FALLBACK_SUPPORTED
            }
            sdkInt >= Build.VERSION_CODES.O -> {
                IslandCompatibilityStatus.IN_APP_ONLY
            }
            else -> {
                IslandCompatibilityStatus.UNSUPPORTED
            }
        }

        // Living Buddy requires SYSTEM_ALERT_WINDOW support (available Android 6.0+)
        val buddySupported = sdkInt >= Build.VERSION_CODES.M

        val detailsEn = when (islandStatus) {
            IslandCompatibilityStatus.NATIVE_SUPPORTED ->
                "Native Vivo Origin Island & SuperX compositor verified on $mfr $model (OriginOS / Android $sdkInt)."
            IslandCompatibilityStatus.ANDROID_FALLBACK_SUPPORTED ->
                "Promoted ongoing notification fallback active on $mfr $model (Android $sdkInt). Native OEM island unavailable."
            IslandCompatibilityStatus.IN_APP_ONLY ->
                "Standard Android notification active on $mfr $model. Native island not supported."
            IslandCompatibilityStatus.UNSUPPORTED ->
                "Origin Island is not supported on this firmware version."
            IslandCompatibilityStatus.UNKNOWN ->
                "Device capability evaluation in progress."
        }

        val detailsTa = when (islandStatus) {
            IslandCompatibilityStatus.NATIVE_SUPPORTED ->
                "Vivo T5 Pro / OriginOS 6 நேட்டிவ் ஆர்ஜின் ஐலேண்ட் வெற்றிகரமாக உறுதிப்படுத்தப்பட்டது."
            IslandCompatibilityStatus.ANDROID_FALLBACK_SUPPORTED ->
                "Android standard notification முறை இயக்கத்தில் உள்ளது. நேட்டிவ் ஐலேண்ட் கிடைக்கவில்லை."
            IslandCompatibilityStatus.IN_APP_ONLY ->
                "இந்த சாதனத்தில் நேரடி அறிவிப்புகள் மட்டுமே செயல்படும்."
            IslandCompatibilityStatus.UNSUPPORTED ->
                "இந்த ஆண்ட்ராய்டு பதிப்பில் ஐலேண்ட் வசதி ஆதரிக்கப்படவில்லை."
            IslandCompatibilityStatus.UNKNOWN ->
                "சாதன சோதனை நடைபெறுகிறது."
        }

        val report = CompatibilityReport(
            islandStatus = islandStatus,
            buddySupported = buddySupported,
            manufacturer = mfr,
            brand = brand,
            model = model,
            androidVersion = sdkInt,
            osVersion = islandInfo.osVersion,
            detailsEnglish = detailsEn,
            detailsTamil = detailsTa
        )

        Log.i(TAG, "Compatibility Report: Island=${report.islandStatus}, Buddy=${report.buddySupported}, Device=$mfr $model")
        cachedReport = report
        return report
    }

    fun isNativeVivoOriginIsland(context: Context): Boolean {
        return inspect(context).islandStatus == IslandCompatibilityStatus.NATIVE_SUPPORTED
    }
}
