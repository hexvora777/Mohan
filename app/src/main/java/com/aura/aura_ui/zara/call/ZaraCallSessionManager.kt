package com.aura.aura_ui.zara.call

import android.content.Context
import android.os.Build
import android.os.OutcomeReceiver
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.CallEndpointException
import android.telecom.DisconnectCause
import android.telecom.InCallService
import android.telecom.VideoProfile
import android.telephony.PhoneNumberUtils
import android.util.Log
import com.aura.aura_ui.agent.conversation.BrainChat
import com.aura.aura_ui.zara.AudioTranscriber
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

/**
 * Single source of truth for active cellular call lifecycle, Telecom control,
 * pre-answer AI countdown, Human Takeover, and live Call UI state.
 */
object ZaraCallSessionManager {

    private const val TAG = "ZaraCallSessionMgr"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _session = MutableStateFlow(CallSessionSnapshot())
    val session: StateFlow<CallSessionSnapshot> = _session.asStateFlow()

    @Volatile private var inCallService: InCallService? = null
    @Volatile private var activeCall: Call? = null
    @Volatile private var activeCallTag: String? = null
    @Volatile private var activeCallCallback: Call.Callback? = null
    @Volatile private var answerTimerJob: Job? = null
    @Volatile private var durationTickerJob: Job? = null
    @Volatile private var previousPreferredAudioRoute: Int = CallAudioState.ROUTE_EARPIECE
    @Volatile private var availableCallEndpoints: List<CallEndpoint> = emptyList()
    @Volatile private var currentEndpointType: Int = -1

    fun attachInCallService(service: InCallService) {
        inCallService = service
    }

    fun detachInCallService(service: InCallService) {
        if (inCallService === service) {
            inCallService = null
        }
    }

    fun onCallAdded(context: Context, call: Call) {
        val details = call.details
        val rawNumber = details?.handle?.schemeSpecificPart?.trim().orEmpty()
        val creationTs = details?.creationTimeMillis ?: 0L
        val telecomCallId = "${creationTs}_${rawNumber}_${System.identityHashCode(call)}"

        // Strict duplicate-session protection for the same Telecom Call instance
        if (activeCall === call || (activeCallTag != null && activeCallTag == telecomCallId && _session.value.state !in setOf(CallSessionState.IDLE, CallSessionState.COMPLETED, CallSessionState.FAILED))) {
            Log.d(TAG, "Ignoring duplicate onCallAdded for $telecomCallId")
            return
        }

        cleanupCallBindings(stopEngine = true)

        val app = context.applicationContext
        val direction = if (details?.callDirection == Call.Details.DIRECTION_OUTGOING) {
            CallDirection.OUTGOING
        } else {
            CallDirection.INCOMING
        }
        val hasEmergencyProp = details?.hasProperty(Call.Details.PROPERTY_EMERGENCY_CALLBACK_MODE) == true ||
            (rawNumber.isNotBlank() && runCatching { PhoneNumberUtils.isEmergencyNumber(rawNumber) }.getOrDefault(false))
        val isEmergency = ZaraCallPolicyLogic.isEmergencyNumberOrProperty(rawNumber, hasEmergencyProp)

        val sessionId = "call_${UUID.randomUUID().toString().take(8)}"
        val config = ZaraCallConfigStore.get(app)
        val caps = CallAudioCapabilityProbe.inspect(app)
        val simLabel = details?.accountHandle?.id?.takeIf { it.isNotBlank() }?.let { "SIM" }

        activeCall = call
        activeCallTag = telecomCallId
        previousPreferredAudioRoute = if (config.audioRoutePreference == CallAudioRoutePreference.BLUETOOTH_PREFERRED) {
            CallAudioState.ROUTE_BLUETOOTH
        } else {
            CallAudioState.ROUTE_WIRED_OR_EARPIECE
        }

        val initialState = when {
            call.state == Call.STATE_ACTIVE -> CallSessionState.CONNECTED
            direction == CallDirection.INCOMING -> CallSessionState.INCOMING
            else -> CallSessionState.ANSWERING
        }

        _session.value = CallSessionSnapshot(
            callSessionId = sessionId,
            state = initialState,
            direction = direction,
            callerName = rawNumber.ifBlank { "Incoming Call" },
            callerNumber = rawNumber,
            simLabel = simLabel,
            identityConfidence = if (rawNumber.isBlank()) CallerIdentityConfidence.WITHHELD_PRIVATE else CallerIdentityConfidence.UNKNOWN_NUMBER,
            isEmergencyCall = isEmergency,
            aiActiveForCall = false,
            humanTakeover = false,
            detectedLanguage = if (config.adaptiveLanguage) "Tamil" else "Tamil",
            audioPathMode = caps.audioPathMode,
            roleGranted = caps.isDefaultDialer,
            permissionsGranted = caps.hasRecordAudio && (caps.isDefaultDialer || caps.hasAnswerPhoneCalls),
            geminiConnected = BrainChat.isConfigured(app),
            statusNote = if (isEmergency) {
                "Emergency call — AI Call Assistant disabled"
            } else if (direction == CallDirection.INCOMING) {
                "Identifying caller..."
            } else {
                "Outgoing call"
            },
            startedAtMs = System.currentTimeMillis(),
            connectedAtMs = if (call.state == Call.STATE_ACTIVE) System.currentTimeMillis() else 0L,
        )

        val cb = object : Call.Callback() {
            override fun onStateChanged(call: Call, state: Int) {
                handleTelecomStateChanged(app, call, state)
            }

            override fun onDetailsChanged(call: Call, details: Call.Details) {
                val updatedHandle = details.handle?.schemeSpecificPart?.trim().orEmpty()
                if (updatedHandle.isNotBlank() && _session.value.callerNumber.isBlank()) {
                    _session.update { it.copy(callerNumber = updatedHandle) }
                }
            }

            override fun onCallDestroyed(targetCall: Call) {
                if (activeCall === targetCall) {
                    finalizeEndedCall(app, targetCall.details?.disconnectCause)
                }
            }
        }
        activeCallCallback = cb
        call.registerCallback(cb)

        // Start duration ticker cleanly once connected or active
        startDurationTicker()

        // Launch foreground service + live In-Call UI
        ZaraCallService.startForCall(app)
        ZaraInCallActivity.launch(app)

        // Resolve caller identity asynchronously from authorized on-device Contacts
        scope.launch {
            resolveCallerAndPlanAi(app, call, sessionId, rawNumber, direction, isEmergency, config, caps)
        }
    }

