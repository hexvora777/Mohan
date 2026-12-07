package com.aura.aura_ui.zara.call

import kotlinx.serialization.Serializable

/** All 20 persistent call assistant session lifecycle states. */
enum class CallSessionState {
    IDLE,
    INCOMING,
    IDENTIFYING,
    WAITING_TO_ANSWER,
    ANSWERING,
    CONNECTED,
    AI_INTRODUCTION,
    LISTENING,
    TRANSCRIBING,
    LANGUAGE_DETECTION,
    GEMINI_PROCESSING,
    GENERATING_SPEECH,
    SPEAKING,
    CALLER_INTERRUPTION,
    HUMAN_TAKEOVER,
    AI_PAUSED,
    RECONNECTING,
    ENDING,
    COMPLETED,
    FAILED,
}

/** Caller intent classifications guiding ZARA receptionist responses and post-call summaries. */
enum class CallPurpose(val label: String) {
    PERSONAL("Personal call"),
    WORK("Work-related call"),
    FAMILY("Family call"),
    DELIVERY("Delivery call"),
    APPOINTMENT("Appointment"),
    CUSTOMER_ENQUIRY("Customer enquiry"),
    UNKNOWN_CALLER("Unknown caller"),
    SPAM_OR_SUSPECTED_FRAUD("Spam or suspected fraud"),
    EMERGENCY_OR_URGENT("Emergency or urgent request"),
    CALLBACK_REQUEST("Callback request"),
    INFORMATION_REQUEST("Information request"),
}

enum class CallHandlingMode(val label: String) {
    /** AI handles all supported incoming cellular calls (subject to exclusions & emergency bypass). */
    BOTH_ALL_INCOMING("All Incoming Calls (Default)"),
    CONTACTS_ONLY("Saved Contacts Only"),
    UNKNOWN_ONLY("Unknown Callers Only"),
}

enum class UnknownCallerPolicy(val label: String) {
    AI_ANSWER("Answer with AI Assistant"),
    SCREEN_AND_LOG("Screen & Log Only"),
    RING_NORMALLY("Ring Normally"),
}

enum class CallAudioRoutePreference(val label: String) {
    SPEAKERPHONE_ASSISTED("Speakerphone Assisted (AI Mode)"),
    OWNER_EARPIECE_ON_TAKEOVER("Earpiece on Owner Takeover"),
    BLUETOOTH_PREFERRED("Bluetooth Headset Preferred"),
}

enum class CallAudioPathMode(val title: String) {
    PRIVILEGED_MODEM_AUDIO("System Modem Audio Path (Privileged)"),
    SPEAKERPHONE_ACOUSTIC_BRIDGE("Speakerphone Acoustic Bridge"),
    MONITOR_ONLY_UNSUPPORTED("Monitor & Call UI Only (OS Blocked Call Audio)"),
}

enum class CallDirection {
    INCOMING,
    OUTGOING,
}

enum class CallerIdentityConfidence(val label: String) {
    EXACT_CONTACT("Exact Contact Match"),
    PARTIAL_MATCH("Partial Contact Match"),
    SCREENING_NAME("Caller ID / Network Name"),
    UNKNOWN_NUMBER("Unknown Number"),
    WITHHELD_PRIVATE("Private / Withheld Number"),
}

enum class CallUrgency(val label: String) {
    NORMAL("Normal"),
    HIGH("High / Urgent"),
    FRAUD_ALERT("Fraud / Phishing Alert"),
}

@Serializable
data class TranscriptTurn(
    val speaker: String, // "caller" | "zara" | "system"
    val text: String,
    val language: String,
    val timestampMs: Long,
)

