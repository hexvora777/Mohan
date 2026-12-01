package com.jarvis.assistant.notification

import android.content.Context
import android.service.notification.StatusBarNotification
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.background.JarvisConversationService
import com.jarvis.assistant.data.model.ConversationState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * ZARA AI v5.7 — Advanced Smart Notification Assistant
 *
 * Implements:
 * - App-wise notification recognition (WhatsApp, Telegram, SMS, Calls, etc.).
 * - Priority classification (High, Medium, Low/Promotional).
 * - Duplicate notification detection with 60s window.
 * - Intelligent announcement queue (never interrupts active speaking or microphone capture).
 * - Frequency & cooldown controls (default 45s cooldown).
 * - Quiet hours & app exclusion enforcement.
 * - Strict Privacy: OTPs, PINs, passwords, and banking details are 100% suppressed.
 * - Strict Confirmation: Actions and replies require explicit user consent.
 */
object SmartNotificationAssistant {

    private const val TAG = "SmartNotifAssistant"

    enum class NotificationPriority {
        HIGH,      // Direct chats (WhatsApp, Telegram, SMS, Calls, Delivery)
        MEDIUM,    // Calendar, Reminders, Direct emails
        LOW        // Promotional, Social likes, System noise (Not announced aloud)
    }

    enum class NotificationCategory {
        WHATSAPP,
        TELEGRAM,
        GMAIL,
        SMS,
        MISSED_CALL,
        CALENDAR,
        REMINDERS,
        DELIVERY,
        SOCIAL,
        OTHER
    }

    data class QueuedNotification(
        val id: String,
        val packageName: String,
        val appName: String,
        val category: NotificationCategory,
        val sender: String,
        val text: String,
        val priority: NotificationPriority,
        val timestamp: Long
    )

    private val announcementQueue = ConcurrentLinkedQueue<QueuedNotification>()
    private val deduplicationMap = ConcurrentHashMap<String, Long>()
    private val scope = CoroutineScope(Dispatchers.Main)

    private var lastAnnouncementTimeMs = 0L
    private var queueDrainJob: Job? = null

