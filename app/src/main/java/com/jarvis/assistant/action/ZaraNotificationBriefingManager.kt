package com.jarvis.assistant.action

import android.content.Context
import com.jarvis.assistant.notification.NotificationContextProvider
import com.jarvis.assistant.notification.SmartNotificationAssistant

/**
 * ZARA AI — Notification Briefing Manager
 *
 * Implements Module 13 specification for notification intelligence and briefing delivery.
 */
object ZaraNotificationBriefingManager {

    fun getSpokenBriefing(context: Context, query: String = "notifications"): String {
        return NotificationContextProvider.formatVoiceResponse(context, query)
    }

    fun hasUnreadPriorityNotifications(context: Context): Boolean {
        return SmartNotificationAssistant.getPendingSummaryText(false) != null
    }
}
