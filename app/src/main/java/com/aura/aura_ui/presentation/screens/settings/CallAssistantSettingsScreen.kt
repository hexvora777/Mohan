package com.aura.aura_ui.presentation.screens.settings

import android.Manifest
import android.app.Activity
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.telecom.TelecomManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.SettingsPhone
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.aura.aura_ui.presentation.components.AuraDivider
import com.aura.aura_ui.presentation.components.AuraPage
import com.aura.aura_ui.presentation.components.AuraRow
import com.aura.aura_ui.presentation.components.AuraSection
import com.aura.aura_ui.presentation.components.AuraSegmented
import com.aura.aura_ui.presentation.components.AuraToggleRow
import com.aura.aura_ui.ui.theme.AuraType
import com.aura.aura_ui.ui.theme.LocalAura
import com.aura.aura_ui.voice.GeminiVoiceCatalog
import com.aura.aura_ui.zara.call.CallAudioCapabilityProbe
import com.aura.aura_ui.zara.call.CallAudioRoutePreference
import com.aura.aura_ui.zara.call.CallHandlingMode
import com.aura.aura_ui.zara.call.CallSessionState
import com.aura.aura_ui.zara.call.UnknownCallerPolicy
import com.aura.aura_ui.zara.call.ZaraCallConfigStore
import com.aura.aura_ui.zara.call.ZaraCallHistoryStore
import com.aura.aura_ui.zara.call.ZaraCallSessionManager
import java.text.DateFormat
import java.util.Date

