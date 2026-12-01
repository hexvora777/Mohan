package com.jarvis.assistant.notification

import android.content.Context
import com.jarvis.assistant.island.ZaraIslandNotificationService
import com.jarvis.assistant.util.PermissionHelper

/**
 * Generates accurate spoken responses for user questions about incoming messages and notifications.
 */
object NotificationContextProvider {

    fun formatVoiceResponse(context: Context, query: String): String {
        val lower = query.lowercase().trim()

        // 1. Check if Notification Listener is enabled
        val isServiceActive = ZaraIslandNotificationService.isConnected
        val hasPermission = PermissionHelper.hasNotificationPermission(context)

        val prefs = (context.applicationContext as? com.jarvis.assistant.JarvisApp)?.preferences
            ?: com.jarvis.assistant.JarvisApp.instance.preferences
        val isTamil = prefs.language.contains("Tamil", ignoreCase = true) || prefs.language.contains("Auto") ||
                lower.contains("வாட்ஸ்அப்") || lower.contains("செய்தி") || lower.contains("நோட்டிபிகேஷன்") || lower.contains("வந்திருக்கா") || lower.contains("யார்")

        if (!isServiceActive && !NotificationRepository.hasNotifications()) {
            return if (isTamil) {
                "எனக்கு இன்னும் Notification அணுமதி (Notification Access) கிடைக்கவில்லை. தயவுசெய்து Settings-ல் ZARA-வின் Notification Access-ஐ Enable செய்யவும்."
            } else {
                "Sir, I currently don't have access to your notification data. Please check whether ZARA's Notification Access is enabled in System Authorizations."
            }
        }

        val all = NotificationRepository.getActiveList()
        if (all.isEmpty()) {
            return if (lower.contains("whatsapp") || lower.contains("வாட்ஸ்அப்")) {
                if (isTamil) "தற்போது வாட்ஸ்அப்பில் புதிய செய்திகள் எதுவும் இல்லை."
                else "Sir, you have no new WhatsApp notifications right now."
            } else {
                if (isTamil) "தற்போது புதிய notifications எதுவும் வரவில்லை."
                else "Sir, you have no unread notifications right now."
            }
        }

        // 2. Query for specific app (e.g. WhatsApp, Gmail, Telegram)
        if (lower.contains("whatsapp") || lower.contains("வாட்ஸ்அப்")) {
            val waNotifs = NotificationRepository.getByPackage("whatsapp")
            return if (waNotifs.isNotEmpty()) {
                val latest = waNotifs.first()
                if (isTamil) {
                    "வாட்ஸ்அப்பில் ${waNotifs.size} செய்திகள் உள்ளன. கடைசியாக ${latest.sender}-இடமிருந்து: '${latest.text}'."
                } else {
                    "Sir, you have ${waNotifs.size} WhatsApp message${if (waNotifs.size > 1) "s" else ""}. Latest from ${latest.sender}: '${latest.text}'."
                }
            } else {
                if (isTamil) "வாட்ஸ்அப்பில் புதிய செய்திகள் எதுவும் இல்லை."
                else "Sir, you have no new WhatsApp messages right now."
            }
        }

        // 3. Query for specific person (e.g. "Did Arun send anything?", "Arun message pannara?")
        val words = lower.split(" ", "?", ".", ",", "!")
            .filter { it !in listOf("did", "send", "anything", "message", "pannara", "from", "any", "new", "zara", "sir", "who", "what", "yaar", "ethavathu") }
        for (w in words) {
            if (w.length > 2) {
                val senderMatches = NotificationRepository.getBySender(w)
                if (senderMatches.isNotEmpty()) {
                    val m = senderMatches.first()
                    return if (isTamil) {
                        "${m.appName}-ல் ${m.sender}: '${m.text}' (${m.formattedTime})."
                    } else {
                        "Sir, ${m.sender} sent you a message on ${m.appName}: '${m.text}' at ${m.formattedTime}."
                    }
                }
            }
        }

        // 4. Query for "Who messaged me?" / "Enakku yaar message pannirukkanga?"
        if (lower.contains("who messaged") || lower.contains("who sent") || lower.contains("yaar message") || lower.contains("yaar pannanga")) {
            val senders = all.map { it.sender }.distinct()
            return if (isTamil) {
                "உங்களுக்கு செய்தி அனுப்பியவர்கள்: ${senders.joinToString(", ")}."
            } else {
                "Sir, you received messages from: ${senders.joinToString(", ")}."
            }
        }

        // 5. Query for "Read my latest notification"
        if (lower.contains("latest") || lower.contains("last") || lower.contains("kadaisi")) {
            val latest = NotificationRepository.getLatest() ?: return if (isTamil) "புதிய அறிவிப்புகள் எதுவும் இல்லை." else "No new notifications found."
            return if (isTamil) {
                "${latest.appName}-ல் கடைசியாக ${latest.sender}: '${latest.text}'."
            } else {
                "Latest notification from ${latest.sender} on ${latest.appName}: '${latest.text}'."
            }
        }

        // 6. General summary ("Any new messages?", "What notifications did I receive?")
        val count = all.size
        val top = all.take(3)
        return if (isTamil) {
            val sb = StringBuilder("உங்களுக்கு மொத்தம் $count அறிவிப்புகள் உள்ளன. ")
            for ((idx, item) in top.withIndex()) {
                sb.append("${item.appName}-ல் ${item.sender}: '${item.text.take(40)}'")
                if (idx < top.size - 1) sb.append(", ")
            }
            sb.append(".")
            sb.toString()
        } else {
            val sb = StringBuilder("Sir, you have $count active notification${if (count > 1) "s" else ""}. ")
            for ((idx, item) in top.withIndex()) {
                sb.append("${item.sender} on ${item.appName} ('${item.text.take(45)}')")
                if (idx < top.size - 1) sb.append(", ")
            }
            sb.append(".")
            sb.toString()
        }
    }
}
