package com.jarvis.assistant.security

import android.util.Log
import com.jarvis.assistant.automation.agent.ZaraTaskStateManager
import com.jarvis.assistant.background.JarvisConversationService

/**
 * ZARA AI — Emergency Stop Mechanism
 * Provides instantaneous hardware/software kill-switch to halt all background
 * automation jobs, interrupt audio playback, and restore system safety.
 */
object ZaraEmergencyStop {

    private const val TAG = "ZaraEmergencyStop"

    fun trigger(reason: String = "User pressed Emergency Stop"): Boolean {
        Log.e(TAG, "EMERGENCY STOP TRIGGERED: $reason")

        // 1. Halt Task State Manager & running agent loops
        ZaraTaskStateManager.emergencyStop(reason)

        // 2. Interrupt audio playback immediately
        JarvisConversationService.interruptPlayback()

        return true
    }

    fun isStopped(): Boolean {
        return ZaraTaskStateManager.currentState.value.isEmergencyStopped
    }

    fun reset() {
        Log.i(TAG, "Emergency stop state cleared")
        ZaraTaskStateManager.resetToIdle()
    }
}
