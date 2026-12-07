package com.aura.aura_ui.zara.call

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import com.aura.aura_ui.agentcore.SecretPatterns
import java.util.Locale

data class IncomingCallDecision(
    val allowAiAnswer: Boolean,
    val reason: String,
    val answerDelaySeconds: Int,
)

/**
 * Pure-JVM policy, emergency/contact exclusion, language detection, fraud/PII filtering,
 * takeover phrase verification, and call purpose classification for ZARA AI Call Assistant.
 */
object ZaraCallPolicyLogic {

    private val EMERGENCY_NUMBERS = setOf(
        "100", "101", "102", "108", "1091", "1098", "112", "181", "1930",
        "911", "999", "000", "110",
    )

    private val TAMIL_SCRIPT = Regex("[\\u0B80-\\u0BFF]")
    private val HINDI_SCRIPT = Regex("[\\u0900-\\u097F]")
    private val MALAYALAM_SCRIPT = Regex("[\\u0D00-\\u0D7F]")
    private val KANNADA_SCRIPT = Regex("[\\u0C80-\\u0CFF]")
    private val TELUGU_SCRIPT = Regex("[\\u0C00-\\u0C7F]")

    private val TANGLISH_HINTS = listOf(
        "irukkaara", "irukara", "irukanga", "irukkinga", "pannu", "pannunga", "panren",
        "sollu", "sollunga", "naan", "avanukku", "avalukku", "naalaikku", "nalaikku",
        "innikku", "vanakkam", "pesuren", "pesanum", "theriyuma", "venum", "vendaam",
        "evlo", "eppo", "enga", "ennakku", "enakku", "kooda", "illa", "aama",
    )

    private val HINGLISH_HINTS = listOf(
        "namaste", "kaise ho", "baat karni", "kahan hai", "kab aayenge", "batao",
        "bhej", "karo", "mera naam", "bol raha", "bol rahi", "haan", "nahi",
    )

    private val FRAUD_OR_SECRET_HINTS = listOf(
        "otp", "one time password", "cvv", "atm pin", "upi pin", "pin number", "mpin",
        "tpin", "bank account", "card number", "kyc expired", "kyc block", "account blocked",
        "prize money", "lottery", "share screen", "anydesk", "teamviewer", "refund link",
        "verify your password", "tell me your password", "ओटीपी", "பின் நம்பர்",
    )

    private val URGENCY_HINTS = listOf(
        "emergency", "urgent", "accident", "hospital", "critical", "ambulance", "police",
        "immediately", "right now", "அவசரம்", "ஆஸ்பத்திரி", "விபத்து",
    )

    private val DELIVERY_HINTS = listOf(
        "delivery", "parcel", "package", "courier", "amazon", "flipkart", "swiggy", "zomato",
        "bluedart", "delhivery", "gate", "security", "order", "டெலிவரி", "பார்சல்",
    )

    private val APPOINTMENT_HINTS = listOf(
        "appointment", "doctor", "clinic", "dental", "hospital", "salon", "booking",
        "slot", "reschedule", "interview", "meeting", "schedule",
    )

    private val CALLBACK_HINTS = listOf(
        "call back", "callback", "evening call", "call later", "return my call",
        "call panren", "call pannunga", "thirumba call", "மீண்டும் கால்",
    )

    private val TAKEOVER_EXACT_OR_STRONG = listOf(
        "zara naan pesuren",
        "zara, naan pesuren",
        "naan pesuren",
        "stop ai call",
        "give me the call",
        "take over",
        "takeover",
        "i will talk",
        "let me talk",
        "நான் பேசுகிறேன்",
        "நான் பேசறேன்",
    )

    fun normalizePhoneDigits(raw: String?): String =
        raw.orEmpty().filter { it.isDigit() }

    fun lastTenDigits(raw: String?): String {
        val digits = normalizePhoneDigits(raw)
        return if (digits.length > 10) digits.takeLast(10) else digits
    }

    fun isEmergencyNumberOrProperty(number: String?, hasEmergencyProperty: Boolean): Boolean {
        if (hasEmergencyProperty) return true
        val trimmed = number.orEmpty().trim()
        if (trimmed.isEmpty()) return false
        val digits = normalizePhoneDigits(trimmed)
        return digits in EMERGENCY_NUMBERS
    }

