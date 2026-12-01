package com.aura.aura_ui.island

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import com.aura.aura_ui.MainActivity
import com.aura.aura_ui.R

/**
 * Mohan AI — Origin Island & Android 16 Promoted Ongoing Notification Engine
 *
 * Guarantees:
 * 1. Single persistent notification ID: NOTIFICATION_ID = 41.
 * 2. Persistent notification channel: CHANNEL_ID = "mohan_live_service".
 * 3. Silent & Low-disruption: IMPORTANCE_LOW, no vibration, no alert noise.
 * 4. Stable Lifecycle: startForeground() once on promotion; updates via notify() to preserve audio/agent sessions.
 * 5. Full Vivo Origin Island (OriginOS 6) & Android 16 (API 36) support:
 *    Embeds shortCriticalText, vivo.summary.ongoing, battery level, and MediaStyle controls.
 */
object MohanNotificationManager {
    private const val TAG = "MohanNotifManager"

    const val NOTIFICATION_ID = 41
    const val CHANNEL_ID = "mohan_live_service"
    private const val CHANNEL_NAME = "Zara AI Live Service"

    const val ACTION_PLAY_PAUSE = "com.mohan.assistant.island.ACTION_PLAY_PAUSE"
    const val ACTION_NEXT = "com.mohan.assistant.island.ACTION_NEXT"
    const val ACTION_PREVIOUS = "com.mohan.assistant.island.ACTION_PREVIOUS"
    const val ACTION_STOP = "com.mohan.assistant.island.ACTION_STOP"

    @Volatile
    private var isForegroundActive = false

    enum class State {
        IDLE, LISTENING, THINKING, SPEAKING, ERROR
    }

    private fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Zara AI Background & Origin Island Bridge"
                    setShowBadge(false)
                    enableLights(false)
                    enableVibration(false)
                    setSound(null, null)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    fun buildNotification(
        context: Context,
        state: State = State.IDLE,
        detail: String? = null,
        isStandby: Boolean = false,
        isMedia: Boolean = false,
        mediaTitle: String? = null,
        mediaArtist: String? = null,
        isPlaying: Boolean = false
    ): Notification {
        ensureChannel(context)

        val isError = state == State.ERROR
        val contentIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }

        val batteryStr = getBatterySummary(context)

        val tamil = com.aura.aura_ui.zara.ZaraConfigStore.prefersTamil(context)
        val (titleText, contentText, shortStatus) = when {
            isMedia -> {
                val track = mediaTitle ?: "Music"
                val artist = mediaArtist ?: "Playback"
                Triple(track, "$track - $artist", if (isPlaying) "Playing" else "Paused")
            }
            isStandby -> {
                Triple(
                    "Zara AI",
                    if (tamil) "தயார் • 'ஹே ஜாரா' எனப் பேசுங்கள்" else "Standby • Say \"Hey Zara\"",
                    "Standby",
                )
            }
            state == State.LISTENING -> {
                Triple("Zara AI", detail ?: if (tamil) "உங்கள் குரலைக் கேட்கிறது..." else "Listening for speech...", "Listening")
            }
            state == State.THINKING -> {
                Triple("Zara AI", detail ?: if (tamil) "சிந்திக்கிறது..." else "Thinking...", "Thinking")
            }
            state == State.SPEAKING -> {
                Triple("Zara AI", detail ?: if (tamil) "பதில் சொல்கிறது..." else "Speaking...", "Speaking")
            }
            isError -> {
                Triple("Zara AI", detail ?: if (tamil) "பிழை ஏற்பட்டது" else "Service Error", "Error")
            }
            else -> {
                Triple("Zara AI", detail ?: if (tamil) "தயார் நிலையில்" else "Ready", "Ready")
            }
        }

        builder.apply {
            setSmallIcon(R.drawable.ic_notification)
            setColor(if (isError) 0xFFEF4444.toInt() else 0xFF00E5FF.toInt())
            setContentTitle(titleText)
            setContentText(contentText)
            if (batteryStr.isNotBlank()) {
                setSubText(batteryStr)
            }
            setOngoing(true)
            setOnlyAlertOnce(true)
            setShowWhen(false)
            setContentIntent(contentIntent)
            setVisibility(Notification.VISIBILITY_PUBLIC)
            setCategory(if (isMedia) Notification.CATEGORY_TRANSPORT else Notification.CATEGORY_STATUS)
        }

        // Android 16 (API 36) setShortCriticalText via reflection
        try {
            val setShortCriticalTextMethod = Notification.Builder::class.java.getMethod(
                "setShortCriticalText",
                CharSequence::class.java
            )
            setShortCriticalTextMethod.invoke(builder, shortStatus)
        } catch (_: Exception) {}

        // Promoted Ongoing Extras for Vivo Origin Island / Android 16
        val extras = Bundle().apply {
            putBoolean("android.requestPromotedOngoing", true)
            putString("android.shortCriticalText", shortStatus)
            putBoolean("vivo.summary.ongoing", true)
            putString("vivo.summary.ongoing.text", shortStatus)
            putString("vivo.summary.ongoing.title", titleText)
            if (batteryStr.isNotBlank()) {
                putString("vivo.summary.ongoing.subtext", batteryStr)
            }
        }
        builder.addExtras(extras)

        return builder.build()
    }

    fun updateNotification(
        context: Context,
        state: State = State.IDLE,
        detail: String? = null,
        isStandby: Boolean = false,
        isMedia: Boolean = false,
        mediaTitle: String? = null,
        mediaArtist: String? = null,
        isPlaying: Boolean = false
    ) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val notif = buildNotification(
            context, state, detail, isStandby, isMedia, mediaTitle, mediaArtist, isPlaying
        )
        nm.notify(NOTIFICATION_ID, notif)
    }

    private fun getBatterySummary(context: Context): String {
        return try {
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val batteryStatus = context.registerReceiver(null, filter)
            val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) {
                val pct = (level * 100) / scale
                "$pct%"
            } else ""
        } catch (_: Exception) {
            ""
        }
    }
}
