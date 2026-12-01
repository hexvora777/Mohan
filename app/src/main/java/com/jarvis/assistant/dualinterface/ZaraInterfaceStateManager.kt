package com.jarvis.assistant.dualinterface

import android.content.Context
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.data.model.ConversationState
import com.jarvis.assistant.island.OriginIslandController
import com.jarvis.assistant.island.ZaraIslandManager

/**
 * ZARA AI — Interface State Manager
 *
 * Coordinates atomic, synchronized state propagation to Vivo Origin Island.
 * Enforces:
 * - One source of truth ([ZaraSessionManager]).
 * - Synchronized transitions: Listening, Thinking, Speaking, Task Progress, Happy, Error, Sleeping.
 * - Clean system lifecycle: purely Vivo Origin Island system integration without overlay windows.
 */
object ZaraInterfaceStateManager {
    private const val TAG = "InterfaceStateManager"

    private fun getAppContext(): Context {
        return JarvisApp.instance.applicationContext
    }

    private fun getSettings(): InterfaceSettingsManager {
        return InterfaceSettingsManager(getAppContext())
    }

    /**
     * Propagates state updates to Vivo Origin Island based on settings.
     */
    fun onStateChanged(state: BuddyState, detail: String? = null) {
        val context = getAppContext()
        val settings = getSettings()

        // Vivo Origin Island update
        if (settings.isOriginIslandEnabled) {
            val convState = when (state) {
                BuddyState.IDLE, BuddyState.SLEEPING -> ConversationState.IDLE
                BuddyState.LISTENING, BuddyState.CURIOUS -> ConversationState.LISTENING
                BuddyState.THINKING, BuddyState.TASK_PROGRESS -> ConversationState.THINKING
                BuddyState.SPEAKING, BuddyState.HAPPY -> ConversationState.SPEAKING
                BuddyState.ERROR -> ConversationState.IDLE
            }

            OriginIslandController.updateVoiceState(
                context = context,
                state = convState,
                detail = detail
            )
        }
    }

    /**
     * Synchronizes real-time microphone audio levels if needed.
     */
    fun onAudioLevelChanged(level: Float) {
        // Vivo Origin Island receives state transitions via onStateChanged
    }

    /**
     * Re-evaluates settings and adjusts Vivo Origin Island accordingly.
     */
    fun syncInterfaces(context: Context) {
        val settings = InterfaceSettingsManager(context)
        val island = ZaraIslandManager.getInstance(context)

        Log.i(TAG, "Syncing interfaces: Island=${settings.isOriginIslandEnabled}")

        if (settings.isOriginIslandEnabled) {
            island.showIsland()
        } else {
            island.hideIsland()
        }
    }
}
