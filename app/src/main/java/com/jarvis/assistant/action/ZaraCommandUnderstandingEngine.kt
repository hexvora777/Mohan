package com.jarvis.assistant.action

import java.util.Calendar
import java.util.Locale
import java.util.regex.Pattern

/**
 * ZARA AI — Universal Command Understanding Engine
 *
 * High-speed native intent and entity parsing for Tamil, Tanglish, English,
 * and mixed commands.
 *
 * Extracts:
 * - Phone numbers & contact names (with Tamil case suffixes like -ku, -kku, -nu)
 * - Dates & times (naalaikku, innaikku, 7 manikku, 6 AM)
 * - Target application names
 * - Message contents & reply intents
 * - Device controls & settings
 */
object ZaraCommandUnderstandingEngine {

    data class ParsedCommand(
        val capability: ZaraCapabilityRegistry.CapabilityId,
        val confidence: Float,
        val contactName: String? = null,
        val phoneNumber: String? = null,
        val appName: String? = null,
        val messageContent: String? = null,
        val hour: Int? = null,
        val minute: Int? = null,
        val minutesFromNow: Int? = null,
        val isRelativeTime: Boolean = false,
        val isToggleOn: Boolean? = null,
        val rawQuery: String = ""
    )

    fun parse(rawUtterance: String): ParsedCommand? {
        val clean = rawUtterance.trim()
        if (clean.isBlank()) return null
        val lower = clean.lowercase(Locale.ROOT)

        // 1. Phone Call Intent: "9876543210 number-ku call pannu", "Amma-ku call pannu", "call Rahul"
        val callParsed = parseCallIntent(clean, lower)
        if (callParsed != null) return callParsed

        // 2. Save Contact Intent: "Indha number Mohan nu save pannu", "Save contact 9876543210 as Mohan"
        val saveParsed = parseSaveContactIntent(clean, lower)
        if (saveParsed != null) return saveParsed

        // 3. Alarm Intent: "Naalaikku 7 manikku alarm vai", "Set alarm for 6 AM", "Cancel alarm"
        val alarmParsed = parseAlarmIntent(clean, lower)
        if (alarmParsed != null) return alarmParsed

        // 4. Reminder Intent: "En reminders list sollu", "Remind me to call Mom at 5 PM"
        val reminderParsed = parseReminderIntent(clean, lower)
        if (reminderParsed != null) return reminderParsed

        // 5. Device Controls: "Wi-Fi on pannu", "Bluetooth on pannu", "Battery level sollu", "Torch on"
        val deviceParsed = parseDeviceControlIntent(clean, lower)
        if (deviceParsed != null) return deviceParsed

        // 6. Notification Queries & Reply: "En notifications sollu", "Indha message-ku reply prepare pannu"
        val notifParsed = parseNotificationIntent(clean, lower)
        if (notifParsed != null) return notifParsed

        // 7. Schedule & Calendar: "Innaikku enna schedule irukku?", "Today schedule"
        val scheduleParsed = parseScheduleIntent(clean, lower)
        if (scheduleParsed != null) return scheduleParsed

        // 8. Screen Intelligence: "Indha screen explain pannu", "What is on my screen"
        val screenParsed = parseScreenIntent(clean, lower)
        if (screenParsed != null) return screenParsed

        // 9. App Open: "YouTube open pannu", "Open WhatsApp"
        val appParsed = parseAppIntent(clean, lower)
        if (appParsed != null) return appParsed

        return null
    }

