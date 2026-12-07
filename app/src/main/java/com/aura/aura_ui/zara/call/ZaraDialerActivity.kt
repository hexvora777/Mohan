package com.aura.aura_ui.zara.call

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.telecom.TelecomManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.aura.aura_ui.zara.CallLauncherActivity

/**
 * Native Default Phone / Dialer activity handling `Intent.ACTION_DIAL` and `tel:` links so
 * ZARA AI qualifies legitimately for [android.app.role.RoleManager.ROLE_DIALER] while preserving
 * full normal outgoing calling.
 */
class ZaraDialerActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val initialNumber = extractNumberFromIntent(intent)

        setContent {
            DialerScreen(
                initialNumber = initialNumber,
                onCall = { number -> placeOutgoingCall(number) },
                onClose = { finish() },
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    private fun extractNumberFromIntent(i: Intent?): String {
        val data = i?.data ?: return ""
        return if (data.scheme == "tel") data.schemeSpecificPart.orEmpty().trim() else ""
    }

    private fun placeOutgoingCall(raw: String) {
        val clean = raw.trim()
        if (clean.isEmpty()) return
        val hasCallPerm = ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        if (hasCallPerm) {
            val placed = runCatching {
                val tm = getSystemService(TelecomManager::class.java)
                tm?.placeCall(Uri.fromParts("tel", clean, null), Bundle())
                tm != null
            }.getOrDefault(false)
            if (placed) {
                finish()
                return
            }
        }
        CallLauncherActivity.launch(this, clean, directCall = hasCallPerm)
        finish()
    }
}

@Composable
private fun DialerScreen(
    initialNumber: String,
    onCall: (String) -> Unit,
    onClose: () -> Unit,
) {
    var digits by remember(initialNumber) { mutableStateOf(initialNumber) }
    val keys = listOf(
        listOf("1", "2", "3"),
        listOf("4", "5", "6"),
        listOf("7", "8", "9"),
        listOf("*", "0", "#"),
    )

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFF0A0D14),
        contentColor = Color(0xFFF3F6FC),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(horizontal = 24.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("ZARA AI Phone", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                    Text("Normal Calling & AI Call Assistant Ready", fontSize = 12.sp, color = Color(0xFF8C9AB5))
                }
                IconButton(onClick = onClose) {
                    Icon(Icons.Default.Close, contentDescription = "Close", tint = Color(0xFF8C9AB5))
                }
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = digits.ifEmpty { "Enter phone number" },
                    fontSize = if (digits.isEmpty()) 20.sp else 34.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (digits.isEmpty()) Color(0xFF6B7892) else Color.White,
                    maxLines = 1,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "Long-press or tap digits; emergency numbers always use normal SIM call directly",
                    fontSize = 11.sp,
                    color = Color(0xFF6B7892),
                )
            }

            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                keys.forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                        row.forEach { k ->
                            Box(
                                modifier = Modifier
                                    .size(72.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFF171D2B))
                                    .clickable { digits += k },
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(k, fontSize = 26.sp, fontWeight = FontWeight.Medium, color = Color.White)
                            }
                        }
                    }
                }

                Spacer(Modifier.height(6.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF171D2B))
                            .clickable { digits += "+" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("+", fontSize = 22.sp, color = Color(0xFF8C9AB5))
                    }

                    Button(
                        onClick = { onCall(digits) },
                        enabled = digits.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF10B981),
                            contentColor = Color.White,
                        ),
                        shape = RoundedCornerShape(36.dp),
                        modifier = Modifier.height(64.dp).width(148.dp),
                    ) {
                        Icon(Icons.Default.Call, contentDescription = "Call")
                        Spacer(Modifier.width(8.dp))
                        Text("Call", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    }

                    IconButton(
                        onClick = { if (digits.isNotEmpty()) digits = digits.dropLast(1) },
                        modifier = Modifier.size(52.dp),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.Backspace,
                            contentDescription = "Backspace",
                            tint = Color(0xFFCBD5E1),
                        )
                    }
                }
            }
        }
    }
}
