package com.aura.aura_ui.zara

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.aura.aura_ui.agentcore.NativeTool
import com.aura.aura_ui.agentcore.SourceResult
import com.aura.aura_ui.agentcore.ToolHub
import com.aura.aura_ui.agentcore.ToolOrigin
import com.aura.aura_ui.agentcore.ToolRisk
import com.aura.aura_ui.agentcore.ToolSpec
import com.aura.aura_ui.services.startActivityAsAura
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale
import java.util.regex.Pattern

/**
 * ZARA AI — Native Tamil / Tanglish Command Engine & AURA Native Tool Bridge.
 *
 * Combines Zara's instant colloquial Tamil/Tanglish parser and hardware/app execution directly with
 * AURA's [NativeTool] registry (`zara_*` tools) and fast-path voice handler.
 */
object ZaraTamilCommandEngine {

    private const val TAG = "ZaraTamilEngine"

    data class DirectResult(
        val handled: Boolean,
        val replyText: String,
        val summaryTitle: String = "Zara Action",
    )

    /**
     * Try executing an instant safe local Tamil/Tanglish command (Torch, Battery, Storage, Volume,
     * Wi-Fi/Bluetooth settings, Alarm/Timer, YouTube search/play, App Launch).
     *
     * Returns null when the utterance is conversational, ambiguous, or multi-step so AURA's full
     * AI agent brain handles it intelligently.
     */
    fun tryDirectTamilCommand(context: Context, rawText: String): DirectResult? {
        if (!ZaraConfigStore.isDirectCommandsEnabled(context)) return null
        val clean = rawText.trim()
        if (clean.isBlank() || clean.startsWith("/")) return null
        val lower = clean.lowercase(Locale.ROOT)
        val tamil = ZaraConfigStore.prefersTamil(context)

        // 0. Creator & Identity ("Unna yaaru create pannanga?", "Who created you?")
        tryCreatorIdentityQuestion(lower, tamil)?.let { msg ->
            return DirectResult(handled = true, replyText = msg, summaryTitle = "Zara AI")
        }

        // 1. Flashlight / Torch
        if (lower.containsAny("torch", "flashlight", "flash light", "விளக்கு", "டார்ச்", "ஃப்ளாஷ்")) {
            val turnOff = lower.containsAny("off", "stop", "close", "disable", "ஆஃப்", "நிறுத்து", "அணை", "moodu")
            val turnOn = !turnOff && lower.containsAny("on", "start", "podu", "vai", "ஆன்", "போடு", "ஆரம்பி")
            if (turnOn || turnOff) {
                val msg = toggleFlashlight(context, turnOn, tamil)
                return DirectResult(handled = true, replyText = msg, summaryTitle = "Flashlight")
            }
        }

        // 2. Battery level query
        if (lower.containsAny("battery", "பேட்டரி", "சார்ஜ்") &&
            lower.containsAny("evlo", "evalavu", "level", "percent", "status", "sollu", "check", "எவ்வளவு", "சொல்லு", "ஆகுதா")
        ) {
            return DirectResult(handled = true, replyText = readBatteryStatus(context, tamil), summaryTitle = "Battery")
        }

        // 3. Storage query
        if (lower.containsAny("storage", "சேமிப்பகம்") &&
            lower.containsAny("evlo", "evalavu", "free", "space", "sollu", "check", "எவ்வளவு", "சொல்லு")
        ) {
            return DirectResult(handled = true, replyText = readStorageStatus(context, tamil), summaryTitle = "Storage")
        }

        // 4. Volume control
        if (lower.containsAny("volume", "sound", "சத்தம்", "வால்யூம்")) {
            val handledMsg = adjustVolumeFromUtterance(context, lower, tamil)
            if (handledMsg != null) {
                return DirectResult(handled = true, replyText = handledMsg, summaryTitle = "Volume")
            }
        }

        // 5. Wi-Fi / Bluetooth settings panel
        if (lower.containsAny("wi-fi", "wifi", "வைஃபை") &&
            lower.containsAny("on", "off", "open", "settings", "podu", "pannu", "ஆன்", "ஆஃப்", "திற")
        ) {
            return DirectResult(handled = true, replyText = openWifiPanel(context, tamil), summaryTitle = "Wi-Fi")
        }
        if (lower.containsAny("bluetooth", "புளூடூத்") &&
            lower.containsAny("on", "off", "open", "settings", "podu", "pannu", "ஆன்", "ஆஃப்", "திற")
        ) {
            return DirectResult(handled = true, replyText = openBluetoothSettings(context, tamil), summaryTitle = "Bluetooth")
        }

        // 6. YouTube song / video search & play ("YouTube la ilayaraja paattu podu", "YouTube-la leo trailer podu")
        if (lower.containsAny("youtube", "யூடியூப்") &&
            !lower.endsWith("open pannu") &&
            !lower.startsWith("open youtube")
        ) {
            val query = extractYouTubeQuery(clean)
            if (!query.isNullOrBlank()) {
                return DirectResult(handled = true, replyText = launchYouTubeQuery(context, query, tamil), summaryTitle = "YouTube")
            }
        }

        // 7. Quick Phone Call ("Amma ku call pannu", "9876543210 ku call pannu")
        val callMsg = tryQuickCall(context, clean, lower, tamil)
        if (callMsg != null) {
            return DirectResult(handled = true, replyText = callMsg, summaryTitle = "Call")
        }

        // 8. Alarm ("7 manikku alarm vai", "6:30 am alarm vai")
        val alarmMsg = trySetAlarmFromUtterance(context, lower, tamil)
        if (alarmMsg != null) {
            return DirectResult(handled = true, replyText = alarmMsg, summaryTitle = "Alarm")
        }

        // 9. Simple App Open ("WhatsApp open pannu", "Camera open pannu")
        val appMsg = tryOpenAppFromUtterance(context, clean, lower, tamil)
        if (appMsg != null) {
            return DirectResult(handled = true, replyText = appMsg, summaryTitle = "Open App")
        }

        return null
    }