    private suspend fun resolveCallerAndPlanAi(
        context: Context,
        call: Call,
        sessionId: String,
        rawNumber: String,
        direction: CallDirection,
        isEmergency: Boolean,
        config: ZaraCallConfig,
        caps: CallPlatformCapabilities,
    ) {
        if (_session.value.callSessionId != sessionId) return
        if (direction == CallDirection.INCOMING && call.state == Call.STATE_RINGING) {
            _session.update { it.copy(state = CallSessionState.IDENTIFYING) }
        }
        val (resolvedName, confidence, known) = lookupCallerIdentity(context, call, rawNumber)
        if (_session.value.callSessionId != sessionId) return

        val purposeInit = if (isEmergency) CallPurpose.EMERGENCY_OR_URGENT else if (known) CallPurpose.PERSONAL else CallPurpose.UNKNOWN_CALLER
        _session.update {
            it.copy(
                callerName = resolvedName,
                identityConfidence = confidence,
                purpose = purposeInit,
            )
        }
        ZaraCallService.updateNotification(context)

        if (direction == CallDirection.OUTGOING) {
            _session.update { it.copy(aiActiveForCall = false, statusNote = "Normal call") }
            if (call.state == Call.STATE_ACTIVE) {
                transitionToHumanActive()
            }
            return
        }

        val decision = ZaraCallPolicyLogic.evaluateIncomingCallDecision(
            config = config,
            callerNumber = rawNumber,
            callerName = resolvedName,
            callerKnown = known,
            isEmergency = isEmergency,
            hasRequiredControlAndAudioPerms = caps.isDefaultDialer || caps.hasAnswerPhoneCalls,
            aiDisabledForCurrentCall = false,
        )

        if (!decision.allowAiAnswer) {
            val friendlyReason = when (decision.reason) {
                "emergency_call_excluded" -> "Emergency call — normal ring only"
                "contact_excluded_by_owner" -> "Excluded contact — AI skipped"
                "ai_call_assistant_disabled" -> "AI Call Assistant disabled"
                "missing_role_or_permissions" -> "Missing Phone Role / Permissions — ring normally"
                else -> "Normal ring (${decision.reason})"
            }
            _session.update {
                it.copy(
                    state = if (call.state == Call.STATE_ACTIVE) CallSessionState.CONNECTED else CallSessionState.INCOMING,
                    aiActiveForCall = false,
                    aiDisabledReason = decision.reason,
                    statusNote = friendlyReason,
                )
            }
            return
        }

        // Only wait & answer if still ringing
        if (call.state != Call.STATE_RINGING && call.state != Call.STATE_SIMULATED_RINGING) {
            return
        }

        answerTimerJob?.cancel()
        answerTimerJob = scope.launch {
            val delaySec = decision.answerDelaySeconds
            for (rem in delaySec downTo 1) {
                if (_session.value.callSessionId != sessionId || _session.value.humanTakeover || !_session.value.aiDisabledReason.isNullOrBlank()) return@launch
                if (call.state != Call.STATE_RINGING && call.state != Call.STATE_SIMULATED_RINGING) return@launch
                _session.update {
                    it.copy(
                        state = CallSessionState.WAITING_TO_ANSWER,
                        aiActiveForCall = true,
                        answerCountdownSeconds = rem,
                        statusNote = "ZARA AI answering in ${rem}s… (Tap Answer / Take Over / Disable AI anytime)",
                    )
                }
                delay(1_000L)
            }
            if (_session.value.callSessionId != sessionId || _session.value.humanTakeover || !_session.value.aiDisabledReason.isNullOrBlank()) return@launch
            if (call.state == Call.STATE_RINGING || call.state == Call.STATE_SIMULATED_RINGING) {
                _session.update {
                    it.copy(
                        state = CallSessionState.ANSWERING,
                        aiActiveForCall = true,
                        answerCountdownSeconds = 0,
                        statusNote = "Answering call via Telecom…",
                    )
                }
                runCatching {
                    call.answer(VideoProfile.STATE_AUDIO_ONLY)
                }.onFailure { err ->
                    Log.e(TAG, "Telecom call.answer failed: ${err.message}")
                    _session.update {
                        it.copy(
                            state = CallSessionState.FAILED,
                            aiActiveForCall = false,
                            errorDetails = "Call.answer failed: ${err.message}",
                            statusNote = "Could not auto-answer: ${err.message}",
                        )
                    }
                }
            }
        }
    }