private val ICON_INSET = 52.dp
private val DELAY_OPTIONS = listOf(0, 3, 5, 8, 12, 15)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CallAssistantSettingsScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val aura = LocalAura.current

    var refresh by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, ev -> if (ev == Lifecycle.Event.ON_RESUME) refresh++ }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    remember(refresh) { ZaraCallConfigStore.get(context); ZaraCallHistoryStore.list(context); true }
    val cfg by ZaraCallConfigStore.config.collectAsState()
    val history by ZaraCallHistoryStore.history.collectAsState()
    val activeCallSnap by ZaraCallSessionManager.session.collectAsState()
    val caps = remember(refresh) { CallAudioCapabilityProbe.inspect(context) }

    var showDialerRationale by remember { mutableStateOf(false) }
    var exclusionDraft by remember { mutableStateOf("") }
    var showOwnerNotesDialog by remember { mutableStateOf(false) }
    var ownerNameDraft by remember(cfg.ownerPreferredName) { mutableStateOf(cfg.ownerPreferredName) }
    var ownerNotesDraft by remember(cfg.approvedOwnerNotes) { mutableStateOf(cfg.approvedOwnerNotes) }

    val roleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        refresh++
        if (res.resultCode != Activity.RESULT_OK) {
            Toast.makeText(context, "Phone role declined — AI Call Assistant will not auto-answer calls without permission.", Toast.LENGTH_LONG).show()
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        refresh++
    }

    fun requestDialerRoleNow() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val rm = context.getSystemService(RoleManager::class.java)
            if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_DIALER)) {
                rm.createRequestRoleIntent(RoleManager.ROLE_DIALER)
            } else null
        } else {
            @Suppress("DEPRECATION")
            Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER).putExtra(
                TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME,
                context.packageName,
            )
        }
        if (intent != null) {
            runCatching { roleLauncher.launch(intent) }
                .onFailure { Toast.makeText(context, "Could not open Default Phone selector: ${it.message}", Toast.LENGTH_SHORT).show() }
        }
    }

    fun requestRequiredCallPermissions() {
        val list = mutableListOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_PHONE_NUMBERS,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
        )
        if (Build.VERSION.SDK_INT >= 31) list += Manifest.permission.BLUETOOTH_CONNECT
        if (Build.VERSION.SDK_INT >= 33) list += Manifest.permission.POST_NOTIFICATIONS
        permLauncher.launch(list.toTypedArray())
    }

    AuraPage("Call Assistant", orbits = true) {
        AuraSection(title = "Master Control & Active Call") {
            AuraToggleRow(
                "Enable AI Call Assistant",
                cfg.enabled,
                { on -> ZaraCallConfigStore.update(context) { it.copy(enabled = on) } },
                icon = Icons.Outlined.Call,
                subtitle = "Handles incoming SIM calls automatically when Phone role & permissions are active",
            )
            AuraDivider(ICON_INSET)
            AuraToggleRow(
                "Temporary Pause (Disable Now)",
                cfg.temporarilyDisabled,
                { paused -> ZaraCallConfigStore.update(context) { it.copy(temporarilyDisabled = paused) } },
                icon = Icons.Outlined.Block,
                subtitle = "Immediately ring normally for all calls without losing settings",
            )
            if (activeCallSnap.state !in setOf(CallSessionState.IDLE, CallSessionState.COMPLETED)) {
                AuraDivider(ICON_INSET)
                AuraRow(
                    title = "Disable AI for Current Call",
                    subtitle = "Switch live call immediately to normal owner conversation",
                    icon = Icons.Outlined.Person,
                    destructive = true,
                    onClick = { ZaraCallSessionManager.disableAiForCurrentCall(context) },
                )
            }
        }

        AuraSection(
            title = "Default Phone Role & Android 16 Feasibility",
            footer = caps.limitationSummary,
        ) {
            AuraRow(
                title = "Default Phone App Role (ROLE_DIALER)",
                icon = Icons.Outlined.SettingsPhone,
                value = if (caps.isDefaultDialer) "Active (Zara AI)" else "Not Set",
                tint = if (caps.isDefaultDialer) null else aura.danger,
                subtitle = "Needed to receive Telecom InCallService call audio route & call answering controls",
                onClick = {
                    if (!caps.isDefaultDialer) {
                        showDialerRationale = true
                    } else {
                        runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
                    }
                },
            )
            AuraDivider(ICON_INSET)
            AuraRow(
                title = "Call & Audio Permissions",
                icon = Icons.Outlined.Security,
                value = if (caps.hasRecordAudio && caps.hasReadPhoneState && caps.hasAnswerPhoneCalls) "Granted" else "Grant",
                subtitle = "Phone state, answer calls, contacts caller ID, microphone & notifications",
                onClick = { requestRequiredCallPermissions() },
            )
            AuraDivider(ICON_INSET)
            AuraRow(
                title = "Audio Path Capability",
                icon = Icons.Outlined.GraphicEq,
                value = caps.audioPathMode.name.substringBefore('_'),
                subtitle = caps.audioPathMode.title,
            )
        }

        AuraSection(title = "Call Mode & Unknown Callers") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Call Handling Mode", style = AuraType.body, color = aura.label)
                AuraSegmented(
                    options = CallHandlingMode.entries,
                    selected = cfg.callMode,
                    label = {
                        when (it) {
                            CallHandlingMode.BOTH_ALL_INCOMING -> "All (Both)"
                            CallHandlingMode.CONTACTS_ONLY -> "Contacts"
                            CallHandlingMode.UNKNOWN_ONLY -> "Unknown"
                        }
                    },
                    onSelect = { m -> ZaraCallConfigStore.update(context) { it.copy(callMode = m) } },
                )
                Spacer(Modifier.height(6.dp))
                Text("Unknown Caller Handling", style = AuraType.body, color = aura.label)
                AuraSegmented(
                    options = UnknownCallerPolicy.entries,
                    selected = cfg.unknownCallerPolicy,
                    label = {
                        when (it) {
                            UnknownCallerPolicy.AI_ANSWER -> "AI Answer"
                            UnknownCallerPolicy.SCREEN_AND_LOG -> "Screen"
                            UnknownCallerPolicy.RING_NORMALLY -> "Ring"
                        }
                    },
                    onSelect = { u -> ZaraCallConfigStore.update(context) { it.copy(unknownCallerPolicy = u) } },
                )
            }
            AuraDivider(ICON_INSET)
            AuraRow(
                title = "Emergency Calls Exclusion",
                icon = Icons.Outlined.Lock,
                value = "Always Bypassed",
                subtitle = "Emergency numbers & callbacks never intercepted by AI",
            )
        }

        AuraSection(title = "Language, Voice & Answering Behavior") {
            AuraToggleRow(
                "Adaptive Multilingual Mode",
                cfg.adaptiveLanguage,
                { v -> ZaraCallConfigStore.update(context) { it.copy(adaptiveLanguage = v) } },
                icon = Icons.Outlined.Translate,
                subtitle = "Detects Tamil, Tanglish, English, Hindi, Malayalam, Kannada & Telugu from caller speech",
            )
            AuraDivider(ICON_INSET)
            AuraToggleRow(
                "AI Caller Introduction Disclosure",
                cfg.callerIntroductionEnabled,
                { v -> ZaraCallConfigStore.update(context) { it.copy(callerIntroductionEnabled = v) } },
                icon = Icons.Outlined.Notifications,
                subtitle = "Clear disclosure that caller is speaking with ZARA AI (never impersonates owner)",
            )
            AuraDivider(ICON_INSET)
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Gemini Live Voice: ${GeminiVoiceCatalog.labelFor(cfg.selectedVoiceId)}",
                    style = AuraType.body,
                    color = aura.label,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    GeminiVoiceCatalog.all.forEach { v ->
                        FilterChip(
                            selected = cfg.selectedVoiceId.equals(v.name, ignoreCase = true),
                            onClick = { ZaraCallConfigStore.update(context) { it.copy(selectedVoiceId = v.name) } },
                            label = { Text("${v.name} (${v.gender.first()})") },
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text("Auto-Answer Delay (seconds)", style = AuraType.body, color = aura.label)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DELAY_OPTIONS.forEach { sec ->
                        FilterChip(
                            selected = cfg.answerDelaySeconds == sec,
                            onClick = { ZaraCallConfigStore.update(context) { it.copy(answerDelaySeconds = sec) } },
                            label = { Text(if (sec == 0) "Instant" else "${sec}s") },
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text("Audio Route Preference", style = AuraType.body, color = aura.label)
                AuraSegmented(
                    options = CallAudioRoutePreference.entries,
                    selected = cfg.audioRoutePreference,
                    label = {
                        when (it) {
                            CallAudioRoutePreference.SPEAKERPHONE_ASSISTED -> "Speaker AI"
                            CallAudioRoutePreference.OWNER_EARPIECE_ON_TAKEOVER -> "Earpiece"
                            CallAudioRoutePreference.BLUETOOTH_PREFERRED -> "Bluetooth"
                        }
                    },
                    onSelect = { r -> ZaraCallConfigStore.update(context) { it.copy(audioRoutePreference = r) } },
                )
            }
            AuraDivider(ICON_INSET)
            AuraRow(
                title = "Owner Name & Approved Info",
                icon = Icons.Outlined.Person,
                value = cfg.ownerPreferredName,
                subtitle = cfg.approvedOwnerNotes.ifBlank { "Set optional safe note callers can be told" },
                onClick = { showOwnerNotesDialog = true },
            )
        }

        AuraSection(title = "Transcript, Privacy & Human Takeover") {
            AuraToggleRow(
                "Human Takeover Voice & Notification Shortcut",
                cfg.humanTakeoverShortcutEnabled,
                { v -> ZaraCallConfigStore.update(context) { it.copy(humanTakeoverShortcutEnabled = v) } },
                icon = Icons.Outlined.RecordVoiceOver,
                subtitle = "Say \"ZARA, naan pesuren\" or tap Take Over in notification / Call UI",
            )
            AuraDivider(ICON_INSET)
            AuraToggleRow(
                "Live Transcript Display",
                cfg.liveTranscriptEnabled,
                { v -> ZaraCallConfigStore.update(context) { it.copy(liveTranscriptEnabled = v) } },
            )
            AuraDivider(ICON_INSET)
            AuraToggleRow(
                "Save Encrypted Call Summary",
                cfg.saveCallSummary,
                { v -> ZaraCallConfigStore.update(context) { it.copy(saveCallSummary = v) } },
                subtitle = "Stored locally with AES-256 encryption; OTPs/PINs redacted; audio never saved",
            )
            AuraDivider(ICON_INSET)
            AuraToggleRow(
                "Save Full Transcript (Opt-In)",
                cfg.saveFullTranscript,
                { v -> ZaraCallConfigStore.update(context) { it.copy(saveFullTranscript = v) } },
                subtitle = "Encrypted local conversation lines only; keep OFF for minimal retention",
            )
        }

        AuraSection(
            title = "Contacts Exclusion List (${cfg.excludedContacts.size})",
            footer = "Excluded numbers or contact names always ring normally even in All Incoming Calls mode.",
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = exclusionDraft,
                    onValueChange = { exclusionDraft = it },
                    placeholder = { Text("Name or phone number") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        val clean = exclusionDraft.trim()
                        if (clean.isNotEmpty()) {
                            ZaraCallConfigStore.update(context) { it.copy(excludedContacts = it.excludedContacts + clean) }
                            exclusionDraft = ""
                        }
                    },
                ) {
                    Text("Add")
                }
            }
            cfg.excludedContacts.sorted().forEach { item ->
                AuraDivider(16.dp)
                AuraRow(
                    title = item,
                    onClick = {
                        ZaraCallConfigStore.update(context) { it.copy(excludedContacts = it.excludedContacts - item) }
                    },
                    trailing = { Text("Remove", style = AuraType.footnote, color = aura.danger) },
                )
            }
        }

        AuraSection(title = "AI Call History (${history.size})") {
            if (history.isEmpty()) {
                AuraRow(
                    title = "No AI call summaries yet",
                    icon = Icons.Outlined.History,
                    subtitle = "Summaries appear here after handled incoming calls",
                )
            } else {
                history.take(12).forEach { rec ->
                    AuraRow(
                        title = "${rec.callerName} · ${rec.purpose}",
                        icon = Icons.Outlined.History,
                        subtitle = "${rec.detectedLanguage} · ${rec.durationSeconds}s · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(rec.startedAtMs))}\n${rec.summary}",
                        trailing = {
                            TextButton(onClick = { ZaraCallHistoryStore.deleteRecord(context, rec.callId) }) {
                                Text("Del", color = aura.danger)
                            }
                        },
                    )
                    AuraDivider(ICON_INSET)
                }
                AuraRow(
                    title = "Delete All Call History",
                    icon = Icons.Outlined.Delete,
                    destructive = true,
                    onClick = {
                        ZaraCallHistoryStore.clearAllHistory(context)
                        Toast.makeText(context, "AI call history deleted", Toast.LENGTH_SHORT).show()
                    },
                )
            }
        }
    }

    if (showDialerRationale) {
        AlertDialog(
            onDismissRequest = { showDialerRationale = false },
            title = { Text("Default Phone App Role") },
            text = {
                Text(
                    "Android requires ZARA AI to hold the Default Phone role (ROLE_DIALER) so Android Telecom routes incoming/outgoing call screens, answer/end controls, and audio routes (Speaker/Bluetooth/Earpiece) here.\n\n" +
                        "Normal outgoing calls, dialpad, and emergency calling stay intact, and you can switch back to your system Phone app anytime.",
                )
            },
            confirmButton = {
                Button(onClick = { showDialerRationale = false; requestDialerRoleNow() }) {
                    Text("Continue to Android Role Picker")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showDialerRationale = false }) { Text("Cancel") }
            },
        )
    }

    if (showOwnerNotesDialog) {
        AlertDialog(
            onDismissRequest = { showOwnerNotesDialog = false },
            title = { Text("Owner Info for AI Call Assistant") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = ownerNameDraft,
                        onValueChange = { ownerNameDraft = it },
                        label = { Text("Preferred Owner Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = ownerNotesDraft,
                        onValueChange = { ownerNotesDraft = it },
                        label = { Text("Approved Public Note (optional)") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        ZaraCallConfigStore.update(context) {
                            it.copy(
                                ownerPreferredName = ownerNameDraft.trim().ifBlank { "Mohan" },
                                approvedOwnerNotes = ownerNotesDraft.trim(),
                            )
                        }
                        showOwnerNotesDialog = false
                    },
                ) { Text("Save") }
            },
            dismissButton = {
                OutlinedButton(onClick = { showOwnerNotesDialog = false }) { Text("Cancel") }
            },
        )
    }
}
