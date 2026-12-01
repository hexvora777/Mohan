package com.jarvis.assistant.action

import android.os.Build

/**
 * ZARA AI — Capability Registry
 *
 * Master registry defining every supported Android capability, required permissions,
 * API level constraints, verification methods, and fallbacks.
 *
 * Golden Rule: Never advertise an action as available if it has no working executor.
 */
object ZaraCapabilityRegistry {

    enum class CapabilityId {
        PHONE_CALL,
        SAVE_CONTACT,
        SEARCH_CONTACT,
        UPDATE_CONTACT,
        DELETE_CONTACT,
        SEND_SMS,
        DRAFT_SMS,
        DRAFT_EMAIL,
        WHATSAPP_MESSAGE,
        WHATSAPP_CALL,
        SET_ALARM,
        CANCEL_ALARM,
        SHOW_ALARMS,
        SET_TIMER,
        SET_REMINDER,
        LIST_REMINDERS,
        CANCEL_REMINDER,
        CALENDAR_EVENT,
        GET_SCHEDULE,
        GET_TASKS,
        ADD_TASK,
        COMPLETE_TASK,
        OPEN_APP,
        OPEN_WEBSITE,
        SEARCH_CHROME,
        SEARCH_YOUTUBE,
        PLAY_YOUTUBE,
        MEDIA_CONTROL,
        FLASHLIGHT,
        VOLUME_CONTROL,
        BRIGHTNESS_CONTROL,
        WIFI_SETTINGS,
        BLUETOOTH_SETTINGS,
        BATTERY_STATUS,
        STORAGE_INFO,
        NETWORK_INFO,
        SETTINGS_PAGE,
        GET_NOTIFICATIONS,
        REPLY_NOTIFICATION,
        DAILY_BRIEFING,
        MEMORY_VAULT,
        SCREEN_EXPLAIN,
        SCREEN_ERROR_ANALYZE,
        AUTONOMOUS_TASK
    }

    enum class ExecutionStatus {
        SUCCESS,
        PARTIAL_SUCCESS,
        NEEDS_PERMISSION,
        NEEDS_CONFIRMATION,
        UNSUPPORTED,
        FAILED,
        CANCELLED
    }

    data class Capability(
        val id: CapabilityId,
        val displayName: String,
        val isAvailable: Boolean = true,
        val minApiLevel: Int = Build.VERSION_CODES.LOLLIPOP,
        val requiredPermissions: List<String> = emptyList(),
        val requiresConfirmation: Boolean = false,
        val fallbackCapability: CapabilityId? = null,
        val description: String = ""
    )

    data class ExecutionResult(
        val capabilityId: CapabilityId,
        val status: ExecutionStatus,
        val isVerified: Boolean,
        val messageTamil: String,
        val messageEnglish: String,
        val data: Map<String, Any?> = emptyMap(),
        val fallbackTriggered: Boolean = false
    )

    private val capabilities = mutableMapOf<CapabilityId, Capability>()

    init {
        registerAll()
    }