    private fun parseCallIntent(clean: String, lower: String): ParsedCommand? {
        val isCall = lower.contains("call") || lower.contains("dial") || lower.contains("phone") ||
                lower.contains("அழை") || lower.contains("பேசு") || lower.contains("கூப்பிடு")
        if (!isCall) return null

        // Avoid false positive on "missed call", "call reminder", "whatsapp call"
        if (lower.contains("missed call") || lower.contains("whatsapp call")) return null

        // Check if there are raw digits
        val rawDigits = clean.filter { it.isDigit() || it == '+' }
        if (rawDigits.length >= 7) {
            return ParsedCommand(
                capability = ZaraCapabilityRegistry.CapabilityId.PHONE_CALL,
                confidence = 0.95f,
                phoneNumber = rawDigits,
                rawQuery = clean
            )
        }

        // Extract contact name: "Amma-ku call pannu", "Call Rahul", "Mohan ku call pannu"
        var candidate = clean
        val prefixes = listOf("call to ", "call ", "dial to ", "dial ", "phone to ", "phone ", "zara ", "hey zara ")
        val suffixes = listOf(
            " number-ku call pannu", " number ku call pannu", " numberku call pannu",
            "-ku call pannu", " ku call pannu", " kku call pannu", " ukku call pannu",
            " call pannu", " phone pannu", " dial pannu", " ku phone pannu", " ku dial pannu",
            " ku call", " ki call", " ko call", "-ku", " ku", " kku", " ukku"
        )
        for (p in prefixes) {
            if (candidate.startsWith(p, ignoreCase = true)) {
                candidate = candidate.substring(p.length).trim()
            }
        }
        for (s in suffixes) {
            if (candidate.endsWith(s, ignoreCase = true)) {
                candidate = candidate.substring(0, candidate.length - s.length).trim()
            }
        }

        // Clean any leftover "call" words
        val cleanedName = candidate.replace(Regex("(?i)\\b(call|dial|phone|pannu|pannunga)\\b"), "").trim()
        if (cleanedName.isNotBlank() && cleanedName.length >= 2) {
            return ParsedCommand(
                capability = ZaraCapabilityRegistry.CapabilityId.PHONE_CALL,
                confidence = 0.90f,
                contactName = cleanedName,
                rawQuery = clean
            )
        }
        return null
    }

    private fun parseSaveContactIntent(clean: String, lower: String): ParsedCommand? {
        val isSave = (lower.contains("save") || lower.contains("சேமி")) &&
                (lower.contains("number") || lower.contains("contact") || lower.contains("எண்") || lower.contains("தொடர்பு"))
        if (!isSave) return null

        // Extract phone number from text or context
        val rawDigits = clean.filter { it.isDigit() || it == '+' }
        val number = if (rawDigits.length >= 5) rawDigits else ZaraConversationContextManager.getLastPhoneNumber()

        // Extract contact name: "Indha number Mohan nu save pannu", "Save this number as Mohan"
        // Patterns: "... [Name] nu save pannu", "... as [Name]", "... [Name] nu"
        var extractedName: String? = null
        val tamilNuPattern = Pattern.compile("(?i)(?:number|number-ah|contact|indha number)\\s+([a-zA-Z\\u0B80-\\u0BFF]+)\\s+(?:nu|endru|ena|nu solli)\\s+save")
        val matcher1 = tamilNuPattern.matcher(clean)
        if (matcher1.find()) {
            extractedName = matcher1.group(1)?.trim()
        }

        if (extractedName.isNullOrBlank()) {
            val asPattern = Pattern.compile("(?i)(?:as|named|name)\\s+([a-zA-Z\\u0B80-\\u0BFF]+)")
            val matcher2 = asPattern.matcher(clean)
            if (matcher2.find()) {
                extractedName = matcher2.group(1)?.trim()
            }
        }

        if (extractedName.isNullOrBlank()) {
            // General clean
            val candidate = clean.replace(Regex("(?i)\\b(indha|number|save|pannu|contact|as|nu|this|please|zara)\\b"), "").trim()
            if (candidate.isNotBlank() && !candidate.all { it.isDigit() }) {
                extractedName = candidate
            }
        }

        return ParsedCommand(
            capability = ZaraCapabilityRegistry.CapabilityId.SAVE_CONTACT,
            confidence = 0.90f,
            contactName = extractedName ?: "New Contact",
            phoneNumber = number,
            rawQuery = clean
        )
    }

