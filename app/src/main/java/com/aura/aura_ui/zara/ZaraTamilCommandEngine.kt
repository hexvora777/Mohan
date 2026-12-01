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
import com.aura.aura_ui.agent.hitl.AskUserAnswer
import com.aura.aura_ui.agent.hitl.AskUserBroker
import com.aura.aura_ui.services.startActivityAsAura
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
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
        val didPlaceCall: Boolean = false,
        val didEnterStandby: Boolean = false,
    )

    private data class CallExecutionResult(
        val replyText: String,
        val didPlaceCall: Boolean = false,
    )

    internal sealed interface ContactLookupResult {
        data class ExactUnique(val displayName: String, val number: String) : ContactLookupResult
        data class Ambiguous(val candidates: List<Pair<String, String>>) : ContactLookupResult
        data object MissingPermission : ContactLookupResult
        data object NotFound : ContactLookupResult
    }

    @Volatile private var pendingCallCandidates: List<Pair<String, String>> = emptyList()
    @Volatile private var pendingCallExpiresAtMs: Long = 0L

    /** Strip a leading attention/wake call ("Hey Zara", "Okay Zara", "Zara", "ஜாரா") if followed by a real command. */
    fun stripLeadingWakePhrase(rawText: String): String {
        val clean = rawText.trim()
        val match = LEADING_WAKE_PREFIX_REGEX.find(clean) ?: return clean
        val after = clean.substring(match.range.last + 1).trim()
        return after
    }

    /**
     * Try executing an instant safe local Tamil/Tanglish command (Torch, Battery, Storage, Volume,
     * Wi-Fi/Bluetooth settings, Alarm/Timer, YouTube search/play, App Launch).
     *
     * Returns null when the utterance is conversational, ambiguous, or multi-step so AURA's full
     * AI agent brain handles it intelligently.
     */
    fun tryDirectTamilCommand(
        context: Context,
        rawText: String,
        isActiveConversation: Boolean = false,
    ): DirectResult? {
        val ctx = prepareDirectContext(context, rawText, isActiveConversation) ?: return null
        if (ctx.earlyResult != null) return ctx.earlyResult

        tryPreCallDirectCommand(context, ctx.clean, ctx.lower, ctx.tamil, ctx.isActiveConversation, onBeforeCall = null)
            ?.let { return it }

        tryQuickCall(context, ctx.clean, ctx.lower, ctx.tamil, onBeforeCall = null)?.let { callRes ->
            return DirectResult(
                handled = true,
                replyText = callRes.replyText,
                summaryTitle = "Call",
                didPlaceCall = callRes.didPlaceCall,
            )
        }

        return tryPostCallDirectCommand(context, ctx.clean, ctx.lower, ctx.tamil)
    }

    /**
     * Suspending version of [tryDirectTamilCommand] used by interactive overlay/voice flows.
     * Supports showing Zara's top selection card ([AskUserBroker]) when multiple contacts match
     * and invoking [onBeforeCall] to minimize overlays before opening Phone / Dual-SIM UI.
     */
    suspend fun tryDirectTamilCommandSuspending(
        context: Context,
        rawText: String,
        isActiveConversation: Boolean = false,
        onBeforeCall: (() -> Unit)? = null,
    ): DirectResult? {
        val ctx = prepareDirectContext(context, rawText, isActiveConversation) ?: return null
        if (ctx.earlyResult != null) return ctx.earlyResult

        tryPreCallDirectCommand(context, ctx.clean, ctx.lower, ctx.tamil, ctx.isActiveConversation, onBeforeCall)
            ?.let { return it }

        tryQuickCallSuspending(context, ctx.clean, ctx.lower, ctx.tamil, onBeforeCall)?.let { callRes ->
            return DirectResult(
                handled = true,
                replyText = callRes.replyText,
                summaryTitle = "Call",
                didPlaceCall = callRes.didPlaceCall,
            )
        }

        return tryPostCallDirectCommand(context, ctx.clean, ctx.lower, ctx.tamil)
    }

    private data class DirectCommandContext(
        val clean: String,
        val lower: String,
        val tamil: Boolean,
        val isActiveConversation: Boolean,
        val earlyResult: DirectResult? = null,
    )

    private fun prepareDirectContext(
        context: Context,
        rawText: String,
        isActiveConversation: Boolean,
    ): DirectCommandContext? {
        if (!ZaraConfigStore.isDirectCommandsEnabled(context)) return null
        val initialClean = rawText.trim()
        if (initialClean.isBlank() || initialClean.startsWith("/")) return null
        val tamil = ZaraConfigStore.prefersTamil(context)

        val hadWakePrefix = LEADING_WAKE_PREFIX_REGEX.containsMatchIn(initialClean)
        val clean = if (hadWakePrefix) stripLeadingWakePhrase(initialClean) else initialClean
        if (hadWakePrefix && clean.isBlank()) {
            val shortAck = if (tamil) "சொல்லுங்க?" else "Yes?"
            return DirectCommandContext(
                clean = "",
                lower = "",
                tamil = tamil,
                isActiveConversation = isActiveConversation,
                earlyResult = DirectResult(handled = true, replyText = shortAck, summaryTitle = "Zara AI"),
            )
        }
        return DirectCommandContext(
            clean = clean,
            lower = clean.lowercase(Locale.ROOT),
            tamil = tamil,
            isActiveConversation = isActiveConversation,
        )
    }

    private fun tryPreCallDirectCommand(
        context: Context,
        clean: String,
        lower: String,
        tamil: Boolean,
        isActiveConversation: Boolean,
        onBeforeCall: (() -> Unit)?,
    ): DirectResult? {
        // -1b. Voice "Standby" command ("Standby ku po", "Go to standby", "ஸ்டாண்ட்பை")
        tryStandbyCommand(clean, lower, tamil)?.let { return it }

        // -0. Pending contact call disambiguation / confirmation follow-up
        tryResolvePendingCall(context, clean, lower, tamil, onBeforeCall)?.let { res ->
            return DirectResult(
                handled = true,
                replyText = res.replyText,
                summaryTitle = "Call",
                didPlaceCall = res.didPlaceCall,
            )
        }

        // 0. Creator & Identity ("Unna yaaru create pannanga?", "Who created you?", "Mohanraj bio")
        tryCreatorIdentityQuestion(lower, tamil)?.let { msg ->
            return DirectResult(handled = true, replyText = msg, summaryTitle = "Zara AI")
        }

        // 0b. Instant offline Time / Date / Day replies (<1 ms latency)
        tryTimeDateReply(lower, tamil)?.let { msg ->
            return DirectResult(handled = true, replyText = msg, summaryTitle = "Time / Date")
        }

        // 0c. Instant offline short greetings / gratitude
        tryGreetingOrThanks(clean, lower, tamil, isActiveConversation)?.let { msg ->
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

        return null
    }

    private fun tryPostCallDirectCommand(
        context: Context,
        clean: String,
        lower: String,
        tamil: Boolean,
    ): DirectResult? {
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

        val callTool = NativeTool(
            spec(
                ToolDescriptor(
                    name = "zara_call_contact",
                    description = "Place a direct phone call (ACTION_CALL when permitted, else pre-filled dialer) to a contact name, Tamil relation (Amma/Appa), or phone number.",
                    requiredParameters = listOf(
                        ToolParameterDescriptor("target", "Contact name, relation, or phone number", ToolParameterType.String),
                    ),
                    optionalParameters = emptyList(),
                ),
                risk = ToolRisk.ACT,
            ),
        ) { args, _ ->
            val target = args.str("target")
            if (target.isBlank()) {
                SourceResult("Contact name or number is required.", isError = true)
            } else {
                val tamil = ZaraConfigStore.prefersTamil(app)
                val resolved = resolveCallNumberAsync(app, target)
                SourceResult(placePhoneCall(app, target, resolved, tamil).replyText)
            }
        }

        return listOf(flashlightTool, volumeTool, deviceStatusTool, youtubeTool, whatsappTool, callTool)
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

    private fun clearPendingCall() {
        pendingCallCandidates = emptyList()
        pendingCallExpiresAtMs = 0L
    }

    private fun tryResolvePendingCall(
        context: Context,
        clean: String,
        lower: String,
        tamil: Boolean,
        onBeforeCall: (() -> Unit)? = null,
    ): CallExecutionResult? {
        val candidates = pendingCallCandidates
        if (candidates.isEmpty()) return null
        if (System.currentTimeMillis() > pendingCallExpiresAtMs) {
            clearPendingCall()
            return null
        }
        val trimmed = lower.replace(Regex("[.!?,\\s]+"), " ").trim()
        if (isCancelWord(trimmed)) {
            clearPendingCall()
            return CallExecutionResult(if (tamil) "சரி, கால் செய்யவில்லை." else "Okay, call cancelled.")
        }
        val labels = buildDisambiguatedOptionLabels(candidates)
        val chosen = matchDisambiguatedCandidate(trimmed, candidates, labels)
        if (chosen != null) {
            clearPendingCall()
            return placePhoneCall(context, chosen.first, chosen, tamil, onBeforeCall)
        }
        // User moved on to a different request — expire disambiguation so new request runs cleanly.
        clearPendingCall()
        return null
    }

    private sealed interface PreparedCallStep {
        data class Done(val result: CallExecutionResult) : PreparedCallStep
        data class NeedDisambiguation(
            val queryLabel: String,
            val candidates: List<Pair<String, String>>,
        ) : PreparedCallStep
    }

    private fun prepareQuickCallStep(
        context: Context,
        clean: String,
        lower: String,
        tamil: Boolean,
        onBeforeCall: (() -> Unit)?,
    ): PreparedCallStep? {
        val hasCallVerb = lower.containsAny(
            "call", "dial", "phone", "ring",
            "கால்", "போன்", "அழை", "கூப்பிடு", "கூப்டு", "பேசு", "பேசணும்", "பேச",
        ) || Regex("(?i)\\b(kal|kaal|cal|fone)\\b").containsMatchIn(lower)
        if (!hasCallVerb) return null
        if (lower.containsAny("missed call", "whatsapp", "reminder", "history", "log", "வந்த கால்")) return null

        val digits = clean.filter { it.isDigit() || it == '+' }
        val directDigits = digits.takeIf { it.count(Char::isDigit) >= 7 }
        if (directDigits != null) {
            clearPendingCall()
            return PreparedCallStep.Done(placePhoneCall(context, directDigits, directDigits to directDigits, tamil, onBeforeCall))
        }

        val variants = extractCallTargetVariants(clean)
        if (variants.isEmpty()) {
            val askWho = if (tamil) {
                "யாருக்கு கால் செய்ய வேண்டும்? பெயர் அல்லது போன் நம்பரைச் சொல்லுங்கள்."
            } else {
                "Who would you like to call? Please say their name or number."
            }
            return PreparedCallStep.Done(CallExecutionResult(askWho))
        }
        val queryLabel = variants.last()
        return when (val lookup = resolveContactLookupVariants(context, variants)) {
            is ContactLookupResult.ExactUnique -> {
                clearPendingCall()
                PreparedCallStep.Done(placePhoneCall(context, lookup.displayName, lookup.displayName to lookup.number, tamil, onBeforeCall))
            }
            is ContactLookupResult.Ambiguous -> {
                PreparedCallStep.NeedDisambiguation(queryLabel, lookup.candidates.take(4))
            }
            ContactLookupResult.MissingPermission -> PreparedCallStep.Done(
                CallExecutionResult(
                    if (tamil) {
                        "காண்டாக்ட்ஸ் அனுமதி (Contacts permission) இல்லாததால் $queryLabel-க்கு கால் செய்ய முடியவில்லை. Settings → Permissions Health சென்று Contacts அனுமதி கொடுங்கள்."
                    } else {
                        "Contacts permission is needed to find $queryLabel. Please enable it in Settings → Permissions Health."
                    },
                ),
            )
            ContactLookupResult.NotFound -> PreparedCallStep.Done(
                CallExecutionResult(
                    if (tamil) {
                        "'$queryLabel' என்ற பெயரில் காண்டாக்ட் எதுவும் கிடைக்கவில்லை. யாருக்கு கால் செய்ய வேண்டும்? சரியான பெயர் அல்லது நம்பரைச் சொல்லுங்கள்."
                    } else {
                        "I couldn't find a contact named '$queryLabel'. Please tell me the exact name or phone number."
                    },
                ),
            )
        }
    }

    private fun tryQuickCall(
        context: Context,
        clean: String,
        lower: String,
        tamil: Boolean,
        onBeforeCall: (() -> Unit)? = null,
    ): CallExecutionResult? {
        return when (val step = prepareQuickCallStep(context, clean, lower, tamil, onBeforeCall)) {
            null -> null
            is PreparedCallStep.Done -> step.result
            is PreparedCallStep.NeedDisambiguation -> CallExecutionResult(
                queueTextPendingDisambiguation(step.candidates, tamil),
            )
        }
    }

    private suspend fun tryQuickCallSuspending(
        context: Context,
        clean: String,
        lower: String,
        tamil: Boolean,
        onBeforeCall: (() -> Unit)?,
    ): CallExecutionResult? {
        return when (val step = prepareQuickCallStep(context, clean, lower, tamil, onBeforeCall)) {
            null -> null
            is PreparedCallStep.Done -> step.result
            is PreparedCallStep.NeedDisambiguation -> {
                val list = step.candidates
                val optionLabels = buildDisambiguatedOptionLabels(list)
                val cancelLabel = if (tamil) "வேண்டாம்" else "Cancel"
                val question: String
                val options: List<String>
                if (list.size == 1) {
                    val only = list[0].first
                    question = if (tamil) {
                        "'$only'-க்கு கால் செய்யட்டுமா?"
                    } else {
                        "Call $only?"
                    }
                    options = listOf(optionLabels[0], cancelLabel)
                } else {
                    question = if (tamil) {
                        "ஒன்றுக்கு மேற்பட்ட காண்டாக்டுகள் உள்ளன. யாருக்கு கால் செய்ய வேண்டும்?"
                    } else {
                        "Multiple contacts found. Who should I call?"
                    }
                    options = optionLabels
                }

                when (val ans = AskUserBroker.shared.ask(question, options, timeoutMs = 45_000L)) {
                    is AskUserAnswer.Answered -> {
                        val trimmed = ans.text.trim()
                        if (isCancelWord(trimmed.lowercase(Locale.ROOT))) {
                            CallExecutionResult(if (tamil) "சரி, கால் செய்யவில்லை." else "Okay, call cancelled.")
                        } else {
                            val chosen = matchDisambiguatedCandidate(trimmed.lowercase(Locale.ROOT), list, optionLabels)
                            if (chosen != null) {
                                clearPendingCall()
                                placePhoneCall(context, chosen.first, chosen, tamil, onBeforeCall)
                            } else {
                                CallExecutionResult(
                                    if (tamil) {
                                        "'$trimmed' புரியவில்லை. கால் ரத்து செய்யப்பட்டது."
                                    } else {
                                        "Cancelled call — '$trimmed' didn't match those contacts."
                                    },
                                )
                            }
                        }
                    }
                    AskUserAnswer.Dismissed, AskUserAnswer.Timeout -> {
                        CallExecutionResult(if (tamil) "சரி, கால் செய்யவில்லை." else "Okay, call cancelled.")
                    }
                    AskUserAnswer.Busy -> {
                        CallExecutionResult(queueTextPendingDisambiguation(list, tamil))
                    }
                }
            }
        }
    }

    private fun queueTextPendingDisambiguation(
        list: List<Pair<String, String>>,
        tamil: Boolean,
    ): String {
        pendingCallCandidates = list
        pendingCallExpiresAtMs = System.currentTimeMillis() + 45_000L
        return if (list.size == 1) {
            val only = list[0].first
            if (tamil) {
                "'$only'-க்கு கால் செய்யட்டுமா? 'ஆம்' அல்லது 'இல்லை' என்று சொல்லுங்கள்."
            } else {
                "Did you mean $only? Say yes to call or no to cancel."
            }
        } else {
            val numbered = list.mapIndexed { i, (name, _) -> "${i + 1}. $name" }.joinToString(", ")
            if (tamil) {
                "ஒன்றுக்கு மேற்பட்ட காண்டாக்டுகள் உள்ளன: $numbered. இதில் யாருக்கு கால் செய்ய வேண்டும்?"
            } else {
                "Multiple contacts found: $numbered. Who should I call?"
            }
        }
    }

    private fun isCancelWord(lowerTrimmed: String): Boolean = lowerTrimmed in setOf(
        "cancel", "no", "nope", "stop", "skip",
        "vendam", "venam", "illa", "illai",
        "வேண்டாம்", "வேணாம்", "இல்ல", "இல்லை", "நிறுத்து",
    )

    internal fun buildDisambiguatedOptionLabels(candidates: List<Pair<String, String>>): List<String> {
        val counts = candidates.groupingBy { it.first.lowercase(Locale.ROOT) }.eachCount()
        return candidates.map { (name, num) ->
            if ((counts[name.lowercase(Locale.ROOT)] ?: 0) > 1) {
                val tail = num.filter(Char::isDigit).takeLast(4)
                if (tail.isNotEmpty()) "$name ($tail)" else name
            } else {
                name
            }
        }
    }

    internal fun matchDisambiguatedCandidate(
        lowerTrimmed: String,
        candidates: List<Pair<String, String>>,
        optionLabels: List<String>,
    ): Pair<String, String>? {
        if (candidates.isEmpty() || lowerTrimmed.isBlank()) return null

        val exactIdx = optionLabels.indexOfFirst { it.equals(lowerTrimmed, ignoreCase = true) }
        if (exactIdx in candidates.indices) return candidates[exactIdx]

        if (candidates.size == 1 && lowerTrimmed in setOf(
                "yes", "yeah", "ok", "okay", "confirm", "call", "seri", "aama", "aamam",
                "pannu", "panna", "pannunga", "ஆம்", "ஆமா", "சரி", "பண்ணு", "பண்ணுங்க", "ஓகே",
            )
        ) {
            return candidates[0]
        }

        val ordinalIdx = when {
            lowerTrimmed in setOf("1", "first", "one", "onnu", "முதல்", "ஒன்னு", "ஒன்று", "ஃபர்ஸ்ட்") -> 0
            lowerTrimmed in setOf("2", "second", "two", "rendu", "ரெண்டு", "இரண்டு", "ரெண்டாவது") -> 1
            lowerTrimmed in setOf("3", "third", "three", "moonu", "மூணு", "மூன்று", "மூன்றாவது") -> 2
            lowerTrimmed in setOf("4", "fourth", "four", "naalu", "நாலு", "நான்கு", "நான்காவது") -> 3
            else -> -1
        }
        if (ordinalIdx in candidates.indices) return candidates[ordinalIdx]

        val queryDigits = lowerTrimmed.filter(Char::isDigit)
        if (queryDigits.length >= 4) {
            val byDigits = candidates.filter { (_, num) ->
                num.filter(Char::isDigit).endsWith(queryDigits)
            }
            if (byDigits.size == 1) return byDigits[0]
        }

        val byName = candidates.filter { (name, _) ->
            name.lowercase(Locale.ROOT).contains(lowerTrimmed) ||
                lowerTrimmed.contains(name.lowercase(Locale.ROOT))
        }
        if (byName.size == 1) return byName[0]

        return null
    }

    private suspend fun resolveCallNumberAsync(context: Context, rawTarget: String): Pair<String, String>? {
        val digits = rawTarget.filter { it.isDigit() || it == '+' }
        digits.takeIf { it.count(Char::isDigit) >= 7 }?.let { return it to it }
        val variants = extractCallTargetVariants(rawTarget).ifEmpty { listOf(rawTarget.trim()) }
        when (val lookup = resolveContactLookupVariants(context, variants)) {
            is ContactLookupResult.ExactUnique -> return lookup.displayName to lookup.number
            is ContactLookupResult.Ambiguous -> if (lookup.candidates.size == 1) return lookup.candidates[0]
            else -> Unit
        }
        val query = variants.last()
        return runCatching {
            withContext(Dispatchers.IO) {
                val res = com.aura.aura_ui.mcp.bridge.AppContactsBridge(context).resolveContact(query)
                if (res.candidates.size == 1) res.candidates[0].let { it.displayName to it.phoneNumber } else null
            }
        }.getOrNull()
    }

    internal fun normalizeDialableNumber(raw: String): String {
        val trimmed = raw.trim()
        val kept = trimmed.filter { it.isDigit() || it == '*' || it == '#' }
        return if (trimmed.startsWith("+") && kept.isNotEmpty()) "+$kept" else kept
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun placePhoneCall(
        context: Context,
        query: String,
        resolved: Pair<String, String>?,
        tamil: Boolean,
        onBeforeCall: (() -> Unit)? = null,
    ): CallExecutionResult {
        if (resolved == null) {
            return CallExecutionResult(
                if (tamil) {
                    "'$query' என்ற பெயரில் காண்டாக்ட் கிடைக்கவில்லை."
                } else {
                    "Could not find a contact matching '$query'."
                },
            )
        }
        val (displayLabel, rawNumber) = resolved
        val cleanNumber = normalizeDialableNumber(rawNumber).ifEmpty { rawNumber.trim() }
        if (cleanNumber.isBlank()) {
            return CallExecutionResult(
                if (tamil) {
                    "'$displayLabel' நம்பரை காண்டாக்ட்ஸில் கண்டுபிடிக்க முடியவில்லை."
                } else {
                    "Could not find a phone number for '$displayLabel'."
                },
            )
        }
        val telUri = Uri.fromParts("tel", cleanNumber, null)
        val canCallDirect = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED

        // Minimize Zara's overlay BEFORE launching the foreground call trampoline so Android's
        // Phone / Dual-SIM chooser UI renders cleanly in front without BAL suppression.
        onBeforeCall?.let { runCatching { it() } }

        val launchedViaTrampoline = CallLauncherActivity.launch(context, cleanNumber, directCall = canCallDirect)
        if (canCallDirect) {
            if (launchedViaTrampoline) {
                return CallExecutionResult(
                    if (tamil) "$displayLabel-க்கு கால் செய்கிறேன்." else "Calling $displayLabel.",
                    didPlaceCall = true,
                )
            }
            val placedTelecom = runCatching {
                val tm = context.getSystemService(android.telecom.TelecomManager::class.java)
                if (tm != null) {
                    tm.placeCall(telUri, android.os.Bundle())
                    true
                } else {
                    false
                }
            }.onFailure {
                Log.w(TAG, "TelecomManager.placeCall failed (${it.message}); falling back to ACTION_CALL")
            }.getOrDefault(false)
            if (placedTelecom) {
                return CallExecutionResult(
                    if (tamil) "$displayLabel-க்கு கால் செய்கிறேன்." else "Calling $displayLabel.",
                    didPlaceCall = true,
                )
            }
            val startedActivity = runCatching {
                context.startActivityAsAura(
                    Intent(Intent.ACTION_CALL, telUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.onFailure {
                Log.w(TAG, "ACTION_CALL activity launch failed: ${it.message}")
            }.isSuccess
            if (startedActivity) {
                return CallExecutionResult(
                    if (tamil) "$displayLabel-க்கு கால் செய்கிறேன்." else "Calling $displayLabel.",
                    didPlaceCall = true,
                )
            }
        }
        val dialed = launchedViaTrampoline || runCatching {
            context.startActivityAsAura(
                Intent(Intent.ACTION_DIAL, telUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.isSuccess
        return CallExecutionResult(
            replyText = if (dialed) {
                if (tamil) {
                    "$displayLabel நம்பரை டயலரில் திறந்துள்ளேன். நேரடியாக கால் செய்ய Settings → Permissions சென்று Phone calls அனுமதி கொடுங்கள்."
                } else {
                    "Opened $displayLabel in the dialer. Grant Phone calls permission in Settings → Permissions to place calls directly."
                }
            } else {
                if (tamil) "கால் செய்ய முடியவில்லை." else "Could not place the call."
            },
            didPlaceCall = dialed,
        )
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

    val CREATOR_FULL_BIO = """
        THE CREATOR BEHIND ZARA AI

        MOHANRAJ
        AI Developer | Independent Creator | Technology Innovator
        Pudukkottai, Tamil Nadu, India

        "Rooted in Tamil Heritage. Driven by Innovation. Built for the Future."

        I am Mohanraj, a Computer Science and Engineering graduate and independent technology developer from Pudukkottai, Tamil Nadu, India.

        Proud of my Tamil roots and inspired by the endless possibilities of technology, I believe that great innovations can emerge from anywhere in the world.

        My passion lies in Artificial Intelligence, intelligent automation, Android development, and next-generation digital experiences.

        As the creator and lead architect of ZARA AI, I aim to build an intelligent personal assistant that brings together voice technology, AI intelligence, automation, and seamless human interaction.

        I don't believe innovation belongs to a particular city, country, or technology hub. It begins with curiosity, grows through dedication, and becomes reality through creation.

        I carry the identity of my homeland while building technology with a global vision.

        My Roots: Pudukkottai, Tamil Nadu.
        My Language: Tamil.
        My Vision: Innovation Without Boundaries.

        MY SIGNATURE
        "From Tamil soil to a world of possibilities. My journey, my vision, my creation."

        MOHANRAJ
        Founder & Lead Architect – ZARA AI
        GitHub: @Hexvora777

        தமிழன் என்ற பெருமை. தொழில்நுட்பத்தில் ஒரு புதிய பயணம்.
    """.trimIndent()

    internal fun isStandbyVoiceCommand(clean: String, lower: String): Boolean {
        val stripped = stripLeadingWakePhrase(clean).ifBlank { lower }
            .lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]+"), " ")
            .replace(Regex("\\b(zara|aura|please|pls|ok|okay|now|just)\\b"), " ")
            .replace(Regex("(?:^|\\s)(?:ஜாரா|ப்ளீஸ்|ஓகே)(?=\\s|$)"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (stripped.isEmpty()) return false
        if (stripped.containsAny("torch", "flashlight", "wifi", "wi-fi", "bluetooth", "alarm", "call", "youtube", "whatsapp")) {
            return false
        }
        if (stripped.containsAny("standby", "stand by", "ஸ்டாண்ட்பை")) return true
        return stripped in setOf(
            "sleep", "go to sleep", "sleep mode", "sleep ku po",
            "be quiet", "stop listening", "mute mic", "mic off",
            "pothum", "podhum", "போதும்", "அமைதியா இரு", "கொஞ்சம் அமைதியா இரு", "தூங்கு",
        )
    }

    internal fun tryStandbyCommand(clean: String, lower: String, tamil: Boolean): DirectResult? {
        if (!isStandbyVoiceCommand(clean, lower)) return null
        val msg = if (tamil) {
            "சரி, Standby-ல் இருக்கிறேன். மீண்டும் 'Hey Zara' அல்லது 'Hey AURA' என்று சொல்லுங்கள்."
        } else {
            "Okay, entering standby mode. Say 'Hey Zara' or 'Hey AURA' whenever you need me."
        }
        return DirectResult(handled = true, replyText = msg, summaryTitle = "Standby", didEnterStandby = true)
    }

    /**
     * Creator identity responder so asking who created/built Zara AI or asking about Mohanraj
     * always answers proudly in Tamil (even offline or on any backend model).
     */
    internal fun tryCreatorIdentityQuestion(lower: String, tamil: Boolean): String? {
        val asksCreator = lower.containsAny(
            "who created", "who made", "who built", "who developed", "who designed",
            "your creator", "your developer", "your maker", "your founder", "creator behind",
            "yaaru create", "yaru create", "yaar create", "yaaru build", "yaru build",
            "yaaru make", "yaru make", "create pannathu", "create pannanga", "create panna",
            "create panni", "pannathu yaaru", "pannathu yaru", "pannanga yaaru", "pannanga yaru",
            "yaaru pannanga", "yaru pannanga", "yaaru senja", "yaru senja", "senjathu yaaru",
            "uruvakiyathu", "uruvakkina", "uruvakina",
            "உருவாக்கினா", "உருவாக்கினார்", "உருவாக்கியது", "உன்னை யார்", "உன்னை யாரு",
            "செய்தது யார்", "கிரியேட்டர்", "டெவலப்பர்",
            "about mohanraj", "who is mohanraj", "mohanraj paththi", "mohanraj pathi",
            "மோகன்ராஜ் பற்றி", "மோகன்ராஜ் யார்", "hexvora777",
        )
        if (!asksCreator) return null
        val wantsDetailedBio = lower.containsAny(
            "full", "detail", "details", "bio", "story", "profile", "about mohanraj",
            "who is mohanraj", "paththi", "pathi", "பற்றி", "விவரம்", "முழு", "signature",
        )
        if (wantsDetailedBio) return CREATOR_FULL_BIO
        return if (tamil) {
            "என்னை மோகன்ராஜ் (Hexvora) உருவாக்கினார்! அவர் தமிழ்நாடு, புதுக்கோட்டையைச் சேர்ந்த CSE பட்டதாரி, AI Developer மற்றும் ZARA AI-யின் Founder & Lead Architect (GitHub: @Hexvora777). 'தமிழன் என்ற பெருமை. தொழில்நுட்பத்தில் ஒரு புதிய பயணம்.' முழு விவரத்தையும் Settings → About → The Creator (Mohanraj) பகுதியில் பார்க்கலாம்."
        } else {
            "I was created by Mohanraj (Hexvora), a Computer Science and Engineering graduate, AI Developer, and Founder & Lead Architect of ZARA AI from Pudukkottai, Tamil Nadu, India (GitHub: @Hexvora777). 'From Tamil soil to a world of possibilities. My journey, my vision, my creation.'"
        }
    }

    internal fun tryTimeDateReply(lower: String, tamil: Boolean): String? {
        val asksTime = lower.containsAny(
            "what time", "current time", "time now", "ippo time", "time enna", "mani enna",
            "என்ன மணி", "மணி என்ன", "நேரம் என்ன", "இப்போ நேரம்",
        ) && !lower.containsAny("alarm", "timer", "reminder", "அலாரம்")
        if (asksTime) {
            val now = LocalTime.now()
            val formatted = now.format(DateTimeFormatter.ofPattern("h:mm a", Locale.US))
            return if (tamil) "இப்போது நேரம் $formatted." else "The current time is $formatted."
        }
        val asksDate = lower.containsAny(
            "what date", "today date", "today's date", "innaikku date", "innaikku enna date",
            "what day is it", "today day", "இன்னைக்கு தேதி", "இன்று என்ன தேதி", "என்ன கிழமை",
        ) && !lower.containsAny("calendar", "meeting", "schedule")
        if (asksDate) {
            val today = LocalDate.now()
            val dateStr = today.format(DateTimeFormatter.ofPattern("dd MMMM yyyy", Locale.US))
            val tamilDay = when (today.dayOfWeek) {
                DayOfWeek.SUNDAY -> "ஞாயிற்றுக்கிழமை"
                DayOfWeek.MONDAY -> "திங்கட்கிழமை"
                DayOfWeek.TUESDAY -> "செவ்வாய்க்கிழமை"
                DayOfWeek.WEDNESDAY -> "புதன்கிழமை"
                DayOfWeek.THURSDAY -> "வியாழக்கிழமை"
                DayOfWeek.FRIDAY -> "வெள்ளிக்கிழமை"
                DayOfWeek.SATURDAY -> "சனிக்கிழமை"
            }
            return if (tamil) "இன்று $tamilDay, $dateStr." else "Today is ${today.dayOfWeek.name.lowercase().replaceFirstChar { it.uppercase() }}, $dateStr."
        }
        return null
    }

    private val LEADING_WAKE_PREFIX_REGEX = Regex(
        pattern = "^(?:hey|ey|ஹே|ஏய்|ஏ)\\s*[,.-]*\\s*(?:zara|zahra|jara|sara|sarah|ஜாரா|ஜரா|சாரா)(?:\\s*[,:.!?-]+|\\s+|\$)",
        options = setOf(RegexOption.IGNORE_CASE),
    )

    internal fun tryGreetingOrThanks(
        clean: String,
        lower: String,
        tamil: Boolean,
        isActiveConversation: Boolean = false,
    ): String? {
        val trimmed = lower.replace(Regex("[.!?,\\s]+"), " ").trim()
        return when (trimmed) {
            "hi", "hello", "vanakkam", "வணக்கம்", "ஹாய்", "ஹலோ" ->
                if (isActiveConversation) {
                    if (tamil) "சொல்லுங்க, என்ன செய்ய வேண்டும்?" else "Yes, how can I help?"
                } else {
                    if (tamil) "வணக்கம்! நான் ஜாரா. சொல்லுங்க, என்ன உதவி செய்யட்டும்?" else "Hello! I'm Zara AI. How can I help you?"
                }
            "hey zara", "hey", "zara", "ஜாரா", "ஹே ஜாரா" ->
                if (tamil) "சொல்லுங்க?" else "Yes?"
            "how are you", "epdi irukka", "eppadi irukka", "epdi irukinga", "எப்படி இருக்க", "எப்படி இருக்கீங்க" ->
                if (tamil) "நான் ரொம்ப நன்றாக இருக்கிறேன்! உங்களுக்கு என்ன உதவி செய்யட்டும்?" else "I'm doing great! What can I help you with?"
            "thanks", "thank you", "nandri", "நன்றி", "ரொம்ப நன்றி" ->
                if (tamil) "பரவாயில்லை! எப்போது வேண்டுமானாலும் கூப்பிடுங்கள்." else "You're welcome! Let me know whenever you need help."
            else -> null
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

    private val TAMIL_CONTACT_ALIASES = mapOf(
        "அம்மா" to listOf("Amma", "Mom", "Mother", "Mummy", "Ammi"),
        "amma" to listOf("Amma", "Mom", "Mother", "Mummy"),
        "அப்பா" to listOf("Appa", "Dad", "Father", "Daddy"),
        "appa" to listOf("Appa", "Dad", "Father", "Daddy"),
        "அண்ணா" to listOf("Anna", "Brother", "Bro"),
        "அண்ணன்" to listOf("Annan", "Anna", "Brother", "Bro"),
        "தம்பி" to listOf("Thambi", "Brother"),
        "அக்கா" to listOf("Akka", "Sister", "Sis"),
        "தங்கை" to listOf("Thangai", "Sister"),
        "மாமா" to listOf("Mama", "Uncle"),
        "அத்தை" to listOf("Athai", "Aunty", "Aunt"),
        "தாத்தா" to listOf("Thatha", "Grandpa", "Grandfather"),
        "பாட்டி" to listOf("Paati", "Grandma", "Grandmother"),
    )

    private val CALL_FILLER_TOKENS_EN = Regex(
        "(?i)\\b(hey\\s+zara|zara|call|cal|kal|kaal|dial|phone|fone|ring|number|num|no|pannu|panna|pannunga|panra|panren|panunga|panu|panni|pannidu|podu|podunga|podra|sollu|sollunga|kudu|kudunga|sey|seyyunga|please|pls|to|a|the|ku|kku|ukku|vukku|kitta|oda|la)\\b",
    )
    private val CALL_FILLER_TOKENS_TA = Regex(
        "அழைக்கவும்|அழை|கூப்பிடு|கூப்டு|பண்ணுங்க|பண்ணு|பண்ணா|பண்ண|பண்ற|பண்ணிடு|போடுங்க|போடு|செய்யுங்க|செய்|கால்|போன்|பேசணும்|பேசு|பேச|நம்பருக்கு|நம்பர்",
    )
    private val RELATION_HONORIFIC_TOKENS = Regex(
        "(?i)(?:\\b(?:sister|sis|akka|thangachi|brother|bro|anna|annan|thambi|sir|madam|mam|ji|avargal)\\b|அக்கா|அண்ணா|அண்ணன்|தம்பி|தங்கை|சார்|மேடம்)",
    )

    internal fun extractCallTargetVariants(clean: String): List<String> {
        var candidate = clean
            .replace(CALL_FILLER_TOKENS_EN, " ")
            .replace(CALL_FILLER_TOKENS_TA, " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val dativeU = "\u0BC1\u0B95\u0BCD\u0B95\u0BC1"
        if (candidate.endsWith(dativeU) && candidate.length > dativeU.length + 1 &&
            !candidate.endsWith("வுக்கு")
        ) {
            // Morphology: e.g. "மோகனுக்கு" -> strip "ுக்கு" (5 chars) and restore virama "்" -> "மோகன்"
            candidate = candidate.dropLast(dativeU.length) + "\u0BCD"
        } else {
            val suffixes = listOf(
                "-vukku", "vukku", "-ukku", "ukku", "-kku", "kku", "-ku", "ku",
                "-kitta", "kitta", "-oda", "oda",
                "விற்கு", "வுக்கு", "ிற்கு", "உக்கு", "இக்கு", "க்கு", "கு", "கிட்ட", "உடன்",
            )
            for (suffix in suffixes) {
                if (candidate.endsWith(suffix, ignoreCase = true) && candidate.length > suffix.length + 1) {
                    candidate = candidate.substring(0, candidate.length - suffix.length).trim()
                    break
                }
            }
        }
        val primary = candidate.trim('-', '_', ' ', ',', '.').takeIf { it.length >= 2 } ?: return emptyList()
        val strippedHonorific = primary
            .replace(RELATION_HONORIFIC_TOKENS, " ")
            .replace(Regex("\\s+"), " ")
            .trim('-', '_', ' ', ',', '.')
            .takeIf { it.length >= 2 && !it.equals(primary, ignoreCase = true) }

        return if (strippedHonorific != null) listOf(primary, strippedHonorific) else listOf(primary)
    }

    internal fun extractCallTargetCandidate(clean: String): String? {
        val variants = extractCallTargetVariants(clean)
        return variants.lastOrNull()
    }

    internal fun transliterateTamilToLatin(text: String): String {
        val vowelIndep = mapOf(
            'அ' to "a", 'ஆ' to "aa", 'இ' to "i", 'ஈ' to "ee",
            'உ' to "u", 'ஊ' to "oo", 'எ' to "e", 'ஏ' to "e",
            'ஐ' to "ai", 'ஒ' to "o", 'ஓ' to "o", 'ஔ' to "au", 'ஃ' to "h",
        )
        val consonants = mapOf(
            'க' to "k", 'ங' to "ng", 'ச' to "s", 'ஞ' to "nj", 'ட' to "t",
            'ண' to "n", 'த' to "th", 'ந' to "n", 'ப' to "p", 'ம' to "m",
            'ய' to "y", 'ர' to "r", 'ல' to "l", 'வ' to "v", 'ழ' to "zh",
            'ள' to "l", 'ற' to "r", 'ன' to "n", 'ஜ' to "j", 'ஷ' to "sh",
            'ஸ' to "s", 'ஹ' to "h", 'ஶ' to "sh",
        )
        val vowelSigns = mapOf(
            'ா' to "a", 'ி' to "i", 'ீ' to "ee", 'ு' to "u", 'ூ' to "oo",
            'ெ' to "e", 'ே' to "e", 'ை' to "ai", 'ொ' to "o", 'ோ' to "o",
            'ௌ' to "au", '்' to "",
        )
        val sb = StringBuilder()
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            val cons = consonants[ch]
            if (cons != null) {
                sb.append(cons)
                val next = text.getOrNull(i + 1)
                val sign = if (next != null) vowelSigns[next] else null
                if (sign != null) {
                    sb.append(sign)
                    i += 2
                } else {
                    sb.append('a')
                    i += 1
                }
            } else {
                sb.append(vowelIndep[ch] ?: ch)
                i += 1
            }
        }
        return sb.toString().lowercase(Locale.ROOT)
    }

    private fun phoneticNorm(s: String): String = s.lowercase(Locale.ROOT)
        .replace("ph", "f")
        .replace("bh", "b")
        .replace("dh", "d")
        .replace("th", "t")
        .replace("kh", "k")
        .replace("gh", "g")
        .replace("sh", "s")
        .replace("zh", "l")
        .replace("aa", "a")
        .replace("ee", "i")
        .replace("oo", "u")
        .replace("k", "g") // Tamil intervocalic 'க' maps closely to 'g'/'h'
        .replace(Regex("[^a-z0-9]"), "")

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(curr[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }

    private fun loadContacts(context: Context): List<Pair<String, String>>? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val contacts = mutableListOf<Pair<String, String>>()
        runCatching {
            val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val proj = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            )
            context.contentResolver.query(uri, proj, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val dName = cursor.getString(0).orEmpty().trim()
                    val num = cursor.getString(1).orEmpty().trim()
                    if (dName.isNotEmpty() && num.isNotEmpty()) {
                        contacts.add(dName to num)
                    }
                }
            }
        }
        return contacts
    }

    private fun resolveContactLookup(context: Context, nameQuery: String): ContactLookupResult {
        val contacts = loadContacts(context) ?: return ContactLookupResult.MissingPermission
        return matchContactsFromList(nameQuery, contacts)
    }

    private fun resolveContactLookupVariants(context: Context, variants: List<String>): ContactLookupResult {
        val contacts = loadContacts(context) ?: return ContactLookupResult.MissingPermission
        return matchContactsFromVariants(variants, contacts)
    }

    internal fun matchContactsFromVariants(
        variants: List<String>,
        rawContacts: List<Pair<String, String>>,
    ): ContactLookupResult {
        if (variants.isEmpty()) return ContactLookupResult.NotFound
        for (variant in variants) {
            val exactRes = matchContactsFromList(variant, rawContacts, exactOnly = true)
            if (exactRes !is ContactLookupResult.NotFound) return exactRes
        }
        return matchContactsFromList(variants.last(), rawContacts, exactOnly = false)
    }

    private fun resolveContactNumber(context: Context, nameQuery: String): Pair<String, String>? =
        when (val res = resolveContactLookup(context, nameQuery)) {
            is ContactLookupResult.ExactUnique -> res.displayName to res.number
            is ContactLookupResult.Ambiguous -> res.candidates.firstOrNull()
            else -> null
        }

    /**
     * Pure JVM contact matcher with strict exact-name-first priority:
     * - Calling "Amma" with exact "Amma" + "Hari Amma" + "Frd Amma" dials "Amma" immediately.
     * - Multiple contacts with identical display name (e.g. 2x "Amma") return [Ambiguous].
     * - Partial word/prefix/fuzzy matches run ONLY when no exact full name exists and prompt for confirmation.
     */
    internal fun matchContactsFromList(
        nameQuery: String,
        rawContacts: List<Pair<String, String>>,
        exactOnly: Boolean = false,
    ): ContactLookupResult {
        val cleanQ = nameQuery.trim()
        if (cleanQ.length < 2) return ContactLookupResult.NotFound

        val deduped = LinkedHashMap<String, Pair<String, String>>()
        for ((name, num) in rawContacts) {
            val d = name.trim()
            val n = num.trim()
            if (d.isEmpty() || n.isEmpty()) continue
            val digitsKey = n.filter(Char::isDigit).takeLast(10).ifEmpty { n }
            val key = "${d.lowercase(Locale.ROOT)}|$digitsKey"
            deduped.putIfAbsent(key, d to n)
        }
        val contacts = deduped.values.toList()
        if (contacts.isEmpty()) return ContactLookupResult.NotFound

        val transliterated = if (cleanQ.any { it in '\u0B80'..'\u0BFF' }) transliterateTamilToLatin(cleanQ) else ""
        val aliasList = TAMIL_CONTACT_ALIASES[cleanQ.lowercase(Locale.ROOT)].orEmpty()
        val searchTerms = (listOf(cleanQ, transliterated) + aliasList)
            .map { it.trim() }
            .filter { it.length >= 2 }
            .distinct()
        val rawLowerTerms = searchTerms.map { it.lowercase(Locale.ROOT) }.toSet()
        val phoneticTerms = searchTerms.map(::phoneticNorm).filter { it.length >= 2 }.distinct()

        // Tier 1A: Exact full-name match ONLY ("Amma" matches ONLY "Amma", never "Hari Amma").
        val exactFullMatches = mutableListOf<Pair<String, String>>()
        for ((dName, num) in contacts) {
            val lowerName = dName.lowercase(Locale.ROOT)
            val normFull = phoneticNorm(dName)
            val isExactFull = lowerName in rawLowerTerms ||
                (normFull.length >= 3 && phoneticTerms.any { it == normFull })
            if (isExactFull) {
                exactFullMatches.add(dName to num)
            }
        }
        if (exactFullMatches.size == 1) {
            return ContactLookupResult.ExactUnique(exactFullMatches[0].first, exactFullMatches[0].second)
        }
        if (exactFullMatches.size > 1) {
            return ContactLookupResult.Ambiguous(exactFullMatches.take(5))
        }
        if (exactOnly) return ContactLookupResult.NotFound

        // Tier 1B: Whole-word match (only reached when no exact full-name contact exists).
        val wholeWordMatches = mutableListOf<Pair<String, String>>()
        for ((dName, num) in contacts) {
            val tokens = dName.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+"))
                .map(::phoneticNorm).filter { it.length >= 3 }
            val isWholeWord = tokens.any { tok -> phoneticTerms.any { pq -> pq.length >= 3 && tok == pq } }
            if (isWholeWord) {
                wholeWordMatches.add(dName to num)
            }
        }
        if (wholeWordMatches.isNotEmpty()) {
            return ContactLookupResult.Ambiguous(wholeWordMatches.take(5))
        }

        // Tier 2: Word-prefix match requiring BOTH query and target token >= 3 chars (never match 1-2 char names like "Aa").
        val prefixMatches = mutableListOf<Pair<String, String>>()
        for ((dName, num) in contacts) {
            val tokens = dName.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+"))
                .map(::phoneticNorm).filter { it.length >= 3 }
            val normFull = phoneticNorm(dName)
            val candidateTokens = (tokens + listOfNotNull(normFull.takeIf { it.length >= 3 })).distinct()
            val matchesPrefix = candidateTokens.any { tok ->
                phoneticTerms.any { pq -> pq.length >= 3 && tok.startsWith(pq) }
            }
            if (matchesPrefix) prefixMatches.add(dName to num)
        }
        if (prefixMatches.isNotEmpty()) {
            return ContactLookupResult.Ambiguous(prefixMatches.take(4))
        }

        // Tier 3: Conservative Levenshtein fuzzy match requiring length >= 4 on both sides (asks confirmation).
        val scoredFuzzy = mutableListOf<Pair<Int, Pair<String, String>>>()
        for ((dName, num) in contacts) {
            val tokens = dName.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+"))
                .map(::phoneticNorm).filter { it.length >= 4 }
            val normFull = phoneticNorm(dName)
            val candidateTokens = (tokens + listOfNotNull(normFull.takeIf { it.length >= 4 })).distinct()
            if (candidateTokens.isEmpty()) continue
            var bestDist = Int.MAX_VALUE
            for (pq in phoneticTerms.filter { it.length >= 4 }) {
                val maxAllowed = (pq.length / 4).coerceAtLeast(1)
                for (tok in candidateTokens) {
                    val d = levenshtein(pq, tok)
                    if (d <= maxAllowed && d < bestDist) bestDist = d
                }
            }
            if (bestDist < Int.MAX_VALUE) scoredFuzzy.add(bestDist to (dName to num))
        }
        if (scoredFuzzy.isNotEmpty()) {
            val top = scoredFuzzy.sortedBy { it.first }.map { it.second }.take(4)
            return ContactLookupResult.Ambiguous(top)
        }
        return ContactLookupResult.NotFound
    }

    private fun String.containsAny(vararg needles: String): Boolean =
        needles.any { this.contains(it, ignoreCase = true) }
}
