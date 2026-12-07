package com.aura.aura_ui.zara.call

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.telecom.CallAudioState
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BluetoothAudio
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Dialpad
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Full-screen live ZARA AI Call Interface (lockscreen-ready, portrait + landscape responsive,
 * permanent "TAKE OVER" control, live transcript unobstructed, honest Audio Path indicator).
 */
class ZaraInCallActivity : ComponentActivity() {

    companion object {
        fun launch(context: Context) {
            val intent = Intent(context.applicationContext, ZaraInCallActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                )
            }
            runCatching { context.applicationContext.startActivity(intent) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        setContent {
            val snap by ZaraCallSessionManager.session.collectAsState()
            LaunchedEffect(snap.state) {
                if (snap.state == CallSessionState.IDLE) {
                    finish()
                }
            }
            ZaraInCallScreen(snap = snap, onCloseFinished = { finish() })
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ZaraInCallScreen(
    snap: CallSessionSnapshot,
    onCloseFinished: () -> Unit,
) {
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
    var showKeypad by remember { mutableStateOf(false) }

    val stateBadge = visualStateBadge(snap.state, snap.answerCountdownSeconds)
    val bgBrush = Brush.verticalGradient(listOf(Color(0xFF070A12), Color(0xFF0E1525), Color(0xFF070A12)))

    Surface(modifier = Modifier.fillMaxSize().background(bgBrush), color = Color.Transparent) {
        Box(modifier = Modifier.fillMaxSize().background(bgBrush).statusBarsPadding().navigationBarsPadding()) {
            if (isLandscape) {
                Row(
                    modifier = Modifier.fillMaxSize().padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(0.45f).fillMaxHeight(),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        CallerHeaderCard(snap, stateBadge)
                        CallControlCluster(
                            snap = snap,
                            showKeypad = showKeypad,
                            onToggleKeypad = { showKeypad = !showKeypad },
                            onCloseFinished = onCloseFinished,
                        )
                    }
                    Column(
                        modifier = Modifier.weight(0.55f).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        HonestAudioPathBanner(snap)
                        Box(Modifier.weight(1f)) {
                            if (showKeypad) {
                                DtmfKeypadCard(onDigit = ZaraCallSessionManager::sendDtmfTone)
                            } else {
                                LiveTranscriptPanel(snap.transcriptTurns, snap.statusNote)
                            }
                        }
                        TakeOverBar(snap)
                    }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CallerHeaderCard(snap, stateBadge)
                    HonestAudioPathBanner(snap)
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        if (showKeypad) {
                            DtmfKeypadCard(onDigit = ZaraCallSessionManager::sendDtmfTone)
                        } else {
                            LiveTranscriptPanel(snap.transcriptTurns, snap.statusNote)
                        }
                    }
                    TakeOverBar(snap)
                    CallControlCluster(
                        snap = snap,
                        showKeypad = showKeypad,
                        onToggleKeypad = { showKeypad = !showKeypad },
                        onCloseFinished = onCloseFinished,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CallerHeaderCard(
    snap: CallSessionSnapshot,
    badge: Pair<String, Color>,
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Color(0xFF111827))
            .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(20.dp))
            .padding(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Default.GraphicEq, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(16.dp))
                Text("ZARA AI Call Assistant", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF38BDF8))
            }
            Text(formatDuration(snap.durationSeconds), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFCBD5E1))
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = snap.callerName.ifBlank { snap.callerNumber.ifBlank { "Incoming Call" } },
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (snap.callerNumber.isNotBlank() && snap.callerNumber != snap.callerName) {
            Text(snap.callerNumber, fontSize = 13.sp, color = Color(0xFF94A3B8))
        }

        Spacer(Modifier.height(10.dp))
        val voiceCfg by ZaraCallConfigStore.config.collectAsState()
        remember(snap.callSessionId) { ZaraCallConfigStore.get(context); true }
        val voiceTag = com.aura.aura_ui.voice.GeminiVoiceCatalog.labelFor(voiceCfg.selectedVoiceId)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            StatusChip(badge.first, badge.second)
            StatusChip("Lang: ${snap.detectedLanguage}", Color(0xFF6366F1))
            StatusChip("Voice: $voiceTag", Color(0xFF8B5CF6))
            StatusChip(
                text = snap.purpose.label,
                color = if (snap.urgency == CallUrgency.FRAUD_ALERT) Color(0xFFEF4444) else Color(0xFF0EA5E9),
            )
            if (snap.isEmergencyCall) {
                StatusChip("Emergency Bypass", Color(0xFFDC2626))
            }
        }
    }
}

@Composable
private fun HonestAudioPathBanner(snap: CallSessionSnapshot) {
    val bgColor = when (snap.audioPathMode) {
        CallAudioPathMode.PRIVILEGED_MODEM_AUDIO -> Color(0xFF064E3B)
        CallAudioPathMode.SPEAKERPHONE_ACOUSTIC_BRIDGE -> Color(0xFF172554)
        CallAudioPathMode.MONITOR_ONLY_UNSUPPORTED -> Color(0xFF451A03)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(bgColor.copy(alpha = 0.72f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Default.Shield, contentDescription = null, tint = Color(0xFF93C5FD), modifier = Modifier.size(16.dp))
        Text(
            text = "${snap.audioPathMode.title} · Route: ${snap.audioRouteLabel}" +
                if (snap.audioPathMode == CallAudioPathMode.SPEAKERPHONE_ACOUSTIC_BRIDGE) {
                    " (Android 16 restricts direct cellular modem injection)"
                } else {
                    ""
                },
            fontSize = 11.sp,
            color = Color(0xFFE2E8F0),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun LiveTranscriptPanel(
    turns: List<TranscriptTurn>,
    statusNote: String,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(turns.size) {
        if (turns.isNotEmpty()) listState.animateScrollToItem(turns.lastIndex)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF0B111E))
            .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(18.dp))
            .padding(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Live Transcript", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF94A3B8))
            Text(statusNote, fontSize = 11.sp, color = Color(0xFF38BDF8), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(8.dp))
        if (turns.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = statusNote.ifBlank { "Conversation transcript will appear here in real time." },
                    fontSize = 13.sp,
                    color = Color(0xFF64748B),
                )
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(turns) { t ->
                    val isZara = t.speaker == "zara"
                    val isSystem = t.speaker == "system"
                    val bubbleBg = when {
                        isSystem -> Color(0xFF1E293B)
                        isZara -> Color(0xFF0F2942)
                        else -> Color(0xFF172033)
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(bubbleBg)
                            .padding(10.dp),
                    ) {
                        Text(
                            text = when {
                                isZara -> "ZARA AI (${t.language})"
                                isSystem -> "System"
                                else -> "Caller (${t.language})"
                            },
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (isZara) Color(0xFF38BDF8) else Color(0xFF34D399),
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(t.text, fontSize = 13.sp, color = Color(0xFFF1F5F9))
                    }
                }
            }
        }
    }
}

@Composable
private fun TakeOverBar(snap: CallSessionSnapshot) {
    val context = LocalContext.current
    if (snap.state == CallSessionState.COMPLETED) return

    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (!snap.humanTakeover && snap.aiActiveForCall) {
            Button(
                onClick = { ZaraCallSessionManager.takeOverCall(context, "ui_takeover_button") },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981), contentColor = Color.White),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f).height(50.dp),
            ) {
                Icon(Icons.Default.Person, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("TAKE OVER CALL", fontWeight = FontWeight.Bold, fontSize = 14.sp)
            }
        } else if (snap.humanTakeover) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF065F46).copy(alpha = 0.7f))
                    .padding(vertical = 12.dp, horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("Owner Active — Normal Two-Way Call Mode", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFFA7F3D0))
            }
        }
    }
}

