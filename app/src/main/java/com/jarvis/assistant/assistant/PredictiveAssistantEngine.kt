package com.jarvis.assistant.assistant

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.notification.NotificationRepository
import com.jarvis.assistant.organizer.DailyBriefingManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Calendar

/**
 * ZARA AI v5.8 — Predictive AI Assistant
 *
 * Evaluates authorized device state (calendar, reminders, notifications, battery, time of day)
 * to anticipate user needs and generate explainable, proactive recommendations in natural Tamil & English.
 */
object PredictiveAssistantEngine {

    private const val TAG = "PredictiveAssistant"

    data class PredictiveSuggestion(
        val id: String,
        val type: SuggestionType,
        val suggestionTamil: String,
        val suggestionEnglish: String,
        val explanationTamil: String,
        val explanationEnglish: String,
        val actionableIntent: String? = null,
        val priority: Int = 1 // 1=High, 2=Medium, 3=Low
    )

    enum class SuggestionType {
        BATTERY_LOW,
        SCHEDULING_CONFLICT,
        UPCOMING_MEETING,
        PENDING_TASKS,
        UNREAD_MESSAGES,
        QUIET_HOURS_ADVISORY
    }

    /**
     * Gathers all proactive suggestions based on current context.
     */
    suspend fun evaluateSuggestions(context: Context): List<PredictiveSuggestion> = withContext(Dispatchers.IO) {
        val prefs = (context.applicationContext as? JarvisApp)?.preferences
            ?: JarvisApp.instance.preferences

        if (!prefs.isPredictiveAssistantEnabled) {
            Log.d(TAG, "Predictive Assistant is disabled by user.")
            return@withContext emptyList()
        }

        val suggestions = mutableListOf<PredictiveSuggestion>()

        // 1. Battery check (< 20% and not charging)
        checkBattery(context)?.let { suggestions.add(it) }

        // 2. Upcoming meetings and calendar conflicts
        checkCalendarAndTasks(context, suggestions)

        // 3. Unread high-priority notifications
        checkUnreadNotifications(context)?.let { suggestions.add(it) }

        suggestions.sortBy { it.priority }
        suggestions
    }

    private fun checkBattery(context: Context): PredictiveSuggestion? {
        return try {
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            val batteryStatus = context.registerReceiver(null, filter) ?: return null
            val level = batteryStatus.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = batteryStatus.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val status = batteryStatus.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL

            val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
            if (pct in 1..20 && !isCharging) {
                PredictiveSuggestion(
                    id = "battery_low_$pct",
                    type = SuggestionType.BATTERY_LOW,
                    suggestionTamil = "உங்கள் பேட்டரி $pct% ஆக குறைந்துள்ளது. Power Saving mode ஆன் செய்யட்டுமா அல்லது சார்ஜரை இணைக்கவா?",
                    suggestionEnglish = "Your battery is down to $pct%. Would you like me to turn on Power Saving Mode?",
                    explanationTamil = "சார்ஜ் குறைவாக இருப்பதால் பேட்டரி தீர்ந்துவிட வாய்ப்புள்ளது.",
                    explanationEnglish = "Battery level is below 20% and the device is not currently charging.",
                    priority = 1
                )
            } else null
        } catch (e: Exception) {
            null
        }
    }

