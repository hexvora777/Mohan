package com.aura.aura_ui.island

import android.content.Context
import android.util.Log

/**
 * Controller singleton for native Vivo Origin Island (Vivo T5 Pro / OriginOS 6 / Android 16 API 36).
 * Bridges state changes atomically to the Origin Island capsule and Promoted Ongoing Notification.
 */
object OriginIslandController {
    private const val TAG = "OriginIslandController"

    fun updateVoiceState(context: Context, state: MohanNotificationManager.State, detail: String? = null) {
        MohanNotificationManager.updateNotification(
            context = context,
            state = state,
            detail = detail,
            isStandby = false
        )
    }

    fun startListening(context: Context) {
        updateVoiceState(context, MohanNotificationManager.State.LISTENING)
    }

    fun startThinking(context: Context) {
        updateVoiceState(context, MohanNotificationManager.State.THINKING)
    }

    fun startSpeaking(context: Context) {
        updateVoiceState(context, MohanNotificationManager.State.SPEAKING)
    }

    fun setStandby(context: Context) {
        MohanNotificationManager.updateNotification(
            context = context,
            state = MohanNotificationManager.State.IDLE,
            isStandby = true
        )
    }

    fun updateMusicState(context: Context, trackTitle: String, artist: String?, isPlaying: Boolean) {
        MohanNotificationManager.updateNotification(
            context = context,
            isMedia = true,
            mediaTitle = trackTitle,
            mediaArtist = artist,
            isPlaying = isPlaying
        )
    }
}