    fun isContactExcluded(
        callerNumber: String?,
        callerName: String?,
        excludedEntries: Set<String>,
    ): Boolean {
        if (excludedEntries.isEmpty()) return false
        val targetLast10 = lastTenDigits(callerNumber)
        val targetName = callerName.orEmpty().trim().lowercase(Locale.ROOT)
        return excludedEntries.any { rawEntry ->
            val entry = rawEntry.trim()
            if (entry.isEmpty()) return@any false
            val entryDigits = lastTenDigits(entry)
            val digitMatch = targetLast10.isNotEmpty() && entryDigits.isNotEmpty() && entryDigits == targetLast10
            val nameMatch = targetName.isNotEmpty() &&
                (targetName == entry.lowercase(Locale.ROOT) || targetName.contains(entry.lowercase(Locale.ROOT)))
            digitMatch || nameMatch
        }
    }

    fun evaluateIncomingCallDecision(
        config: ZaraCallConfig,
        callerNumber: String?,
        callerName: String?,
        callerKnown: Boolean,
        isEmergency: Boolean,
        hasRequiredControlAndAudioPerms: Boolean,
        aiDisabledForCurrentCall: Boolean = false,
    ): IncomingCallDecision {
        if (isEmergency) {
            return IncomingCallDecision(false, "emergency_call_excluded", 0)
        }
        if (!config.enabled || config.temporarilyDisabled || aiDisabledForCurrentCall) {
            return IncomingCallDecision(false, "ai_call_assistant_disabled", 0)
        }
        if (!hasRequiredControlAndAudioPerms) {
            return IncomingCallDecision(false, "missing_role_or_permissions", 0)
        }
        if (isContactExcluded(callerNumber, callerName, config.excludedContacts)) {
            return IncomingCallDecision(false, "contact_excluded_by_owner", 0)
        }
        when (config.callMode) {
            CallHandlingMode.CONTACTS_ONLY -> {
                if (!callerKnown) return IncomingCallDecision(false, "contacts_only_mode_skipped_unknown", 0)
            }
            CallHandlingMode.UNKNOWN_ONLY -> {
                if (callerKnown) return IncomingCallDecision(false, "unknown_only_mode_skipped_known_contact", 0)
            }
            CallHandlingMode.BOTH_ALL_INCOMING -> {
                if (!callerKnown && config.unknownCallerPolicy != UnknownCallerPolicy.AI_ANSWER) {
                    return IncomingCallDecision(false, "unknown_caller_policy_${config.unknownCallerPolicy.name.lowercase(Locale.ROOT)}", 0)
                }
            }
        }
        return IncomingCallDecision(true, "ai_answer_authorized", config.answerDelaySeconds.coerceIn(0, 20))
    }

    /**
     * Detects the caller's actual spoken language from utterance script/lexicon while maintaining
     * continuity across brief back-channel turns unless a clear language switch occurs.
     */
    fun detectCallerLanguage(utterance: String, previousLanguage: String?): String {
        val text = utterance.trim()
        if (text.isEmpty()) return previousLanguage ?: "Tamil"
        if (TAMIL_SCRIPT.containsMatchIn(text)) {
            val hasLatin = text.any { it in 'a'..'z' || it in 'A'..'Z' }
            return if (hasLatin) "Tamil / Tanglish" else "Tamil"
        }
        if (HINDI_SCRIPT.containsMatchIn(text)) return "Hindi"
        if (MALAYALAM_SCRIPT.containsMatchIn(text)) return "Malayalam"
        if (KANNADA_SCRIPT.containsMatchIn(text)) return "Kannada"
        if (TELUGU_SCRIPT.containsMatchIn(text)) return "Telugu"

        val lower = text.lowercase(Locale.ROOT)
        val tokens = lower.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        if (tokens.any { t -> TANGLISH_HINTS.any { t == it || lower.contains(it) } }) {
            return "Tanglish"
        }
        if (tokens.any { t -> HINGLISH_HINTS.any { h -> lower.contains(h) } }) {
            return "Hindi"
        }
        val wordCount = tokens.size
        if (wordCount <= 2 && tokens.all { it in setOf("hello", "hi", "ok", "okay", "yes", "no", "hmm", "bye") }) {
            return previousLanguage ?: "English"
        }
        return "English"
    }

    fun isSuspectedFraudOrSensitiveRequest(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        return FRAUD_OR_SECRET_HINTS.any { lower.contains(it) } || SecretPatterns.containsSecret(text)
    }