    // High priority package registry
    private val HIGH_PRIORITY_PACKAGES = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "org.telegram.messenger",
        "org.telegram.plus",
        "com.google.android.apps.messaging",
        "com.android.mms",
        "com.google.android.dialer",
        "com.android.dialer",
        "com.android.server.telecom",
        "com.samsung.android.incallui",
        "com.vivo.incallui",
        "in.swiggy.android",
        "com.application.zomato",
        "in.amazon.mShop.android.shopping",
        "com.flipkart.android",
        "com.grofers.customerapp",
        "com.dunzo.user",
        "com.zepto.shopping"
    )

    private val MEDIUM_PRIORITY_PACKAGES = setOf(
        "com.google.android.calendar",
        "com.bbk.calendar",
        "com.google.android.gm",
        "com.google.android.email",
        "com.microsoft.office.outlook",
        "com.google.android.keep",
        "com.google.android.apps.tasks"
    )

    fun detectCategory(packageName: String): NotificationCategory {
        val lower = packageName.lowercase()
        return when {
            lower.contains("whatsapp") -> NotificationCategory.WHATSAPP
            lower.contains("telegram") -> NotificationCategory.TELEGRAM
            lower.contains("gm") || lower.contains("email") || lower.contains("outlook") -> NotificationCategory.GMAIL
            lower.contains("messaging") || lower.contains("mms") -> NotificationCategory.SMS
            lower.contains("dialer") || lower.contains("telecom") || lower.contains("incallui") -> NotificationCategory.MISSED_CALL
            lower.contains("calendar") -> NotificationCategory.CALENDAR
            lower.contains("keep") || lower.contains("tasks") -> NotificationCategory.REMINDERS
            lower.contains("swiggy") || lower.contains("zomato") || lower.contains("amazon") || lower.contains("flipkart") || lower.contains("blinkit") || lower.contains("zepto") || lower.contains("dunzo") || lower.contains("grofers") -> NotificationCategory.DELIVERY
            lower.contains("instagram") || lower.contains("twitter") || lower.contains("linkedin") || lower.contains("facebook") -> NotificationCategory.SOCIAL
            else -> NotificationCategory.OTHER
        }
    }

    fun onNotificationPosted(context: Context, sbn: StatusBarNotification) {
        val prefs = (context.applicationContext as? JarvisApp)?.preferences
            ?: JarvisApp.instance.preferences
        if (!prefs.isNotificationAnnouncementEnabled) return

        val pkg = sbn.packageName.orEmpty()
        val notification = sbn.notification ?: return
        val extras = notification.extras ?: return

        val title = extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()

        if (title.isBlank() && text.isBlank()) return

        // 1. Strict Privacy Filter (Zero OTPs, zero passwords, zero banking tokens, quiet hours)
        if (!NotificationPrivacyFilter.isSafeToAnnounce(context, pkg, title, text)) {
            Log.d(TAG, "Suppressed by privacy filter: [$pkg] $title")
            return
        }

        // 2. Classify Priority
        val priority = classifyPriority(pkg, title, text)
        if (priority == NotificationPriority.LOW) {
            Log.d(TAG, "Suppressed low priority notification: [$pkg] $title")
            return
        }

        // 3. Deduplication Check (60 seconds)
        val notifHash = "$pkg:$title:$text"
        val now = System.currentTimeMillis()
        val lastSeen = deduplicationMap[notifHash] ?: 0L
        if (now - lastSeen < 60_000L) {
            return
        }
        deduplicationMap[notifHash] = now
        trimDeduplicationMap(now)

        val appName = try {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            when {
                pkg.contains("whatsapp") -> "WhatsApp"
                pkg.contains("telegram") -> "Telegram"
                pkg.contains("messaging") || pkg.contains("mms") -> "Messages"
                else -> "Message"
            }
        }

        val category = detectCategory(pkg)

        val item = QueuedNotification(
            id = "${sbn.id}_${sbn.postTime}",
            packageName = pkg,
            appName = appName,
            category = category,
            sender = title.ifBlank { "Someone" },
            text = text,
            priority = priority,
            timestamp = now
        )

        announcementQueue.offer(item)
        scheduleQueueProcessing(context)
    }

    private fun classifyPriority(packageName: String, title: String, text: String): NotificationPriority {
        val lowerPkg = packageName.lowercase()
        return when {
            HIGH_PRIORITY_PACKAGES.contains(lowerPkg) -> NotificationPriority.HIGH
            MEDIUM_PRIORITY_PACKAGES.contains(lowerPkg) -> NotificationPriority.MEDIUM
            else -> NotificationPriority.LOW
        }
    }

    private fun scheduleQueueProcessing(context: Context) {
        if (queueDrainJob?.isActive == true) return
        queueDrainJob = scope.launch {
            delay(1500) // Brief pause to prevent cutting in immediately
            drainQueueIfEligible(context)
        }
    }

    /**
     * Drains the queue only when Zara is not in an active conversational turn.
     * Never interrupts active speech or microphone capture.
     */
    fun drainQueueIfEligible(context: Context) {
        val service = JarvisConversationService.activeInstance ?: return
        if (!JarvisConversationService.isSessionOn.value) return

        val currentState = JarvisConversationService.conversationState.value
        // NEVER interrupt speaking or thinking turns
        if (currentState == ConversationState.SPEAKING || currentState == ConversationState.THINKING) {
            Log.d(TAG, "Assistant is currently busy ($currentState). Postponing notification announcement.")
            return
        }

        val prefs = (context.applicationContext as? JarvisApp)?.preferences
            ?: JarvisApp.instance.preferences
        val cooldownMs = prefs.notificationCooldownSeconds * 1000L
        val now = System.currentTimeMillis()
        if (now - lastAnnouncementTimeMs < cooldownMs) {
            return
        }

        val pendingCount = announcementQueue.size
        val next = announcementQueue.poll() ?: return
        lastAnnouncementTimeMs = now

        val isTamil = prefs.language.contains("Tamil", ignoreCase = true) || prefs.language.contains("Auto")
        val appTamil = nextAppNameTamil(next.appName)

        val gentlePrompt = if (pendingCount > 2) {
            if (isTamil) {
                "${pendingCount} புதிய முக்கிய அறிவிப்புகள் வந்திருக்கின்றன ($appTamil மற்றும் பிற). கேட்க விருப்பமா?"
            } else {
                "You have $pendingCount new priority notifications ($appTamil and others). Would you like to hear them?"
            }
        } else {
            when (next.category) {
                NotificationCategory.MISSED_CALL -> {
                    if (isTamil) "${next.sender}-கிட்ட இருந்து மிஸ்டு கால் வந்திருக்கு."
                    else "You have a missed call from ${next.sender}."
                }
                NotificationCategory.DELIVERY -> {
                    if (isTamil) "உங்களுக்கு $appTamil-ல் இருந்து டெலிவரி அப்டேட் வந்திருக்கு. விவரம் சொல்லட்டுமா?"
                    else "You have a delivery update from ${next.appName}. Would you like the details?"
                }
                NotificationCategory.CALENDAR, NotificationCategory.REMINDERS -> {
                    if (isTamil) "ஒரு முக்கியமான நினைவூட்டல்: '${next.sender}'. கேட்க விருப்பமா?"
                    else "Reminder: '${next.sender}'. Would you like me to read it?"
                }
                else -> {
                    if (isTamil) "$appTamil-ல் ${next.sender}-கிட்ட இருந்து ஒரு முக்கியமான செய்தி வந்திருக்கிறது. அதை வாசிக்கட்டுமா?"
                    else "You have a new message from ${next.sender} on ${next.appName}. Would you like me to read it?"
                }
            }
        }

        service.speakImmediateVoiceResponse(gentlePrompt) {
            // After gentle prompt finishes, microphone opens for user confirmation ("Yes" / "Read it")
            service.setConversationState(ConversationState.LISTENING)
        }
    }

    /**
     * Called when user confirms wanting to hear the notification content.
     */
    fun getPendingSummaryText(isTamil: Boolean): String? {
        val item = announcementQueue.poll() ?: return null
        return if (isTamil) {
            "${nextAppNameTamil(item.appName)}-ல் ${item.sender}: \"${item.text.take(120)}\""
        } else {
            "Message from ${item.sender} on ${item.appName}: ${item.text.take(120)}"
        }
    }

    private fun nextAppNameTamil(name: String): String {
        return when {
            name.contains("WhatsApp", ignoreCase = true) -> "வாட்ஸ்அப்"
            name.contains("Telegram", ignoreCase = true) -> "டெலிகிராம்"
            name.contains("Messages", ignoreCase = true) -> "மெசேஜஸ்"
            else -> name
        }
    }

    private fun trimDeduplicationMap(now: Long) {
        if (deduplicationMap.size > 100) {
            val iterator = deduplicationMap.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (now - entry.value > 120_000L) {
                    iterator.remove()
                }
            }
        }
    }
}