@Composable
private fun CallControlCluster(
    snap: CallSessionSnapshot,
    showKeypad: Boolean,
    onToggleKeypad: () -> Unit,
    onCloseFinished: () -> Unit,
) {
    val context = LocalContext.current
    val isRinging = snap.state in setOf(
        CallSessionState.INCOMING,
        CallSessionState.IDENTIFYING,
        CallSessionState.WAITING_TO_ANSWER,
    )

    if (snap.state == CallSessionState.COMPLETED) {
        Button(
            onClick = onCloseFinished,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(14.dp),
        ) {
            Text("Done")
        }
        return
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
        if (isRinging) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { ZaraCallSessionManager.rejectCall(context) },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444), contentColor = Color.White),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f).height(54.dp),
                ) {
                    Icon(Icons.Default.CallEnd, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Decline", fontWeight = FontWeight.SemiBold)
                }
                Button(
                    onClick = { ZaraCallSessionManager.answerManually(context) },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981), contentColor = Color.White),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f).height(54.dp),
                ) {
                    Icon(Icons.Default.Call, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("Answer Myself", fontWeight = FontWeight.SemiBold)
                }
            }
            if (snap.aiActiveForCall) {
                OutlinedButton(
                    onClick = { ZaraCallSessionManager.disableAiForCurrentCall(context) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("Disable AI for Current Call", color = Color(0xFFFBBF24))
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RoundCallToggle(
                    icon = if (snap.isMuted) Icons.Default.MicOff else Icons.Default.Mic,
                    label = if (snap.isMuted) "Unmute" else "Mute",
                    active = snap.isMuted,
                    onClick = { ZaraCallSessionManager.setMuted(!snap.isMuted) },
                )
                RoundCallToggle(
                    icon = Icons.AutoMirrored.Filled.VolumeUp,
                    label = "Speaker",
                    active = snap.isSpeakerOn,
                    onClick = { ZaraCallSessionManager.setSpeaker(!snap.isSpeakerOn) },
                )
                if (snap.isBluetoothAvailable) {
                    RoundCallToggle(
                        icon = Icons.Default.BluetoothAudio,
                        label = "Bluetooth",
                        active = snap.isBluetoothOn,
                        onClick = {
                            val next = if (snap.isBluetoothOn) CallAudioState.ROUTE_WIRED_OR_EARPIECE else CallAudioState.ROUTE_BLUETOOTH
                            ZaraCallSessionManager.setAudioRouteMask(next)
                        },
                    )
                }
                RoundCallToggle(
                    icon = Icons.Default.Dialpad,
                    label = "Keypad",
                    active = showKeypad,
                    onClick = onToggleKeypad,
                )
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    IconButton(
                        onClick = { ZaraCallSessionManager.endCall() },
                        modifier = Modifier.size(56.dp).clip(CircleShape).background(Color(0xFFEF4444)),
                    ) {
                        Icon(Icons.Default.CallEnd, contentDescription = "End Call", tint = Color.White)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text("End", fontSize = 11.sp, color = Color(0xFFFCA5A5))
                }
            }
        }
    }
}