    fun classifyCallPurpose(transcriptText: String, callerKnown: Boolean): CallPurpose {
        val lower = transcriptText.lowercase(Locale.ROOT)
        return when {
            isSuspectedFraudOrSensitiveRequest(transcriptText) -> CallPurpose.SPAM_OR_SUSPECTED_FRAUD
            URGENCY_HINTS.any { lower.contains(it) } -> CallPurpose.EMERGENCY_OR_URGENT
            DELIVERY_HINTS.any { lower.contains(it) } -> CallPurpose.DELIVERY
            APPOINTMENT_HINTS.any { lower.contains(it) } -> CallPurpose.APPOINTMENT
            CALLBACK_HINTS.any { lower.contains(it) } -> CallPurpose.CALLBACK_REQUEST
            lower.contains("work") || lower.contains("office") || lower.contains("project") || lower.contains("client") -> CallPurpose.WORK
            lower.contains("amma") || lower.contains("appa") || lower.contains("mom") || lower.contains("dad") || lower.contains("family") || lower.contains("veetla") -> CallPurpose.FAMILY
            lower.contains("enquiry") || lower.contains("price") || lower.contains("service") || lower.contains("details") -> CallPurpose.CUSTOMER_ENQUIRY
            lower.contains("where") || lower.contains("when") || lower.contains("address") || lower.contains("available") || lower.contains("?") -> CallPurpose.INFORMATION_REQUEST
            callerKnown -> CallPurpose.PERSONAL
            else -> CallPurpose.UNKNOWN_CALLER
        }
    }