    /** Expose Zara's native device, YouTube, WhatsApp, and contact tools inside AURA AgentCore. */
    fun zaraTools(app: Context): List<NativeTool> {
        fun spec(descriptor: ToolDescriptor, risk: ToolRisk = ToolRisk.ACT) =
            ToolSpec(descriptor, risk, ToolOrigin.NATIVE, ToolHub.CORE, resultOrigin = null)

        fun JsonObject.str(k: String): String = this[k]?.jsonPrimitive?.contentOrNull.orEmpty().trim()

        val flashlightTool = NativeTool(
            spec(
                ToolDescriptor(
                    name = "zara_flashlight",
                    description = "Turn phone camera flashlight/torch ON or OFF immediately.",
                    requiredParameters = listOf(
                        ToolParameterDescriptor("enabled", "true to turn on, false to turn off", ToolParameterType.Boolean),
                    ),
                    optionalParameters = emptyList(),
                ),
            ),
        ) { args, _ ->
            val enabled = args["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
            SourceResult(toggleFlashlight(app, enabled, ZaraConfigStore.prefersTamil(app)))
        }

        val volumeTool = NativeTool(
            spec(
                ToolDescriptor(
                    name = "zara_volume",
                    description = "Set media audio volume percentage (0 to 100).",
                    requiredParameters = listOf(
                        ToolParameterDescriptor("percent", "Volume percentage 0-100", ToolParameterType.Integer),
                    ),
                    optionalParameters = emptyList(),
                ),
            ),
        ) { args, _ ->
            val pct = (args["percent"]?.jsonPrimitive?.intOrNull ?: 50).coerceIn(0, 100)
            SourceResult(setVolumePercent(app, pct, ZaraConfigStore.prefersTamil(app)))
        }

        val deviceStatusTool = NativeTool(
            spec(
                ToolDescriptor(
                    name = "zara_device_status",
                    description = "Read current battery percentage, charging status, and free storage GB.",
                    requiredParameters = emptyList(),
                    optionalParameters = emptyList(),
                ),
                risk = ToolRisk.READ,
            ),
        ) { _, _ ->
            val tamil = ZaraConfigStore.prefersTamil(app)
            SourceResult("${readBatteryStatus(app, tamil)} ${readStorageStatus(app, tamil)}")
        }

        val youtubeTool = NativeTool(
            spec(
                ToolDescriptor(
                    name = "zara_youtube_play",
                    description = "Search and play a song or video directly in YouTube.",
                    requiredParameters = listOf(
                        ToolParameterDescriptor("query", "Song or video search query", ToolParameterType.String),
                    ),
                    optionalParameters = emptyList(),
                ),
            ),
        ) { args, _ ->
            val query = args.str("query")
            if (query.isBlank()) {
                SourceResult("Query is required.", isError = true)
            } else {
                SourceResult(launchYouTubeQuery(app, query, ZaraConfigStore.prefersTamil(app)))
            }
        }

        val whatsappTool = NativeTool(
            spec(
                ToolDescriptor(
                    name = "zara_whatsapp_open",
                    description = "Open a pre-filled WhatsApp chat for a contact name or phone number (user taps Send).",
                    requiredParameters = listOf(
                        ToolParameterDescriptor("recipient", "Contact name or phone number", ToolParameterType.String),
                    ),
                    optionalParameters = listOf(
                        ToolParameterDescriptor("message", "Message text to pre-fill", ToolParameterType.String),
                    ),
                ),
                risk = ToolRisk.COMMIT,
            ),
        ) { args, _ ->
            val recipient = args.str("recipient")
            val message = args.str("message")
            if (recipient.isBlank()) {
                SourceResult("Recipient is required.", isError = true)
            } else {
                SourceResult(openWhatsAppChat(app, recipient, message, ZaraConfigStore.prefersTamil(app)))
            }
        }

        return listOf(flashlightTool, volumeTool, deviceStatusTool, youtubeTool, whatsappTool)
    }

    private fun toggleFlashlight(context: Context, on: Boolean, tamil: Boolean): String {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cm.cameraIdList.firstOrNull() ?: "0"
            cm.setTorchMode(cameraId, on)
            if (tamil) {
                if (on) "ஃப்ளாஷ்லைட் ஆன் செய்யப்பட்டது." else "ஃப்ளாஷ்லைட் அணைக்கப்பட்டது."
            } else {
                if (on) "Flashlight turned on." else "Flashlight turned off."
            }
        } catch (e: Exception) {
            Log.w(TAG, "Flashlight toggle error: ${e.message}")
            if (tamil) "ஃப்ளாஷ்லைட்டை இயக்க முடியவில்லை." else "Could not toggle flashlight."
        }
    }

