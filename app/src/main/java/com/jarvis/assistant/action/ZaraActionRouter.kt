package com.jarvis.assistant.action

import android.content.Context
import android.util.Log
import com.jarvis.assistant.accessibility.ZaraAccessibilityService
import com.jarvis.assistant.automation.agent.ZaraAgent
import org.json.JSONObject

/**
 * ZARA AI — 5-Tier Action Routing Engine
 * Inspired by AURA Assistant architecture.
 *
 * Implements strict hierarchy:
 * Tier 1: System Intents (0ms delay, 100% reliable framework intents)
 * Tier 2: Media & Notification Controls (MediaSession, NotificationListener, RemoteInput)
 * Tier 3: Curated Deep Links (YouTube, Spotify, Maps, Browser URLs)
 * Tier 4: Connected Services (Local DB, Personal Memory, Weather, Telecom)
 * Tier 5: Accessibility UI Automation Fallback (Only when Tiers 1-4 cannot fulfill)
 */
object ZaraActionRouter {

    private const val TAG = "ZaraActionRouter"

    enum class RoutingTier {
        TIER_1_SYSTEM_INTENT,
        TIER_2_MEDIA_NOTIFICATIONS,
        TIER_3_DEEP_LINK,
        TIER_4_CONNECTED_SERVICE,
        TIER_5_ACCESSIBILITY_FALLBACK
    }

    data class RouteResult(
        val tier: RoutingTier,
        val success: Boolean,
        val verified: Boolean,
        val messageEnglish: String,
        val messageTamil: String,
        val data: Map<String, Any> = emptyMap()
    ) {
        fun toJsonObject(): JSONObject = JSONObject().apply {
            put("tier", tier.name)
            put("success", success)
            put("verified", verified)
            put("message", messageEnglish)
            put("message_tamil", messageTamil)
            if (data.isNotEmpty()) {
                put("data", JSONObject(data))
            }
        }
    }