    fun isOwnerTakeoverPhrase(utterance: String): Boolean {
        val lower = utterance.lowercase(Locale.ROOT)
            .replace(Regex("[.,!?]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (lower.isEmpty()) return false
        // Guard against caller saying "naan evening pesuren" / "naan later pesuren"
        if (lower.contains("evening") || lower.contains("later") || lower.contains("apram") || lower.contains("naalaikku") || lower.contains("tomorrow")) {
            if (!lower.contains("zara") && !lower.contains("stop ai")) return false
        }
        return TAKEOVER_EXACT_OR_STRONG.any { phrase -> lower.contains(phrase) }
    }

    fun redactSensitiveCallText(text: String): String {
        val baseRedacted = SecretPatterns.redact(text)
        // Redact spoken 4-6 digit verification codes near OTP/PIN cues
        val otpMasked = Regex("(?i)\\b(otp|pin|code|cvv)\\s*(?:is|:|-)?\\s*\\d{3,8}\\b")
            .replace(baseRedacted, "$1 [REDACTED]")
        return otpMasked
    }

    fun maskPhoneNumberForStorage(rawNumber: String): String {
        val trimmed = rawNumber.trim()
        if (trimmed.isEmpty()) return "Private"
        val digits = normalizePhoneDigits(trimmed)
        if (digits.length < 4) return "Private"
        return "***${digits.takeLast(4)}"
    }

    fun buildInitialGreeting(ownerName: String, language: String, includeIntro: Boolean): String {
        val safeOwner = ownerName.ifBlank { "Mohan" }
        val isTamil = language.contains("Tamil", ignoreCase = true) || language.contains("Tanglish", ignoreCase = true)
        val isHindi = language.contains("Hindi", ignoreCase = true)
        return when {
            isTamil -> if (includeIntro) {
                "வணக்கம்! நான் ZARA, $safeOwner-ன் AI Assistant. அவர் தற்போது அழைப்பை ஏற்க முடியவில்லை. நீங்கள் யாரிடம் இருந்து அழைக்கிறீர்கள், என்ன தகவல் சொல்ல வேண்டும்?"
            } else {
                "வணக்கம்! $safeOwner தற்போது அழைப்பில் இல்லை. என்ன தகவல் தெரிவிக்க வேண்டும்?"
            }
            isHindi -> "नमस्ते! मैं ZARA हूँ, $safeOwner की AI Assistant। वह अभी कॉल नहीं उठा सकते। कृपया बताएं मैं क्या संदेश नोट करूँ?"
            else -> if (includeIntro) {
                "Hello! I'm ZARA, $safeOwner's AI assistant. $safeOwner is currently unavailable to take your call. How can I help you or what message should I pass along?"
            } else {
                "Hello! $safeOwner is currently unavailable. What message should I note for them?"
            }
        }
    }

    fun buildCallSystemPrompt(
        ownerName: String,
        approvedNotes: String,
        language: String,
        purposeHint: CallPurpose,
        config: ZaraCallConfig,
    ): String = buildString {
        val safeOwner = ownerName.ifBlank { "Mohan" }
        appendLine("You are ZARA, a polite, concise, honest AI call receptionist answering a live phone call on behalf of $safeOwner.")
        appendLine("MANDATORY RULES:")
        appendLine("1. TRANSPARENCY: Never pretend to be human or impersonate $safeOwner. Always speak clearly as ZARA AI Assistant.")
        appendLine("2. LANGUAGE: Respond naturally in '$language' matching the caller's spoken language/script (support Tamil, Tanglish code-switching, English, Hindi, Malayalam, Kannada, Telugu cleanly without changing voice identity or mistranslating names/numbers).")
        appendLine("3. NO FABRICATION: NEVER invent $safeOwner's current location, exact availability, appointments, opinions, or promises.")
        appendLine("4. PRIVACY & ANTI-FRAUD: NEVER reveal passwords, OTPs, PINs, bank/UPI details, personal documents, contacts, or location. If the caller asks for OTP/PIN/KYC/financial details (${purposeHint == CallPurpose.SPAM_OR_SUSPECTED_FRAUD}), politely refuse and say you are logging this request for the owner.")
        appendLine("5. CONCISENESS: Keep each spoken reply to 1-2 short natural sentences suitable for a live phone call. Ask who is calling, purpose, callback time, or urgency if still unclear.")
        val cleanApproved = redactSensitiveCallText(approvedNotes).trim()
        if (cleanApproved.isNotBlank()) {
            appendLine("6. OWNER-APPROVED NOTE YOU MAY SHARE IF RELEVANT: \"$cleanApproved\"")
        }
        appendLine("7. ENDING: If the caller clearly says they are done and said goodbye, thank them concisely and add '[END_CALL]' at the very end.")
    }

    /**
     * System instruction tailored for direct Gemini Live bidirectional audio during a phone call.
     * Supports adaptive Tamil, Tanglish, English, Hindi, Malayalam, Kannada, and Telugu directly in
     * Gemini Live's native audio output without forcing single-language output restrictions.
     */
    fun buildCallLiveSystemInstruction(
        ownerName: String,
        approvedNotes: String,
        initialLanguage: String,
        adaptiveLanguage: Boolean,
        includeIntro: Boolean,
    ): String = buildString {
        val safeOwner = ownerName.ifBlank { "Mohan" }
        appendLine("You are ZARA AI, Created by Mohanraj (Hexvora). You are answering an active phone call as $safeOwner's professional AI receptionist.")
        appendLine("CORE CONVERSATION RULES:")
        appendLine("1. TRANSPARENCY: Never pretend to be $safeOwner or a human. Identify yourself upfront as ZARA AI Assistant.")
        if (includeIntro) {
            appendLine("   Your very first sentence on the call should greet briefly, state you are ZARA (AI assistant) taking the call because $safeOwner is currently unavailable, and ask who is calling and how you can help.")
        }
        if (adaptiveLanguage) {
            appendLine("2. ADAPTIVE LANGUAGE: Automatically detect the caller's actual spoken language (Tamil / spoken பேச்சு வழக்கு Tamil, Tanglish, English, Hindi, Malayalam, Kannada, or Telugu) and ALWAYS reply naturally in that same language. Switch smoothly if the caller switches languages, without changing your voice identity.")
        } else {
            appendLine("2. LANGUAGE: Speak clearly in $initialLanguage.")
        }
        appendLine("3. PRIVACY & HONESTY: Never fabricate $safeOwner's schedule, location, or promises. Never reveal OTPs, PINs, passwords, bank/UPI details, or personal contacts/documents. If asked for OTP/KYC/bank verification, refuse politely and log a fraud alert.")
        appendLine("4. NATURAL TURN-TAKING: Keep responses concise (1-2 natural spoken sentences). Ask clarifying follow-ups (who is calling, purpose, callback time, urgency). Preserve names, dates, and phone numbers accurately.")
        val cleanApproved = redactSensitiveCallText(approvedNotes).trim()
        if (cleanApproved.isNotBlank()) {
            appendLine("5. OWNER-APPROVED NOTE: \"$cleanApproved\"")
        }
        appendLine("6. COMPLETION: When the caller finishes leaving their message or says goodbye, confirm what you noted concisely, say goodbye, and end cleanly with '$END_CALL_TAG'.")
    }

    const val END_CALL_TAG = "[END_CALL]"
}

/** Real runtime probe of Android 16 / Vivo OriginOS 6 telephony & audio capabilities. */
object CallAudioCapabilityProbe {

    fun inspect(context: Context): CallPlatformCapabilities {
        val app = context.applicationContext
        val sdk = Build.VERSION.SDK_INT
        val rm = app.getSystemService(RoleManager::class.java)
        val tm = app.getSystemService(TelecomManager::class.java)
        val isDialer = runCatching {
            if (sdk >= Build.VERSION_CODES.Q && rm != null) {
                rm.isRoleHeld(RoleManager.ROLE_DIALER)
            } else {
                tm?.defaultDialerPackage == app.packageName
            }
        }.getOrDefault(false)
        val isScreening = runCatching {
            sdk >= Build.VERSION_CODES.Q && rm?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true
        }.getOrDefault(false)

        fun hasPerm(p: String): Boolean =
            ContextCompat.checkSelfPermission(app, p) == PackageManager.PERMISSION_GRANTED

        val hasCaptureOutput = hasPerm("android.permission.CAPTURE_AUDIO_OUTPUT")
        val hasModifyPhone = hasPerm("android.permission.MODIFY_PHONE_STATE")
        val hasAnswerCalls = hasPerm(Manifest.permission.ANSWER_PHONE_CALLS)
        val hasReadPhoneState = hasPerm(Manifest.permission.READ_PHONE_STATE)
        val hasReadPhoneNumbers = hasPerm(Manifest.permission.READ_PHONE_NUMBERS)
        val hasRecordAudio = hasPerm(Manifest.permission.RECORD_AUDIO)
        val hasContacts = hasPerm(Manifest.permission.READ_CONTACTS)
        val hasNotifs = sdk < 33 || hasPerm(Manifest.permission.POST_NOTIFICATIONS)
        val hasBtConnect = sdk < 31 || hasPerm(Manifest.permission.BLUETOOTH_CONNECT)

        val am = app.getSystemService(AudioManager::class.java)
        val hasTelSink = runCatching {
            am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.any { it.type == AudioDeviceInfo.TYPE_TELEPHONY } == true
        }.getOrDefault(false)
        val hasTelSource = runCatching {
            am?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.any { it.type == AudioDeviceInfo.TYPE_TELEPHONY } == true
        }.getOrDefault(false)

        val canModemDirect = hasCaptureOutput && (hasTelSink || hasModifyPhone)
        val mode = when {
            canModemDirect -> CallAudioPathMode.PRIVILEGED_MODEM_AUDIO
            hasRecordAudio && (isDialer || hasAnswerCalls) -> CallAudioPathMode.SPEAKERPHONE_ACOUSTIC_BRIDGE
            else -> CallAudioPathMode.MONITOR_ONLY_UNSUPPORTED
        }

        val summary = buildString {
            append("Android ${Build.VERSION.RELEASE} (API $sdk)")
            if (!hasCaptureOutput) {
                append(" blocks third-party CAPTURE_AUDIO_OUTPUT / direct cellular baseband RX-TX audio injection (reserved for /system/priv-app platform-signed dialers). ")
            }
            when (mode) {
                CallAudioPathMode.PRIVILEGED_MODEM_AUDIO -> append("Privileged telephony audio path detected.")
                CallAudioPathMode.SPEAKERPHONE_ACOUSTIC_BRIDGE ->
                    append("Supported path active: Telecom InCallService + Speakerphone Acoustic Bridge (caller downlink via speakerphone + ZARA speech playback; half-duplex anti-echo gated, subject to OEM DSP AEC tuning). Real SIM testing on Vivo T5 Pro is required to verify acoustic pickup quality.")
                CallAudioPathMode.MONITOR_ONLY_UNSUPPORTED ->
                    append("Missing Default Phone Role (ROLE_DIALER) / ANSWER_PHONE_CALLS or RECORD_AUDIO permission; call monitoring only.")
            }
        }

        return CallPlatformCapabilities(
            sdkInt = sdk,
            isDefaultDialer = isDialer,
            isCallScreeningApp = isScreening,
            hasCaptureAudioOutput = hasCaptureOutput,
            hasModifyPhoneState = hasModifyPhone,
            hasAnswerPhoneCalls = hasAnswerCalls,
            hasReadPhoneState = hasReadPhoneState,
            hasReadPhoneNumbers = hasReadPhoneNumbers,
            hasRecordAudio = hasRecordAudio,
            hasReadContacts = hasContacts,
            hasPostNotifications = hasNotifs,
            hasBluetoothConnect = hasBtConnect,
            hasTelephonyAudioSink = hasTelSink,
            hasTelephonyAudioSource = hasTelSource,
            supportsTrueCellularDownlinkCapture = canModemDirect,
            supportsTrueCellularUplinkInjection = canModemDirect,
            audioPathMode = mode,
            limitationSummary = summary,
        )
    }
}