    private fun readBatteryStatus(context: Context, tamil: Boolean): String {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS) == BatteryManager.BATTERY_STATUS_CHARGING
        return if (tamil) {
            val state = if (charging) "சார்ஜ் ஆகிறது" else "சார்ஜ் ஆகவில்லை"
            "பேட்டரி $pct% உள்ளது, $state."
        } else {
            val state = if (charging) "charging" else "not charging"
            "Battery is $pct%, $state."
        }
    }

    private fun readStorageStatus(context: Context, tamil: Boolean): String {
        return try {
            val stat = StatFs(Environment.getDataDirectory().path)
            val freeGb = (stat.availableBlocksLong * stat.blockSizeLong) / (1024L * 1024L * 1024L)
            val totalGb = (stat.blockCountLong * stat.blockSizeLong) / (1024L * 1024L * 1024L)
            if (tamil) "மொத்த சேமிப்பகம் $totalGb GB, இதில் $freeGb GB காலியாக உள்ளது."
            else "Total storage $totalGb GB, $freeGb GB available."
        } catch (_: Exception) {
            if (tamil) "சேமிப்பக அளவைப் படிக்க முடியவில்லை." else "Could not read storage status."
        }
    }

    private fun setVolumePercent(context: Context, pct: Int, tamil: Boolean): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return if (tamil) "ஒலியளவை மாற்ற முடியவில்லை." else "Could not adjust volume."
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val idx = (max * (pct / 100f)).toInt().coerceIn(0, max)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, idx, AudioManager.FLAG_SHOW_UI)
        return if (tamil) "ஒலியளவு $pct% ஆக அமைக்கப்பட்டது." else "Media volume set to $pct%."
    }

    private fun adjustVolumeFromUtterance(context: Context, lower: String, tamil: Boolean): String? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        val pctMatch = Regex("(\\d{1,3})\\s*%?").find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (pctMatch != null && pctMatch in 0..100) {
            return setVolumePercent(context, pctMatch, tamil)
        }
        val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val currentPct = (current * 100) / max
        return when {
            lower.containsAny("mute", "silent", "zero", "ம்யூட்") -> setVolumePercent(context, 0, tamil)
            lower.containsAny("full", "max", "100", "முழு") -> setVolumePercent(context, 100, tamil)
            lower.containsAny("up", "increase", "high", "kootu", "ethi", "அதிகம்", "ஏத்து") ->
                setVolumePercent(context, (currentPct + 20).coerceAtMost(100), tamil)
            lower.containsAny("down", "decrease", "low", "kammi", "kurai", "குறை") ->
                setVolumePercent(context, (currentPct - 20).coerceAtLeast(0), tamil)
            else -> null
        }
    }

    private fun openWifiPanel(context: Context, tamil: Boolean): String {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivityAsAura(intent) }
        return if (tamil) "வைஃபை அமைப்புகள் திறக்கப்பட்டது." else "Opened Wi-Fi settings."
    }

    private fun openBluetoothSettings(context: Context, tamil: Boolean): String {
        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivityAsAura(intent) }
        return if (tamil) "புளூடூத் அமைப்புகள் திறக்கப்பட்டது." else "Opened Bluetooth settings."
    }

    private fun extractYouTubeQuery(clean: String): String? {
        val stripped = clean
            .replace(Regex("(?i)\\b(hey\\s+zara|zara|youtube|la|-la|il|in|on|search|play|panna|pannu|pannunga|podu|paadu|podunga|video|paattu|song|songs|music)\\b"), " ")
            .replace(Regex("யூடியூப்|பாட்டு|போடு|வீடியோ|தேடு|இல்|ல"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return stripped.takeIf { it.length >= 2 }
    }

    private fun launchYouTubeQuery(context: Context, query: String, tamil: Boolean): String {
        val ytUri = Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
        val intent = Intent(Intent.ACTION_VIEW, ytUri).apply {
            setPackage("com.google.android.youtube")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = runCatching { context.startActivityAsAura(intent) }.isSuccess ||
            runCatching { context.startActivityAsAura(Intent(Intent.ACTION_VIEW, ytUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        return if (launched) {
            if (tamil) "யூடியூபில் '$query' தேடித் திறக்கிறேன்." else "Searching '$query' on YouTube."
        } else {
            if (tamil) "யூடியூப் திறக்க முடியவில்லை." else "Could not open YouTube."
        }
    }

    private fun tryQuickCall(context: Context, clean: String, lower: String, tamil: Boolean): String? {
        if (!lower.containsAny("call", "dial", "அழை", "கூப்பிடு")) return null
        if (lower.containsAny("missed call", "whatsapp", "reminder", "history")) return null

        val digits = clean.filter { it.isDigit() || it == '+' }
        var targetNumber: String? = digits.takeIf { it.length >= 7 }
        var displayLabel = targetNumber

        if (targetNumber == null) {
            var candidate = clean
                .replace(Regex("(?i)\\b(hey\\s+zara|zara|call|dial|phone|number|pannu|pannunga|to)\\b"), " ")
                .replace(Regex("அழை|கூப்பிடு|பண்ணு|போன்"), " ")
                .trim()
            for (suffix in listOf("-ukku", "ukku", "-kku", "kku", "-ku", "ku", "க்கு", "கு")) {
                if (candidate.endsWith(suffix, ignoreCase = true) && candidate.length > suffix.length + 1) {
                    candidate = candidate.substring(0, candidate.length - suffix.length).trim()
                    break
                }
            }
            if (candidate.length < 2) return null
            val resolved = resolveContactNumber(context, candidate) ?: return null
            targetNumber = resolved.second
            displayLabel = resolved.first
        }

        val canCallDirect = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        val action = if (canCallDirect) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, Uri.parse("tel:${Uri.encode(targetNumber)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivityAsAura(intent) }
        return if (tamil) "$displayLabel-க்கு கால் செய்கிறேன்." else "Calling $displayLabel."
    }

    private fun openWhatsAppChat(context: Context, recipient: String, message: String, tamil: Boolean): String {
        val digits = recipient.filter { it.isDigit() }
        val number = if (digits.length >= 7) {
            digits
        } else {
            resolveContactNumber(context, recipient)?.second?.filter { it.isDigit() }.orEmpty()
        }
        val cleanPhone = when {
            number.length == 10 -> "91$number"
            else -> number
        }
        val url = if (cleanPhone.isNotBlank()) {
            "https://api.whatsapp.com/send?phone=$cleanPhone" +
                if (message.isNotBlank()) "&text=${Uri.encode(message)}" else ""
        } else {
            "https://api.whatsapp.com/send?text=${Uri.encode(message)}"
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            setPackage("com.whatsapp")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val ok = runCatching { context.startActivityAsAura(intent) }.isSuccess ||
            runCatching { context.startActivityAsAura(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        return if (ok) {
            if (tamil) "$recipient-க்கு வாட்ஸ்அப் திறக்கப்பட்டது." else "Opened WhatsApp chat for $recipient."
        } else {
            if (tamil) "வாட்ஸ்அப் திறக்க முடியவில்லை." else "Could not open WhatsApp."
        }
    }

    private fun trySetAlarmFromUtterance(context: Context, lower: String, tamil: Boolean): String? {
        if (!lower.containsAny("alarm", "அலாரம்")) return null
        if (lower.containsAny("cancel", "delete", "off", "நிறுத்து", "ரத்து")) return null

        val p = Pattern.compile("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|manikku|mani|மணிக்கு|மணி)?")
        val m = p.matcher(lower)
        if (!m.find()) return null
        var hour = m.group(1)?.toIntOrNull() ?: return null
        val minute = m.group(2)?.toIntOrNull() ?: 0
        val mer = m.group(3)?.lowercase(Locale.ROOT).orEmpty()
        if (mer == "pm" && hour in 1..11) hour += 12
        if (mer == "am" && hour == 12) hour = 0
        if (hour !in 0..23 || minute !in 0..59) return null

        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val ok = runCatching { context.startActivityAsAura(intent) }.isSuccess
        if (!ok) return null
        val hhmm = String.format(Locale.US, "%02d:%02d", hour, minute)
        return if (tamil) "$hhmm-க்கு அலாரம் செட் செய்யப்பட்டது." else "Alarm set for $hhmm."
    }

    private val NON_APP_FILLERS = setOf(
        "app", "the", "this", "that", "one", "for", "and", "or", "in", "on", "to", "it",
        "is", "me", "my", "we", "he", "she", "no", "ok", "okay", "hey", "zara", "aura",
        "ஒரு", "இந்த", "அந்த", "ஆப்", "என்", "நான்", "நீ",
    )

    private val EXPLICIT_OPEN_VERBS = setOf(
        "open", "launch", "start", "run", "திற", "ஓபன்", "திறக்க", "ஆன்",
    )

    /**
     * Creator identity responder so asking who created/built Zara AI always answers cleanly
     * in Tamil (even offline or on any backend model).
     */
    internal fun tryCreatorIdentityQuestion(lower: String, tamil: Boolean): String? {
        val asksCreator = lower.containsAny(
            "who created", "who made", "who built", "who developed", "who designed",
            "your creator", "your developer", "your maker", "your founder",
            "yaaru create", "yaru create", "yaar create", "yaaru build", "yaru build",
            "yaaru make", "yaru make", "create pannathu", "create pannanga", "create panna",
            "create panni", "pannathu yaaru", "pannathu yaru", "pannanga yaaru", "pannanga yaru",
            "yaaru pannanga", "yaru pannanga", "yaaru senja", "yaru senja", "senjathu yaaru",
            "uruvakiyathu", "uruvakkina", "uruvakina",
            "உருவாக்கினா", "உருவாக்கினார்", "உருவாக்கியது", "உன்னை யார்", "உன்னை யாரு",
            "செய்தது யார்", "கிரியேட்டர்", "டெவலப்பர்",
        )
        if (!asksCreator) return null
        return if (tamil) {
            "என்னை மோகன்ராஜ் (Hexvora) உருவாக்கினார். நான் உங்கள் தமிழ் மற்றும் Tanglish AI உதவியாளர் ஜாரா (Zara AI). சொல்லுங்க, என்ன உதவி செய்யட்டும்?"
        } else {
            "I was created and built by Mohanraj (Hexvora). I am Zara AI, your personal assistant."
        }
    }

    /**
     * Guard against spurious voice transcriptions (e.g., Android STT mishearing background noise
     * or Tamil speech as "Morphe") accidentally triggering `launch_app` inside the LLM agent.
     *
     * Returns the matched installed app label if the voice utterance is an ambiguous bare app-name
     * hallucination without an explicit open/action intent; null otherwise.
     */
    fun findUnrequestedBareAppMatch(context: Context, rawText: String): String? {
        val clean = rawText.trim()
        if (clean.isBlank()) return null
        val lower = clean.lowercase(Locale.ROOT)
        // If user explicitly asked to open/launch/use/search something, allow normal handling.
        if (hasExplicitOpenVerb(lower)) return null
        val words = lower.split(Regex("[\\s.,!?]+")).filter { it.isNotBlank() }
        if (words.isEmpty() || words.size > 3) return null

        val hasActionIntent = lower.containsAny(
            "call", "dial", "message", "whatsapp", "play", "song", "video", "alarm", "timer",
            "battery", "storage", "torch", "flash", "volume", "wifi", "bluetooth", "weather",
            "time", "date", "what", "who", "how", "why", "when", "where", "tell", "check",
            "find", "search", "read", "send", "make", "set", "turn",
            "பண்ணு", "போடு", "சொல்லு", "காட்டு", "என்ன", "எவ்வளவு", "யார்", "எங்கே", "எப்போது",
        )
        if (hasActionIntent) return null

        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = runCatching { pm.queryIntentActivities(mainIntent, 0) }.getOrDefault(emptyList())

        // Known STT phonetic hallucinations for "Morphe" or similar bare 1-2 word app-name hits.
        if (isMorpheNoiseWords(words)) {
            val morpheApp = apps.firstOrNull {
                val label = it.loadLabel(pm).toString()
                label.contains("morph", ignoreCase = true) ||
                    it.activityInfo.packageName.contains("morph", ignoreCase = true)
            }
            return morpheApp?.loadLabel(pm)?.toString() ?: "Morphe"
        }

        // For any single bare word matching an installed launcher app (except Zara AI itself),
        // avoid auto-opening unless user actually says "open".
        if (words.size == 1 && words[0].length >= 3 && words[0] !in NON_APP_FILLERS) {
            val bare = words[0]
            val hit = apps.firstOrNull {
                it.activityInfo.packageName != context.packageName &&
                    it.loadLabel(pm).toString().trim().equals(bare, ignoreCase = true)
            }
            if (hit != null) {
                return hit.loadLabel(pm).toString()
            }
        }
        return null
    }

    internal fun isMorpheNoiseWords(words: List<String>): Boolean =
        words.any {
            it in setOf("morphe", "morph", "morf", "morfi", "morphi", "morfy", "morphy", "மோர்ஃப்", "மோர்ஃபே", "மார்பு", "மோர்ஃபி")
        }

    internal fun hasExplicitOpenVerb(lower: String): Boolean {
        if (lower.contains("?")) return true
        val words = lower.split(Regex("[\\s.,!?]+")).filter { it.isNotBlank() }
        return words.any { it in EXPLICIT_OPEN_VERBS } ||
            lower.containsAny("திற", "ஓபன்", "திறக்க")
    }

    private fun tryOpenAppFromUtterance(context: Context, clean: String, lower: String, tamil: Boolean): String? {
        val isOpen = lower.endsWith("open pannu") || lower.endsWith("open pannunga") ||
            lower.endsWith(" open") || lower.startsWith("open ") ||
            lower.startsWith("launch ") || lower.contains("திற") || lower.contains("ஓபன்")
        if (!isOpen || clean.split(Regex("\\s+")).size > 5) return null

        val targetName = clean
            .replace(Regex("(?i)\\b(hey\\s+zara|zara|open|launch|start|pannu|pannunga|app|please)\\b"), " ")
            .replace("திற", " ")
            .replace("ஓபன்", " ")
            .replace("பண்ணு", " ")
            .trim()
        if (targetName.length < 3 || targetName.lowercase(Locale.ROOT) in NON_APP_FILLERS) return null

        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, 0)
        // Prefer exact match, then word/prefix match (>= 4 chars) — NEVER blind middle substring
        // matching (e.g. "or" matching inside "Morphe").
        val match = apps.firstOrNull {
            it.loadLabel(pm).toString().trim().equals(targetName, ignoreCase = true)
        } ?: apps.firstOrNull {
            val label = it.loadLabel(pm).toString().trim()
            val labelWords = label.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+"))
            labelWords.any { w -> w == targetName.lowercase(Locale.ROOT) } ||
                (targetName.length >= 4 && label.startsWith(targetName, ignoreCase = true))
        } ?: return null

        val pkg = match.activityInfo.packageName
        val label = match.loadLabel(pm).toString()
        val launch = pm.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return null
        runCatching { context.startActivityAsAura(launch) }
        return if (tamil) "$label திறக்கப்பட்டது." else "Opened $label."
    }

    private fun resolveContactNumber(context: Context, nameQuery: String): Pair<String, String>? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        return runCatching {
            val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val proj = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            )
            context.contentResolver.query(
                uri,
                proj,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$nameQuery%"),
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val dName = cursor.getString(0).orEmpty()
                    val num = cursor.getString(1).orEmpty()
                    if (num.isNotBlank()) dName to num else null
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun String.containsAny(vararg needles: String): Boolean =
        needles.any { this.contains(it, ignoreCase = true) }
}