    private fun parseAlarmIntent(clean: String, lower: String): ParsedCommand? {
        val isAlarm = lower.contains("alarm") || lower.contains("அலாரம்") || lower.contains("எழுப்பு")
        if (!isAlarm) return null

        if (lower.contains("cancel") || lower.contains("stop") || lower.contains("delete") || lower.contains("off") || lower.contains("அணை")) {
            return ParsedCommand(
                capability = ZaraCapabilityRegistry.CapabilityId.CANCEL_ALARM,
                confidence = 0.95f,
                rawQuery = clean
            )
        }

        if (lower.contains("show") || lower.contains("view") || lower.contains("list") || lower.contains("காட்டு")) {
            return ParsedCommand(
                capability = ZaraCapabilityRegistry.CapabilityId.SHOW_ALARMS,
                confidence = 0.95f,
                rawQuery = clean
            )
        }

        // Relative alarm: "in 30 minutes", "30 nimisham kazhithu"
        val relMatcher = Pattern.compile("(\\d+)\\s*(?:min|mins|minute|minutes|நிமிடம்|நிமிஷம்)").matcher(lower)
        if (relMatcher.find()) {
            val mins = relMatcher.group(1)?.toIntOrNull() ?: 30
            return ParsedCommand(
                capability = ZaraCapabilityRegistry.CapabilityId.SET_ALARM,
                confidence = 0.92f,
                minutesFromNow = mins,
                isRelativeTime = true,
                rawQuery = clean
            )
        }

        // Time extraction: "naalaikku 7 manikku", "7 AM", "7:30", "காலை 6 மணி"
        val (h, m) = extractHourAndMinute(clean, lower)
        return ParsedCommand(
            capability = ZaraCapabilityRegistry.CapabilityId.SET_ALARM,
            confidence = 0.90f,
            hour = h,
            minute = m,
            rawQuery = clean
        )
    }

    private fun parseReminderIntent(clean: String, lower: String): ParsedCommand? {
        val isReminder = lower.contains("reminder") || lower.contains("remind") || lower.contains("நினைவூட்டல்")
        if (!isReminder) return null

        if (lower.contains("list") || lower.contains("show") || lower.contains("sollu") || lower.contains("enna") || lower.contains("பட்டியல்")) {
            return ParsedCommand(
                capability = ZaraCapabilityRegistry.CapabilityId.LIST_REMINDERS,
                confidence = 0.95f,
                rawQuery = clean
            )
        }

        val (h, m) = extractHourAndMinute(clean, lower)
        val title = clean.replace(Regex("(?i)\\b(remind|me|to|reminder|set|pannu|zara|enakku)\\b"), "").trim()
        return ParsedCommand(
            capability = ZaraCapabilityRegistry.CapabilityId.SET_REMINDER,
            confidence = 0.88f,
            hour = h,
            minute = m,
            messageContent = title.ifBlank { "Reminder" },
            rawQuery = clean
        )
    }

    private fun parseDeviceControlIntent(clean: String, lower: String): ParsedCommand? {
        // Wi-Fi
        if (lower.contains("wifi") || lower.contains("wi-fi") || lower.contains("வைஃபை")) {
            val on = !lower.contains("off") && !lower.contains("anai") && !lower.contains("close")
            return ParsedCommand(
                capability = ZaraCapabilityRegistry.CapabilityId.WIFI_SETTINGS,
                confidence = 0.95f,
                isToggleOn = on,
                rawQuery = clean
            )
        }

        // Bluetooth
        if (lower.contains("bluetooth") || lower.contains("ப்ளூடூத்") || lower.contains("புளூடூத்")) {
            val on = !lower.contains("off") && !lower.contains("anai") && !lower.contains("close")
            return ParsedCommand(
                capability = ZaraCapabilityRegistry.CapabilityId.BLUETOOTH_SETTINGS,
                confidence = 0.95f,
                isToggleOn = on,
                rawQuery = clean
            )
        }

        // Battery
        if (lower.contains("battery") || lower.contains("பேட்டரி") || lower.contains("charge") || lower.contains("சார்ஜ்")) {
            return ParsedCommand(
                capability = ZaraCapabilityRegistry.CapabilityId.BATTERY_STATUS,
                confidence = 0.95f,
                rawQuery = clean
            )
        }

        // Flashlight / Torch
        if (lower.contains("torch") || lower.contains("flashlight") || lower.contains("லைட்") || lower.contains("டார்ச்")) {
            val on = !lower.contains("off") && !lower.contains("anai") && !lower.contains("close")
            return ParsedCommand(
                capability = ZaraCapabilityRegistry.CapabilityId.FLASHLIGHT,
                confidence = 0.95f,
                isToggleOn = on,
                rawQuery = clean
            )
        }

        // Storage
        if (lower.contains("storage") || lower.contains("memory space") || lower.contains("மெமரி")) {
            return ParsedCommand(
                capability = ZaraCapabilityRegistry.CapabilityId.STORAGE_INFO,
                confidence = 0.95f,
                rawQuery = clean
            )
        }

        return null
    }