    private fun handleTelecomStateChanged(context: Context, call: Call, state: Int) {
        val snap = _session.value
        when (state) {
            Call.STATE_ACTIVE -> {
                val now = System.currentTimeMillis()
                val connectedTs = if (snap.connectedAtMs > 0L) snap.connectedAtMs else now
                if (snap.aiActiveForCall && !snap.humanTakeover && snap.aiDisabledReason == null && !snap.isEmergencyCall) {
                    _session.update {
                        it.copy(
                            state = CallSessionState.CONNECTED,
                            connectedAtMs = connectedTs,
                            answerCountdownSeconds = 0,
                            statusNote = "Connected — starting ZARA AI Assistant",
                        )
                    }
                    ZaraCallService.updateNotification(context)
                    ZaraCallAssistantEngine.startSession(context, snap.callSessionId)
                } else {
                    transitionToHumanActive(connectedTs)
                    ZaraCallService.updateNotification(context)
                }
            }
            Call.STATE_HOLDING -> {
                _session.update { it.copy(state = CallSessionState.AI_PAUSED, statusNote = "Call on hold") }
            }
            Call.STATE_DISCONNECTING -> {
                answerTimerJob?.cancel()
                ZaraCallAssistantEngine.stopSession(reason = "telecom_disconnecting")
                _session.update { it.copy(state = CallSessionState.ENDING, statusNote = "Ending call…") }
            }
            Call.STATE_DISCONNECTED -> {
                finalizeEndedCall(context, call.details?.disconnectCause)
            }
        }
    }

    fun onCallRemoved(context: Context, call: Call) {
        if (activeCall === call) {
            finalizeEndedCall(context, call.details?.disconnectCause)
        }
    }

    fun onCallAudioStateChanged(audioState: CallAudioState) {
        val route = audioState.route
        val label = when {
            (route and CallAudioState.ROUTE_BLUETOOTH) != 0 -> "Bluetooth"
            (route and CallAudioState.ROUTE_SPEAKER) != 0 -> "Speaker"
            (route and CallAudioState.ROUTE_WIRED_HEADSET) != 0 -> "Wired Headset"
            else -> "Earpiece"
        }
        val btAvail = audioState.supportedBluetoothDevices.isNotEmpty()
        _session.update {
            it.copy(
                audioRouteLabel = label,
                isMuted = audioState.isMuted,
                isSpeakerOn = (route and CallAudioState.ROUTE_SPEAKER) != 0,
                isBluetoothAvailable = btAvail,
                isBluetoothOn = (route and CallAudioState.ROUTE_BLUETOOTH) != 0,
            )
        }
    }

