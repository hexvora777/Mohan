package com.aura.aura_ui.presentation.screens.legal

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.aura.aura_ui.presentation.components.AuraMark
import com.aura.aura_ui.presentation.components.AuraScreenScaffold
import com.aura.aura_ui.presentation.components.MonoCardGroup
import com.aura.aura_ui.presentation.components.MonoDivider
import com.aura.aura_ui.presentation.components.rememberMonoScheme

/**
 * Dedicated Creator attribution screen for Mohanraj (@Hexvora777) — Founder & Lead Architect of ZARA AI.
 */
@Composable
fun CreatorScreen(onNavigateBack: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = rememberMonoScheme()
    val context = LocalContext.current

    AuraScreenScaffold(
        title = "The Creator Behind ZARA AI",
        subtitle = "Mohanraj • Pudukkottai, Tamil Nadu, India",
        onBack = onNavigateBack,
        modifier = modifier,
    ) {
        MonoCardGroup(scheme) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                AuraMark(size = 52.dp, tint = scheme.textPrimary)
                Spacer(Modifier.height(14.dp))
                Text(
                    text = "THE CREATOR BEHIND ZARA AI",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = scheme.textSecondary,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "MOHANRAJ",
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = scheme.textPrimary,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "AI Developer | Independent Creator | Technology Innovator",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = scheme.textPrimary,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "\uD83D\uDCCD Pudukkottai, Tamil Nadu, India \uD83C\uDDEE\uD83C\uDDF3",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.textSecondary,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "\"Rooted in Tamil Heritage. Driven by Innovation. Built for the Future.\"",
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontStyle = FontStyle.Italic,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = scheme.textPrimary,
                    textAlign = TextAlign.Center,
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        MonoCardGroup(scheme) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 16.dp),
            ) {
                val paragraphs = listOf(
                    "I am Mohanraj, a Computer Science and Engineering graduate and independent technology developer from Pudukkottai, Tamil Nadu, India.",
                    "Proud of my Tamil roots and inspired by the endless possibilities of technology, I believe that great innovations can emerge from anywhere in the world.",
                    "My passion lies in Artificial Intelligence, intelligent automation, Android development, and next-generation digital experiences.",
                    "As the creator and lead architect of ZARA AI, I aim to build an intelligent personal assistant that brings together voice technology, AI intelligence, automation, and seamless human interaction.",
                    "I don't believe innovation belongs to a particular city, country, or technology hub. It begins with curiosity, grows through dedication, and becomes reality through creation.",
                    "I carry the identity of my homeland while building technology with a global vision.",
                )
                paragraphs.forEachIndexed { idx, p ->
                    if (idx > 0) Spacer(Modifier.height(10.dp))
                    Text(
                        text = p,
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.textPrimary,
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        MonoCardGroup(scheme) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 14.dp),
            ) {
                Text(
                    text = "My Roots: Pudukkottai, Tamil Nadu.",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = scheme.textPrimary,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "My Language: Tamil.",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = scheme.textPrimary,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "My Vision: Innovation Without Boundaries.",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = scheme.textPrimary,
                )
            }
            MonoDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 16.dp),
            ) {
                Text(
                    text = "MY SIGNATURE",
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = scheme.textSecondary,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "\"From Tamil soil to a world of possibilities. My journey, my vision, my creation.\"",
                    style = MaterialTheme.typography.bodyMedium.copy(fontStyle = FontStyle.Italic),
                    color = scheme.textPrimary,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "MOHANRAJ",
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = scheme.textPrimary,
                )
                Text(
                    text = "Founder & Lead Architect – ZARA AI",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.textPrimary,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "GitHub: @Hexvora777",
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Hexvora777"))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    },
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "தமிழன் என்ற பெருமை. தொழில்நுட்பத்தில் ஒரு புதிய பயணம்.",
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = scheme.textPrimary,
                )
            }
        }
        Spacer(Modifier.height(32.dp))
    }
}