    suspend fun routeAction(
        context: Context,
        actionName: String,
        args: Map<String, Any> = emptyMap()
    ): RouteResult {
        Log.i(TAG, "Routing action: '$actionName' with args: $args")

        val cleanName = actionName.trim().lowercase()

        // -------------------------------------------------------------
        // TIER 1: System Intents (Alarms, Torch, Volume, Call, Apps, Battery)
        // -------------------------------------------------------------
        when (cleanName) {
            "call", "call_contact", "call_phone_or_contact" -> {
                val target = (args["phone_number"] ?: args["contact_name"] ?: args["target"] ?: "").toString()
                val execRes = ZaraActionExecutor.executeCall(context, target)
                return RouteResult(
                    tier = RoutingTier.TIER_1_SYSTEM_INTENT,
                    success = execRes.status == ZaraCapabilityRegistry.ExecutionStatus.SUCCESS || execRes.status == ZaraCapabilityRegistry.ExecutionStatus.PARTIAL_SUCCESS,
                    verified = execRes.isVerified,
                    messageEnglish = execRes.messageEnglish,
                    messageTamil = execRes.messageTamil
                )
            }

            "set_torch", "set_flashlight", "torch", "flashlight" -> {
                val enable = (args["enabled"] as? Boolean) ?: true
                val execRes = ZaraActionExecutor.executeFlashlight(context, enable)
                return RouteResult(
                    tier = RoutingTier.TIER_1_SYSTEM_INTENT,
                    success = execRes.status == ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                    verified = execRes.isVerified,
                    messageEnglish = execRes.messageEnglish,
                    messageTamil = execRes.messageTamil
                )
            }

            "set_alarm", "manage_alarms" -> {
                val hour = (args["hour"] as? Number)?.toInt() ?: 7
                val min = (args["minute"] as? Number)?.toInt() ?: 0
                val label = (args["label"] as? String) ?: "Zara Alarm"
                val execRes = ZaraActionExecutor.executeSetAlarm(context, hour, min, label)
                return RouteResult(
                    tier = RoutingTier.TIER_1_SYSTEM_INTENT,
                    success = execRes.status == ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                    verified = execRes.isVerified,
                    messageEnglish = execRes.messageEnglish,
                    messageTamil = execRes.messageTamil
                )
            }

            "set_timer", "manage_timers" -> {
                val seconds = (args["seconds"] as? Number)?.toInt() ?: 300
                val label = (args["label"] as? String) ?: "Zara Timer"
                val execRes = ZaraActionExecutor.executeSetTimer(context, seconds, label)
                return RouteResult(
                    tier = RoutingTier.TIER_1_SYSTEM_INTENT,
                    success = execRes.status == ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                    verified = execRes.isVerified,
                    messageEnglish = execRes.messageEnglish,
                    messageTamil = execRes.messageTamil
                )
            }

            "set_volume", "adjust_volume" -> {
                val action = (args["action"] as? String) ?: "set"
                val pct = (args["percentage"] as? Number)?.toInt()
                val execRes = ZaraActionExecutor.executeVolume(context, action, pct)
                return RouteResult(
                    tier = RoutingTier.TIER_1_SYSTEM_INTENT,
                    success = execRes.status == ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                    verified = execRes.isVerified,
                    messageEnglish = execRes.messageEnglish,
                    messageTamil = execRes.messageTamil
                )
            }

            "open_app", "launch_app" -> {
                val appName = (args["app_name"] ?: args["appName"] ?: "").toString()
                val execRes = ZaraActionExecutor.executeAppLaunch(context, appName)
                return RouteResult(
                    tier = RoutingTier.TIER_1_SYSTEM_INTENT,
                    success = execRes.status == ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                    verified = execRes.isVerified,
                    messageEnglish = execRes.messageEnglish,
                    messageTamil = execRes.messageTamil
                )
            }

            "manage_device_control" -> {
                val action = (args["action"] as? String) ?: "battery"
                val enabled = args["enabled"] as? Boolean
                val pct = (args["percentage"] as? Number)?.toInt()
                val execRes = ZaraActionExecutor.executeDeviceControl(context, action, enabled, pct)
                return RouteResult(
                    tier = RoutingTier.TIER_1_SYSTEM_INTENT,
                    success = execRes.status == ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                    verified = execRes.isVerified,
                    messageEnglish = execRes.messageEnglish,
                    messageTamil = execRes.messageTamil
                )
            }
        }

        // -------------------------------------------------------------
        // TIER 2: Media & Notification Controls
        // -------------------------------------------------------------
        when (cleanName) {
            "media_playback_control", "media_control" -> {
                val action = (args["action"] as? String) ?: "toggle"
                val ok = com.jarvis.assistant.automation.youtube.YouTubeController.sendMediaKey(context, action)
                return RouteResult(
                    tier = RoutingTier.TIER_2_MEDIA_NOTIFICATIONS,
                    success = ok,
                    verified = ok,
                    messageEnglish = "Media command '$action' sent.",
                    messageTamil = "மீடியா கட்டளை '$action' செயல்படுத்தப்பட்டது."
                )
            }

            "get_notifications", "summarize_notifications" -> {
                val briefing = ZaraNotificationBriefingManager.generateVoiceBriefing(context, isTamil = false)
                val briefingTa = ZaraNotificationBriefingManager.generateVoiceBriefing(context, isTamil = true)
                return RouteResult(
                    tier = RoutingTier.TIER_2_MEDIA_NOTIFICATIONS,
                    success = true,
                    verified = true,
                    messageEnglish = briefing,
                    messageTamil = briefingTa
                )
            }

            "reply_notification" -> {
                val key = (args["notification_key"] as? String) ?: ""
                val text = (args["reply_text"] as? String) ?: ""
                val ok = com.jarvis.assistant.island.ZaraIslandNotificationService.replyToNotification(key, text)
                return RouteResult(
                    tier = RoutingTier.TIER_2_MEDIA_NOTIFICATIONS,
                    success = ok,
                    verified = ok,
                    messageEnglish = if (ok) "Reply sent." else "Could not send notification reply.",
                    messageTamil = if (ok) "பதில் அனுப்பப்பட்டது." else "பதில் அனுப்ப முடியவில்லை."
                )
            }
        }

        // -------------------------------------------------------------
        // TIER 3: Curated Deep Links (YouTube, Spotify, Maps, Browser)
        // -------------------------------------------------------------
        when (cleanName) {
            "search_and_play_youtube", "play_youtube", "youtube_search" -> {
                val query = (args["query"] as? String) ?: "favorite song"
                val res = com.jarvis.assistant.automation.youtube.YouTubeController.searchAndPlay(context, query)
                return RouteResult(
                    tier = RoutingTier.TIER_3_DEEP_LINK,
                    success = res.success,
                    verified = res.success,
                    messageEnglish = res.message ?: "Opened YouTube for '$query'.",
                    messageTamil = "'$query' YouTube-ல் இயக்கப்படுகிறது."
                )
            }

            "manage_maps", "open_maps", "navigate" -> {
                val query = (args["query"] ?: args["destination"] ?: "").toString()
                val execRes = ZaraActionExecutor.executeMaps(context, "navigate", query)
                return RouteResult(
                    tier = RoutingTier.TIER_3_DEEP_LINK,
                    success = execRes.status == ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                    verified = execRes.isVerified,
                    messageEnglish = execRes.messageEnglish,
                    messageTamil = execRes.messageTamil
                )
            }

            "open_website", "open_url" -> {
                val urls = (args["urls"] as? List<*>)?.mapNotNull { it?.toString() }
                    ?: listOfNotNull(args["url"]?.toString())
                val app = context.applicationContext as? com.jarvis.assistant.JarvisApp
                val ok = app?.phoneControlManager?.openUrlsInChromeTabs(urls) ?: false
                return RouteResult(
                    tier = RoutingTier.TIER_3_DEEP_LINK,
                    success = ok,
                    verified = ok,
                    messageEnglish = "Opened website in Chrome.",
                    messageTamil = "Chrome-ல் இணையதளம் திறக்கப்பட்டது."
                )
            }
        }

        // -------------------------------------------------------------
        // TIER 4: Connected Services (Contacts, Memory, WhatsApp, Weather)
        // -------------------------------------------------------------
        when (cleanName) {
            "send_whatsapp_message" -> {
                val recipient = (args["recipient_name"] ?: args["recipient"] ?: "").toString()
                val msg = (args["message"] ?: "").toString()
                val confirmed = (args["confirmed"] as? Boolean) ?: true
                val waRes = com.jarvis.assistant.util.WhatsAppMessenger.sendMessage(
                    context = context,
                    recipientName = recipient,
                    message = msg,
                    confirmed = confirmed
                )
                val ok = waRes is com.jarvis.assistant.util.WhatsAppMessenger.SendResult.Success
                return RouteResult(
                    tier = RoutingTier.TIER_4_CONNECTED_SERVICE,
                    success = ok,
                    verified = ok,
                    messageEnglish = if (ok) "Sent WhatsApp message to $recipient." else "Could not send WhatsApp message.",
                    messageTamil = if (ok) "$recipient-க்கு WhatsApp செய்தி அனுப்பப்பட்டது." else "WhatsApp செய்தி அனுப்ப முடியவில்லை."
                )
            }

            "save_memory", "personal_memory" -> {
                val key = (args["key"] as? String) ?: "note"
                val value = (args["value"] as? String) ?: ""
                val execRes = ZaraActionExecutor.executePersonalMemory(context, "save", key, value)
                return RouteResult(
                    tier = RoutingTier.TIER_4_CONNECTED_SERVICE,
                    success = execRes.status == ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                    verified = execRes.isVerified,
                    messageEnglish = execRes.messageEnglish,
                    messageTamil = execRes.messageTamil
                )
            }

            "manage_contacts" -> {
                val action = (args["action"] as? String) ?: "save"
                val name = (args["name"] as? String) ?: "Contact"
                val phone = (args["phone_number"] as? String) ?: ""
                val execRes = ZaraActionExecutor.executeSaveContact(context, name, phone)
                return RouteResult(
                    tier = RoutingTier.TIER_4_CONNECTED_SERVICE,
                    success = execRes.status == ZaraCapabilityRegistry.ExecutionStatus.SUCCESS,
                    verified = execRes.isVerified,
                    messageEnglish = execRes.messageEnglish,
                    messageTamil = execRes.messageTamil
                )
            }
        }

        // -------------------------------------------------------------
        // TIER 5: Accessibility UI Automation Fallback
        // -------------------------------------------------------------
        Log.i(TAG, "Tiers 1-4 could not fulfill '$actionName'; falling back to Tier 5 Accessibility UI Automation")

        return when (cleanName) {
            "click_ui_element", "tap" -> {
                val target = (args["element_id"] ?: args["text"] ?: args["target"] ?: "").toString()
                val ok = ZaraAccessibilityService.clickElement(target)
                RouteResult(
                    tier = RoutingTier.TIER_5_ACCESSIBILITY_FALLBACK,
                    success = ok,
                    verified = ok,
                    messageEnglish = if (ok) "Tapped '$target'." else "Could not find '$target' to tap.",
                    messageTamil = if (ok) "'$target' தொடப்பட்டது." else "'$target' கண்டுபிடிக்க முடியவில்லை."
                )
            }

            "type_text", "type" -> {
                val text = (args["text"] ?: "").toString()
                val ok = ZaraAccessibilityService.typeTextIntoFocused(text)
                RouteResult(
                    tier = RoutingTier.TIER_5_ACCESSIBILITY_FALLBACK,
                    success = ok,
                    verified = ok,
                    messageEnglish = if (ok) "Entered text." else "No input field currently focused.",
                    messageTamil = if (ok) "உரை உள்ளிடப்பட்டது." else "உள்ளீட்டு இடம் கிடைக்கவில்லை."
                )
            }

            "scroll_screen", "scroll" -> {
                val dirStr = (args["direction"] as? String)?.uppercase() ?: "DOWN"
                val dir = try {
                    ZaraAccessibilityService.ScrollDirection.valueOf(dirStr)
                } catch (_: Exception) {
                    ZaraAccessibilityService.ScrollDirection.DOWN
                }
                val ok = ZaraAccessibilityService.scroll(dir)
                RouteResult(
                    tier = RoutingTier.TIER_5_ACCESSIBILITY_FALLBACK,
                    success = ok,
                    verified = ok,
                    messageEnglish = "Scrolled screen $dirStr.",
                    messageTamil = "திரை $dirStr நகர்த்தப்பட்டது."
                )
            }

            "press_global_key", "navigate" -> {
                val key = (args["key"] ?: "").toString().lowercase()
                val ok = when (key) {
                    "back" -> ZaraAccessibilityService.pressBack()
                    "home" -> ZaraAccessibilityService.pressHome()
                    "recents" -> ZaraAccessibilityService.pressRecentApps()
                    "notifications" -> ZaraAccessibilityService.openNotifications()
                    else -> false
                }
                RouteResult(
                    tier = RoutingTier.TIER_5_ACCESSIBILITY_FALLBACK,
                    success = ok,
                    verified = ok,
                    messageEnglish = "Executed navigation $key.",
                    messageTamil = "$key வழிசெலுத்தல் செய்யப்பட்டது."
                )
            }

            else -> {
                // If complex multi-step goal, delegate to ZaraAgent
                val goal = (args["goal"] ?: actionName).toString()
                val agentRes = ZaraAgent.executeGoal(context, goal)
                RouteResult(
                    tier = RoutingTier.TIER_5_ACCESSIBILITY_FALLBACK,
                    success = agentRes.success,
                    verified = agentRes.isVerified,
                    messageEnglish = agentRes.messageEnglish,
                    messageTamil = agentRes.messageTamil,
                    data = mapOf("completed_steps" to agentRes.completedSteps)
                )
            }
        }
    }
}