    private fun parseNotificationIntent(clean: String, lower: String): ParsedCommand? {
        val isNotif = lower.contains("notification") || lower.contains("notifications") ||
                lower.contains("நோட்டிபிகேஷன்") || lower.contains("அறிவிப்பு")

        if (isNotif && (lower.contains("sollu") || lower.contains("summary") || lower.contains("read") || lower.contains("enna") || lower.contains("check"))) {
            return ParsedCommand(
                capability = ZaraCapabilityRegistry.CapabilityId.GET_NOTIFICATIONS,
                confidence = 0.95f,
                rawQuery = clean
            )
        }

        // Reply prepare: "Indha message-ku reply prepare pannu", "Reply to this message"
        if ((lower.contains("reply") || lower.contains("பதில்")) && (lower.contains("prepare") || lower.contains("draft") || lower.contains("pannu"))) {
            return ParsedCommand(
                capability = ZaraCapabilityRegistry.CapabilityId.REPLY_NOTIFICATION,
                confidence = 0.92f,
                rawQuery = clean
            )
        }

        return null
    }

    private fun parseScheduleIntent(clean: String, lower: String): ParsedCommand? {
        val isSchedule = lower.contains("schedule") || lower.contains("திட்டம்") || lower.contains("calendar") ||
                lower.contains("agenda") || (lower.contains("enna") && lower.contains("plan"))
        if (isSchedule) {
            return ParsedCommand(
                capability = ZaraCapabilityRegistry.CapabilityId.GET_SCHEDULE,
                confidence = 0.90f,
                rawQuery = clean
            )
        }
        return null
    }

    private fun parseScreenIntent(clean: String, lower: String): ParsedCommand? {
        val isScreen = lower.contains("screen") || lower.contains("திரை")
        if (isScreen && (lower.contains("explain") || lower.contains("sollu") || lower.contains("enna irukku") || lower.contains("describe"))) {
            return ParsedCommand(
                capability = ZaraCapabilityRegistry.CapabilityId.SCREEN_EXPLAIN,
                confidence = 0.95f,
                rawQuery = clean
            )
        }
        return null
    }

    private fun parseAppIntent(clean: String, lower: String): ParsedCommand? {
        val isOpen = lower.contains("open") || lower.contains("launch") || lower.contains("திற") || lower.contains("போ")
        if (!isOpen) return null

        val candidate = clean.replace(Regex("(?i)\\b(open|launch|pannu|thira|app|the|please|zara)\\b"), "").trim()
        if (candidate.isNotBlank() && candidate.length >= 2) {
            return ParsedCommand(
                capability = ZaraCapabilityRegistry.CapabilityId.OPEN_APP,
                confidence = 0.88f,
                appName = candidate,
                rawQuery = clean
            )
        }
        return null
    }

    private fun extractHourAndMinute(clean: String, lower: String): Pair<Int, Int> {
        val isPm = lower.contains("pm") || lower.contains("evening") || lower.contains("night") ||
                lower.contains("sayandhram") || lower.contains("iravu") || lower.contains("மதியம்") || lower.contains("மாலை")
        val isAm = lower.contains("am") || lower.contains("morning") || lower.contains("kaalai") || lower.contains("காலை")

        val timePattern = Pattern.compile("(\\d{1,2})(?::(\\d{2}))?\\s*(?:mani|manikku|மணி|am|pm)?", Pattern.CASE_INSENSITIVE)
        val matcher = timePattern.matcher(clean)
        var h = 7 // Default 7 AM
        var m = 0
        if (matcher.find()) {
            val rawH = matcher.group(1)?.toIntOrNull() ?: 7
            val rawM = matcher.group(2)?.toIntOrNull() ?: 0
            m = rawM
            h = when {
                isPm && rawH < 12 -> rawH + 12
                isAm && rawH == 12 -> 0
                else -> rawH
            }
        }
        return Pair(h, m)
    }
}
