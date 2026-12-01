package com.jarvis.assistant.activation

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.data.model.ConversationState
import com.jarvis.assistant.organizer.CalendarManager
import com.jarvis.assistant.organizer.NotesManager
import com.jarvis.assistant.organizer.ReminderManager
import com.jarvis.assistant.organizer.TaskManager
import com.jarvis.assistant.notification.NotificationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * ZARA AI v5.7 — Intelligent Activation & Context-Aware Companion Engine
 *
 * Implements:
 * - Wake-word & manual activation handler.
 * - Time-based greeting (Morning, Afternoon, Evening, Night).
 * - Welcome-back experience (adaptive response if activated recently < 3 minutes).
 * - Session restoration & duplicate activation prevention (unique event ID).
 * - Reconnection recovery (NEVER repeats greeting on network blips/reconnects).
 * - Context-aware greeting using only verified device metrics (battery, calendar, notifications, tasks).
 * - Absolute Truthfulness: Zero hallucination of device states, events, or unread messages.
 * - Pure Gemini Live Native Neural Voice dispatch (Aoede / Puck).
 */
object IntelligentActivationEngine {

    private const val TAG = "ActivationEngine"

    enum class ActivationTrigger {
        WAKE_WORD,           // Spoke "Hey Zara"
        MANUAL_MIC_TAP,      // Tapped mic orb in UI
        APP_OPEN,            // Opened Zara assistant
        NOTIFICATION_ACTION, // Tapped notification button
        RECONNECTION         // Network reconnect (No greeting)
    }

    data class ActivationEvent(
        val eventId: String = UUID.randomUUID().toString(),
        val trigger: ActivationTrigger,
        val timestamp: Long = System.currentTimeMillis(),
        var isHandled: Boolean = false
    )

    private var activeEvent: ActivationEvent? = null
    private var lastActivationTimeMs: Long = 0L
    private var hasSpokenGreetingInCurrentSession: Boolean = false
    private val scope = CoroutineScope(Dispatchers.Main)

