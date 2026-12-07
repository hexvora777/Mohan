package com.aura.aura_ui.zara.call

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.aura.aura_ui.R
import com.aura.aura_ui.compat.ForegroundServiceCompat
import com.aura.aura_ui.compat.ForegroundTypePolicy

/**
 * Ongoing foreground service backing ZARA AI live cellular calls & CallStyle notifications
 * (provides full-screen lockscreen call UI + permanent one-tap "Take Over" & "End Call" controls).
 */
class ZaraCallService : Service() {

    companion object {
        private const val TAG = "ZaraCallService"
        private const val CHANNEL_ACTIVE = "zara_active_call_v1"
        private const val CHANNEL_SUMMARY = "zara_call_summary_v1"
        private const val NOTIF_ACTIVE_ID = 4401
        private const val NOTIF_SUMMARY_BASE = 4500

        const val ACTION_START_OR_UPDATE = "com.aura.aura_ui.zara.call.START_OR_UPDATE"
        const val ACTION_ANSWER_MANUAL = "com.aura.aura_ui.zara.call.ANSWER_MANUAL"
        const val ACTION_DECLINE = "com.aura.aura_ui.zara.call.DECLINE"
        const val ACTION_TAKE_OVER = "com.aura.aura_ui.zara.call.TAKE_OVER"
        const val ACTION_END_CALL = "com.aura.aura_ui.zara.call.END_CALL"
        const val ACTION_DISABLE_AI_CURRENT = "com.aura.aura_ui.zara.call.DISABLE_AI_CURRENT"

        fun startForCall(context: Context) {
            val intent = Intent(context.applicationContext, ZaraCallService::class.java).apply {
                action = ACTION_START_OR_UPDATE
            }
            ForegroundServiceCompat.startSafely(context.applicationContext, intent)
        }

        fun updateNotification(context: Context) {
            val nm = context.applicationContext.getSystemService(NotificationManager::class.java) ?: return
            ensureChannels(context.applicationContext, nm)
            nm.notify(NOTIF_ACTIVE_ID, buildCallNotification(context.applicationContext))
        }

        fun stopService(context: Context) {
            val app = context.applicationContext
            runCatching { app.stopService(Intent(app, ZaraCallService::class.java)) }
            runCatching {
                app.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ACTIVE_ID)
            }
        }

        fun postCallSummaryNotification(context: Context, record: CallSummaryRecord) {
            val app = context.applicationContext
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val nm = app.getSystemService(NotificationManager::class.java) ?: return
            ensureChannels(app, nm)
            val title = if (record.urgency.contains("Fraud", ignoreCase = true)) {
                "ZARA Call Alert: ${record.callerName} (Suspected Fraud)"
            } else {
                "Call Summary: ${record.callerName}"
            }
            val body = buildString {
                append("${record.purpose} · ${record.detectedLanguage} · ${record.durationSeconds}s")
                record.messageCaptured?.takeIf { it.isNotBlank() }?.let { append("\nMessage: ${it.take(140)}") }
            }
            val openAppIntent = PendingIntent.getActivity(
                app,
                4510,
                Intent(app, com.aura.aura_ui.MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val n = NotificationCompat.Builder(app, CHANNEL_SUMMARY)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setContentIntent(openAppIntent)
                .build()
            nm.notify(NOTIF_SUMMARY_BASE + (record.callId.hashCode() and 0xFF), n)
        }

        private fun ensureChannels(context: Context, nm: NotificationManager) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            if (nm.getNotificationChannel(CHANNEL_ACTIVE) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ACTIVE, "ZARA Active Phone Calls", NotificationManager.IMPORTANCE_HIGH).apply {
                        description = "Live phone call status and Human Takeover controls"
                        setShowBadge(false)
                    },
                )
            }
            if (nm.getNotificationChannel(CHANNEL_SUMMARY) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_SUMMARY, "ZARA AI Call Summaries", NotificationManager.IMPORTANCE_DEFAULT).apply {
                        description = "Post-call AI summaries and urgent callback alerts"
                    },
                )
            }
        }

        private fun actionPendingIntent(context: Context, reqCode: Int, action: String): PendingIntent =
            PendingIntent.getService(
                context,
                reqCode,
                Intent(context, ZaraCallService::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        private fun buildCallNotification(context: Context): Notification {
            val snap = ZaraCallSessionManager.session.value
            val callerTitle = snap.callerName.ifBlank { snap.callerNumber.ifBlank { "Incoming Call" } }
            val person = Person.Builder().setName(callerTitle).setImportant(true).build()
            val fullScreenPi = PendingIntent.getActivity(
                context,
                4402,
                Intent(context, ZaraInCallActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val isRinging = snap.state in setOf(
                CallSessionState.INCOMING,
                CallSessionState.IDENTIFYING,
                CallSessionState.WAITING_TO_ANSWER,
            )

            val style = if (isRinging) {
                NotificationCompat.CallStyle.forIncomingCall(
                    person,
                    actionPendingIntent(context, 4403, ACTION_DECLINE),
                    actionPendingIntent(context, 4404, ACTION_ANSWER_MANUAL),
                )
            } else {
                NotificationCompat.CallStyle.forOngoingCall(
                    person,
                    actionPendingIntent(context, 4405, ACTION_END_CALL),
                )
            }

            val builder = NotificationCompat.Builder(context, CHANNEL_ACTIVE)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(callerTitle)
                .setContentText(snap.statusNote.ifBlank { "ZARA AI Call Assistant" })
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setOngoing(true)
                .setContentIntent(fullScreenPi)
                .setFullScreenIntent(fullScreenPi, true)
                .setStyle(style)

            if (!isRinging && snap.aiActiveForCall && !snap.humanTakeover) {
                builder.addAction(
                    0,
                    "Take Over",
                    actionPendingIntent(context, 4406, ACTION_TAKE_OVER),
                )
            } else if (isRinging && snap.aiActiveForCall) {
                builder.addAction(
                    0,
                    "Disable AI",
                    actionPendingIntent(context, 4407, ACTION_DISABLE_AI_CURRENT),
                )
            }
            return builder.build()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_ANSWER_MANUAL -> ZaraCallSessionManager.answerManually(applicationContext)
            ACTION_DECLINE -> ZaraCallSessionManager.rejectCall(applicationContext)
            ACTION_TAKE_OVER -> ZaraCallSessionManager.takeOverCall(applicationContext, "notification")
            ACTION_DISABLE_AI_CURRENT -> ZaraCallSessionManager.disableAiForCurrentCall(applicationContext)
            ACTION_END_CALL -> ZaraCallSessionManager.endCall()
        }

        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null) ensureChannels(applicationContext, nm)
        val notif = buildCallNotification(applicationContext)

        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val declared = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        val safeType = ForegroundTypePolicy.resolve(declared, micGranted, Build.VERSION.SDK_INT)
        runCatching {
            ServiceCompat.startForeground(this, NOTIF_ACTIVE_ID, notif, safeType)
        }.onFailure { err ->
            Log.w(TAG, "phoneCall FGS failed ($err); trying specialUse fallback")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                runCatching {
                    ServiceCompat.startForeground(this, NOTIF_ACTIVE_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                }.onFailure { Log.e(TAG, "Fallback FGS start failed: ${it.message}") }
            }
        }
        return START_NOT_STICKY
    }
}