data class CallPlatformCapabilities(
    val sdkInt: Int,
    val isDefaultDialer: Boolean,
    val isCallScreeningApp: Boolean,
    val hasCaptureAudioOutput: Boolean,
    val hasModifyPhoneState: Boolean,
    val hasAnswerPhoneCalls: Boolean,
    val hasReadPhoneState: Boolean,
    val hasReadPhoneNumbers: Boolean,
    val hasRecordAudio: Boolean,
    val hasReadContacts: Boolean,
    val hasPostNotifications: Boolean,
    val hasBluetoothConnect: Boolean,
    val hasTelephonyAudioSink: Boolean,
    val hasTelephonyAudioSource: Boolean,
    val supportsTrueCellularDownlinkCapture: Boolean,
    val supportsTrueCellularUplinkInjection: Boolean,
    val audioPathMode: CallAudioPathMode,
    val limitationSummary: String,
)

@Serializable
data class CallSummaryRecord(
    val callId: String,
    val callerName: String,
    val callerNumberMasked: String,
    val callerIdentityConfidence: String,
    val direction: String,
    val detectedLanguage: String,
    val purpose: String,
    val urgency: String,
    val summary: String,
    val messageCaptured: String?,
    val callbackRequested: String?,
    val aiHandlingStatus: String,
    val audioPathMode: String,
    val durationSeconds: Long,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val transcriptLines: List<TranscriptTurn> = emptyList(),
)

data class CallSessionSnapshot(
    val callSessionId: String = "",
    val state: CallSessionState = CallSessionState.IDLE,
    val direction: CallDirection = CallDirection.INCOMING,
    val callerName: String = "",
    val callerNumber: String = "",
    val simLabel: String? = null,
    val identityConfidence: CallerIdentityConfidence = CallerIdentityConfidence.UNKNOWN_NUMBER,
    val isEmergencyCall: Boolean = false,
    val aiActiveForCall: Boolean = false,
    val aiDisabledReason: String? = null,
    val humanTakeover: Boolean = false,
    val detectedLanguage: String = "Tamil",
    val purpose: CallPurpose = CallPurpose.UNKNOWN_CALLER,
    val urgency: CallUrgency = CallUrgency.NORMAL,
    val audioRouteLabel: String = "Earpiece",
    val audioPathMode: CallAudioPathMode = CallAudioPathMode.MONITOR_ONLY_UNSUPPORTED,
    val isMuted: Boolean = false,
    val isSpeakerOn: Boolean = false,
    val isBluetoothAvailable: Boolean = false,
    val isBluetoothOn: Boolean = false,
    val currentCallerTranscript: String = "",
    val currentZaraResponse: String = "",
    val transcriptTurns: List<TranscriptTurn> = emptyList(),
    val statusNote: String = "",
    val errorDetails: String? = null,
    val roleGranted: Boolean = false,
    val permissionsGranted: Boolean = false,
    val geminiConnected: Boolean = false,
    val ttsSpeaking: Boolean = false,
    val answerCountdownSeconds: Int = 0,
    val startedAtMs: Long = 0L,
    val connectedAtMs: Long = 0L,
    val durationSeconds: Long = 0L,
    val messageDraftDeliveredNote: String? = null,
)

data class ZaraCallConfig(
    val enabled: Boolean = true,
    val temporarilyDisabled: Boolean = false,
    val callMode: CallHandlingMode = CallHandlingMode.BOTH_ALL_INCOMING,
    val adaptiveLanguage: Boolean = true,
    val selectedVoiceId: String = "Achird",
    val answerDelaySeconds: Int = 5,
    val callerIntroductionEnabled: Boolean = true,
    val liveTranscriptEnabled: Boolean = true,
    val saveCallSummary: Boolean = true,
    val saveFullTranscript: Boolean = false,
    val audioRoutePreference: CallAudioRoutePreference = CallAudioRoutePreference.SPEAKERPHONE_ASSISTED,
    val humanTakeoverShortcutEnabled: Boolean = true,
    val excludedContacts: Set<String> = emptySet(),
    val emergencyAlwaysExcluded: Boolean = true,
    val unknownCallerPolicy: UnknownCallerPolicy = UnknownCallerPolicy.AI_ANSWER,
    val ownerPreferredName: String = "Mohan",
    val approvedOwnerNotes: String = "",
)
