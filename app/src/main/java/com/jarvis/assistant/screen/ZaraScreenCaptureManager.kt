package com.jarvis.assistant.screen

import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import com.jarvis.assistant.accessibility.ZaraAccessibilityService
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.vision.ScreenCaptureManager
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ZARA AI — Screen Capture Manager
 * Coordinates screenshot acquisition across:
 * 1. Accessibility Service Hardware Buffer capture (zero-permission on Android 11+).
 * 2. MediaProjection background video/frame stream.
 */
object ZaraScreenCaptureManager {

    private const val TAG = "ZaraScreenCapture"

    fun isMediaProjectionActive(): Boolean {
        return ScreenCaptureManager.getInstance().isScreenShareActive()
    }

    suspend fun captureScreenBitmap(timeoutMs: Long = 2000L): Bitmap? {
        return withTimeoutOrNull(timeoutMs) {
            // Method 1: Check if ScreenCaptureManager has a fresh frame from MediaProjection
            val projectionMgr = ScreenCaptureManager.getInstance()
            if (projectionMgr.hasRecentFrame(1500L)) {
                val frame = projectionMgr.captureSnapshot()
                if (frame != null) {
                    Log.d(TAG, "Acquired screen bitmap via active MediaProjection stream")
                    return@withTimeoutOrNull frame
                }
            }

            // Method 2: AccessibilityService hardware screenshot (Android 11+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val jarvisA11y = JarvisAccessibilityService.instance
                if (jarvisA11y != null) {
                    val a11yBitmap = JarvisAccessibilityService.captureScreenBitmap()
                    if (a11yBitmap != null) {
                        Log.d(TAG, "Acquired screen bitmap via Accessibility Service Hardware Buffer")
                        return@withTimeoutOrNull a11yBitmap
                    }
                }
            }

            // Method 3: Fallback to any cached bitmap from MediaProjection
            val fallbackBitmap = projectionMgr.captureSnapshot()
            if (fallbackBitmap != null) {
                Log.d(TAG, "Acquired screen bitmap via MediaProjection fallback snapshot")
                return@withTimeoutOrNull fallbackBitmap
            }

            Log.w(TAG, "No screen capture mechanism currently available")
            null
        }
    }
}