    fun onCallEndpointChanged(endpoint: CallEndpoint) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        currentEndpointType = endpoint.endpointType
        val label = when (endpoint.endpointType) {
            CallEndpoint.TYPE_BLUETOOTH -> endpoint.endpointName.toString().ifBlank { "Bluetooth" }
            CallEndpoint.TYPE_SPEAKER -> "Speaker"
            CallEndpoint.TYPE_WIRED_HEADSET -> "Wired Headset"
            else -> "Earpiece"
        }
        _session.update {
            it.copy(
                audioRouteLabel = label,
                isSpeakerOn = endpoint.endpointType == CallEndpoint.TYPE_SPEAKER,
                isBluetoothOn = endpoint.endpointType == CallEndpoint.TYPE_BLUETOOTH,
            )
        }
    }

    fun onAvailableCallEndpointsChanged(endpoints: List<CallEndpoint>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        availableCallEndpoints = endpoints.toList()
        val hasBt = endpoints.any { it.endpointType == CallEndpoint.TYPE_BLUETOOTH }
        _session.update { it.copy(isBluetoothAvailable = hasBt) }
    }

    /** Instant Owner Takeover: silences AI, stops AI mic/TTS, switches back to user audio, keeps SIM call live! */
    fun takeOverCall(context: Context, triggerSource: String = "button") {
        answerTimerJob?.cancel()
        val snap = _session.value
        if (snap.state in setOf(CallSessionState.IDLE, CallSessionState.COMPLETED, CallSessionState.FAILED)) {
            return
        }
        ZaraCallAssistantEngine.stopSession(reason = "human_takeover_$triggerSource")

        val call = activeCall
        if (call != null && (call.state == Call.STATE_RINGING || call.state == Call.STATE_SIMULATED_RINGING)) {
            _session.update {
                it.copy(
                    humanTakeover = true,
                    aiActiveForCall = false,
                    aiDisabledReason = "human_takeover_$triggerSource",
                    state = CallSessionState.ANSWERING,
                    ttsSpeaking = false,
                    answerCountdownSeconds = 0,
                    statusNote = "Owner taking call…",
                )
            }
            runCatching { call.answer(VideoProfile.STATE_AUDIO_ONLY) }
        } else {
            transitionToHumanActive()
        }
        restoreOwnerAudioRoute()
        appendSystemTurn("Owner took over call ($triggerSource). ZARA AI stopped.")
        ZaraCallService.updateNotification(context)
    }

    fun disableAiForCurrentCall(context: Context) {
        takeOverCall(context, triggerSource = "disable_ai_for_call")
    }

    fun answerManually(context: Context) {
        takeOverCall(context, triggerSource = "manual_answer")
    }

    fun rejectCall(context: Context) {
        answerTimerJob?.cancel()
        ZaraCallAssistantEngine.stopSession(reason = "rejected")
        val call = activeCall
        if (call != null) {
            runCatching { call.reject(Call.REJECT_REASON_DECLINED) }
                .onFailure { runCatching { call.reject(false, null) } }
        }
        _session.update { it.copy(state = CallSessionState.ENDING, aiActiveForCall = false, statusNote = "Declining call…") }
    }

    fun endCall() {
        answerTimerJob?.cancel()
        ZaraCallAssistantEngine.stopSession(reason = "user_or_ai_end_call")
        runCatching { activeCall?.disconnect() }
        _session.update { it.copy(state = CallSessionState.ENDING, statusNote = "Disconnecting…") }
    }

    fun setMuted(muted: Boolean) {
        runCatching { inCallService?.setMuted(muted) }
        _session.update { it.copy(isMuted = muted) }
    }

    fun setSpeaker(on: Boolean) {
        val route = if (on) CallAudioState.ROUTE_SPEAKER else CallAudioState.ROUTE_WIRED_OR_EARPIECE
        switchAudioRouteCompat(route)
    }

    fun setAudioRouteMask(routeMask: Int) {
        switchAudioRouteCompat(routeMask)
    }

    fun sendDtmfTone(digit: Char) {
        runCatching {
            activeCall?.playDtmfTone(digit)
            scope.launch {
                delay(180L)
                runCatching { activeCall?.stopDtmfTone() }
            }
        }
    }

    internal fun requestSpeakerForAiMode() {
        val svc = inCallService ?: return
        val isBt = _session.value.isBluetoothOn
        previousPreferredAudioRoute = if (isBt) CallAudioState.ROUTE_BLUETOOTH else CallAudioState.ROUTE_EARPIECE
        switchAudioRouteCompat(CallAudioState.ROUTE_SPEAKER, svc)
    }

    private fun restoreOwnerAudioRoute() {
        val svc = inCallService ?: return
        val btAvail = _session.value.isBluetoothAvailable
        val target = if (btAvail && previousPreferredAudioRoute == CallAudioState.ROUTE_BLUETOOTH) {
            CallAudioState.ROUTE_BLUETOOTH
        } else {
            CallAudioState.ROUTE_WIRED_OR_EARPIECE
        }
        switchAudioRouteCompat(target, svc)
    }

    private fun switchAudioRouteCompat(routeMask: Int, svc: InCallService? = inCallService) {
        val service = svc ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && availableCallEndpoints.isNotEmpty()) {
            val targetEndpoint = when {
                (routeMask and CallAudioState.ROUTE_SPEAKER) != 0 ->
                    availableCallEndpoints.firstOrNull { it.endpointType == CallEndpoint.TYPE_SPEAKER }
                (routeMask and CallAudioState.ROUTE_BLUETOOTH) != 0 ->
                    availableCallEndpoints.firstOrNull { it.endpointType == CallEndpoint.TYPE_BLUETOOTH }
                else ->
                    availableCallEndpoints.firstOrNull { it.endpointType == CallEndpoint.TYPE_WIRED_HEADSET }
                        ?: availableCallEndpoints.firstOrNull { it.endpointType == CallEndpoint.TYPE_EARPIECE }
            }
            if (targetEndpoint != null) {
                runCatching {
                    service.requestCallEndpointChange(
                        targetEndpoint,
                        service.mainExecutor,
                        object : OutcomeReceiver<Void, CallEndpointException> {
                            override fun onResult(result: Void?) {}
                            override fun onError(error: CallEndpointException) {
                                Log.w(TAG, "requestCallEndpointChange failed: ${error.message}")
                            }
                        },
                    )
                }.onSuccess { return }
            }
        }
        @Suppress("DEPRECATION")
        runCatching { service.setAudioRoute(routeMask) }
    }

    private fun transitionToHumanActive(connectedTs: Long = System.currentTimeMillis()) {
        _session.update {
            it.copy(
                state = CallSessionState.HUMAN_TAKEOVER,
                humanTakeover = true,
                aiActiveForCall = false,
                ttsSpeaking = false,
                answerCountdownSeconds = 0,
                connectedAtMs = if (it.connectedAtMs > 0L) it.connectedAtMs else connectedTs,
                statusNote = "Owner speaking — Normal call mode active",
            )
        }
    }

    internal fun updateSessionState(transform: (CallSessionSnapshot) -> CallSessionSnapshot) {
        _session.update(transform)
    }

    internal fun appendTranscriptTurn(speaker: String, text: String, language: String) {
        val clean = ZaraCallPolicyLogic.redactSensitiveCallText(text).trim()
        if (clean.isEmpty()) return
        val turn = TranscriptTurn(speaker, clean, language, System.currentTimeMillis())
        _session.update { snap ->
            val nextTurns = snap.transcriptTurns + turn
            val combinedCaller = nextTurns.filter { it.speaker == "caller" }.joinToString(" ") { it.text }
            val callerKnown = snap.identityConfidence in setOf(CallerIdentityConfidence.EXACT_CONTACT, CallerIdentityConfidence.PARTIAL_MATCH)
            val updatedPurpose = ZaraCallPolicyLogic.classifyCallPurpose(combinedCaller, callerKnown)
            val updatedUrgency = when {
                updatedPurpose == CallPurpose.SPAM_OR_SUSPECTED_FRAUD -> CallUrgency.FRAUD_ALERT
                updatedPurpose == CallPurpose.EMERGENCY_OR_URGENT -> CallUrgency.HIGH
                else -> snap.urgency
            }
            snap.copy(
                transcriptTurns = nextTurns,
                currentCallerTranscript = if (speaker == "caller") clean else snap.currentCallerTranscript,
                currentZaraResponse = if (speaker == "zara") clean else snap.currentZaraResponse,
                detectedLanguage = language,
                purpose = updatedPurpose,
                urgency = updatedUrgency,
            )
        }
    }

    private fun appendSystemTurn(note: String) {
        val snap = _session.value
        _session.update {
            it.copy(
                transcriptTurns = it.transcriptTurns + TranscriptTurn("system", note, snap.detectedLanguage, System.currentTimeMillis()),
            )
        }
    }

    private fun finalizeEndedCall(context: Context, cause: DisconnectCause?) {
        val snap = _session.value
        if (snap.state in setOf(CallSessionState.IDLE, CallSessionState.COMPLETED)) return

        answerTimerJob?.cancel()
        durationTickerJob?.cancel()
        ZaraCallAssistantEngine.finalizeAndSaveSummary(context, snap, cause)
        cleanupCallBindings(stopEngine = true)

        val endTs = System.currentTimeMillis()
        val measuredSec = if (snap.connectedAtMs > 0L) ((endTs - snap.connectedAtMs) / 1000L).coerceAtLeast(0L) else 0L
        _session.update {
            it.copy(
                state = CallSessionState.COMPLETED,
                ttsSpeaking = false,
                durationSeconds = measuredSec,
                statusNote = cause?.label?.toString()?.takeIf { l -> l.isNotBlank() } ?: "Call ended",
            )
        }
        ZaraCallService.stopService(context)
    }

    private fun cleanupCallBindings(stopEngine: Boolean) {
        answerTimerJob?.cancel()
        answerTimerJob = null
        durationTickerJob?.cancel()
        durationTickerJob = null
        if (stopEngine) {
            ZaraCallAssistantEngine.stopSession(reason = "cleanup")
        }
        val oldCall = activeCall
        val oldCb = activeCallCallback
        if (oldCall != null && oldCb != null) {
            runCatching { oldCall.unregisterCallback(oldCb) }
        }
        activeCall = null
        activeCallCallback = null
        activeCallTag = null
    }

    private fun startDurationTicker() {
        durationTickerJob?.cancel()
        durationTickerJob = scope.launch {
            while (isActive) {
                delay(1_000L)
                val snap = _session.value
                if (snap.state in setOf(CallSessionState.IDLE, CallSessionState.COMPLETED, CallSessionState.FAILED)) break
                if (snap.connectedAtMs > 0L) {
                    val secs = ((System.currentTimeMillis() - snap.connectedAtMs) / 1000L).coerceAtLeast(0L)
                    _session.update { it.copy(durationSeconds = secs) }
                }
            }
        }
    }

    private fun lookupCallerIdentity(
        context: Context,
        call: Call,
        rawNumber: String,
    ): Triple<String, CallerIdentityConfidence, Boolean> {
        val netName = call.details?.callerDisplayName?.trim()?.takeIf { it.isNotBlank() }
            ?: if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                call.details?.contactDisplayName?.trim()?.takeIf { it.isNotBlank() }
            } else {
                null
            }
        if (rawNumber.isBlank()) {
            return Triple(netName ?: "Private Number", CallerIdentityConfidence.WITHHELD_PRIVATE, false)
        }
        val phoneLookupName = lookupViaPhoneLookup(context, rawNumber)
        if (!phoneLookupName.isNullOrBlank()) {
            return Triple(phoneLookupName, CallerIdentityConfidence.EXACT_CONTACT, true)
        }
        if (!netName.isNullOrBlank()) {
            val savedMatch = AudioTranscriber.safeContactNameHints(context)
                .firstOrNull { it.equals(netName, ignoreCase = true) }
            if (savedMatch != null) {
                return Triple(savedMatch, CallerIdentityConfidence.EXACT_CONTACT, true)
            }
            return Triple(netName, CallerIdentityConfidence.SCREENING_NAME, false)
        }
        return Triple(rawNumber, CallerIdentityConfidence.UNKNOWN_NUMBER, false)
    }

    private fun lookupViaPhoneLookup(context: Context, rawNumber: String): String? = runCatching {
        if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.READ_CONTACTS)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        val uri = android.net.Uri.withAppendedPath(
            android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
            android.net.Uri.encode(rawNumber),
        )
        context.contentResolver.query(uri, arrayOf(android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.trim()?.takeIf { it.isNotBlank() } else null
            }
    }.getOrNull()
}