    private fun registerAll() {
        register(
            Capability(
                id = CapabilityId.PHONE_CALL,
                displayName = "Phone Call",
                requiredPermissions = listOf("android.permission.CALL_PHONE"),
                fallbackCapability = CapabilityId.PHONE_CALL, // ACTION_DIAL fallback
                description = "Places phone call directly or opens prefilled system dialer."
            )
        )
        register(
            Capability(
                id = CapabilityId.SAVE_CONTACT,
                displayName = "Save Contact",
                requiredPermissions = listOf("android.permission.WRITE_CONTACTS"),
                description = "Saves contact directly to ContactsContract or launches prefilled insert intent."
            )
        )
        register(
            Capability(
                id = CapabilityId.SEARCH_CONTACT,
                displayName = "Search Contact",
                requiredPermissions = listOf("android.permission.READ_CONTACTS"),
                description = "Searches contacts by name and returns matching names and phone numbers."
            )
        )
        register(
            Capability(
                id = CapabilityId.SEND_SMS,
                displayName = "Send SMS",
                requiredPermissions = listOf("android.permission.SEND_SMS"),
                requiresConfirmation = true,
                description = "Dispatches SMS directly or opens prefilled SMS compose sheet."
            )
        )
        register(
            Capability(
                id = CapabilityId.DRAFT_SMS,
                displayName = "Draft SMS",
                description = "Opens system SMS composer with recipient and message prefilled."
            )
        )
        register(
            Capability(
                id = CapabilityId.DRAFT_EMAIL,
                displayName = "Draft Email",
                description = "Opens email app with recipient, subject, and body prefilled."
            )
        )
        register(
            Capability(
                id = CapabilityId.WHATSAPP_MESSAGE,
                displayName = "WhatsApp Message",
                requiresConfirmation = true,
                description = "Stages and dispatches WhatsApp messages with optional privacy PIN bypass."
            )
        )
        register(
            Capability(
                id = CapabilityId.WHATSAPP_CALL,
                displayName = "WhatsApp Call",
                description = "Initiates WhatsApp voice or video call."
            )
        )
        register(
            Capability(
                id = CapabilityId.SET_ALARM,
                displayName = "Set Alarm",
                requiredPermissions = listOf("com.android.alarm.permission.SET_ALARM"),
                description = "Schedules an alarm via Android AlarmClock."
            )
        )
        register(
            Capability(
                id = CapabilityId.CANCEL_ALARM,
                displayName = "Cancel Alarm",
                description = "Dismisses or opens alarm screen to cancel alarms."
            )
        )
        register(
            Capability(
                id = CapabilityId.SHOW_ALARMS,
                displayName = "Show Alarms",
                description = "Opens system clock/alarm list."
            )
        )
        register(
            Capability(
                id = CapabilityId.SET_TIMER,
                displayName = "Set Timer",
                description = "Starts countdown timer with alert sound."
            )
        )
        register(
            Capability(
                id = CapabilityId.SET_REMINDER,
                displayName = "Set Reminder",
                description = "Schedules persistent Room + AlarmManager high-priority reminder."
            )
        )
        register(
            Capability(
                id = CapabilityId.LIST_REMINDERS,
                displayName = "List Reminders",
                description = "Lists upcoming active reminders."
            )
        )
        register(
            Capability(
                id = CapabilityId.CALENDAR_EVENT,
                displayName = "Calendar Event",
                requiredPermissions = listOf("android.permission.WRITE_CALENDAR"),
                description = "Creates calendar event or opens calendar insert sheet."
            )
        )
        register(
            Capability(
                id = CapabilityId.GET_SCHEDULE,
                displayName = "Get Schedule",
                requiredPermissions = listOf("android.permission.READ_CALENDAR"),
                description = "Reads today's calendar events and checks time conflicts."
            )
        )
        register(
            Capability(
                id = CapabilityId.GET_TASKS,
                displayName = "Get Tasks",
                description = "Lists pending to-do tasks from Room database."
            )
        )
        register(
            Capability(
                id = CapabilityId.ADD_TASK,
                displayName = "Add Task",
                description = "Inserts a to-do item into task list."
            )
        )
        register(
            Capability(
                id = CapabilityId.COMPLETE_TASK,
                displayName = "Complete Task",
                description = "Marks a task completed."
            )
        )
        register(
            Capability(
                id = CapabilityId.OPEN_APP,
                displayName = "Open App",
                description = "Launches installed application by name or package."
            )
        )
        register(
            Capability(
                id = CapabilityId.OPEN_WEBSITE,
                displayName = "Open Website",
                description = "Opens URLs in Chrome tabs."
            )
        )
        register(
            Capability(
                id = CapabilityId.PLAY_YOUTUBE,
                displayName = "Play YouTube",
                description = "Searches and plays video/song on YouTube."
            )
        )
        register(
            Capability(
                id = CapabilityId.FLASHLIGHT,
                displayName = "Flashlight",
                requiredPermissions = listOf("android.permission.CAMERA"),
                description = "Toggles hardware torch/flashlight via CameraManager."
            )
        )
        register(
            Capability(
                id = CapabilityId.VOLUME_CONTROL,
                displayName = "Volume Control",
                description = "Adjusts media volume percent or step."
            )
        )
        register(
            Capability(
                id = CapabilityId.BRIGHTNESS_CONTROL,
                displayName = "Brightness Control",
                description = "Adjusts screen brightness or opens display settings."
            )
        )
        register(
            Capability(
                id = CapabilityId.WIFI_SETTINGS,
                displayName = "Wi-Fi Settings",
                description = "Opens Wi-Fi settings or toggle panel honestly."
            )
        )
        register(
            Capability(
                id = CapabilityId.BLUETOOTH_SETTINGS,
                displayName = "Bluetooth Settings",
                description = "Opens Bluetooth settings or toggle panel honestly."
            )
        )
        register(
            Capability(
                id = CapabilityId.BATTERY_STATUS,
                displayName = "Battery Status",
                description = "Reads current battery level and charging status."
            )
        )
        register(
            Capability(
                id = CapabilityId.STORAGE_INFO,
                displayName = "Storage Info",
                description = "Reads available and total internal device storage."
            )
        )
        register(
            Capability(
                id = CapabilityId.NETWORK_INFO,
                displayName = "Network Info",
                description = "Checks active internet connectivity state (Wi-Fi, 5G, 4G)."
            )
        )
        register(
            Capability(
                id = CapabilityId.SETTINGS_PAGE,
                displayName = "Settings Page",
                description = "Navigates to specified Android settings screen."
            )
        )
        register(
            Capability(
                id = CapabilityId.GET_NOTIFICATIONS,
                displayName = "Get Notifications",
                description = "Reads active notifications excluding OTPs and PINs."
            )
        )
        register(
            Capability(
                id = CapabilityId.REPLY_NOTIFICATION,
                displayName = "Reply to Notification",
                requiresConfirmation = true,
                description = "Sends direct reply to an active notification via RemoteInput."
            )
        )
        register(
            Capability(
                id = CapabilityId.DAILY_BRIEFING,
                displayName = "Daily Briefing",
                description = "Summarizes today's agenda (events, tasks, alarms, weather)."
            )
        )
        register(
            Capability(
                id = CapabilityId.MEMORY_VAULT,
                displayName = "Personal Memory Vault",
                description = "AES-256 encrypted persistent memory operations."
            )
        )
        register(
            Capability(
                id = CapabilityId.SCREEN_EXPLAIN,
                displayName = "Screen Intelligence Explain",
                description = "Explains active on-screen content and elements."
            )
        )
        register(
            Capability(
                id = CapabilityId.SCREEN_ERROR_ANALYZE,
                displayName = "Screen Error Analysis",
                description = "Detects error dialogs and banners on screen."
            )
        )
        register(
            Capability(
                id = CapabilityId.AUTONOMOUS_TASK,
                displayName = "Autonomous Task",
                description = "Multi-step planned task execution."
            )
        )
    }

    fun register(capability: Capability) {
        capabilities[capability.id] = capability
    }

    fun get(id: CapabilityId): Capability? = capabilities[id]

    fun isSupported(id: CapabilityId): Boolean {
        val cap = capabilities[id] ?: return false
        return cap.isAvailable && Build.VERSION.SDK_INT >= cap.minApiLevel
    }
}
