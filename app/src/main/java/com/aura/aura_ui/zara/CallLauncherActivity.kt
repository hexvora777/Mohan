package com.aura.aura_ui.zara

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.core.content.ContextCompat
import com.aura.aura_ui.services.startActivityAsAura

/**
 * Transparent 1-frame foreground [Activity] trampoline for reliable outgoing calls.
 *
 * Launching `Intent.ACTION_CALL` / `Intent.ACTION_DIAL` from an overlay service can be silently
 * suppressed by Android background-activity-launch (BAL) rules or hide a Dual-SIM chooser behind
 * Zara's overlay window. Jumping cleanly through this short-lived foreground activity guarantees
 * Android's system Phone / SIM-picker UI appears in front immediately.
 */
class CallLauncherActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cleanNumber = intent?.getStringExtra(EXTRA_PHONE_NUMBER)?.trim().orEmpty()
        val preferDirect = intent?.getBooleanExtra(EXTRA_DIRECT_CALL, true) ?: true

        if (cleanNumber.isEmpty()) {
            finishQuietly()
            return
        }

        val telUri = Uri.fromParts("tel", cleanNumber, null)
        val hasCallPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CALL_PHONE,
        ) == PackageManager.PERMISSION_GRANTED

        var launched = false
        if (preferDirect && hasCallPerm) {
            launched = runCatching {
                startActivity(Intent(Intent.ACTION_CALL, telUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }.onFailure { err ->
                Log.w(TAG, "ACTION_CALL failed inside CallLauncherActivity: ${err.message}")
            }.getOrDefault(false)
        }

        if (!launched) {
            runCatching {
                startActivity(Intent(Intent.ACTION_DIAL, telUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { err ->
                Log.e(TAG, "ACTION_DIAL fallback failed inside CallLauncherActivity: ${err.message}")
            }
        }

        finishQuietly()
    }

    private fun finishQuietly() {
        runCatching { finishAndRemoveTask() }.onFailure { finish() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching { overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0) }
        } else {
            @Suppress("DEPRECATION")
            runCatching { overridePendingTransition(0, 0) }
        }
    }

    companion object {
        private const val TAG = "CallLauncherActivity"
        private const val EXTRA_PHONE_NUMBER = "extra_phone_number"
        private const val EXTRA_DIRECT_CALL = "extra_direct_call"

        fun launch(context: Context, cleanNumber: String, directCall: Boolean = true): Boolean {
            val trimmed = cleanNumber.trim()
            if (trimmed.isEmpty()) return false
            return runCatching {
                val intent = Intent(context, CallLauncherActivity::class.java).apply {
                    putExtra(EXTRA_PHONE_NUMBER, trimmed)
                    putExtra(EXTRA_DIRECT_CALL, directCall)
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                            Intent.FLAG_ACTIVITY_NO_TASK_RESET or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION or
                            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                    )
                }
                context.startActivityAsAura(intent)
                true
            }.onFailure { err ->
                Log.w(TAG, "Unable to start CallLauncherActivity: ${err.message}")
            }.getOrDefault(false)
        }
    }
}
