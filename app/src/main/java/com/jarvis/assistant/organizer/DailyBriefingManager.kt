package com.jarvis.assistant.organizer

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.notification.NotificationRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DailyBriefingManager(
    private val context: Context,
    private val notesManager: NotesManager,
    private val reminderManager: ReminderManager,
    private val taskManager: TaskManager
) {
    suspend fun getDailyBriefing(language: String): String = withContext(Dispatchers.IO) {
        val prefs = (context.applicationContext as? JarvisApp)?.preferences
            ?: JarvisApp.instance.preferences

        val isTamil = language.contains("Tamil", ignoreCase = true) ||
                language.contains("தமிழ்") ||
                prefs.language.contains("Tamil", ignoreCase = true)

        if (!prefs.isDailyBriefingEnabled) {
            return@withContext if (isTamil) {
                "தினசரி சுருக்கம் (Daily Briefing) அமைப்புகளில் முடக்கப்பட்டுள்ளது."
            } else {
                "Daily briefing is currently disabled in Settings."
            }
        }

        // Verified Metrics
        val tasks = taskManager.getPendingTasks()
        val reminders = reminderManager.getPendingReminders()
        val recentNotes = notesManager.getAllNotes().take(3)
        val calendarEvents = CalendarManager.getTodayEvents(context)
        val todayStr = SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(Date())

        // Battery check
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: 50
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else 50
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val isLowBattery = batteryPct <= 20 && !isCharging

        // Unread priority notifications
        val unreadNotifs = NotificationRepository.getUnreadList().filter { !it.isSuppressed }

        if (isTamil) {
            val sb = StringBuilder()
            val userName = prefs.userName.ifBlank { "Mohanraj" }
            sb.append("வணக்கம் $userName! இன்றைய ($todayStr) முக்கிய சுருக்கம்:\n\n")

            if (isLowBattery) {
                sb.append("🔋 பேட்டரி எச்சரிக்கை: பேட்டரி $batteryPct% மட்டுமே உள்ளது. சார்ஜரை இணைக்கவும்.\n\n")
            }

            if (calendarEvents.isNotEmpty()) {
                sb.append("📅 இன்றைய கேலெண்டர் நிகழ்வுகள் (${calendarEvents.size}):\n")
                calendarEvents.forEachIndexed { i, ev ->
                    sb.append("${i + 1}. ${ev.title} (${ev.formattedTimeRange})\n")
                }
                sb.append("\n")
            } else {
                sb.append("📅 இன்று கேலெண்டர் நிகழ்வுகள் எதுவும் இல்லை.\n\n")
            }

            if (tasks.isNotEmpty()) {
                sb.append("📋 நிலுவையில் உள்ள பணிகள் (${tasks.size}):\n")
                tasks.forEachIndexed { i, t -> sb.append("${i + 1}. ${t.title} [${t.priority}]\n") }
                sb.append("\n")
            } else {
                sb.append("📋 இன்றைய பணிகள் அனைத்தும் முடிக்கப்பட்டுவிட்டன.\n\n")
            }

            if (reminders.isNotEmpty()) {
                sb.append("⏰ வரவிருக்கும் நினைவூட்டல்கள்:\n")
                reminders.forEachIndexed { i, r ->
                    val time = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(r.triggerTimeMs))
                    sb.append("${i + 1}. ${r.title} - $time\n")
                }
                sb.append("\n")
            }

            if (unreadNotifs.isNotEmpty()) {
                sb.append("📩 வாசிக்கப்படாத முக்கிய அறிவிப்புகள் (${unreadNotifs.size}):\n")
                unreadNotifs.take(3).forEach { n ->
                    val sender = n.sender.ifBlank { n.appName }
                    sb.append("• ${n.appName} ($sender): ${n.text.take(60)}\n")
                }
                sb.append("\n")
            }

            if (recentNotes.isNotEmpty()) {
                sb.append("📝 சமீபத்திய குறிப்புகள்:\n")
                recentNotes.forEach { n -> sb.append("• ${n.title}: ${n.content.take(50)}\n") }
            }
            sb.toString().trim()
        } else {
            val sb = StringBuilder()
            val userName = prefs.userName.ifBlank { "Mohanraj" }
            sb.append("Good day $userName! Here is your daily summary for $todayStr:\n\n")

            if (isLowBattery) {
                sb.append("🔋 Battery Alert: Battery is at $batteryPct%. Please connect your charger.\n\n")
            }

            if (calendarEvents.isNotEmpty()) {
                sb.append("📅 Today's Calendar Schedule (${calendarEvents.size}):\n")
                calendarEvents.forEachIndexed { i, ev ->
                    sb.append("${i + 1}. ${ev.title} (${ev.formattedTimeRange})\n")
                }
                sb.append("\n")
            } else {
                sb.append("📅 No calendar events scheduled for today.\n\n")
            }

            if (tasks.isNotEmpty()) {
                sb.append("📋 Pending Tasks (${tasks.size}):\n")
                tasks.forEachIndexed { i, t -> sb.append("${i + 1}. ${t.title} (${t.priority})\n") }
                sb.append("\n")
            } else {
                sb.append("📋 No pending tasks for today.\n\n")
            }

            if (reminders.isNotEmpty()) {
                sb.append("⏰ Upcoming Reminders:\n")
                reminders.forEachIndexed { i, r ->
                    val time = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(r.triggerTimeMs))
                    sb.append("${i + 1}. ${r.title} at $time\n")
                }
                sb.append("\n")
            }

            if (unreadNotifs.isNotEmpty()) {
                sb.append("📩 Unread Priority Notifications (${unreadNotifs.size}):\n")
                unreadNotifs.take(3).forEach { n ->
                    val sender = n.sender.ifBlank { n.appName }
                    sb.append("• ${n.appName} ($sender): ${n.text.take(60)}\n")
                }
                sb.append("\n")
            }

            if (recentNotes.isNotEmpty()) {
                sb.append("📝 Recent Notes:\n")
                recentNotes.forEach { n -> sb.append("• ${n.title}: ${n.content.take(60)}\n") }
            }
            sb.toString().trim()
        }
    }
}
