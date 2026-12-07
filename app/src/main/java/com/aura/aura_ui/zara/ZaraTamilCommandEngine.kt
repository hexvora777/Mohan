package com.aura.aura_ui.zara

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.aura.aura_ui.accessibility.AuraAccessibilityService
import com.aura.aura_ui.accessibility.ScreenGeometry
import com.aura.aura_ui.accessibility.UIElementData
import com.aura.aura_ui.accessibility.UITreeExtractor
import com.aura.aura_ui.agentcore.NativeTool
import com.aura.aura_ui.agentcore.Origin
import com.aura.aura_ui.agentcore.SecretPatterns
import com.aura.aura_ui.agentcore.SourceResult
import com.aura.aura_ui.agentcore.ToolHub
import com.aura.aura_ui.agentcore.ToolOrigin
import com.aura.aura_ui.agentcore.ToolRisk
import com.aura.aura_ui.agentcore.ToolSpec
import com.aura.aura_ui.agent.hitl.AskUserAnswer
import com.aura.aura_ui.agent.hitl.AskUserBroker
import com.aura.aura_ui.mcp.AppRestrictedApps
import com.aura.aura_ui.mcp.bridge.AppContactsBridge
import com.aura.aura_ui.mcp.bridge.AppDeviceBridge
import com.aura.aura_ui.mcp.bridge.AppNotificationBridge
import com.aura.aura_ui.mcp.bridge.AppSystemIntentBridge
import com.aura.aura_ui.services.startActivityAsAura
import com.aura.mcp.bridge.SpecialAccessState
import com.aura.mcp.bridge.SystemIntentSpec
import com.aura.mcp.server.SensitivePolicy
import com.aura.mcp.tools.NotificationDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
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

    internal data class CallExecutionResult(
        val replyText: String,
        val didPlaceCall: Boolean = false,
        val didOpenDialer: Boolean = false,
        val errorCode: String? = null,
        val awaitingDisambiguation: Boolean = false,
    )

    internal data class WhatsAppOpenResult(
        val replyText: String,
        val success: Boolean,
        val openedApp: String? = null,
        val errorCode: String? = null,
        val status: ExecutionStatus = if (success) ExecutionStatus.PREFILLED else ExecutionStatus.FAILED,
        val resolvedRecipient: String? = null,
        val resolvedDigits: String? = null,
        val verificationEvidence: String = "",
    )

    internal data class WhatsAppSendUiMatch(
        val sendButton: UIElementData?,
        val recipientConfirmed: Boolean,
        val wrongChatDetected: Boolean,
        val observedHeader: String?,
    )

    internal data class HardwareActionResult(
        val replyText: String,
        val status: ExecutionStatus,
        val verificationEvidence: String,
        val userInteractionRequired: Boolean = false,
        val errorCode: String? = null,
    )

    internal sealed interface ContactLookupResult {
        data class ExactUnique(val displayName: String, val number: String) : ContactLookupResult
        data class Ambiguous(val candidates: List<Pair<String, String>>) : ContactLookupResult
        data object MissingPermission : ContactLookupResult
        data object NotFound : ContactLookupResult
    }

    @Volatile private var pendingCallCandidates: List<Pair<String, String>> = emptyList()
    @Volatile private var pendingCallSttQuery: String = ""
    @Volatile private var pendingCallExpiresAtMs: Long = 0L

    internal fun hasPendingCall(): Boolean =
        pendingCallCandidates.isNotEmpty() && System.currentTimeMillis() <= pendingCallExpiresAtMs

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
            val reqAct = when {
                lower.containsAny("off", "disable", "ஆஃப்") -> "off"
                lower.containsAny("on", "enable", "ஆன்") -> "on"
                else -> null
            }
            return DirectResult(handled = true, replyText = openBluetoothSettings(context, tamil, reqAct), summaryTitle = "Bluetooth")
        }

        // 6. YouTube song / video search & play ("YouTube la ilayaraja paattu podu", "YouTube open panni Leo song play pannu")
        if (lower.containsAny("youtube", "யூடியூப்") &&
            !lower.endsWith("open pannu") &&
            !lower.endsWith("open pannunga") &&
            !lower.startsWith("open youtube")
        ) {
            val query = extractYouTubeQuery(clean)
            if (!query.isNullOrBlank()) {
                return DirectResult(handled = true, replyText = launchYouTubeQuery(context, query, tamil), summaryTitle = "YouTube")
            }
            if (lower.containsAny("song", "music", "paattu", "pattu", "video", "play", "open", "பாட்டு", "பாடல்", "மியூசிக்", "திற")) {
                return DirectResult(handled = true, replyText = launchYouTubeHome(context, tamil), summaryTitle = "YouTube")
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
        fun spec(
            descriptor: ToolDescriptor,
            risk: ToolRisk = ToolRisk.ACT,
            egress: Boolean = false,
            resultOrigin: Origin? = null,
        ) = ToolSpec(descriptor, risk, ToolOrigin.NATIVE, ToolHub.CORE, resultOrigin = resultOrigin, egress = egress)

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
            val res = toggleFlashlightVerified(app, enabled, ZaraConfigStore.prefersTamil(app))
            SourceResult(
                "status=${res.status.name}; ${res.replyText} [${res.verificationEvidence}]",
                isError = res.status == ExecutionStatus.FAILED,
            )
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
            val reply = setVolumePercent(app, pct, ZaraConfigStore.prefersTamil(app))
            val failed = reply.contains("Could not", ignoreCase = true) || reply.contains("முடியல")
            SourceResult(reply, isError = failed)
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
                    description = "Open YouTube, search for a song or video, tap the best matching result when Accessibility is active, and report verified playback status.",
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
                val res = ZaraVideoPlaybackEngine.playYouTubeQuery(app, query, ZaraConfigStore.prefersTamil(app))
                SourceResult(
                    "status=${res.status.name}; ${res.replyText} [${res.verificationEvidence}]",
                    isError = res.status == ZaraVideoPlaybackEngine.PlaybackStatus.FAILED,
                )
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
                val res = openWhatsAppChatDetailed(app, recipient, message, ZaraConfigStore.prefersTamil(app))
                SourceResult(res.replyText, isError = !res.success)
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
                when (val lookup = resolveMessagingRecipient(app, target)) {
                    is ContactLookupResult.ExactUnique -> {
                        val callRes = placePhoneCall(app, target, lookup.displayName to lookup.number, tamil)
                        SourceResult(callRes.replyText, isError = callRes.errorCode != null)
                    }
                    is ContactLookupResult.MissingPermission -> SourceResult(
                        if (tamil) "Contacts permission இல்லாததால '$target'-ஐ தேட முடியல."
                        else "Contacts permission is needed to find '$target'.",
                        isError = true,
                    )
                    is ContactLookupResult.Ambiguous -> {
                        val names = lookup.candidates.take(4).joinToString(", ") { it.first }
                        SourceResult(
                            if (tamil) "பல contacts பொருந்துது: $names. சரியான பெயரை சொல்லுங்க."
                            else "Multiple contacts matched '$target': $names. Please specify the full name.",
                            isError = true,
                        )
                    }
                    is ContactLookupResult.NotFound -> SourceResult(
                        if (tamil) "'$target' என்ற name-ல் contact கிடைக்கல."
                        else "Could not find a contact matching '$target'.",
                        isError = true,
                    )
                }
            }
        }

        val wifiTool = NativeTool(
            spec(
                ToolDescriptor(
                    name = "zara_wifi",
                    description = "Check Wi-Fi state, toggle via Accessibility when available, or open the system Wi-Fi panel cleanly (never pretends radio changed without verification).",
                    requiredParameters = listOf(
                        ToolParameterDescriptor("action", "on | off | open", ToolParameterType.String),
                    ),
                    optionalParameters = emptyList(),
                ),
            ),
        ) { args, _ ->
            val action = args.str("action").ifBlank { "open" }
            val res = executeWifiControl(app, action, ZaraConfigStore.prefersTamil(app))
            SourceResult(
                "status=${res.status.name}; ${res.replyText} [${res.verificationEvidence}]",
                isError = res.status == ExecutionStatus.FAILED,
            )
        }

        val bluetoothTool = NativeTool(
            spec(
                ToolDescriptor(
                    name = "zara_bluetooth",
                    description = "Check Bluetooth state, toggle via Accessibility when available, or open Bluetooth settings cleanly (never pretends radio changed without verification).",
                    requiredParameters = listOf(
                        ToolParameterDescriptor("action", "on | off | open", ToolParameterType.String),
                    ),
                    optionalParameters = emptyList(),
                ),
            ),
        ) { args, _ ->
            val action = args.str("action").ifBlank { "open" }
            val res = executeBluetoothControl(app, action, ZaraConfigStore.prefersTamil(app))
            SourceResult(
                "status=${res.status.name}; ${res.replyText} [${res.verificationEvidence}]",
                isError = res.status == ExecutionStatus.FAILED,
            )
        }

        val smsTool = NativeTool(
            spec(
                ToolDescriptor(
                    name = "zara_sms",
                    description = "Resolve a contact/number, open the SMS composer, and tap Send automatically when Accessibility is active (falls back cleanly to PREFILLED if manual confirmation is needed).",
                    requiredParameters = listOf(
                        ToolParameterDescriptor("recipient", "Contact name or phone number", ToolParameterType.String),
                        ToolParameterDescriptor("message", "SMS message body to send", ToolParameterType.String),
                    ),
                    optionalParameters = emptyList(),
                ),
                risk = ToolRisk.COMMIT,
            ),
        ) { args, _ ->
            val recipient = args.str("recipient")
            val message = args.str("message")
            val tamil = ZaraConfigStore.prefersTamil(app)
            if (recipient.isBlank() || message.isBlank()) {
                SourceResult("Both recipient and message are required for SMS.", isError = true)
            } else {
                val res = sendSmsVerified(app, recipient, message, tamil)
                SourceResult(
                    "status=${res.status.name}; ${res.replyText} [${res.verificationEvidence}]",
                    isError = res.status == ExecutionStatus.FAILED || res.errorCode != null,
                )
            }
        }

        return listOf(
            flashlightTool,
            volumeTool,
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "zara_brightness",
                        description = "Read or adjust screen brightness (action: up | down | set, optional percent 0-100).",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("action", "up | down | set", ToolParameterType.String),
                        ),
                        optionalParameters = listOf(
                            ToolParameterDescriptor("percent", "Target brightness percentage 0-100 when action=set", ToolParameterType.Integer),
                        ),
                    ),
                ),
            ) { args, _ ->
                val action = args.str("action").ifBlank { "set" }
                val pct = args["percent"]?.jsonPrimitive?.intOrNull
                val res = adjustBrightnessVerified(app, action, pct, ZaraConfigStore.prefersTamil(app))
                SourceResult(
                    "status=${res.status.name}; ${res.replyText} [${res.verificationEvidence}]",
                    isError = res.status == ExecutionStatus.FAILED,
                )
            },
            deviceStatusTool,
            youtubeTool,
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "zara_media_control",
                        description = "Control active media/YouTube/music playback (pause | resume | play | next | previous | stop) with playback verification.",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("command", "pause | resume | play | next | previous | stop", ToolParameterType.String),
                        ),
                        optionalParameters = emptyList(),
                    ),
                ),
            ) { args, _ ->
                val cmd = args.str("command")
                val res = ZaraVideoPlaybackEngine.controlMediaPlayback(app, cmd, ZaraConfigStore.prefersTamil(app))
                SourceResult(
                    "status=${res.status.name}; ${res.replyText} [${res.verificationEvidence}]",
                    isError = res.status == ZaraVideoPlaybackEngine.PlaybackStatus.FAILED,
                )
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "zara_whatsapp_send",
                        description = "Resolve a contact/number, open WhatsApp chat with clean message text, verify the recipient header, and tap Send automatically when Accessibility is active (falls back honestly to PREFILLED if Send tap needs user action).",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("recipient", "Contact name, relation, or phone number", ToolParameterType.String),
                            ToolParameterDescriptor("message", "Exact clean message body to send", ToolParameterType.String),
                        ),
                        optionalParameters = emptyList(),
                    ),
                    risk = ToolRisk.COMMIT,
                ),
            ) { args, _ ->
                val recipient = args.str("recipient")
                val message = args.str("message")
                if (recipient.isBlank() || message.isBlank()) {
                    SourceResult("Both recipient and message are required to send a WhatsApp message.", isError = true)
                } else {
                    val res = sendWhatsAppVerified(app, recipient, message, ZaraConfigStore.prefersTamil(app))
                    SourceResult(
                        "status=${res.status.name}; ${res.replyText} [${res.verificationEvidence}]",
                        isError = res.status == ExecutionStatus.FAILED || res.errorCode != null,
                    )
                }
            },
            whatsappTool,
            smsTool,
            callTool,
            wifiTool,
            bluetoothTool,
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "zara_set_alarm",
                        description = "Set a device alarm for an exact 24h hour (0-23) and minute (0-59) with optional clean label.",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("hour", "24-hour clock hour 0-23", ToolParameterType.Integer),
                            ToolParameterDescriptor("minute", "Minute 0-59", ToolParameterType.Integer),
                        ),
                        optionalParameters = listOf(
                            ToolParameterDescriptor("label", "Optional concise alarm label", ToolParameterType.String),
                        ),
                    ),
                ),
            ) { args, _ ->
                val h = args["hour"]?.jsonPrimitive?.intOrNull ?: -1
                val m = args["minute"]?.jsonPrimitive?.intOrNull ?: 0
                val label = args.str("label").takeIf { it.isNotBlank() }
                val tamil = ZaraConfigStore.prefersTamil(app)
                val msg = setAlarmFromParsed(app, h, m, tamil, label)
                if (msg != null) {
                    SourceResult("status=COMPLETED; $msg")
                } else {
                    SourceResult("status=FAILED; Could not set alarm for $h:$m.", isError = true)
                }
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "zara_set_timer",
                        description = "Start a countdown timer for the given duration in seconds.",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("seconds", "Timer duration in seconds (>=1)", ToolParameterType.Integer),
                        ),
                        optionalParameters = listOf(
                            ToolParameterDescriptor("label", "Optional concise timer label", ToolParameterType.String),
                        ),
                    ),
                ),
            ) { args, _ ->
                val secs = (args["seconds"]?.jsonPrimitive?.intOrNull ?: 0).coerceAtLeast(1)
                val label = args.str("label").takeIf { it.isNotBlank() }
                val res = AppSystemIntentBridge(app).dispatch(SystemIntentSpec.SetTimer(secs, label))
                if (res.success) {
                    SourceResult("status=COMPLETED; Timer started for $secs seconds.")
                } else {
                    SourceResult("status=FAILED; ${res.error ?: "Could not start timer."}", isError = true)
                }
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "zara_open_app",
                        description = "Open an installed app by its name cleanly (enforces security & payment privacy policy).",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("app_name", "Human-readable name of the installed app", ToolParameterType.String),
                        ),
                        optionalParameters = emptyList(),
                    ),
                ),
            ) { args, _ ->
                val name = args.str("app_name")
                val tamil = ZaraConfigStore.prefersTamil(app)
                if (name.isBlank()) {
                    SourceResult("app_name is required.", isError = true)
                } else {
                    val reply = launchInstalledAppByName(app, name, tamil)
                    if (reply == null) {
                        SourceResult("status=FAILED; Could not find installed app '$name'.", isError = true)
                    } else {
                        val blocked = reply.contains("security policy", ignoreCase = true) ||
                            reply.contains("முடியாது") ||
                            reply.contains("முடியல")
                        SourceResult(
                            "status=${if (blocked) "FAILED" else "OPENED"}; $reply",
                            isError = blocked,
                        )
                    }
                }
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "zara_open_settings",
                        description = "Open a specific Android Settings page (general | wifi | bluetooth | display | sound | battery | notifications | accessibility | apps).",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("panel", "Settings section identifier", ToolParameterType.String),
                        ),
                        optionalParameters = emptyList(),
                    ),
                ),
            ) { args, _ ->
                val panel = args.str("panel").lowercase(Locale.ROOT)
                val action = when (panel) {
                    "wifi", "wi-fi" -> Settings.ACTION_WIFI_SETTINGS
                    "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
                    "display", "brightness" -> Settings.ACTION_DISPLAY_SETTINGS
                    "sound", "volume" -> Settings.ACTION_SOUND_SETTINGS
                    "battery" -> Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                    "notifications" -> Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
                    "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
                    "apps" -> Settings.ACTION_APPLICATION_SETTINGS
                    else -> Settings.ACTION_SETTINGS
                }
                val ok = runCatching {
                    app.startActivityAsAura(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.isSuccess
                if (ok) {
                    SourceResult("status=OPENED; Opened $panel settings.")
                } else {
                    SourceResult("status=FAILED; Could not open $panel settings.", isError = true)
                }
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "zara_find_contacts",
                        description = "Search contacts by name, relation (Amma/Appa/Anna/Sis), or alias via Zara's unified contact resolver.",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("query", "Contact name or relation to look up", ToolParameterType.String),
                        ),
                        optionalParameters = emptyList(),
                    ),
                    risk = ToolRisk.READ,
                ),
            ) { args, _ ->
                val query = args.str("query")
                if (query.isBlank()) {
                    SourceResult("query is required.", isError = true)
                } else {
                    when (val lookup = resolveMessagingRecipient(app, query, query)) {
                        is ContactLookupResult.ExactUnique -> SourceResult("FOUND: ${lookup.displayName} (${lookup.number})")
                        is ContactLookupResult.Ambiguous -> SourceResult(
                            "AMBIGUOUS: Multiple contacts matched '$query': " +
                                lookup.candidates.take(6).joinToString(", ") { "${it.first} (${it.second})" },
                        )
                        ContactLookupResult.MissingPermission -> SourceResult(
                            "status=WAITING_FOR_PERMISSION; READ_CONTACTS permission not granted.",
                            isError = true,
                        )
                        ContactLookupResult.NotFound -> SourceResult("NOT_FOUND: No saved contact matching '$query'.")
                    }
                }
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "zara_notifications_summary",
                        description = "Read non-sensitive active notifications summary (strictly excludes financial/banking/auth notifications and OTP/PIN/CVV secrets).",
                        requiredParameters = emptyList(),
                        optionalParameters = emptyList(),
                    ),
                    risk = ToolRisk.READ,
                ),
            ) { _, _ ->
                val bridge = AppNotificationBridge(app)
                if (bridge.accessState() != SpecialAccessState.ENABLED) {
                    SourceResult("status=WAITING_FOR_PERMISSION; Notification listener access is not enabled.", isError = true)
                } else {
                    val restricted = runCatching { AppRestrictedApps.get(app) }.getOrNull()
                    val selected = NotificationDigest.select(
                        snapshots = bridge.activeNotifications(),
                        includeOngoing = false,
                        packageFilter = null,
                        limit = 8,
                        isBlocked = { pkg ->
                            NotificationDigest.isSensitivePackage(pkg) ||
                                SensitivePolicy.screenPackage(pkg) is SensitivePolicy.Decision.Block ||
                                (restricted?.contains(pkg) == true)
                        },
                    ).filter { snap ->
                        !containsFinancialOrSecretNotification(snap.appName, snap.title, snap.text)
                    }
                    if (selected.isEmpty()) {
                        SourceResult("No non-sensitive notifications to show.")
                    } else {
                        val lines = selected.joinToString("\n") { n ->
                            val cleanTitle = SecretPatterns.redact(NotificationDigest.clip(n.title, 80).orEmpty())
                            val cleanText = SecretPatterns.redact(NotificationDigest.clip(n.text, 160).orEmpty())
                            "- ${n.appName}: $cleanTitle ${if (cleanText.isNotBlank()) "— $cleanText" else ""}".trim()
                        }
                        SourceResult(lines)
                    }
                }
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "zara_note_save",
                        description = "Save or update a categorized personal note in ZARA's persistent knowledge base (deduplicated, blocks secrets/OTPs/PINs).",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("title", "Short title for the note (e.g., 'Project architecture')", ToolParameterType.String),
                            ToolParameterDescriptor("content", "Note content to store", ToolParameterType.String),
                        ),
                        optionalParameters = listOf(
                            ToolParameterDescriptor("category", "Category such as architecture, routines, work, personal, general", ToolParameterType.String),
                        ),
                    ),
                ),
            ) { args, _ ->
                val title = args.str("title")
                val content = args.str("content")
                val category = args.str("category").ifBlank { "general" }
                when (val res = ZaraKnowledgeStore.get(app).saveNote(title, content, category)) {
                    is ZaraKnowledgeStore.SaveOutcome.Created -> SourceResult("Saved note '${res.entry.title}' [id=${res.entry.id}, category=${res.entry.category}].")
                    is ZaraKnowledgeStore.SaveOutcome.Updated -> SourceResult("Updated note '${res.entry.title}' [id=${res.entry.id}, category=${res.entry.category}].")
                    is ZaraKnowledgeStore.SaveOutcome.Duplicate -> SourceResult("Note already exists with same content ('${res.entry.title}' [id=${res.entry.id}]).")
                    is ZaraKnowledgeStore.SaveOutcome.Rejected -> SourceResult(res.reason, isError = true)
                }
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "zara_note_update",
                        description = "Update an existing personal note by title or id.",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("target", "Existing note title or id", ToolParameterType.String),
                            ToolParameterDescriptor("content", "Updated note content", ToolParameterType.String),
                        ),
                        optionalParameters = listOf(
                            ToolParameterDescriptor("category", "Optional new category", ToolParameterType.String),
                        ),
                    ),
                ),
            ) { args, _ ->
                val target = args.str("target")
                val content = args.str("content")
                val category = args.str("category").ifBlank { null }
                when (val res = ZaraKnowledgeStore.get(app).updateNote(target, content, category)) {
                    is ZaraKnowledgeStore.SaveOutcome.Updated -> SourceResult("Updated '${res.entry.title}' [category=${res.entry.category}].")
                    is ZaraKnowledgeStore.SaveOutcome.Rejected -> SourceResult(res.reason, isError = true)
                    else -> SourceResult("Updated note.")
                }
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "zara_knowledge_search",
                        description = "Search saved personal notes and indexed documents by keywords, title, or category, returning matching snippets and citations.",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("query", "Search keywords or topic (empty string lists recent entries)", ToolParameterType.String),
                        ),
                        optionalParameters = listOf(
                            ToolParameterDescriptor("category", "Optional category filter", ToolParameterType.String),
                        ),
                    ),
                    risk = ToolRisk.READ,
                ),
            ) { args, _ ->
                val query = args.str("query")
                val category = args.str("category").ifBlank { null }
                val hits = ZaraKnowledgeStore.get(app).search(query, category)
                if (hits.isEmpty()) {
                    SourceResult("No saved notes or indexed documents matched '$query'.")
                } else {
                    val out = hits.joinToString("\n\n") { h ->
                        "[${h.kind}:${h.id} | ${h.category}] ${h.title} (source=${h.source}):\n${h.content.take(400)}"
                    }
                    SourceResult(out)
                }
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "zara_note_delete",
                        description = "Delete a saved note from ZARA's personal knowledge base by title or id.",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("target", "Note title or id to remove", ToolParameterType.String),
                        ),
                        optionalParameters = emptyList(),
                    ),
                    risk = ToolRisk.COMMIT,
                ),
            ) { args, _ ->
                val target = args.str("target")
                if (target.isBlank()) {
                    SourceResult("target note title or id is required.", isError = true)
                } else if (ZaraKnowledgeStore.get(app).deleteEntry(target)) {
                    SourceResult("Deleted note '$target'.")
                } else {
                    SourceResult("No saved note found matching '$target'.", isError = true)
                }
            },
            // --- Universal Download Engine (8 Gemini-callable tools) ---
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "search_download_sources",
                        description = "Search the web and extract direct downloadable file links (PDF, question papers, images, documents) without needing Accessibility or storage permissions.",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("query", "What document/file to search for (e.g. 'NEET 2024 question paper pdf')", ToolParameterType.String),
                        ),
                        optionalParameters = listOf(
                            ToolParameterDescriptor("file_type", "Preferred extension filter: pdf | doc | image | zip | any (default pdf)", ToolParameterType.String),
                        ),
                    ),
                    risk = ToolRisk.READ,
                    egress = true,
                    resultOrigin = Origin.WEB,
                ),
            ) { args, _ ->
                val query = args.str("query")
                val fileType = args.str("file_type").ifBlank { "pdf" }
                if (query.isBlank()) {
                    SourceResult("query is required.", isError = true)
                } else {
                    val links = WebDownloadDiscovery.searchDownloadSources(app, query, fileType)
                    val payload = buildJsonObject {
                        put("status", if (links.isEmpty()) "no_results" else "ok")
                        put("count", links.size)
                        put(
                            "candidates",
                            buildJsonArray {
                                links.forEach { link ->
                                    add(
                                        buildJsonObject {
                                            put("url", link.url)
                                            put("title", link.title)
                                            put("extension", link.extension)
                                            put("isTrustedOfficial", link.isTrustedOfficial)
                                            put("score", link.score)
                                            put("sourcePage", link.sourcePage)
                                        },
                                    )
                                }
                            },
                        )
                        put(
                            "next_step",
                            if (links.isEmpty()) {
                                "Broaden query or ask the user if they have a specific website URL."
                            } else {
                                "Inspect a promising candidate URL with inspect_download_link, or pass a verified direct PDF URL to start_file_download."
                            },
                        )
                    }
                    SourceResult(payload.toString())
                }
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "inspect_download_link",
                        description = "Inspect a candidate URL via HEAD/GET to verify direct downloadable file headers (MIME type, size, filename), detect login/CAPTCHA barriers, and extract embedded PDF links from HTML pages.",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("url", "Candidate http/https URL to inspect", ToolParameterType.String),
                        ),
                        optionalParameters = emptyList(),
                    ),
                    risk = ToolRisk.READ,
                    egress = true,
                    resultOrigin = Origin.WEB,
                ),
            ) { args, _ ->
                val url = args.str("url")
                if (url.isBlank()) {
                    SourceResult("url is required.", isError = true)
                } else {
                    val info = WebDownloadDiscovery.inspectLink(url)
                    val payload = buildJsonObject {
                        put("ok", info.ok)
                        put("originalUrl", info.originalUrl)
                        put("finalUrl", info.finalUrl)
                        put("httpStatus", info.httpStatus)
                        put("mimeType", info.mimeType)
                        put("contentLength", info.contentLength)
                        put("suggestedFilename", info.suggestedFilename)
                        put("isDirectDownloadable", info.isDirectDownloadable)
                        put("requiresAuthOrLogin", info.requiresAuthOrLogin)
                        put("requiresCaptchaOrHuman", info.requiresCaptchaOrHuman)
                        info.errorCode?.let { put("errorCode", it) }
                        info.errorMessage?.let { put("errorMessage", it) }
                        put(
                            "embeddedDownloadLinks",
                            buildJsonArray {
                                info.embeddedDownloadLinks.take(8).forEach { link ->
                                    add(
                                        buildJsonObject {
                                            put("url", link.url)
                                            put("title", link.title)
                                            put("extension", link.extension)
                                            put("isTrustedOfficial", link.isTrustedOfficial)
                                        },
                                    )
                                }
                            },
                        )
                    }
                    SourceResult(payload.toString(), isError = !info.ok && info.embeddedDownloadLinks.isEmpty())
                }
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "start_file_download",
                        description = "Download a verified file URL directly to the device Downloads folder via Android DownloadManager and verify completion, byte count, and file magic bytes (e.g. %PDF-). Needs no Accessibility or storage permission.",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("url", "Direct download URL or page with embedded download link", ToolParameterType.String),
                        ),
                        optionalParameters = listOf(
                            ToolParameterDescriptor("filename", "Optional clean filename with extension (e.g. NEET_2024_Question_Paper.pdf)", ToolParameterType.String),
                            ToolParameterDescriptor("original_request", "Short summary of user's request for tracking", ToolParameterType.String),
                        ),
                    ),
                    risk = ToolRisk.ACT,
                    egress = true,
                    resultOrigin = Origin.WEB,
                ),
            ) { args, _ ->
                val url = args.str("url")
                val fname = args.str("filename").ifBlank { null }
                val reqDesc = args.str("original_request").ifBlank { "Zara Download" }
                if (url.isBlank()) {
                    SourceResult("url is required.", isError = true)
                } else {
                    val task = ZaraDownloadTaskManager.get(app).downloadWithAndroidDownloadManager(
                        context = app,
                        url = url,
                        requestedFilename = fname,
                        originalRequest = reqDesc,
                    )
                    val payload = buildJsonObject {
                        put("taskId", task.taskId)
                        put("state", task.state.name)
                        put("filename", task.filename)
                        put("mimeType", task.mimeType)
                        put("method", task.method.name)
                        put("bytesDownloaded", task.bytesDownloaded)
                        put("totalBytes", task.totalBytes)
                        task.destinationUri?.let { put("destinationUri", it) }
                        task.localFilePath?.let { put("localFilePath", it) }
                        task.verificationResult?.let { put("verificationResult", it) }
                        task.errorDetails?.let { put("errorDetails", it) }
                    }
                    val err = task.state in setOf(
                        DownloadTaskState.FAILED,
                        DownloadTaskState.PERMISSION_REQUIRED,
                        DownloadTaskState.AUTHENTICATION_REQUIRED,
                    )
                    SourceResult(payload.toString(), isError = err)
                }
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "get_download_status",
                        description = "Check real live progress, verification result, and saved path of an active or recent download task by taskId, filename, or URL.",
                        requiredParameters = emptyList(),
                        optionalParameters = listOf(
                            ToolParameterDescriptor("target", "taskId, filename substring, or URL (omit for latest tasks)", ToolParameterType.String),
                        ),
                    ),
                    risk = ToolRisk.READ,
                ),
            ) { args, _ ->
                val target = args.str("target").ifBlank { null }
                val mgr = ZaraDownloadTaskManager.get(app)
                val task = if (target != null) mgr.syncAndGetStatus(app, target) else mgr.syncAndGetStatus(app, null)
                if (task == null) {
                    SourceResult("No download task found matching '${target.orEmpty()}'.")
                } else {
                    val payload = buildJsonObject {
                        put("taskId", task.taskId)
                        put("state", task.state.name)
                        put("filename", task.filename)
                        put("mimeType", task.mimeType)
                        put("bytesDownloaded", task.bytesDownloaded)
                        put("totalBytes", task.totalBytes)
                        task.destinationUri?.let { put("destinationUri", it) }
                        task.localFilePath?.let { put("localFilePath", it) }
                        task.verificationResult?.let { put("verificationResult", it) }
                        task.errorDetails?.let { put("errorDetails", it) }
                    }
                    SourceResult(payload.toString())
                }
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "list_downloaded_files",
                        description = "List verified Zara downloads and MediaStore Downloads on the phone without requiring Photos & media or All-files storage permission.",
                        requiredParameters = emptyList(),
                        optionalParameters = listOf(
                            ToolParameterDescriptor("query", "Optional filename or topic substring (e.g. 'NEET')", ToolParameterType.String),
                            ToolParameterDescriptor("limit", "Maximum entries to return (default 15)", ToolParameterType.Integer),
                        ),
                    ),
                    risk = ToolRisk.READ,
                ),
            ) { args, _ ->
                val query = args.str("query").ifBlank { null }
                val limit = (args["limit"]?.jsonPrimitive?.intOrNull ?: 15).coerceIn(1, 30)
                val items = ZaraDownloadTaskManager.get(app).listDownloadsAndMediaStore(app, query, limit)
                val payload = buildJsonObject {
                    put("status", "ok")
                    put("count", items.size)
                    put(
                        "files",
                        buildJsonArray {
                            items.forEach { t ->
                                add(
                                    buildJsonObject {
                                        put("taskId", t.taskId)
                                        put("filename", t.filename)
                                        put("state", t.state.name)
                                        put("mimeType", t.mimeType)
                                        put("bytesDownloaded", t.bytesDownloaded)
                                        t.destinationUri?.let { put("destinationUri", it) }
                                        t.localFilePath?.let { put("localFilePath", it) }
                                        t.verificationResult?.let { put("verificationResult", it) }
                                    },
                                )
                            }
                        },
                    )
                }
                SourceResult(payload.toString())
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "open_downloaded_file",
                        description = "Open a verified downloaded file (PDF, image, document) in the device's viewer app by taskId, filename, or content URI.",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("target", "taskId, filename substring, or content URI", ToolParameterType.String),
                        ),
                        optionalParameters = emptyList(),
                    ),
                ),
            ) { args, _ ->
                val target = args.str("target")
                if (target.isBlank()) {
                    SourceResult("target is required.", isError = true)
                } else {
                    val (ok, msg) = ZaraDownloadTaskManager.get(app).openDownloadedFile(app, target)
                    SourceResult(msg, isError = !ok)
                }
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "cancel_download",
                        description = "Cancel an active or queued download task by taskId, filename, or URL.",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("target", "taskId, filename substring, or URL", ToolParameterType.String),
                        ),
                        optionalParameters = emptyList(),
                    ),
                ),
            ) { args, _ ->
                val target = args.str("target")
                val cancelled = ZaraDownloadTaskManager.get(app).cancelTask(app, target.ifBlank { null })
                if (cancelled == null) {
                    SourceResult("No download task found matching '$target'.", isError = true)
                } else {
                    SourceResult("Cancelled download '${cancelled.filename}' (taskId=${cancelled.taskId}).")
                }
            },
            NativeTool(
                spec(
                    ToolDescriptor(
                        name = "retry_download",
                        description = "Retry a failed, interrupted, or cancelled download task by taskId, filename, or URL.",
                        requiredParameters = listOf(
                            ToolParameterDescriptor("target", "taskId, filename substring, or URL", ToolParameterType.String),
                        ),
                        optionalParameters = emptyList(),
                    ),
                    risk = ToolRisk.ACT,
                    egress = true,
                    resultOrigin = Origin.WEB,
                ),
            ) { args, _ ->
                val target = args.str("target")
                val retried = ZaraDownloadTaskManager.get(app).retryTask(app, target.ifBlank { null })
                if (retried == null) {
                    SourceResult("No download task found matching '$target'.", isError = true)
                } else {
                    val payload = buildJsonObject {
                        put("taskId", retried.taskId)
                        put("state", retried.state.name)
                        put("filename", retried.filename)
                        retried.destinationUri?.let { put("destinationUri", it) }
                        retried.localFilePath?.let { put("localFilePath", it) }
                        retried.errorDetails?.let { put("errorDetails", it) }
                    }
                    SourceResult(
                        payload.toString(),
                        isError = retried.state in setOf(DownloadTaskState.FAILED, DownloadTaskState.AUTHENTICATION_REQUIRED),
                    )
                }
            },
        )
    }

    internal suspend fun toggleFlashlightVerified(context: Context, on: Boolean, tamil: Boolean): HardwareActionResult {
        val cm = runCatching { context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager }.getOrNull()
            ?: return HardwareActionResult(
                replyText = if (tamil) "Flashlight service கிடைக்கல." else "Flashlight service unavailable.",
                status = ExecutionStatus.FAILED,
                verificationEvidence = "no_camera_manager",
                errorCode = "no_camera_manager",
            )
        var observedState: Boolean? = null
        val cb = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                observedState = enabled
            }
        }
        var registered = false
        return try {
            val ids = cm.cameraIdList
            val flashCameraId = ids.firstOrNull { id ->
                runCatching {
                    cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }.getOrDefault(false)
            } ?: ids.firstOrNull() ?: "0"

            registered = runCatching {
                cm.registerTorchCallback(cb, Handler(Looper.getMainLooper()))
                true
            }.getOrDefault(false)

            cm.setTorchMode(flashCameraId, on)
            for (i in 0 until 4) {
                if (observedState == on) break
                delay(35L)
            }
            val verified = observedState == on
            val status = if (verified) ExecutionStatus.VERIFIED else ExecutionStatus.COMPLETED
            val reply = if (tamil) {
                if (on) "Flashlight on பண்ணிட்டேன்." else "Flashlight off பண்ணிட்டேன்."
            } else {
                if (on) "Flashlight turned on." else "Flashlight turned off."
            }
            HardwareActionResult(
                replyText = reply,
                status = status,
                verificationEvidence = if (verified) "torch_callback_verified:$on" else "torch_api_applied:$on",
            )
        } catch (e: Exception) {
            Log.w(TAG, "Flashlight verified toggle error: ${e.message}")
            HardwareActionResult(
                replyText = if (tamil) "Flashlight ${if (on) "on" else "off"} பண்ண முடியல." else "Could not turn flashlight ${if (on) "on" else "off"}.",
                status = ExecutionStatus.FAILED,
                verificationEvidence = "torch_exception:${e.message ?: "error"}",
                errorCode = "flashlight_toggle_failed",
            )
        } finally {
            if (registered) {
                runCatching { cm.unregisterTorchCallback(cb) }
            }
        }
    }

    internal fun toggleFlashlight(context: Context, on: Boolean, tamil: Boolean): String {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                runCatching {
                    cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }.getOrDefault(false)
            } ?: cm.cameraIdList.firstOrNull() ?: "0"
            cm.setTorchMode(cameraId, on)
            if (tamil) {
                if (on) "Flashlight on பண்ணிட்டேன்." else "Flashlight off பண்ணிட்டேன்."
            } else {
                if (on) "Flashlight turned on." else "Flashlight turned off."
            }
        } catch (e: Exception) {
            Log.w(TAG, "Flashlight toggle error: ${e.message}")
            if (tamil) "Flashlight on பண்ண முடியல." else "Could not toggle flashlight."
        }
    }

    internal fun readBatteryStatus(context: Context, tamil: Boolean): String {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS) == BatteryManager.BATTERY_STATUS_CHARGING
        return if (tamil) {
            val state = if (charging) "charge ஆகுது" else "charge ஆகல"
            "Battery $pct% இருக்கு, $state."
        } else {
            val state = if (charging) "charging" else "not charging"
            "Battery is $pct%, $state."
        }
    }

    internal fun readStorageStatus(context: Context, tamil: Boolean): String {
        return try {
            val stat = StatFs(Environment.getDataDirectory().path)
            val freeGb = (stat.availableBlocksLong * stat.blockSizeLong) / (1024L * 1024L * 1024L)
            val totalGb = (stat.blockCountLong * stat.blockSizeLong) / (1024L * 1024L * 1024L)
            if (tamil) "மொத்த Storage $totalGb GB-ல் $freeGb GB free-ஆ இருக்கு."
            else "Total storage $totalGb GB, $freeGb GB available."
        } catch (_: Exception) {
            if (tamil) "Storage status படிக்க முடியல." else "Could not read storage status."
        }
    }

    private fun setVolumePercent(context: Context, pct: Int, tamil: Boolean): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return if (tamil) "Volume change பண்ண முடியல." else "Could not adjust volume."
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val idx = (max * (pct / 100f)).toInt().coerceIn(0, max)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, idx, AudioManager.FLAG_SHOW_UI)
        return if (tamil) "Volume $pct% set பண்ணிட்டேன்." else "Media volume set to $pct%."
    }

    internal fun adjustVolumeFromUtterance(context: Context, lower: String, tamil: Boolean): String? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val currentPct = (current * 100) / max
        val pctMatch = Regex("(\\d{1,3})\\s*%?").find(lower)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val isDeltaUp = lower.containsAny("up", "increase", "raise", "kootu", "ethi", "அதிகம்", "ஏத்து")
        val isDeltaDown = lower.containsAny("down", "decrease", "lower", "reduce", "kammi", "kurai", "குறை")
        if (pctMatch != null && pctMatch in 0..100) {
            return when {
                isDeltaUp && lower.containsAny("by", "%") && !lower.containsAny("to") ->
                    setVolumePercent(context, (currentPct + pctMatch).coerceAtMost(100), tamil)
                isDeltaDown && lower.containsAny("by", "%") && !lower.containsAny("to") ->
                    setVolumePercent(context, (currentPct - pctMatch).coerceAtLeast(0), tamil)
                else -> setVolumePercent(context, pctMatch, tamil)
            }
        }
        return when {
            lower.containsAny("mute", "silent", "zero", "ம்யூட்") -> setVolumePercent(context, 0, tamil)
            lower.containsAny("full", "max", "100", "முழு") -> setVolumePercent(context, 100, tamil)
            isDeltaUp -> setVolumePercent(context, (currentPct + 20).coerceAtMost(100), tamil)
            isDeltaDown -> setVolumePercent(context, (currentPct - 20).coerceAtLeast(0), tamil)
            else -> null
        }
    }

    internal fun readWifiEnabled(context: Context): Boolean? = runCatching {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_WIFI_STATE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return@runCatching null
        }
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wm?.isWifiEnabled
    }.getOrNull()

    internal fun readBluetoothEnabled(context: Context): Boolean? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return@runCatching null
        }
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        bm?.adapter?.isEnabled
    }.getOrNull()

    /**
     * Pure-JVM toggle switch selector for Android Settings panels / Bluetooth Settings UI trees.
     * Supports both self-labelled Switch nodes and split AndroidX `TwoTargetPreference` rows where
     * the text label sits horizontally left of an unlabeled `isCheckable` switch widget.
     */
    internal fun selectSettingsToggleNode(
        elements: List<UIElementData>,
        keywords: List<String>,
        targetEnabled: Boolean,
    ): UIElementData? {
        if (elements.isEmpty()) return null
        val lowerKeywords = keywords.map { it.lowercase(Locale.ROOT) }
        val checkables = elements.filter { it.isEnabled && it.isCheckable }
        if (checkables.isEmpty()) return null

        // 1. Direct label + checkable match on the same node
        val directMatch = checkables.firstOrNull { node ->
            val combined = "${node.text.orEmpty()} ${node.contentDescription.orEmpty()} ${node.viewId.orEmpty()}"
                .lowercase(Locale.ROOT)
            lowerKeywords.any { combined.contains(it) }
        }
        if (directMatch != null) return directMatch

        // 2. Vertically aligned label row ("Wi-Fi" / "Use Bluetooth") paired with a checkable switch
        val labelNodes = elements.filter { el ->
            val combined = "${el.text.orEmpty()} ${el.contentDescription.orEmpty()}".trim().lowercase(Locale.ROOT)
            combined.isNotEmpty() && lowerKeywords.any { combined.contains(it) }
        }
        for (label in labelNodes) {
            val aligned = checkables.minByOrNull { sw -> kotlin.math.abs(sw.bounds.centerY - label.bounds.centerY) }
            if (aligned != null && kotlin.math.abs(aligned.bounds.centerY - label.bounds.centerY) <= 110) {
                return aligned
            }
        }

        // 3. Single toggle switch inside a focused connectivity panel
        if (checkables.size == 1 && checkables[0].isChecked != targetEnabled) {
            return checkables[0]
        }
        return null
    }

    private suspend fun attemptAccessibilityRadioToggle(
        context: Context,
        keywords: List<String>,
        targetEnabled: Boolean,
        readRadioState: () -> Boolean?,
    ): Boolean? {
        val svc = AuraAccessibilityService.instance ?: return null
        val deviceBridge = AppDeviceBridge(context)
        var switchNode: UIElementData? = null
        for (attempt in 0 until 5) {
            delay(if (attempt == 0) 450L else 280L)
            val fg = deviceBridge.foregroundPackage()?.lowercase(Locale.ROOT).orEmpty()
            if (fg.contains("settings") || fg.contains("systemui") || fg.contains("android")) {
                val elements = runCatching { UITreeExtractor(svc).getUIElements() }.getOrDefault(emptyList())
                switchNode = selectSettingsToggleNode(elements, keywords, targetEnabled)
                if (switchNode != null) break
            }
        }
        val targetNode = switchNode ?: return null
        if (targetNode.isChecked == targetEnabled) {
            return readRadioState() ?: true
        }
        val tapped = runCatching { svc.tapAwait(targetNode.bounds.centerX, targetNode.bounds.centerY) }.getOrDefault(false)
        if (!tapped) return null
        delay(450L)
        val radioAfter = readRadioState()
        if (radioAfter != null) return radioAfter == targetEnabled
        val updatedElements = runCatching { UITreeExtractor(svc).getUIElements() }.getOrDefault(emptyList())
        val updatedSwitch = selectSettingsToggleNode(updatedElements, keywords, targetEnabled)
        return updatedSwitch?.isChecked == targetEnabled
    }

    internal suspend fun executeWifiControl(
        context: Context,
        requestedAction: String?,
        tamil: Boolean,
    ): HardwareActionResult {
        val normAction = requestedAction?.trim()?.lowercase(Locale.ROOT) ?: "open"
        val currentState = readWifiEnabled(context)
        if (normAction == "off" && currentState == false) {
            return HardwareActionResult(
                replyText = if (tamil) "Wi-Fi ஏற்கனவே off-ல தான் இருக்கு." else "Wi-Fi is already off.",
                status = ExecutionStatus.VERIFIED,
                verificationEvidence = "wifi_already_off",
                userInteractionRequired = false,
            )
        }
        if (normAction == "on" && currentState == true) {
            return HardwareActionResult(
                replyText = if (tamil) "Wi-Fi ஏற்கனவே on-ல தான் இருக்கு." else "Wi-Fi is already on.",
                status = ExecutionStatus.VERIFIED,
                verificationEvidence = "wifi_already_on",
                userInteractionRequired = false,
            )
        }

        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launched = runCatching { context.startActivityAsAura(intent) }.isSuccess
        if (!launched) {
            return HardwareActionResult(
                replyText = if (tamil) "Wi-Fi settings open பண்ண முடியல." else "Could not open Wi-Fi settings.",
                status = ExecutionStatus.FAILED,
                verificationEvidence = "wifi_panel_launch_failed",
                errorCode = "wifi_panel_launch_failed",
            )
        }

        if (normAction == "on" || normAction == "off") {
            val targetEnabled = normAction == "on"
            val toggledVerified = attemptAccessibilityRadioToggle(
                context = context,
                keywords = listOf("wi-fi", "wifi", "wlan", "internet"),
                targetEnabled = targetEnabled,
                readRadioState = { readWifiEnabled(context) },
            )
            if (toggledVerified == true) {
                val msg = if (tamil) {
                    if (targetEnabled) "Wi-Fi on பண்ணிட்டேன் (verified)." else "Wi-Fi off பண்ணிட்டேன் (verified)."
                } else {
                    if (targetEnabled) "Turned Wi-Fi on (verified)." else "Turned Wi-Fi off (verified)."
                }
                return HardwareActionResult(
                    replyText = msg,
                    status = ExecutionStatus.VERIFIED,
                    verificationEvidence = "wifi_verified_$normAction",
                    userInteractionRequired = false,
                )
            }
            val waitMsg = if (tamil) {
                "Android restriction காரணமா Wi-Fi-ஐ நேரடியா $normAction பண்ண முடியல — Wi-Fi panel open பண்ணிட்டேன், அங்க toggle பண்ணுங்க."
            } else {
                "Android restricts direct Wi-Fi changes; I opened the Wi-Fi panel for you to toggle Wi-Fi $normAction."
            }
            return HardwareActionResult(
                replyText = waitMsg,
                status = ExecutionStatus.WAITING_FOR_USER,
                verificationEvidence = "wifi_panel_waiting_for_user",
                userInteractionRequired = true,
            )
        }

        return HardwareActionResult(
            replyText = if (tamil) "Wi-Fi settings open பண்ணிட்டேன்." else "Opened Wi-Fi settings.",
            status = ExecutionStatus.OPENED,
            verificationEvidence = "wifi_panel_opened",
            userInteractionRequired = true,
        )
    }

    internal suspend fun executeBluetoothControl(
        context: Context,
        requestedAction: String?,
        tamil: Boolean,
    ): HardwareActionResult {
        val normAction = requestedAction?.trim()?.lowercase(Locale.ROOT) ?: "open"
        val currentState = readBluetoothEnabled(context)
        if (normAction == "off" && currentState == false) {
            return HardwareActionResult(
                replyText = if (tamil) "Bluetooth ஏற்கனவே off-ல தான் இருக்கு." else "Bluetooth is already off.",
                status = ExecutionStatus.VERIFIED,
                verificationEvidence = "bluetooth_already_off",
                userInteractionRequired = false,
            )
        }
        if (normAction == "on" && currentState == true) {
            return HardwareActionResult(
                replyText = if (tamil) "Bluetooth ஏற்கனவே on-ல தான் இருக்கு." else "Bluetooth is already on.",
                status = ExecutionStatus.VERIFIED,
                verificationEvidence = "bluetooth_already_on",
                userInteractionRequired = false,
            )
        }

        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launched = runCatching { context.startActivityAsAura(intent) }.isSuccess
        if (!launched) {
            return HardwareActionResult(
                replyText = if (tamil) "Bluetooth settings open பண்ண முடியல." else "Could not open Bluetooth settings.",
                status = ExecutionStatus.FAILED,
                verificationEvidence = "bluetooth_settings_launch_failed",
                errorCode = "bluetooth_settings_launch_failed",
            )
        }

        if (normAction == "on" || normAction == "off") {
            val targetEnabled = normAction == "on"
            val toggledVerified = attemptAccessibilityRadioToggle(
                context = context,
                keywords = listOf("use bluetooth", "bluetooth"),
                targetEnabled = targetEnabled,
                readRadioState = { readBluetoothEnabled(context) },
            )
            if (toggledVerified == true) {
                val msg = if (tamil) {
                    if (targetEnabled) "Bluetooth on பண்ணிட்டேன் (verified)." else "Bluetooth off பண்ணிட்டேன் (verified)."
                } else {
                    if (targetEnabled) "Turned Bluetooth on (verified)." else "Turned Bluetooth off (verified)."
                }
                return HardwareActionResult(
                    replyText = msg,
                    status = ExecutionStatus.VERIFIED,
                    verificationEvidence = "bluetooth_verified_$normAction",
                    userInteractionRequired = false,
                )
            }
            val waitMsg = if (tamil) {
                "Android restriction காரணமா Bluetooth-ஐ நேரடியா $normAction பண்ண முடியல — Bluetooth settings open பண்ணிட்டேன், அங்க toggle பண்ணுங்க."
            } else {
                "Android doesn't allow direct Bluetooth changes; I opened Bluetooth settings for you to turn it $normAction."
            }
            return HardwareActionResult(
                replyText = waitMsg,
                status = ExecutionStatus.WAITING_FOR_USER,
                verificationEvidence = "bluetooth_settings_waiting_for_user",
                userInteractionRequired = true,
            )
        }

        return HardwareActionResult(
            replyText = if (tamil) "Bluetooth settings open பண்ணிட்டேன்." else "Opened Bluetooth settings.",
            status = ExecutionStatus.OPENED,
            verificationEvidence = "bluetooth_settings_opened",
            userInteractionRequired = true,
        )
    }

    internal fun openWifiPanel(context: Context, tamil: Boolean, requestedAction: String? = null): String {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.Panel.ACTION_WIFI)
        } else {
            Intent(Settings.ACTION_WIFI_SETTINGS)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = runCatching { context.startActivityAsAura(intent) }.isSuccess
        if (!ok) {
            return if (tamil) "Wi-Fi settings open பண்ண முடியல." else "Could not open Wi-Fi settings."
        }
        return when (requestedAction) {
            "off" -> if (tamil) {
                "Android security restriction காரணமா Wi-Fi-ஐ நேரடியா off பண்ண முடியல. Wi-Fi panel open பண்ணிட்டேன், அங்கிருந்து off பண்ணிக்கோங்க."
            } else {
                "Android restricts apps from turning Wi-Fi off directly, so I opened the Wi-Fi panel for you."
            }
            "on" -> if (tamil) {
                "Android security restriction காரணமா Wi-Fi-ஐ நேரடியா on பண்ண முடியல. Wi-Fi panel open பண்ணிட்டேன், அங்கிருந்து on பண்ணிக்கோங்க."
            } else {
                "Android restricts apps from turning Wi-Fi on directly, so I opened the Wi-Fi panel for you."
            }
            else -> if (tamil) "Wi-Fi settings open பண்ணிட்டேன்." else "Opened Wi-Fi settings."
        }
    }

    internal fun openBluetoothSettings(context: Context, tamil: Boolean, requestedAction: String? = null): String {
        val intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = runCatching { context.startActivityAsAura(intent) }.isSuccess
        if (!ok) {
            return if (tamil) "Bluetooth settings open பண்ண முடியல." else "Could not open Bluetooth settings."
        }
        return when (requestedAction) {
            "off" -> if (tamil) {
                "Android permission restriction காரணமா Bluetooth-ஐ நேரடியா off பண்ண முடியல. Bluetooth settings open பண்ணிட்டேன், அங்கிருந்து off பண்ணிக்கோங்க."
            } else {
                "Android doesn't allow apps to turn Bluetooth off directly, so I opened Bluetooth settings for you."
            }
            "on" -> if (tamil) {
                "Android permission restriction காரணமா Bluetooth-ஐ நேரடியா on பண்ண முடியல. Bluetooth settings open பண்ணிட்டேன்."
            } else {
                "Android doesn't allow apps to turn Bluetooth on directly, so I opened Bluetooth settings for you."
            }
            else -> if (tamil) "Bluetooth settings open பண்ணிட்டேன்." else "Opened Bluetooth settings."
        }
    }

    internal fun extractYouTubeQuery(clean: String): String? =
        VoiceIntelligenceEngine.extractSearchOrMediaQuery(clean, preserveSongsPlural = true)

    internal fun launchYouTubeQuery(context: Context, query: String, tamil: Boolean): String {
        val ytUri = Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
        val intent = Intent(Intent.ACTION_VIEW, ytUri).apply {
            setPackage("com.google.android.youtube")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = runCatching { context.startActivityAsAura(intent) }.isSuccess ||
            runCatching { context.startActivityAsAura(Intent(Intent.ACTION_VIEW, ytUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        return if (launched) {
            if (tamil) "YouTube-ல் '$query' search பண்ணி open பண்ணிட்டேன்." else "Opened YouTube search for '$query'."
        } else {
            if (tamil) "YouTube open பண்ண முடியல." else "Could not open YouTube."
        }
    }

    internal fun launchYouTubeHome(context: Context, tamil: Boolean): String {
        val pm = context.packageManager
        val launchIntent = pm.getLaunchIntentForPackage("com.google.android.youtube")
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launched = runCatching { context.startActivityAsAura(launchIntent) }.isSuccess
        return if (launched) {
            if (tamil) "YouTube open பண்ணிட்டேன்." else "Opened YouTube."
        } else {
            if (tamil) "YouTube open பண்ண முடியல." else "Could not open YouTube."
        }
    }

    private fun clearPendingCall() {
        pendingCallCandidates = emptyList()
        pendingCallSttQuery = ""
        pendingCallExpiresAtMs = 0L
    }

    internal fun tryResolvePendingCall(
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
            return CallExecutionResult(
                replyText = if (tamil) "சரி, call cancel பண்ணிட்டேன்." else "Okay, call cancelled.",
                errorCode = "call_cancelled",
            )
        }
        val labels = buildDisambiguatedOptionLabels(candidates)
        val chosen = matchDisambiguatedCandidate(trimmed, candidates, labels)
        if (chosen != null) {
            val sttHeard = pendingCallSttQuery
            if (sttHeard.isNotBlank()) {
                AppContactsBridge.recordDisambiguationChoice(context, sttHeard, chosen.first, chosen.second)
            }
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

        val directDigits = extractPhoneNumberFromUtterance(clean)
        if (directDigits != null) {
            clearPendingCall()
            return PreparedCallStep.Done(placePhoneCall(context, directDigits, directDigits to directDigits, tamil, onBeforeCall))
        }

        val variants = extractCallTargetVariants(clean)
        val contacts = loadContacts(context) ?: return PreparedCallStep.Done(
            CallExecutionResult(
                replyText = if (tamil) {
                    "Contacts permission இல்லாததால call பண்ண முடியல. Settings → Permissions-ல் Contacts permission allow பண்ணுங்க."
                } else {
                    "Contacts permission is needed to find contacts. Please enable it in Settings → Permissions Health."
                },
                errorCode = "missing_contacts_permission",
            ),
        )

        val lookup = matchContactsFromVariantsAndSentence(clean, variants, contacts)
        if (variants.isEmpty() && lookup !is ContactLookupResult.ExactUnique && lookup !is ContactLookupResult.Ambiguous) {
            val askWho = if (tamil) {
                "யாருக்கு அல்லது எந்த number-க்கு call பண்ணணும்னு சொல்லுங்க."
            } else {
                "Who would you like to call? Please say their name or number."
            }
            return PreparedCallStep.Done(CallExecutionResult(askWho))
        }
        val queryLabel = variants.lastOrNull() ?: clean.take(28).trim()
        return when (lookup) {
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
                        "Contacts permission இல்லாததால் '$queryLabel'-ஐ தேட முடியல. Settings → Permissions-ல் Contacts allow பண்ணுங்க."
                    } else {
                        "Contacts permission is needed to find $queryLabel. Please enable it in Settings → Permissions Health."
                    },
                ),
            )
            ContactLookupResult.NotFound -> PreparedCallStep.Done(
                CallExecutionResult(
                    if (tamil) {
                        "'$queryLabel' என்ற name-ல் contact கிடைக்கல. சரியான name அல்லது number சொல்லுங்க."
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
                queueTextPendingDisambiguation(step.queryLabel, step.candidates, tamil),
            )
        }
    }

    internal suspend fun executeCallByEntities(
        context: Context,
        contactName: String?,
        phoneNumber: String?,
        rawClause: String,
        tamil: Boolean,
        onBeforeCall: (() -> Unit)? = null,
    ): CallExecutionResult {
        // Explicit digits (including short emergency/service codes like 100/108/112 when explicitly provided)
        val explicitDigits = phoneNumber?.trim()?.takeIf { it.isNotBlank() }
            ?: extractPhoneNumberFromUtterance(rawClause, minDigits = 3)
        if (explicitDigits != null) {
            clearPendingCall()
            return placePhoneCall(context, explicitDigits, explicitDigits to explicitDigits, tamil, onBeforeCall)
        }

        // If NLU/clarification already extracted a contact name ("Mohan", "Monisha sis"),
        // resolve & disambiguate directly without requiring a call verb in rawClause (fixes clarification "Mohan").
        val cleanName = contactName?.trim()?.takeIf { it.length >= 2 }
        if (cleanName != null) {
            val variants = extractCallTargetVariants(cleanName).ifEmpty { listOf(cleanName) }
            val contacts = loadContacts(context)
            if (contacts != null) {
                val lookup = matchContactsFromVariantsAndSentence(cleanName, variants, contacts)
                val step = when (lookup) {
                    is ContactLookupResult.ExactUnique ->
                        PreparedCallStep.Done(placePhoneCall(context, lookup.displayName, lookup.displayName to lookup.number, tamil, onBeforeCall))
                    is ContactLookupResult.Ambiguous ->
                        PreparedCallStep.NeedDisambiguation(cleanName, lookup.candidates.take(4))
                    ContactLookupResult.MissingPermission -> PreparedCallStep.Done(
                        CallExecutionResult(
                            if (tamil) "Contacts permission இல்லாததால் '$cleanName'-ஐ தேட முடியல. Settings → Permissions-ல் Contacts allow பண்ணுங்க."
                            else "Contacts permission is needed to find $cleanName. Please enable it in Settings → Permissions Health.",
                            errorCode = "missing_contacts_permission",
                        ),
                    )
                    ContactLookupResult.NotFound -> {
                        // Also try learned STT aliases, nicknames & relations from Room ContactResolver before failing
                        when (val aliasHit = resolveViaBridgeVariants(context, listOf(cleanName) + variants)) {
                            is ContactLookupResult.ExactUnique ->
                                PreparedCallStep.Done(placePhoneCall(context, aliasHit.displayName, aliasHit.displayName to aliasHit.number, tamil, onBeforeCall))
                            is ContactLookupResult.Ambiguous ->
                                PreparedCallStep.NeedDisambiguation(cleanName, aliasHit.candidates.take(4))
                            else -> PreparedCallStep.Done(
                                CallExecutionResult(
                                    if (tamil) "'$cleanName' என்ற name-ல் contact கிடைக்கல. சரியான name அல்லது number சொல்லுங்க."
                                    else "I couldn't find a contact named '$cleanName'. Please tell me the exact name or phone number.",
                                    errorCode = "contact_not_found",
                                ),
                            )
                        }
                    }
                }
                return resolvePreparedCallStepSuspending(context, step, tamil, onBeforeCall)
            } else {
                return CallExecutionResult(
                    if (tamil) {
                        "Contacts permission இல்லாததால call பண்ண முடியல. Settings → Permissions-ல் Contacts permission allow பண்ணுங்க."
                    } else {
                        "Contacts permission is needed to find contacts. Please enable it in Settings → Permissions Health."
                    },
                    errorCode = "missing_contacts_permission",
                )
            }
        }

        return tryQuickCallSuspending(
            context = context,
            clean = rawClause,
            lower = rawClause.lowercase(Locale.ROOT),
            tamil = tamil,
            onBeforeCall = onBeforeCall,
        ) ?: prepareQuickCallStep(context, rawClause, rawClause.lowercase(Locale.ROOT), tamil, onBeforeCall).let { step ->
            when (step) {
                null -> CallExecutionResult(
                    if (tamil) "யாருக்கு அல்லது எந்த number-க்கு call பண்ணணும்னு சொல்லுங்க." else "Who would you like to call?",
                    errorCode = "missing_call_target",
                )
                else -> resolvePreparedCallStepSuspending(context, step, tamil, onBeforeCall)
            }
        }
    }

    internal suspend fun tryQuickCallSuspending(
        context: Context,
        clean: String,
        lower: String,
        tamil: Boolean,
        onBeforeCall: (() -> Unit)?,
    ): CallExecutionResult? {
        val step = prepareQuickCallStep(context, clean, lower, tamil, onBeforeCall) ?: return null
        return resolvePreparedCallStepSuspending(context, step, tamil, onBeforeCall)
    }

    private suspend fun resolvePreparedCallStepSuspending(
        context: Context,
        step: PreparedCallStep,
        tamil: Boolean,
        onBeforeCall: (() -> Unit)?,
    ): CallExecutionResult {
        return when (step) {
            is PreparedCallStep.Done -> step.result
            is PreparedCallStep.NeedDisambiguation -> {
                val list = step.candidates
                val optionLabels = buildDisambiguatedOptionLabels(list)
                val cancelLabel = "Cancel"
                val question: String
                val options: List<String>
                if (list.size == 1) {
                    val only = list[0].first
                    question = if (tamil) "'$only'-க்கு call பண்ணட்டுமா?" else "Call $only?"
                    options = listOf(optionLabels[0], cancelLabel)
                } else {
                    question = if (tamil) "ஒன்றுக்கும் மேற்பட்ட contacts இருக்கு. யாருக்கு call பண்ணணும்?" else "Multiple contacts found. Who should I call?"
                    options = optionLabels
                }

                when (val ans = AskUserBroker.shared.ask(question, options, timeoutMs = 45_000L)) {
                    is AskUserAnswer.Answered -> {
                        val trimmed = ans.text.trim()
                        val cleaned = stripLeadingWakePhrase(trimmed).ifBlank { trimmed }
                        if (isCancelWord(cleaned.lowercase(Locale.ROOT))) {
                            CallExecutionResult(
                                if (tamil) "சரி, call cancel பண்ணிட்டேன்." else "Okay, call cancelled.",
                                errorCode = "call_cancelled",
                            )
                        } else {
                            val chosen = matchDisambiguatedCandidate(cleaned.lowercase(Locale.ROOT), list, optionLabels)
                            if (chosen != null) {
                                if (step.queryLabel.isNotBlank()) {
                                    AppContactsBridge.recordDisambiguationChoice(context, step.queryLabel, chosen.first, chosen.second)
                                }
                                clearPendingCall()
                                placePhoneCall(context, chosen.first, chosen, tamil, onBeforeCall)
                            } else {
                                CallExecutionResult(
                                    if (tamil) "'$cleaned' புரியல. Call cancel பண்ணிட்டேன்." else "Cancelled call — '$cleaned' didn't match those contacts.",
                                    errorCode = "disambiguation_mismatch",
                                )
                            }
                        }
                    }
                    AskUserAnswer.Dismissed -> CallExecutionResult(
                        if (tamil) "சரி, call cancel பண்ணிட்டேன்." else "Okay, call cancelled.",
                        errorCode = "call_cancelled",
                    )
                    AskUserAnswer.Timeout -> CallExecutionResult(
                        if (tamil) "நேரம் முடிஞ்சது, call cancel பண்ணிட்டேன்." else "Timed out waiting for contact selection, so I cancelled the call.",
                        errorCode = "call_timeout",
                    )
                    AskUserAnswer.Busy -> CallExecutionResult(
                        replyText = queueTextPendingDisambiguation(step.queryLabel, list, tamil),
                        awaitingDisambiguation = true,
                    )
                }
            }
        }
    }

    private fun queueTextPendingDisambiguation(
        queryLabel: String,
        list: List<Pair<String, String>>,
        tamil: Boolean,
    ): String {
        pendingCallCandidates = list
        pendingCallSttQuery = queryLabel
        pendingCallExpiresAtMs = System.currentTimeMillis() + 45_000L
        return if (list.size == 1) {
            val only = list[0].first
            if (tamil) {
                "'$only'-க்கு call பண்ணட்டுமா? 'ஆமா' அல்லது 'இல்ல' என்று சொல்லுங்க."
            } else {
                "Did you mean $only? Say yes to call or no to cancel."
            }
        } else {
            val numbered = list.mapIndexed { i, (name, _) -> "${i + 1}. $name" }.joinToString(", ")
            if (tamil) {
                "ஒன்றுக்கும் மேற்பட்ட contacts இருக்கு: $numbered. யாருக்கு call பண்ணணும்?"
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
        val cleaned = stripLeadingWakePhrase(lowerTrimmed)
            .replace(Regex("^(?:option|number|no\\.?|select|pick|call)\\s+"), "")
            .replace(Regex("(?:\\s+(?:one|number|option|please|pls|pannu|panna|pannunga))+$"), "")
            .trim()
            .ifBlank { lowerTrimmed }

        val exactIdx = optionLabels.indexOfFirst { it.equals(cleaned, ignoreCase = true) || it.equals(lowerTrimmed, ignoreCase = true) }
        if (exactIdx in candidates.indices) return candidates[exactIdx]

        if (candidates.size == 1 && cleaned in setOf(
                "yes", "yeah", "yep", "sure", "go ahead", "ok", "okay", "confirm", "call", "seri", "aama", "aamam",
                "pannu", "panna", "pannunga", "ஆம்", "ஆமா", "சரி", "பண்ணு", "பண்ணுங்க", "ஓகே",
            )
        ) {
            return candidates[0]
        }

        val ordinalIdx = when {
            cleaned in setOf("1", "1st", "first", "one", "onnu", "முதல்", "ஒன்னு", "ஒன்று", "ஃபர்ஸ்ட்") -> 0
            cleaned in setOf("2", "2nd", "second", "two", "rendu", "ரெண்டு", "இரண்டு", "ரெண்டாவது") -> 1
            cleaned in setOf("3", "3rd", "third", "three", "moonu", "மூணு", "மூன்று", "மூன்றாவது") -> 2
            cleaned in setOf("4", "4th", "fourth", "four", "naalu", "நாலு", "நான்கு", "நான்காவது") -> 3
            else -> -1
        }
        if (ordinalIdx in candidates.indices) return candidates[ordinalIdx]

        val queryDigits = cleaned.filter(Char::isDigit)
        if (queryDigits.length >= 4) {
            val byDigits = candidates.filter { (_, num) ->
                num.filter(Char::isDigit).endsWith(queryDigits)
            }
            if (byDigits.size == 1) return byDigits[0]
        }

        val byName = candidates.filter { (name, _) ->
            name.lowercase(Locale.ROOT).contains(cleaned) ||
                cleaned.contains(name.lowercase(Locale.ROOT))
        }
        if (byName.size == 1) return byName[0]

        return null
    }

    private suspend fun resolveViaBridgeAlias(context: Context, query: String): ContactLookupResult {
        if (query.isBlank()) return ContactLookupResult.NotFound
        return runCatching {
            withContext(Dispatchers.IO) {
                val res = AppContactsBridge(context).resolveContact(query)
                when (res.status) {
                    com.aura.mcp.bridge.ContactResolution.STATUS_PERMISSION_DENIED -> ContactLookupResult.MissingPermission
                    com.aura.mcp.bridge.ContactResolution.STATUS_AUTO -> {
                        val c = res.candidates.firstOrNull()
                        if (c != null) ContactLookupResult.ExactUnique(c.displayName, c.phoneNumber) else ContactLookupResult.NotFound
                    }
                    com.aura.mcp.bridge.ContactResolution.STATUS_DISAMBIGUATE -> {
                        if (res.candidates.size == 1) {
                            ContactLookupResult.ExactUnique(res.candidates[0].displayName, res.candidates[0].phoneNumber)
                        } else if (res.candidates.isNotEmpty()) {
                            ContactLookupResult.Ambiguous(res.candidates.map { it.displayName to it.phoneNumber })
                        } else {
                            ContactLookupResult.NotFound
                        }
                    }
                    else -> ContactLookupResult.NotFound
                }
            }
        }.getOrDefault(ContactLookupResult.NotFound)
    }

    private suspend fun resolveViaBridgeVariants(context: Context, queries: List<String>): ContactLookupResult {
        for (q in queries.map { it.trim() }.filter { it.length >= 2 }.distinct()) {
            val hit = resolveViaBridgeAlias(context, q)
            if (hit !is ContactLookupResult.NotFound) return hit
        }
        return ContactLookupResult.NotFound
    }

    /**
     * Unified contact lookup for messaging (WhatsApp / SMS) and calling:
     * preserves exact matches, strips relation honorifics (`"Monisha sis"` -> `"Monisha"`),
     * scans whole sentences if needed, checks Room `ContactResolver` (nicknames, relations & STT aliases),
     * and distinguishes MissingPermission / Ambiguous.
     */
    internal suspend fun resolveMessagingRecipient(
        context: Context,
        rawRecipient: String,
        rawSentence: String = rawRecipient,
    ): ContactLookupResult {
        extractPhoneNumberFromUtterance(rawRecipient, minDigits = 7)?.let {
            return ContactLookupResult.ExactUnique(rawRecipient.trim(), it)
        }
        val contacts = loadContacts(context) ?: return ContactLookupResult.MissingPermission
        val variants = extractCallTargetVariants(rawRecipient).ifEmpty { listOf(rawRecipient.trim()) }
        val direct = matchContactsFromVariantsAndSentence(rawSentence, variants, contacts)
        if (direct is ContactLookupResult.ExactUnique || direct is ContactLookupResult.Ambiguous) {
            return direct
        }
        return resolveViaBridgeVariants(context, listOf(rawRecipient) + variants)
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
                    "'$query' என்ற name-ல் contact கிடைக்கல."
                } else {
                    "Could not find a contact matching '$query'."
                },
                errorCode = "contact_not_found",
            )
        }
        val (displayLabel, rawNumber) = resolved
        val cleanNumber = normalizeDialableNumber(rawNumber).ifEmpty { rawNumber.trim() }
        if (cleanNumber.isBlank()) {
            return CallExecutionResult(
                if (tamil) {
                    "'$displayLabel' number-ஐ contacts-ல் கண்டுபிடிக்க முடியல."
                } else {
                    "Could not find a phone number for '$displayLabel'."
                },
                errorCode = "missing_phone_number",
            )
        }
        val telUri = Uri.fromParts("tel", cleanNumber, null)
        val canCallDirect = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED

        // Minimize Zara's overlay BEFORE launching dialer/call UI cleanly without BAL suppression.
        onBeforeCall?.let { runCatching { it() } }

        val launchedViaTrampoline = CallLauncherActivity.launch(context, cleanNumber, directCall = canCallDirect)
        if (canCallDirect) {
            if (launchedViaTrampoline) {
                return CallExecutionResult(
                    if (tamil) "$displayLabel-க்கு call பண்றேன்." else "Calling $displayLabel.",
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
                    if (tamil) "$displayLabel-க்கு call பண்றேன்." else "Calling $displayLabel.",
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
                    if (tamil) "$displayLabel-க்கு call பண்றேன்." else "Calling $displayLabel.",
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
                    "$displayLabel number dialer-ல் open பண்ணிட்டேன். Direct call பண்ண Settings → Permissions-ல் Phone permission allow பண்ணுங்க."
                } else {
                    "Opened $displayLabel in the dialer. Grant Phone calls permission in Settings → Permissions to place calls directly."
                }
            } else {
                if (tamil) "Call பண்ண முடியல." else "Could not place the call."
            },
            // Only dialer pre-fill happened when CALL_PHONE isn't granted — never report didPlaceCall = true
            didPlaceCall = false,
            didOpenDialer = dialed,
            errorCode = if (dialed) null else "call_launch_failed",
        )
    }

    private fun isIndiaTelephonyLocale(context: Context): Boolean {
        val tm = runCatching { context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager }.getOrNull()
        val simCountry = tm?.simCountryIso?.trim().orEmpty()
        val netCountry = tm?.networkCountryIso?.trim().orEmpty()
        val localeCountry = Locale.getDefault().country.trim()
        return simCountry.equals("IN", ignoreCase = true) ||
            netCountry.equals("IN", ignoreCase = true) ||
            localeCountry.equals("IN", ignoreCase = true)
    }

    internal fun openWhatsAppChat(context: Context, recipient: String, message: String, tamil: Boolean): String =
        kotlinx.coroutines.runBlocking {
            openWhatsAppChatDetailed(context, recipient, message, tamil).replyText
        }

    internal suspend fun openWhatsAppChatDetailed(
        context: Context,
        recipient: String,
        message: String,
        tamil: Boolean,
        resolvedPhoneOverride: String? = null,
    ): WhatsAppOpenResult {
        val directDigits = recipient.filter { it.isDigit() }
        var resolvedLabel = recipient.trim()
        val rawNumber = when {
            !resolvedPhoneOverride.isNullOrBlank() -> resolvedPhoneOverride.trim()
            directDigits.length >= 7 -> recipient.trim()
            else -> when (val lookup = resolveMessagingRecipient(context, recipient, recipient)) {
                is ContactLookupResult.ExactUnique -> {
                    resolvedLabel = lookup.displayName
                    lookup.number
                }
                is ContactLookupResult.MissingPermission -> {
                    return WhatsAppOpenResult(
                        replyText = if (tamil) {
                            "Contacts permission இல்லாததால '$recipient' number எடுக்க முடியல. Settings → Permissions-ல் Contacts permission allow பண்ணுங்க."
                        } else {
                            "Contacts permission is needed to find $recipient's number. Please allow Contacts access in Settings → Permissions."
                        },
                        success = false,
                        errorCode = "missing_contacts_permission",
                    )
                }
                is ContactLookupResult.Ambiguous -> {
                    val names = lookup.candidates.take(4).joinToString(", ") { it.first }
                    return WhatsAppOpenResult(
                        replyText = if (tamil) {
                            "'$recipient' பெயர்ல பல contacts இருக்கு ($names). யாருக்கு message அனுப்பணும்னு முழு பெயரை சொல்லுங்க."
                        } else {
                            "Multiple contacts match '$recipient' ($names). Which one should I message on WhatsApp?"
                        },
                        success = false,
                        errorCode = "ambiguous_contact",
                    )
                }
                ContactLookupResult.NotFound -> ""
            }
        }
        val rawDigits = rawNumber.filter { it.isDigit() }
        val hasExplicitIntlPrefix = rawNumber.startsWith("+") || rawNumber.startsWith("00")
        val normalizedLocalDigits = if (!hasExplicitIntlPrefix && rawDigits.length == 11 && rawDigits.startsWith("0")) {
            rawDigits.drop(1)
        } else {
            rawDigits
        }
        val cleanPhone = when {
            hasExplicitIntlPrefix -> rawDigits.removePrefix("00")
            normalizedLocalDigits.length == 10 &&
                normalizedLocalDigits.firstOrNull() in '6'..'9' &&
                isIndiaTelephonyLocale(context) -> "91$normalizedLocalDigits"
            else -> rawDigits
        }
        if (cleanPhone.isBlank() && directDigits.length < 7 && message.isBlank()) {
            return WhatsAppOpenResult(
                replyText = if (tamil) {
                    "'$recipient' contact கிடைக்கல, மேலும் என்ன message அனுப்பணும்னு சொல்லுங்க."
                } else {
                    "I couldn't find '$recipient' in your contacts. Please share their name or number and the message."
                },
                success = false,
                errorCode = "contact_not_found",
            )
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
            if (cleanPhone.isNotBlank()) {
                WhatsAppOpenResult(
                    replyText = if (tamil) {
                        "$resolvedLabel-க்கு WhatsApp-ல message pre-fill பண்ணி open பண்ணிட்டேன். Send tap பண்ணுங்க."
                    } else {
                        "Opened pre-filled WhatsApp chat for $resolvedLabel. Tap Send to confirm."
                    },
                    success = true,
                    openedApp = "WhatsApp",
                    status = ExecutionStatus.PREFILLED,
                    resolvedRecipient = resolvedLabel,
                    resolvedDigits = cleanPhone,
                    verificationEvidence = "whatsapp_chat_prefilled:$resolvedLabel",
                )
            } else {
                WhatsAppOpenResult(
                    replyText = if (tamil) {
                        "'$recipient' number contacts-ல கிடைக்கல. Message pre-fill பண்ணி WhatsApp chooser open பண்ணிருக்கேன்."
                    } else {
                        "I couldn't find a saved number for '$recipient', so I opened WhatsApp with your message pre-filled for you to pick the contact."
                    },
                    success = false,
                    openedApp = "WhatsApp",
                    errorCode = "whatsapp_recipient_not_found",
                    status = ExecutionStatus.FAILED,
                )
            }
        } else {
            WhatsAppOpenResult(
                replyText = if (tamil) "WhatsApp open பண்ண முடியல." else "Could not open WhatsApp.",
                success = false,
                errorCode = "whatsapp_launch_failed",
                status = ExecutionStatus.FAILED,
            )
        }
    }

    /** True when notification metadata looks financial, banking, OTP, or PIN-related (never read aloud or sent to Gemini). */
    internal fun containsFinancialOrSecretNotification(appName: String?, title: String?, text: String?): Boolean {
        val combined = listOfNotNull(appName, title, text).joinToString(" ")
        if (combined.isBlank()) return false
        if (SecretPatterns.containsSecret(combined)) return true
        val lower = combined.lowercase(Locale.ROOT)
        val otpOrPinWord = listOf(
            "otp", "one time password", "one-time password", "verification code",
            "upi pin", "mpin", "atm pin", "cvv", "debited", "credited", "a/c ",
            "bank", "transaction password", "netbanking", "card ending", "txn ",
        )
        return otpOrPinWord.any { lower.contains(it) }
    }

    /** Adjust screen brightness via WRITE_SETTINGS with verification or permission settings handoff. */
    internal fun adjustBrightnessVerified(
        context: Context,
        action: String,
        percent: Int?,
        tamil: Boolean,
    ): HardwareActionResult {
        if (!Settings.System.canWrite(context)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivityAsAura(intent) }
            val reply = if (tamil) {
                "Brightness மாற்ற Modify System Settings permission வேணும். Settings open பண்ணிட்டேன், allow பண்ணுங்க."
            } else {
                "Modify System Settings permission is needed to adjust screen brightness. I opened the permission screen for you."
            }
            return HardwareActionResult(
                replyText = reply,
                status = ExecutionStatus.WAITING_FOR_PERMISSION,
                verificationEvidence = "write_settings_permission_missing",
                userInteractionRequired = true,
                errorCode = "missing_write_settings",
            )
        }
        return runCatching {
            val resolver = context.contentResolver
            Settings.System.putInt(
                resolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
            )
            val current = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 128).coerceIn(10, 255)
            val target = when (action.lowercase(Locale.ROOT).trim()) {
                "up", "increase", "brighter", "high" -> (current + 51).coerceIn(10, 255)
                "down", "decrease", "dim", "low" -> (current - 51).coerceIn(10, 255)
                else -> {
                    val p = (percent ?: 60).coerceIn(5, 100)
                    ((p / 100.0) * 255.0).toInt().coerceIn(10, 255)
                }
            }
            Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, target)
            val readBack = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, target)
            val readPct = ((readBack * 100.0) / 255.0).toInt().coerceIn(0, 100)
            val reply = if (tamil) {
                "Screen brightness $readPct%-க்கு set பண்ணிட்டேன்."
            } else {
                "Set screen brightness to $readPct%."
            }
            HardwareActionResult(
                replyText = reply,
                status = ExecutionStatus.VERIFIED,
                verificationEvidence = "brightness_verified_raw=$readBack($readPct%)",
            )
        }.getOrElse { e ->
            HardwareActionResult(
                replyText = if (tamil) "Brightness மாற்ற முடியல." else "Could not adjust screen brightness.",
                status = ExecutionStatus.FAILED,
                verificationEvidence = "brightness_exception:${e.message ?: "error"}",
                errorCode = "brightness_failed",
            )
        }
    }

    /**
     * Pure-JVM evaluator inspecting an Accessibility UI tree inside WhatsApp:
     * verifies recipient chat header match (when visible) and finds the Send button safely.
     */
    internal fun evaluateWhatsAppSendUi(
        elements: List<UIElementData>,
        expectedRecipient: String,
        expectedPhoneDigits: String,
        screenHeightPx: Int,
    ): WhatsAppSendUiMatch {
        val headerLimitY = (screenHeightPx.coerceAtLeast(1000) * 0.20f).toInt()
        val topTexts = elements.filter { el ->
            el.bounds.top <= headerLimitY &&
                (!el.text.isNullOrBlank() || !el.contentDescription.isNullOrBlank()) &&
                (el.viewId?.contains("conversation_contact_name", ignoreCase = true) == true ||
                    el.viewId?.contains("action_bar", ignoreCase = true) == true ||
                    el.viewId?.contains("toolbar", ignoreCase = true) == true ||
                    el.bounds.top >= 40)
        }.mapNotNull { (it.text ?: it.contentDescription)?.trim()?.takeIf { s -> s.isNotEmpty() } }

        val recipientTokens = expectedRecipient.lowercase(Locale.ROOT)
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 2 }
        val tailDigits = expectedPhoneDigits.filter(Char::isDigit).takeLast(7)

        val matchedHeader = topTexts.firstOrNull { hdr ->
            val lowerHdr = hdr.lowercase(Locale.ROOT)
            val hdrDigits = hdr.filter(Char::isDigit)
            (recipientTokens.isNotEmpty() && recipientTokens.any { lowerHdr.contains(it) }) ||
                (tailDigits.length >= 6 && hdrDigits.contains(tailDigits))
        }
        val explicitHeaderCandidate = elements.firstOrNull {
            it.viewId?.contains("conversation_contact_name", ignoreCase = true) == true &&
                !it.text.isNullOrBlank()
        }?.text?.trim()
        val wrongChat = matchedHeader == null &&
            !explicitHeaderCandidate.isNullOrBlank() &&
            !explicitHeaderCandidate.lowercase(Locale.ROOT).let { h ->
                recipientTokens.any { h.contains(it) } ||
                    (tailDigits.length >= 6 && explicitHeaderCandidate.filter(Char::isDigit).contains(tailDigits))
            }

        val sendLabels = setOf("send", "send message", "அனுப்பு")
        val sendBtn = elements.firstOrNull { el ->
            val vid = el.viewId?.lowercase(Locale.ROOT).orEmpty()
            val desc = el.contentDescription?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val txt = el.text?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val isVoiceNote = desc.contains("voice message") || desc.contains("record")
            !isVoiceNote && el.isEnabled && (
                (vid.endsWith(":id/send") || vid.endsWith("/send") || vid.contains("conversation_send") || vid.endsWith(":id/send_btn")) ||
                    ((el.isClickable || el.bounds.bottom > screenHeightPx * 0.40) &&
                        (desc in sendLabels || txt in sendLabels))
                )
        }

        return WhatsAppSendUiMatch(
            sendButton = sendBtn,
            recipientConfirmed = matchedHeader != null,
            wrongChatDetected = wrongChat,
            observedHeader = matchedHeader ?: explicitHeaderCandidate,
        )
    }

    /** Verify after tapping Send whether the composer cleared or the message bubble appeared. */
    internal fun verifyWhatsAppSentAfterTap(
        elementsAfter: List<UIElementData>,
        sentMessage: String,
    ): Boolean {
        val normMsg = sentMessage.trim().lowercase(Locale.ROOT)
        if (normMsg.isBlank()) return false
        val composerNode = elementsAfter.firstOrNull {
            it.viewId?.contains("entry", ignoreCase = true) == true ||
                it.viewId?.contains("input", ignoreCase = true) == true
        }
        val composerCleared = composerNode != null &&
            (composerNode.text.isNullOrBlank() || composerNode.text?.trim().equals("Message", ignoreCase = true))
        val bubbleSeen = elementsAfter.any { el ->
            el.viewId?.contains("entry", ignoreCase = true) != true &&
                (el.text?.trim()?.lowercase(Locale.ROOT)?.contains(normMsg) == true)
        }
        return composerCleared || bubbleSeen
    }

    /**
     * Full end-to-end WhatsApp send pipeline:
     * 1. Cleans quote particles & blocks secret/OTP exfiltration,
     * 2. Resolves exact contact (never auto-sends on Ambiguous),
     * 3. Launches pre-filled WhatsApp chat,
     * 4. Uses AccessibilityService to verify chat header, tap Send, and confirm sent state.
     */
    internal suspend fun sendWhatsAppVerified(
        context: Context,
        recipient: String,
        message: String,
        tamil: Boolean,
        resolvedPhoneOverride: String? = null,
    ): WhatsAppOpenResult {
        val cleanMsg = VoiceTaskExecutor.stripTrailingQuoteParticle(message)
        if (cleanMsg.isBlank()) {
            return WhatsAppOpenResult(
                replyText = if (tamil) "அனுப்ப வேண்டிய message என்னன்னு சொல்லுங்க." else "What message should I send on WhatsApp?",
                success = false,
                errorCode = "empty_whatsapp_message",
                status = ExecutionStatus.FAILED,
            )
        }
        if (SecretPatterns.containsSecret(cleanMsg)) {
            return WhatsAppOpenResult(
                replyText = if (tamil) {
                    "OTP, PIN, password அல்லது card details-ஐ message வழியா அனுப்ப பாதுகாப்பு கொள்கை அனுமதிக்காது."
                } else {
                    "For your security, I cannot send OTPs, PINs, passwords, or payment details in messages."
                },
                success = false,
                errorCode = "secret_blocked_whatsapp",
                status = ExecutionStatus.FAILED,
            )
        }

        val opened = openWhatsAppChatDetailed(context, recipient, cleanMsg, tamil, resolvedPhoneOverride)
        if (!opened.success) return opened

        val label = opened.resolvedRecipient ?: recipient
        val digits = opened.resolvedDigits.orEmpty()
        val svc = AuraAccessibilityService.instance
            ?: return opened.copy(
                verificationEvidence = "prefilled_accessibility_disabled",
            )

        val deviceBridge = AppDeviceBridge(context)
        val (_, screenH) = ScreenGeometry.realSizePx(svc)
        var uiMatch: WhatsAppSendUiMatch? = null
        for (attempt in 0 until 12) {
            delay(if (attempt == 0) 850L else 350L)
            val fg = deviceBridge.foregroundPackage()
            if (fg == "com.whatsapp" || fg == "com.whatsapp.w4b") {
                val elements = runCatching { UITreeExtractor(svc).getUIElements() }.getOrDefault(emptyList())
                val match = evaluateWhatsAppSendUi(elements, label, digits, screenH)
                if (match.wrongChatDetected) {
                    return WhatsAppOpenResult(
                        replyText = if (tamil) {
                            "WhatsApp-ல வேற chat (${match.observedHeader}) open ஆகிருக்கறதால auto-send நிறுத்திட்டேன். நீங்க check பண்ணி Send பண்ணுங்க."
                        } else {
                            "Opened WhatsApp, but the visible header (${match.observedHeader}) didn't clearly match $label, so I stopped before sending. Please review and tap Send."
                        },
                        success = true,
                        openedApp = "WhatsApp",
                        status = ExecutionStatus.PREFILLED,
                        resolvedRecipient = label,
                        resolvedDigits = digits,
                        verificationEvidence = "header_mismatch:${match.observedHeader}",
                    )
                }
                if (match.sendButton != null) {
                    uiMatch = match
                    break
                }
            }
        }

        val sendBtn = uiMatch?.sendButton
        val whatsappPackages = setOf("com.whatsapp", "com.whatsapp.w4b")
        val whatsappViewIds = listOf(":id/send", "/send", "conversation_send", ":id/send_btn")
        val sendLabels = listOf("Send", "அனுப்பு", "Send message")

        val gestureTapped = if (sendBtn != null) {
            runCatching { svc.tapAwait(sendBtn.bounds.centerX, sendBtn.bounds.centerY) }.getOrDefault(false)
        } else {
            false
        }
        var postElements = if (gestureTapped) {
            delay(480L)
            runCatching { UITreeExtractor(svc).getUIElements() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        var sentConfirmed = gestureTapped && verifyWhatsAppSentAfterTap(postElements, cleanMsg)
        var semanticClicked = false

        if (!sentConfirmed) {
            semanticClicked = runCatching {
                svc.clickActionButton(whatsappPackages, whatsappViewIds, sendLabels)
            }.getOrDefault(false)
            if (semanticClicked) {
                delay(480L)
                postElements = runCatching { UITreeExtractor(svc).getUIElements() }.getOrDefault(emptyList())
                sentConfirmed = verifyWhatsAppSentAfterTap(postElements, cleanMsg)
            }
        }

        if (!gestureTapped && !semanticClicked) {
            return opened.copy(
                verificationEvidence = if (sendBtn == null) "prefilled_send_button_not_found" else "prefilled_send_tap_failed",
            )
        }

        return if (sentConfirmed) {
            WhatsAppOpenResult(
                replyText = if (tamil) {
                    "$label-க்கு WhatsApp message அனுப்பிட்டேன்."
                } else {
                    "Sent your WhatsApp message to $label."
                },
                success = true,
                openedApp = "WhatsApp",
                status = ExecutionStatus.VERIFIED,
                resolvedRecipient = label,
                resolvedDigits = digits,
                verificationEvidence = if (semanticClicked && !gestureTapped) {
                    "whatsapp_send_verified_semantic_click"
                } else {
                    "whatsapp_send_verified_ui"
                },
            )
        } else {
            WhatsAppOpenResult(
                replyText = if (tamil) {
                    "$label-க்கு WhatsApp-ல Send tap பண்ணிட்டேன்."
                } else {
                    "Tapped Send on WhatsApp for $label."
                },
                success = true,
                openedApp = "WhatsApp",
                status = ExecutionStatus.COMPLETED,
                resolvedRecipient = label,
                resolvedDigits = digits,
                verificationEvidence = if (semanticClicked) {
                    "whatsapp_send_semantic_click_unverified_bubble"
                } else {
                    "whatsapp_send_tapped_unverified_bubble"
                },
            )
        }
    }

    /** Locate the Send button inside an SMS composer screen for pure-JVM testing and device automation. */
    internal fun evaluateSmsSendUi(elements: List<UIElementData>, screenHeightPx: Int): UIElementData? {
        val sendLabels = setOf("send", "send sms", "sms", "அனுப்பு")
        val smsViewIds = listOf("send_message_button_icon", "send_message_button", ":id/send", "send_sms", "send_btn")
        return elements.firstOrNull { el ->
            val vid = el.viewId?.lowercase(Locale.ROOT).orEmpty()
            val desc = el.contentDescription?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val txt = el.text?.trim()?.lowercase(Locale.ROOT).orEmpty()
            val excluded = desc.contains("attach") || desc.contains("voice") || desc.contains("record") || desc.contains("sim")
            !excluded && el.isEnabled && (
                smsViewIds.any { vid.contains(it) } ||
                    ((el.isClickable || el.bounds.bottom > screenHeightPx * 0.40) &&
                        (desc in sendLabels || txt in sendLabels))
                )
        }
    }

    /** Resolve contact, launch pre-filled SMS composer, and tap Send automatically when Accessibility is active. */
    internal suspend fun sendSmsVerified(
        context: Context,
        recipient: String,
        message: String,
        tamil: Boolean,
    ): WhatsAppOpenResult {
        val cleanMsg = VoiceTaskExecutor.stripTrailingQuoteParticle(message)
        if (cleanMsg.isBlank()) {
            return WhatsAppOpenResult(
                replyText = if (tamil) "அனுப்ப வேண்டிய SMS message என்னன்னு சொல்லுங்க." else "What message should I send via SMS?",
                success = false,
                errorCode = "empty_sms_message",
                status = ExecutionStatus.FAILED,
            )
        }
        if (SecretPatterns.containsSecret(cleanMsg)) {
            return WhatsAppOpenResult(
                replyText = if (tamil) {
                    "OTP, PIN, password அல்லது card details-ஐ SMS வழியா அனுப்ப பாதுகாப்பு கொள்கை அனுமதிக்காது."
                } else {
                    "For your security, I cannot send OTPs, PINs, passwords, or payment details via SMS."
                },
                success = false,
                errorCode = "secret_blocked_sms",
                status = ExecutionStatus.FAILED,
            )
        }

        val lookup = resolveMessagingRecipient(context, recipient)
        val (displayName, number) = when (lookup) {
            is ContactLookupResult.ExactUnique -> lookup.displayName to lookup.number
            is ContactLookupResult.MissingPermission -> return WhatsAppOpenResult(
                replyText = if (tamil) "Contacts permission தேவைப்படுது." else "Contacts permission is needed to find '$recipient'.",
                success = false,
                errorCode = "missing_contacts_permission",
                status = ExecutionStatus.WAITING_FOR_USER,
            )
            is ContactLookupResult.Ambiguous -> return WhatsAppOpenResult(
                replyText = if (tamil) {
                    "பல contacts பொருந்துது: ${lookup.candidates.take(4).joinToString(", ")}. சரியான பெயரை சொல்லுங்க."
                } else {
                    "Multiple contacts matched '$recipient': ${lookup.candidates.take(4).joinToString(", ")}."
                },
                success = false,
                errorCode = "ambiguous_contact",
                status = ExecutionStatus.WAITING_FOR_USER,
            )
            is ContactLookupResult.NotFound -> return WhatsAppOpenResult(
                replyText = if (tamil) "'$recipient' contact கிடைக்கல." else "Could not find a saved contact matching '$recipient'.",
                success = false,
                errorCode = "contact_not_found",
                status = ExecutionStatus.FAILED,
            )
        }

        val dispatched = AppSystemIntentBridge(context).dispatch(SystemIntentSpec.ComposeSms(number, cleanMsg))
        if (!dispatched.success) {
            return WhatsAppOpenResult(
                replyText = dispatched.error ?: if (tamil) "SMS app open பண்ண முடியல." else "Could not open SMS composer.",
                success = false,
                errorCode = "sms_launch_failed",
                status = ExecutionStatus.FAILED,
            )
        }

        val svc = AuraAccessibilityService.instance ?: return WhatsAppOpenResult(
            replyText = if (tamil) {
                "$displayName-க்கு SMS open பண்ணிருக்கேன். Send tap பண்ணுங்க."
            } else {
                "Opened pre-filled SMS composer for $displayName."
            },
            success = true,
            openedApp = "Messages",
            status = ExecutionStatus.PREFILLED,
            resolvedRecipient = displayName,
            resolvedDigits = number.filter(Char::isDigit),
            verificationEvidence = "sms_prefilled_accessibility_disabled",
        )

        val deviceBridge = AppDeviceBridge(context)
        val (_, screenH) = ScreenGeometry.realSizePx(svc)
        val smsPackages = setOf(
            "com.google.android.apps.messaging",
            "com.android.mms",
            "com.vivo.message",
            "com.samsung.android.messaging",
            "com.oneplus.mms",
        )
        var sendBtn: UIElementData? = null
        for (attempt in 0 until 10) {
            delay(if (attempt == 0) 800L else 350L)
            val fg = deviceBridge.foregroundPackage()?.lowercase(Locale.ROOT).orEmpty()
            if (fg in smsPackages || fg.contains("messag") || fg.contains("mms") || fg.contains("sms")) {
                val elements = runCatching { UITreeExtractor(svc).getUIElements() }.getOrDefault(emptyList())
                sendBtn = evaluateSmsSendUi(elements, screenH)
                if (sendBtn != null) break
            }
        }

        val gestureTapped = if (sendBtn != null) {
            runCatching { svc.tapAwait(sendBtn.bounds.centerX, sendBtn.bounds.centerY) }.getOrDefault(false)
        } else {
            false
        }
        val semanticClicked = if (!gestureTapped) {
            runCatching {
                svc.clickActionButton(
                    targetPackages = emptySet(),
                    viewIdSuffixes = listOf("send_message_button_icon", "send_message_button", ":id/send", "send_sms"),
                    labels = listOf("Send", "Send SMS", "SMS", "அனுப்பு"),
                    excludedTerms = listOf("attach", "voice", "record", "sim"),
                )
            }.getOrDefault(false)
        } else {
            false
        }

        if (!gestureTapped && !semanticClicked) {
            return WhatsAppOpenResult(
                replyText = if (tamil) {
                    "$displayName-க்கு SMS open பண்ணிருக்கேன். Send button கண்டுபிடிக்க முடியாததால நீங்க Send tap பண்ணுங்க."
                } else {
                    "Opened pre-filled SMS composer for $displayName."
                },
                success = true,
                openedApp = "Messages",
                status = ExecutionStatus.PREFILLED,
                resolvedRecipient = displayName,
                resolvedDigits = number.filter(Char::isDigit),
                verificationEvidence = "sms_prefilled_send_not_found",
            )
        }

        delay(450L)
        return WhatsAppOpenResult(
            replyText = if (tamil) "$displayName-க்கு SMS அனுப்பிட்டேன்." else "Sent SMS to $displayName.",
            success = true,
            openedApp = "Messages",
            status = ExecutionStatus.VERIFIED,
            resolvedRecipient = displayName,
            resolvedDigits = number.filter(Char::isDigit),
            verificationEvidence = if (semanticClicked) "sms_sent_semantic_click" else "sms_sent_ui",
        )
    }

    internal fun setAlarmFromParsed(context: Context, hour: Int, minute: Int, tamil: Boolean, label: String? = null): String? {
        if (hour !in 0..23 || minute !in 0..59) return null
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            label?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val ok = runCatching { context.startActivityAsAura(intent) }.isSuccess
        if (!ok) return null
        val hhmm = String.format(Locale.US, "%02d:%02d", hour, minute)
        return if (tamil) "$hhmm-க்கு alarm set பண்ணிட்டேன்." else "Alarm set for $hhmm."
    }

    internal fun trySetAlarmFromUtterance(
        context: Context,
        lower: String,
        tamil: Boolean,
        requireKeyword: Boolean = true,
    ): String? {
        if (requireKeyword && !lower.containsAny("alarm", "அலாரம்")) return null
        if (lower.containsAny("cancel", "delete", "off", "நிறுத்து", "ரத்து")) return null

        val p = Pattern.compile("(\\d{1,2})(?:[:.](\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.|manikku|mani|மணிக்கு|மணி)?")
        val m = p.matcher(lower)
        if (!m.find()) return null
        var hour = m.group(1)?.toIntOrNull() ?: return null
        val minute = m.group(2)?.toIntOrNull() ?: 0
        val mer = m.group(3)?.lowercase(Locale.ROOT).orEmpty().replace(".", "")
        val isMorning = mer == "am" || lower.containsAny("kaalaila", "kalaila", "morning", "காலை", "காலையில")
        val isEveningNight = mer == "pm" || lower.containsAny("saayangaalam", "evening", "night", "rathiri", "raathiri", "மாலை", "இரவு", "ராத்திரி", "madhiyam", "afternoon")
        if (isEveningNight && hour in 1..11) hour += 12
        if (isMorning && hour == 12) hour = 0
        return setAlarmFromParsed(context, hour, minute, tamil)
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
        val isExplanatoryQuestion = stripped.containsAny(
            "why", "what", "how", "when", "explain", "exist", "meaning", "mean",
            "என்ன", "ஏன்", "எப்படி",
        ) && !stripped.containsAny("enter standby", "go to standby", "standby mode ku po", "standby mode-க்கு போ")
        if (isExplanatoryQuestion) return false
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
            "சரி, Standby-ல் இருக்கேன். எப்ப வேணுமோ 'Hey Zara' அல்லது 'Hey AURA' சொல்லுங்க."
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
        ) && !lower.containsAny("alarm", "timer", "reminder", "meeting", "schedule", "calendar", "event", "அலாரம்", "மீட்டிங்")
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

    // Strip leading wake words (`"ZARA ..."`, `"Okay Zara, ..."`, `"Hey AURA, ..."`), while protecting names like `"Sara-ku ..."`.
    private val LEADING_WAKE_PREFIX_REGEX = Regex(
        pattern = "^(?:(?:hey|hi|ey|ok|okay|ஹே|ஏய்|ஏ|ஓகே)\\s*[,.-]*\\s*(?:zara|zahra|zaara|zora|jara|sara|sarah|aura|ஜாரா|ஜரா|சாரா|ஆரா)|(?:zara|zahra|zaara|aura|ஜாரா|ஜரா|ஆரா))(?!\\s*-?(?:ku|kku|ukku|kitta|க்கு|கிட்ட)\\b)(?:\\s*[,:.!?-]+\\s*|\\s+(?=.+)|\$)",
        options = setOf(RegexOption.IGNORE_CASE),
    )

    internal fun tryGreetingOrThanks(
        clean: String,
        lower: String,
        tamil: Boolean,
        isActiveConversation: Boolean = false,
    ): String? {
        val trimmed = lower.replace(Regex("[.!?:,\\-\\s]+"), " ").trim()
        return when (trimmed) {
            "hi", "hello", "vanakkam", "வணக்கம்", "ஹாய்", "ஹலோ" ->
                if (isActiveConversation) {
                    if (tamil) "சொல்லுங்க, என்ன செய்ய வேண்டும்?" else "Yes, how can I help?"
                } else {
                    if (tamil) "வணக்கம்! நான் Zara. சொல்லுங்க, என்ன help பண்ணட்டும்?" else "Hello! I'm Zara AI. How can I help you?"
                }
            "hey zara", "hi zara", "ok zara", "okay zara", "hey aura", "aura", "hey", "zara", "ஜாரா", "ஹே ஜாரா" ->
                if (tamil) "சொல்லுங்க?" else "Yes?"
            "how are you", "epdi irukka", "eppadi irukka", "epdi irukinga", "eppadi irukkinga", "எப்படி இருக்க", "எப்படி இருக்கீங்க" ->
                if (tamil) "Hey! நான் super-ஆ இருக்கேன்! நீங்க எப்படி இருக்கீங்க? என்ன help வேணும்?" else "Hey! I'm doing great! What can I help you with?"
            "thanks", "thank you", "nandri", "நன்றி", "ரொம்ப நன்றி" ->
                if (tamil) "பரவாயில்லை! எப்ப வேணுமோ கூப்பிடுங்க." else "You're welcome! Let me know whenever you need help."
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

    private fun checkAppSecurityPolicy(
        context: Context,
        pkg: String?,
        label: String,
        tamil: Boolean,
    ): String? {
        val blockedByStaticPolicy = (pkg != null && SensitivePolicy.screenPackage(pkg) is SensitivePolicy.Decision.Block) ||
            SensitivePolicy.screenSpokenRequest("open $label") is SensitivePolicy.Decision.Block
        val blockedByUserList = pkg != null && runCatching { AppRestrictedApps.get(context).contains(pkg) }.getOrDefault(false)
        if (!blockedByStaticPolicy && !blockedByUserList) return null
        return if (tamil) {
            "Security policy காரணமாக '$label' app-ஐ open பண்ண முடியாது."
        } else {
            "I cannot open $label because it is restricted by security policy."
        }
    }

    private fun launchPackageSafely(
        context: Context,
        pkg: String,
        label: String,
        tamil: Boolean,
    ): String? {
        checkAppSecurityPolicy(context, pkg, label, tamil)?.let { return it }
        val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: return null
        val ok = runCatching { context.startActivityAsAura(launch) }.isSuccess
        return if (ok) {
            if (tamil) "$label open பண்ணிட்டேன்." else "Opened $label."
        } else {
            if (tamil) "$label open பண்ண முடியல." else "Could not open $label."
        }
    }

    internal fun launchInstalledAppByName(context: Context, appName: String, tamil: Boolean): String? {
        checkAppSecurityPolicy(context, null, appName, tamil)?.let { return it }
        if (appName.equals("Settings", ignoreCase = true)) {
            val ok = runCatching {
                context.startActivityAsAura(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess
            return if (ok) {
                if (tamil) "Settings open பண்ணிட்டேன்." else "Opened Settings."
            } else {
                if (tamil) "Settings open பண்ண முடியல." else "Could not open Settings."
            }
        }
        if (appName.equals("YouTube", ignoreCase = true)) {
            return launchYouTubeHome(context, tamil)
        }
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, 0)
        val match = apps.firstOrNull {
            it.loadLabel(pm).toString().trim().equals(appName, ignoreCase = true)
        } ?: apps.firstOrNull {
            val label = it.loadLabel(pm).toString().trim()
            val labelWords = label.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{M}\\p{N}]+"))
            labelWords.any { w -> w == appName.lowercase(Locale.ROOT) } ||
                (appName.length >= 4 && label.startsWith(appName, ignoreCase = true))
        } ?: return null
        val pkg = match.activityInfo.packageName
        val label = match.loadLabel(pm).toString()
        return launchPackageSafely(context, pkg, label, tamil)
    }

    internal fun tryOpenAppFromUtterance(context: Context, clean: String, lower: String, tamil: Boolean): String? {
        val isOpen = lower.endsWith("open pannu") || lower.endsWith("open pannunga") ||
            lower.endsWith(" open") || lower.startsWith("open ") ||
            lower.startsWith("launch ") || lower.contains("திற") || lower.contains("ஓபன்")
        if (!isOpen || clean.split(Regex("\\s+")).size > 9) return null

        val targetName = stripLeadingWakePhrase(clean)
            .replace(Regex("(?i)\\b(?:hey\\s+zara|zara|open|launch|start|panni|pannittu|pannu|pannunga|panra|app|intha|indha|antha|andha|ippo|ipo|en|my|please|pls|la|-la)\\b"), " ")
            .replace(Regex("(?:^|\\s)(?:திறந்து|திறக்க|திற|ஓபன்|பண்ணிட்டு|பண்ணி|பண்ணுங்க|பண்ணு|இந்த|அந்த|இப்போ|என்|ஆப்)(?=\\s|$|[,.!?-])"), " ")
            .replace(Regex("-?(?:ஐ|யை)(?=\\s|\$)"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (targetName.length < 3 || targetName.lowercase(Locale.ROOT) in NON_APP_FILLERS) return null

        checkAppSecurityPolicy(context, null, targetName, tamil)?.let { return it }

        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, 0)
        // Prefer exact match, then word/prefix match (>= 4 chars) — NEVER blind middle substring
        // matching (e.g. "or" matching inside "Morphe").
        val match = apps.firstOrNull {
            it.loadLabel(pm).toString().trim().equals(targetName, ignoreCase = true)
        } ?: apps.firstOrNull {
            val label = it.loadLabel(pm).toString().trim()
            val labelWords = label.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{M}\\p{N}]+"))
            labelWords.any { w -> w == targetName.lowercase(Locale.ROOT) } ||
                (targetName.length >= 4 && label.startsWith(targetName, ignoreCase = true))
        } ?: return null

        val pkg = match.activityInfo.packageName
        val label = match.loadLabel(pm).toString()
        return launchPackageSafely(context, pkg, label, tamil)
    }

    private val SPOKEN_DIGIT_WORDS = mapOf(
        "zero" to '0', "oh" to '0', "o" to '0', "பூஜ்ஜியம்" to '0', "சைபர்" to '0',
        "one" to '1', "onnu" to '1', "ஒன்னு" to '1', "ஒன்று" to '1',
        "two" to '2', "rendu" to '2', "ரெண்டு" to '2', "இரண்டு" to '2',
        "three" to '3', "moonu" to '3', "மூணு" to '3', "மூன்று" to '3',
        "four" to '4', "naalu" to '4', "நாலு" to '4', "நான்கு" to '4',
        "five" to '5', "anju" to '5', "அஞ்சு" to '5', "ஐந்து" to '5',
        "six" to '6', "aaru" to '6', "ஆறு" to '6',
        "seven" to '7', "ezhu" to '7', "ஏழு" to '7',
        "eight" to '8', "ettu" to '8', "எட்டு" to '8',
        "nine" to '9', "onbathu" to '9', "ஒன்பது" to '9',
    )

    internal fun extractPhoneNumberFromUtterance(clean: String, minDigits: Int = 7): String? {
        val minBound = minDigits.coerceAtLeast(3)
        val digitMatches = Regex("\\+?\\d[\\d\\s\\-()]{${(minBound - 2).coerceAtLeast(1)},20}\\d").findAll(clean)
            .map { normalizeDialableNumber(it.value) }
            .filter { it.count(Char::isDigit) in minBound..15 }
            .toList()
        if (digitMatches.isNotEmpty()) {
            return digitMatches.maxByOrNull { it.count(Char::isDigit) }
        }
        val compact = clean.filter { it.isDigit() || it == '+' }
        if (compact.count(Char::isDigit) in minBound..15) return compact

        // Spoken digit word parser (e.g., "nine eight seven six double five four three two one")
        val tokens = clean.lowercase(Locale.ROOT)
            .split(Regex("[^\\p{L}\\p{M}\\p{N}]+"))
            .filter { it.isNotBlank() }
        var best = ""
        val curr = StringBuilder()
        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]
            val mult = when (tok) {
                "double", "டபுள்" -> 2
                "triple", "ட்ரிபிள்" -> 3
                else -> 1
            }
            if (mult > 1 && i + 1 < tokens.size) {
                val nextDigit = SPOKEN_DIGIT_WORDS[tokens[i + 1]] ?: tokens[i + 1].singleOrNull()?.takeIf(Char::isDigit)
                if (nextDigit != null) {
                    repeat(mult) { curr.append(nextDigit) }
                    i += 2
                    continue
                }
            }
            val d = SPOKEN_DIGIT_WORDS[tok]
            if (d != null) {
                curr.append(d)
            } else if (tok.all(Char::isDigit) && tok.isNotEmpty()) {
                curr.append(tok)
            } else {
                if (curr.length > best.length) best = curr.toString()
                curr.clear()
            }
            i++
        }
        if (curr.length > best.length) best = curr.toString()
        return best.takeIf { it.length in minBound..15 }
    }

    internal fun contactSearchAliases(query: String): List<String> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList()
        val aliases = linkedSetOf<String>()
        TAMIL_CONTACT_ALIASES[clean.lowercase(Locale.ROOT)]?.let { aliases += it }
        val stripped = clean.replace(RELATION_HONORIFIC_TOKENS, " ").replace(Regex("\\s+"), " ").trim()
        if (stripped.isNotBlank() && !stripped.equals(clean, ignoreCase = true)) {
            aliases += stripped
            TAMIL_CONTACT_ALIASES[stripped.lowercase(Locale.ROOT)]?.let { aliases += it }
        }
        return aliases.toList()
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
        "(?i)\\b(?:hey\\s+zara|okay\\s+zara|ok\\s+zara|hi\\s+zara|hey\\s+aura|zara|aura|hey|hi|ok|okay|" +
            "can|could|would|will|you|make|give|place|up|again|call|cal|kal|kaal|dial|phone|fone|ring|" +
            "number|num|no|nambar|nambarku|particular|perticular|name|saved|contact|contacts|mobile|cell|sim|" +
            "pannu|panna|pannunga|panra|panren|panunga|panu|panni|pannidu|podu|podunga|podra|" +
            "solli|solra|solren|sollu|sollunga|sonna|sonnen|kudu|kudunga|sey|seyyunga|pesu|pesanum|pesa|pesalam|" +
            "please|pls|kindly|intha|indha|antha|andha|ithu|athu|oru|naan|nan|en|ennoda|yennoda|namma|enakku|" +
            "avan|aval|avanga|avar|ivanga|ippo|ipo|udane|udaney|konjam|seekiram|right|now|today|only|just|" +
            "da|di|nu|ne|ya|thaan|than|um|to|a|an|the|my|his|her|their|this|that|for|me|from|with|on|of|" +
            "ku|kku|ukku|vukku|kitta|oda|yoda|kooda|la|laam)\\b",
    )
    private val CALL_FILLER_TOKENS_TA_VERB = Regex(
        "அழைக்கவும்|அழை|கூப்பிடு|கூப்டு|பண்ணுங்க|பண்ணு|பண்ணா|பண்ண|பண்றேன்|பண்ற|பண்ணிடு|பண்ணி|போடுங்க|போடு|செய்யுங்க|செய்|கால்|போன்|பேசணும்|பேசு|பேச|நம்பருக்கு|நம்பர்",
    )
    private val CALL_FILLER_TOKENS_TA_WORD = Regex(
        "(?:^|\\s)(?:இந்த|அந்த|இது|அது|ஒரு|நான்|என்|என்னோட|நம்ம|எனக்கு|அவன்|அவள்|அவங்க|அவர்|சொல்லி|சொல்றேன்|சொல்ற|சொன்னேன்|சொன்ன|இப்போ|உடனே|கொஞ்சம்|பெயர்|பெயரில்|காண்டாக்ட்|மொபைல்|தயவுசெய்து|மட்டும்|வேணும்|வேண்டும்|என்ற|என்று|னு|கூட|தான்|ஓட|யோட|கிட்ட|இருந்து)(?=\\s|$|[,.!?-])",
    )
    private val RELATION_HONORIFIC_TOKENS = Regex(
        "(?i)(?:\\b(?:sister|sis|akka|thangachi|brother|bro|anna|annan|thambi|sir|madam|mam|ji|garu|avargal)\\b|அக்கா|அண்ணா|அண்ணன்|தம்பி|தங்கை|சார்|மேடம்)",
    )

    internal fun extractCallTargetVariants(clean: String): List<String> {
        var candidate = clean
            .replace(Regex("(?i)\\bcall\\s+back\\b"), " ")
            .replace(CALL_FILLER_TOKENS_EN, " ")
            .replace(CALL_FILLER_TOKENS_TA_VERB, " ")
            .replace(CALL_FILLER_TOKENS_TA_WORD, " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val variants = linkedSetOf<String>()
        val dativeU = "\u0BC1\u0B95\u0BCD\u0B95\u0BC1"
        if (candidate.endsWith(dativeU) && candidate.length > dativeU.length + 1 &&
            !candidate.endsWith("வுக்கு")
        ) {
            // Morphology: emit BOTH consonant-final virama form ("மோகன்") AND u-final form ("ராமு"/"பாலு")
            val viramaForm = candidate.dropLast(dativeU.length) + "\u0BCD"
            val uForm = candidate.dropLast(4) // drop "க்கு", retaining vowel sign "ு"
            variants.add(viramaForm)
            variants.add(uForm)
            candidate = viramaForm
        } else {
            val suffixes = listOf(
                "-vukku", "vukku", "-ukku", "ukku", "-kku", "kku", "-ku", "ku",
                "-kitta", "kitta", "-oda", "oda",
                "விற்கு", "வுடன்", "வுக்கு", "யுடன்", "ிற்கு", "உக்கு", "இக்கு", "க்கு", "கு", "கிட்ட", "உடன்",
            )
            for (suffix in suffixes) {
                if (candidate.endsWith(suffix, ignoreCase = true) && candidate.length > suffix.length + 1) {
                    candidate = candidate.substring(0, candidate.length - suffix.length).trim()
                    break
                }
            }
        }
        val cleanedList = (variants + listOf(candidate))
            .map { it.trim('-', '_', ' ', ',', '.', '!', '?') }
            .filter { it.length >= 2 }
            .distinct()
        if (cleanedList.isEmpty()) return emptyList()

        val out = linkedSetOf<String>()
        for (item in cleanedList) {
            out += item
            val strippedHonorific = item
                .replace(RELATION_HONORIFIC_TOKENS, " ")
                .replace(Regex("\\s+"), " ")
                .trim('-', '_', ' ', ',', '.', '!', '?')
                .takeIf { it.length >= 2 && !it.equals(item, ignoreCase = true) }
            if (strippedHonorific != null) out += strippedHonorific
        }
        return out.toList()
    }

    internal fun extractCallTargetCandidate(clean: String): String? {
        val variants = extractCallTargetVariants(clean)
        val first = variants.firstOrNull() ?: return null
        val honorificStripped = first
            .replace(RELATION_HONORIFIC_TOKENS, " ")
            .replace(Regex("\\s+"), " ")
            .trim('-', '_', ' ', ',', '.', '!', '?')
            .takeIf { it.length >= 2 }
        return honorificStripped ?: first
    }

    internal fun transliterateTamilToLatin(text: String): String {
        val normalizedText = text
            .replace("ஸ்ரீ", "sri")
            .replace("ஶ்ரீ", "sri")
            .replace("க்ஷ", "ksh")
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
        while (i < normalizedText.length) {
            val ch = normalizedText[i]
            val cons = consonants[ch]
            if (cons != null) {
                sb.append(cons)
                val next = normalizedText.getOrNull(i + 1)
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

    /**
     * Normalizes English and Tamil-transliterated spellings to common Indian phonetic roots:
     * merges Tamil unvoiced/voiced pairs (`p`↔`b`, `t`↔`d`, `k`↔`g`), collapses doubled letters,
     * and treats aspiration digraphs consistently (`th`/`dh`->`d`, `ph`/`bh`->`b`, `sh`/`ch`->`s`).
     */
    private fun phoneticNorm(s: String): String = s.lowercase(Locale.ROOT)
        .replace("ph", "b")
        .replace("bh", "b")
        .replace("dh", "d")
        .replace("th", "d")
        .replace("kh", "g")
        .replace("gh", "g")
        .replace("ch", "s")
        .replace("sh", "s")
        .replace("zh", "l")
        .replace("aa", "a")
        .replace("ee", "i")
        .replace("oo", "u")
        .replace("ea", "i")
        .replace("ou", "u")
        .replace('p', 'b')
        .replace('t', 'd')
        .replace('c', 'g')
        .replace('k', 'g')
        .replace('q', 'g')
        .replace('w', 'v')
        .replace(Regex("[^a-z0-9]"), "")
        .replace(Regex("(.)\\1+"), "$1")

    /**
     * Secondary Indian consonant-cluster equivalence: collapses Tamil epenthetic vowels inserted
     * before liquids/glides (`"பிரியா"` b-i-riya -> `"briya"` == `"Priya"`, `"பிரவீன்"` -> `"Praveen"`,
     * `"மோகன்"` intervocalic `g` <-> `h` == `"Mohan"`).
     */
    private fun clusterPhoneticNorm(s: String): String = phoneticNorm(s)
        .replace(Regex("([bgdsj])([iu])([rlvy])"), "$1$3")
        .replace(Regex("(?<=[aeiou])h(?=[aeiou])"), "g")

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

    internal fun resolveContactLookup(context: Context, nameQuery: String): ContactLookupResult {
        val contacts = loadContacts(context) ?: return ContactLookupResult.MissingPermission
        return matchContactsFromList(nameQuery, contacts)
    }

    internal fun matchContactsFromVariantsAndSentence(
        fullUtterance: String,
        variants: List<String>,
        rawContacts: List<Pair<String, String>>,
    ): ContactLookupResult {
        val direct = matchContactsFromVariants(variants, rawContacts)
        if (direct is ContactLookupResult.ExactUnique || direct is ContactLookupResult.Ambiguous) {
            return direct
        }
        return findMentionedContactsInUtterance(fullUtterance, rawContacts)
    }

    /**
     * Scans a longer colloquial Tamil/Tanglish/English sentence directly against saved phonebook
     * names so surrounding conversation words never prevent matching a real contact name (prefers
     * the longest contiguous exact/phonetic contact name match, e.g. "Hari Amma" over "Amma").
     */
    internal fun findMentionedContactsInUtterance(
        utterance: String,
        rawContacts: List<Pair<String, String>>,
    ): ContactLookupResult {
        val contacts = dedupeContacts(rawContacts)
        if (contacts.isEmpty()) return ContactLookupResult.NotFound

        val uttWords = utterance.trim()
            .split(Regex("[^\\p{L}\\p{M}\\p{N}]+"))
            .filter { it.isNotBlank() }
        if (uttWords.isEmpty()) return ContactLookupResult.NotFound

        // Build expanded phonetic representations for every utterance word (preserving order).
        val uttTokenSets = uttWords.map { rawWord ->
            val strippedTamil = stripTamilSuffixForToken(rawWord)
            val latin = if (strippedTamil.any { it in '\u0B80'..'\u0BFF' }) {
                transliterateTamilToLatin(strippedTamil)
            } else {
                ""
            }
            val aliases = TAMIL_CONTACT_ALIASES[strippedTamil.lowercase(Locale.ROOT)].orEmpty()
            (listOf(rawWord, strippedTamil, latin) + aliases)
                .map { it.trim() }
                .filter { it.length >= 2 }
                .flatMap { listOf(it.lowercase(Locale.ROOT), phoneticNorm(it), clusterPhoneticNorm(it)) }
                .filter { it.length >= 2 }
                .toSet()
        }

        val scoredHits = mutableListOf<Pair<Int, Pair<String, String>>>()
        for ((dName, num) in contacts) {
            val dTokens = dName.trim().split(Regex("[^\\p{L}\\p{M}\\p{N}]+")).filter { it.isNotBlank() }
            val cleanDLen = dName.filter(Char::isLetterOrDigit).length
            if (dTokens.isEmpty() || cleanDLen < 3) continue
            val dPatterns = dTokens.map { t ->
                setOf(t.lowercase(Locale.ROOT), phoneticNorm(t), clusterPhoneticNorm(t))
                    .filter { it.length >= 2 }
                    .toSet()
            }
            if (dPatterns.any { it.isEmpty() }) continue

            var matched = false
            for (start in 0..(uttTokenSets.size - dPatterns.size)) {
                val allMatch = dPatterns.indices.all { k ->
                    uttTokenSets[start + k].any { it in dPatterns[k] }
                }
                if (allMatch) {
                    matched = true
                    break
                }
            }
            if (matched) {
                val score = dPatterns.size * 100 + cleanDLen
                scoredHits.add(score to (dName to num))
            }
        }
        if (scoredHits.isEmpty()) return ContactLookupResult.NotFound
        val topScore = scoredHits.maxOf { it.first }
        val winners = scoredHits.filter { it.first == topScore }.map { it.second }.distinctBy {
            "${it.first.lowercase(Locale.ROOT)}|${it.second.filter(Char::isDigit).takeLast(10)}"
        }
        return if (winners.size == 1) {
            ContactLookupResult.ExactUnique(winners[0].first, winners[0].second)
        } else {
            ContactLookupResult.Ambiguous(winners.take(5))
        }
    }

    private fun stripTamilSuffixForToken(word: String): String {
        val dativeU = "\u0BC1\u0B95\u0BCD\u0B95\u0BC1"
        if (word.endsWith(dativeU) && word.length > dativeU.length + 1 && !word.endsWith("வுக்கு")) {
            return word.dropLast(dativeU.length) + "\u0BCD"
        }
        for (suffix in listOf("விற்கு", "வுடன்", "வுக்கு", "யுடன்", "ிற்கு", "உக்கு", "இக்கு", "க்கு", "கு", "கிட்ட", "உடன்", "-ku", "-kku", "-ukku")) {
            if (word.endsWith(suffix, ignoreCase = true) && word.length > suffix.length + 1) {
                return word.substring(0, word.length - suffix.length)
            }
        }
        return word
    }

    private fun dedupeContacts(rawContacts: List<Pair<String, String>>): List<Pair<String, String>> {
        val deduped = LinkedHashMap<String, Pair<String, String>>()
        for ((name, num) in rawContacts) {
            val d = name.trim()
            val n = num.trim()
            if (d.isEmpty() || n.isEmpty()) continue
            val digitsKey = n.filter(Char::isDigit).takeLast(10).ifEmpty { n }
            val key = "${d.lowercase(Locale.ROOT)}|$digitsKey"
            deduped.putIfAbsent(key, d to n)
        }
        return deduped.values.toList()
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

    internal fun resolveContactNumber(context: Context, nameQuery: String): Pair<String, String>? =
        when (val res = resolveContactLookup(context, nameQuery)) {
            is ContactLookupResult.ExactUnique -> res.displayName to res.number
            is ContactLookupResult.Ambiguous -> res.candidates.firstOrNull()
            else -> null
        }

    /**
     * Pure JVM contact matcher with strict exact-name-first priority + Indian Tamil/English
     * phonetic equivalence (`"பிரியா"`->`"Priya"`, `"கார்த்திக்"`->`"Karthik"`, `"தினேஷ்"`->`"Dinesh"`):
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

        val contacts = dedupeContacts(rawContacts)
        if (contacts.isEmpty()) return ContactLookupResult.NotFound

        val transliterated = if (cleanQ.any { it in '\u0B80'..'\u0BFF' }) transliterateTamilToLatin(cleanQ) else ""
        val aliasList = TAMIL_CONTACT_ALIASES[cleanQ.lowercase(Locale.ROOT)].orEmpty()
        val searchTerms = (listOf(cleanQ, transliterated) + aliasList)
            .map { it.trim() }
            .filter { it.length >= 2 }
            .distinct()
        val rawLowerTerms = searchTerms.map { it.lowercase(Locale.ROOT) }.toSet()
        val phoneticTerms = searchTerms.map(::phoneticNorm).filter { it.length >= 2 }.distinct()
        val clusterTerms = searchTerms.map(::clusterPhoneticNorm).filter { it.length >= 3 }.distinct()

        // Tier 1A: Exact full-name match ONLY ("Amma" matches ONLY "Amma", never "Hari Amma").
        val exactFullMatches = mutableListOf<Pair<String, String>>()
        for ((dName, num) in contacts) {
            val lowerName = dName.lowercase(Locale.ROOT)
            val normFull = phoneticNorm(dName)
            val clusterFull = clusterPhoneticNorm(dName)
            val isExactFull = lowerName in rawLowerTerms ||
                (normFull.length >= 3 && phoneticTerms.any { it == normFull }) ||
                (clusterFull.length >= 3 && clusterTerms.any { it == clusterFull })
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
            val rawToks = dName.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{M}\\p{N}]+"))
            val tokens = rawToks.map(::phoneticNorm).filter { it.length >= 3 }
            val clusterToks = rawToks.map(::clusterPhoneticNorm).filter { it.length >= 3 }
            val isWholeWord = tokens.any { tok -> phoneticTerms.any { pq -> pq.length >= 3 && tok == pq } } ||
                clusterToks.any { tok -> clusterTerms.any { pq -> pq.length >= 3 && tok == pq } }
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
            val tokens = dName.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{M}\\p{N}]+"))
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
            val tokens = dName.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{M}\\p{N}]+"))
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
        needles.any { n ->
            if (n.any { it in '\u0B80'..'\u0BFF' } || ' ' in n || '-' in n) {
                this.contains(n, ignoreCase = true)
            } else {
                Regex("\\b${Regex.escape(n)}\\b", RegexOption.IGNORE_CASE).containsMatchIn(this)
            }
        }
}