@Composable
private fun RoundCallToggle(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        IconButton(
            onClick = onClick,
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(if (active) Color(0xFF2563EB) else Color(0xFF1E293B)),
        ) {
            Icon(icon, contentDescription = label, tint = Color.White)
        }
        Spacer(Modifier.height(4.dp))
        Text(label, fontSize = 11.sp, color = Color(0xFFCBD5E1))
    }
}

@Composable
private fun DtmfKeypadCard(onDigit: (Char) -> Unit) {
    val rows = listOf(listOf('1', '2', '3'), listOf('4', '5', '6'), listOf('7', '8', '9'), listOf('*', '0', '#'))
    Column(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF0B111E))
            .padding(16.dp),
        verticalArrangement = Arrangement.SpaceEvenly,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                row.forEach { c ->
                    Box(
                        modifier = Modifier
                            .size(58.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF1E293B))
                            .clickable { onDigit(c) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(c.toString(), fontSize = 22.sp, fontWeight = FontWeight.Medium, color = Color.White)
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusChip(text: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(color.copy(alpha = 0.22f))
            .border(1.dp, color.copy(alpha = 0.55f), RoundedCornerShape(999.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(text, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = color.copy(alpha = 0.95f))
    }
}

private fun visualStateBadge(state: CallSessionState, countdownSec: Int): Pair<String, Color> = when (state) {
    CallSessionState.INCOMING, CallSessionState.IDENTIFYING -> "Incoming Call" to Color(0xFF38BDF8)
    CallSessionState.WAITING_TO_ANSWER -> "AI Answering (${countdownSec}s)" to Color(0xFFF59E0B)
    CallSessionState.ANSWERING, CallSessionState.CONNECTED, CallSessionState.AI_INTRODUCTION -> "AI Introduction" to Color(0xFF38BDF8)
    CallSessionState.LISTENING, CallSessionState.TRANSCRIBING, CallSessionState.LANGUAGE_DETECTION -> "Listening to Caller" to Color(0xFF10B981)
    CallSessionState.GEMINI_PROCESSING, CallSessionState.GENERATING_SPEECH -> "Processing Response" to Color(0xFFA855F7)
    CallSessionState.SPEAKING -> "ZARA Speaking" to Color(0xFF0EA5E9)
    CallSessionState.CALLER_INTERRUPTION -> "Caller Interrupted" to Color(0xFFF97316)
    CallSessionState.HUMAN_TAKEOVER -> "Human Takeover" to Color(0xFF10B981)
    CallSessionState.AI_PAUSED, CallSessionState.RECONNECTING, CallSessionState.FAILED -> "AI Disconnected / Paused" to Color(0xFFEF4444)
    CallSessionState.ENDING, CallSessionState.COMPLETED -> "Call Completed" to Color(0xFF94A3B8)
    CallSessionState.IDLE -> "Idle" to Color(0xFF64748B)
}

private fun formatDuration(totalSec: Long): String {
    val mins = totalSec / 60
    val secs = totalSec % 60
    return "%02d:%02d".format(mins, secs)
}