    /**
     * Entrypoint for initiating a Zara activation.
     * Guarantees duplicate prevention and triggers session startup.
     */
    fun onActivationRequested(
        context: Context,
        trigger: ActivationTrigger,
        pendingCommand: String? = null
    ): ActivationEvent? {
        val now = System.currentTimeMillis()
        // Deduplicate rapid triggers (< 1200ms) with same trigger
        if (now - lastActivationTimeMs < 1200L && activeEvent?.trigger == trigger) {
            Log.d(TAG, "Duplicate activation suppressed within debounce window: $trigger")
            return null
        }
        lastActivationTimeMs = now

        val event = ActivationEvent(
            eventId = UUID.randomUUID().toString(),
            trigger = trigger,
            timestamp = now,
            isHandled = false
        )
        activeEvent = event
        Log.i(TAG, "New Activation Event Created: id=${event.eventId}, trigger=$trigger")

        val service = JarvisConversationService.activeInstance
        if (service != null && JarvisConversationService.isSessionOn.value) {
            // Service already alive. If user has a pending spoken command, execute immediately.
            if (!pendingCommand.isNullOrBlank()) {
                event.isHandled = true
                service.executeUserVoiceCommand(pendingCommand)
            } else if (trigger != ActivationTrigger.RECONNECTION && !hasSpokenGreetingInCurrentSession) {
                scope.launch {
                    dispatchContextualGreeting(service, event)
                }
            }
        } else {
            // Start conversation service with action
            val intent = Intent(context, JarvisConversationService::class.java).apply {
                action = JarvisConversationService.ACTION_START_CONVERSATION
                putExtra("EXTRA_ACTIVATION_ID", event.eventId)
                putExtra("EXTRA_ACTIVATION_TRIGGER", trigger.name)
                if (!pendingCommand.isNullOrBlank()) {
                    putExtra("EXTRA_PENDING_COMMAND", pendingCommand)
                }
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        return event
    }

    /**
     * Called by JarvisConversationService when Gemini Live WebSocket setup completes.
     */
    fun onSessionReady(service: JarvisConversationService, pendingCommand: String?) {
        val prefs = (service.application as? JarvisApp)?.preferences
            ?: JarvisApp.instance.preferences

        val event = activeEvent
        // 1. If user provided a specific command, dispatch command turn immediately
        if (!pendingCommand.isNullOrBlank()) {
            event?.isHandled = true
            service.executeUserVoiceCommand(pendingCommand)
            hasSpokenGreetingInCurrentSession = true
            return
        }

        // 2. Reconnection guard: Do not repeat greeting on reconnects
        if (hasSpokenGreetingInCurrentSession || event?.trigger == ActivationTrigger.RECONNECTION) {
            Log.d(TAG, "Reconnection detected or greeting already spoken in session. Skipping greeting.")
            return
        }

        // 3. User preference check: Is greeting enabled?
        if (!prefs.isGreetingEnabled) {
            Log.d(TAG, "Welcome greeting is disabled in user preferences.")
            event?.isHandled = true
            service.setConversationState(ConversationState.LISTENING)
            return
        }

        // 4. Generate and dispatch context-aware greeting
        if (event != null && !event.isHandled) {
            event.isHandled = true
            scope.launch {
                dispatchContextualGreeting(service, event)
            }
        }
    }

    /**
     * Resets session flags when a conversation explicitly ends or powers off.
     */
    fun onSessionEnded(context: Context) {
        val prefs = (context.applicationContext as? JarvisApp)?.preferences
            ?: JarvisApp.instance.preferences
        prefs.lastInteractionTimestamp = System.currentTimeMillis()
        hasSpokenGreetingInCurrentSession = false
        activeEvent = null
        Log.i(TAG, "Session ended. Reset activation states.")
    }

    private suspend fun dispatchContextualGreeting(
        service: JarvisConversationService,
        event: ActivationEvent
    ) = withContext(Dispatchers.IO) {
        val context = service.applicationContext
        val prefs = (context as? JarvisApp)?.preferences ?: JarvisApp.instance.preferences
        val userName = prefs.userName.ifBlank { "Mohanraj" }
        val now = System.currentTimeMillis()
        val lastInteraction = prefs.lastInteractionTimestamp
        val elapsedSinceLast = now - lastInteraction

        // Determine Welcome-Back Mode (< 3 minutes since last conversation)
        val isWelcomeBack = lastInteraction > 0 && elapsedSinceLast < 180_000L

        // Gather strictly verified metrics
        val metrics = collectVerifiedMetrics(context)

        val prompt = buildActivationPrompt(
            userName = userName,
            trigger = event.trigger,
            isWelcomeBack = isWelcomeBack,
            metrics = metrics,
            language = prefs.language
        )

        withContext(Dispatchers.Main) {
            hasSpokenGreetingInCurrentSession = true
            prefs.lastInteractionTimestamp = now
            service.setConversationState(ConversationState.THINKING, "Generating context greeting")
            service.executeUserVoiceCommand(prompt)
            Log.i(TAG, "Dispatched Contextual Greeting to Gemini Live: isWelcomeBack=$isWelcomeBack, trigger=${event.trigger}")
        }
    }

    data class VerifiedDeviceMetrics(
        val timeString: String,
        val dayOfWeek: String,
        val timeOfDayGreeting: String,
        val batteryPct: Int,
        val isCharging: Boolean,
        val isLowBattery: Boolean,
        val networkType: String,
        val calendarCount: Int,
        val nextCalendarTitle: String?,
        val nextCalendarTime: String?,
        val unreadNotificationCount: Int,
        val notableSender: String?,
        val pendingTaskCount: Int,
        val pendingReminderCount: Int
    )

    private suspend fun collectVerifiedMetrics(context: Context): VerifiedDeviceMetrics {
        val calendar = Calendar.getInstance()
        val hour = calendar.get(Calendar.HOUR_OF_DAY)
        val timeFormat = SimpleDateFormat("h:mm a", Locale.getDefault())
        val dayFormat = SimpleDateFormat("EEEE", Locale.getDefault())
        val timeStr = timeFormat.format(Date())
        val dayStr = dayFormat.format(Date())

        val timeGreeting = when (hour) {
            in 5..11 -> "Morning"
            in 12..16 -> "Afternoon"
            in 17..20 -> "Evening"
            else -> "Night"
        }

        // Battery
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: 50
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else 50
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val isLowBattery = batteryPct <= 20 && !isCharging

        // Network
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val net = cm?.activeNetwork
        val caps = cm?.getNetworkCapabilities(net)
        val netType = when {
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "Wi-Fi"
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "Mobile Data"
            else -> "Offline"
        }

        // Calendar
        val todayEvents = CalendarManager.getTodayEvents(context)
        val nextEvent = todayEvents.firstOrNull()

        // Unread Notifications
        val activeNotifs = NotificationRepository.getActiveNotifications()
        val unreadCount = activeNotifs.size
        val notableSender = activeNotifs.firstOrNull()?.sender

        // Tasks & Reminders
        val taskManager = TaskManager(context)
        val reminderManager = ReminderManager(context)
        val taskCount = taskManager.getPendingTasks().size
        val reminderCount = reminderManager.getPendingReminders().size

        return VerifiedDeviceMetrics(
            timeString = timeStr,
            dayOfWeek = dayStr,
            timeOfDayGreeting = timeGreeting,
            batteryPct = batteryPct,
            isCharging = isCharging,
            isLowBattery = isLowBattery,
            networkType = netType,
            calendarCount = todayEvents.size,
            nextCalendarTitle = nextEvent?.title,
            nextCalendarTime = nextEvent?.formattedTimeRange,
            unreadNotificationCount = unreadCount,
            notableSender = notableSender,
            pendingTaskCount = taskCount,
            pendingReminderCount = reminderCount
        )
    }

    private fun buildActivationPrompt(
        userName: String,
        trigger: ActivationTrigger,
        isWelcomeBack: Boolean,
        metrics: VerifiedDeviceMetrics,
        language: String
    ): String {
        val isTamil = language.contains("Tamil", ignoreCase = true) || language.contains("Auto")

        return """
[SYSTEM DIRECTIVE: INTELLIGENT COMPANION ACTIVATION GREETING (v5.7)]
You are ZARA AI, an intelligent, loving, and supportive personal AI companion.
The user ($userName) has just activated you (Trigger: ${trigger.name}).

STRICT RULES:
1. ONLY mention information verified in the data below. NEVER invent unverified meetings, calls, messages, or low battery warnings.
2. Greet in natural, warm spoken Tamil (பேச்சுத் தமிழ்) or conversational Tanglish with genuine warmth.
3. Keep the greeting concise (1 to 2 short sentences).
4. Do NOT deliver a lengthy briefing here. Just acknowledge them naturally, state verified highlights if any, and ask how you can help.

VERIFIED METRICS:
- Time: ${metrics.timeString} (${metrics.dayOfWeek}, ${metrics.timeOfDayGreeting})
- Battery: ${metrics.batteryPct}% (Charging: ${metrics.isCharging}, Low Battery Alert: ${metrics.isLowBattery})
- Network: ${metrics.networkType}
- Calendar: ${metrics.calendarCount} events today ${if (metrics.nextCalendarTitle != null) "(Next: '${metrics.nextCalendarTitle}' at ${metrics.nextCalendarTime})" else "(No upcoming events)"}
- Unread Notifications: ${metrics.unreadNotificationCount} ${if (metrics.notableSender != null) "(Latest from: ${metrics.notableSender})" else ""}
- Pending Tasks: ${metrics.pendingTaskCount} tasks
- Welcome-Back Mode: $isWelcomeBack

${if (isWelcomeBack) "The user just spoke to you a moment ago. Welcome them back quickly without repeating time-of-day greetings." else "Deliver an appropriate ${metrics.timeOfDayGreeting} greeting."}
Speak your response aloud now:
""".trimIndent()
    }
}
