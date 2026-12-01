package com.aura.aura_ui.island

import android.content.Context
import com.aura.aura_ui.zara.ZaraConfigStore

/**
 * Controller singleton for native Vivo Origin Island (Vivo / OriginOS 6 / Android 16 API 36).
 * Bridges state changes atomically to the Origin Island capsule and Promoted Ongoing Notification.
 */
object OriginIslandController {

    fun updateVoiceState(context: Context, state: MohanNotificationManager.State, detail: String? = null) {
        if (!ZaraConfigStore.isOriginIslandEnabled(context)) return
        MohanNotificationManager.updateNotification(
            context = context,
            state = state,
            detail = detail,
            isStandby = false,
        )
    }

    fun startListening(context: Context, detail: String? = null) {
        updateVoiceState(context, MohanNotificationManager.State.LISTENING, detail)
    }

    fun startThinking(context: Context, detail: String? = null) {
        updateVoiceState(context, MohanNotificationManager.State.THINKING, detail)
    }

    fun startSpeaking(context: Context, detail: String? = null) {
        updateVoiceState(context, MohanNotificationManager.State.SPEAKING, detail)
    }

    fun setStandby(context: Context) {
        if (!ZaraConfigStore.isOriginIslandEnabled(context)) {
            cancel(context)
            return
        }
        MohanNotificationManager.updateNotification(
            context = context,
            state = MohanNotificationManager.State.IDLE,
            isStandby = true,
        )
    }

    fun updateMusicState(context: Context, trackTitle: String, artist: String?, isPlaying: Boolean) {
        if (!ZaraConfigStore.isOriginIslandEnabled(context)) return
        MohanNotificationManager.updateNotification(
            context = context,
            isMedia = true,
            mediaTitle = trackTitle,
            mediaArtist = artist,
            isPlaying = isPlaying,
        )
    }

    fun cancel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager ?: return
        nm.cancel(MohanNotificationManager.NOTIFICATION_ID)
    }
}