    private suspend fun checkCalendarAndTasks(context: Context, outList: MutableList<PredictiveSuggestion>) {
        try {
            val taskManager = com.jarvis.assistant.organizer.TaskManager(context)
            val tasks = taskManager.getPendingTasks()

            if (tasks.isNotEmpty()) {
                val highPriority = tasks.filter { it.priority.equals("HIGH", ignoreCase = true) }
                val targetCount = if (highPriority.isNotEmpty()) highPriority.size else tasks.size
                outList.add(
                    PredictiveSuggestion(
                        id = "pending_tasks_$targetCount",
                        type = SuggestionType.PENDING_TASKS,
                        suggestionTamil = "இன்று உங்களுக்கு $targetCount பணிகள் நிலுவையில் உள்ளன. அவற்றை சரிபார்க்கட்டுமா?",
                        suggestionEnglish = "You have $targetCount pending tasks for today. Would you like to review them?",
                        explanationTamil = "முக்கியமான பணிகள் இன்னும் முடிக்கப்படாமல் உள்ளன.",
                        explanationEnglish = "You have uncompleted tasks scheduled in your task list.",
                        priority = 2
                    )
                )
            }

            // Calendar events
            if (com.jarvis.assistant.organizer.CalendarManager.hasCalendarPermission(context)) {
                val now = System.currentTimeMillis()
                val calendarEvents = com.jarvis.assistant.organizer.CalendarManager.getTodayEvents(context)
                    .filter { it.endMs > now }
                    .sortedBy { it.startMs }

                if (calendarEvents.size >= 2) {
                    // Check conflict: overlapping start times
                    for (i in 0 until calendarEvents.size - 1) {
                        val e1 = calendarEvents[i]
                        val e2 = calendarEvents[i + 1]
                        if (Math.abs(e1.startMs - e2.startMs) < 30 * 60 * 1000L || (e1.endMs > e2.startMs)) {
                            outList.add(
                                PredictiveSuggestion(
                                    id = "conflict_${e1.id}_${e2.id}",
                                    type = SuggestionType.SCHEDULING_CONFLICT,
                                    suggestionTamil = "கவனம்: '${e1.title}' மற்றும் '${e2.title}' ஆகிய இரண்டும் ஒரே நேரத்தில் பதிவாகியுள்ளன. ஒன்றை மாற்றியமைக்கவா?",
                                    suggestionEnglish = "Notice: '${e1.title}' and '${e2.title}' overlap at almost the same time. Would you like to reschedule one?",
                                    explanationTamil = "கால அட்டவணையில் இரண்டு நிகழ்வுகள் ஒரே நேரத்தில் மோதுகின்றன.",
                                    explanationEnglish = "Two scheduled calendar events have overlapping start times.",
                                    priority = 1
                                )
                            )
                            break
                        }
                    }
                } else if (calendarEvents.size == 1) {
                    val nextEvent = calendarEvents.first()
                    val minutesUntil = ((nextEvent.startMs - now) / 60000L).coerceAtLeast(0)
                    if (minutesUntil in 5..35) {
                        outList.add(
                            PredictiveSuggestion(
                                id = "upcoming_event_${nextEvent.id}",
                                type = SuggestionType.UPCOMING_MEETING,
                                suggestionTamil = "இன்னும் $minutesUntil நிமிடங்களில் '${nextEvent.title}' மீட்டிங் உள்ளது. போனை வைப்ரேட் அல்லது Silent-ல் வைக்கவா?",
                                suggestionEnglish = "'${nextEvent.title}' starts in $minutesUntil minutes. Shall I mute or vibrate your phone?",
                                explanationTamil = "அடுத்த 30 நிமிடத்திற்குள் உங்களுக்கு காலண்டர் மீட்டிங் உள்ளது.",
                                explanationEnglish = "You have a meeting starting within 30 minutes.",
                                priority = 2
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error checking calendar/tasks: ${e.message}")
        }
    }

    private fun checkUnreadNotifications(context: Context): PredictiveSuggestion? {
        return try {
            val active = NotificationRepository.getActiveList()
            val highPriority = active.filter { it.canReply || it.packageName.contains("whatsapp") || it.packageName.contains("messaging") }
            if (highPriority.size >= 2) {
                PredictiveSuggestion(
                    id = "unread_notifs_${highPriority.size}",
                    type = SuggestionType.UNREAD_MESSAGES,
                    suggestionTamil = "உங்களுக்கு ${highPriority.size} புதிய முக்கியமான வாட்ஸ்அப் / மெசேஜ்கள் வந்துள்ளன. வாசிக்கட்டுமா?",
                    suggestionEnglish = "You have ${highPriority.size} unread priority messages. Would you like me to read them?",
                    explanationTamil = "பதில் அளிக்கப்படாத புதிய செய்திகள் காத்திருக்கின்றன.",
                    explanationEnglish = "You have pending unread direct communications from contacts.",
                    priority = 2
                )
            } else null
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Formats recommendations as a spoken text string for Gemini Live tools or briefings.
     */
    suspend fun getSpokenSuggestions(context: Context, isTamil: Boolean): String {
        val list = evaluateSuggestions(context)
        if (list.isEmpty()) {
            return if (isTamil) "தற்போது எந்தவித உடனடி பரிந்துரைகளும் தேவையில்லை. உங்கள் நாள் சீராக உள்ளது."
            else "Everything is running smoothly right now. No urgent suggestions."
        }

        val top = list.first()
        return if (isTamil) top.suggestionTamil else top.suggestionEnglish
    }
}
