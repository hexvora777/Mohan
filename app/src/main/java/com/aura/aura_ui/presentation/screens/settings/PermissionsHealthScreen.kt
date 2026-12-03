package com.aura.aura_ui.presentation.screens.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.aura.aura_ui.agent.conversation.BrainChat
import com.aura.aura_ui.agent.conversation.CompanionConfig
import com.aura.aura_ui.agent.llm.LlmEndpointCatalog
import com.aura.aura_ui.mcp.AppRestrictedApps
import com.aura.aura_ui.mcp.bridge.ProviderKeyStore
import com.aura.aura_ui.presentation.components.MonoCardGroup
import com.aura.aura_ui.presentation.components.MonoDivider
import com.aura.aura_ui.presentation.components.MonoSectionLabel
import com.aura.aura_ui.presentation.components.PermissionToggleRow
import com.aura.aura_ui.presentation.components.AuraScreenScaffold
import com.aura.aura_ui.presentation.components.permissionIcon
import com.aura.aura_ui.presentation.components.rememberMonoScheme
import com.aura.aura_ui.presentation.permissions.AuraPermission
import com.aura.aura_ui.presentation.permissions.PermissionRegistry
import com.aura.aura_ui.presentation.permissions.openPermissionSystemPage
import com.aura.aura_ui.ui.theme.MonoScheme

// ============================================================================
// PERMISSIONS HEALTH — every permission / special access AURA can use, each as
// a uniform toggle (PermissionToggleRow). Runtime perms flip in place; special
// access routes to the right system page. Statuses re-check on ON_RESUME (i.e.
// when the user returns from a system settings page). Built on the shared
// AuraScreenScaffold so it matches Settings exactly (spec v2 §2).
// ============================================================================

@Composable
fun PermissionsHealthScreen(
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = rememberMonoScheme()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // Bump to force status re-evaluation after returning from system settings.
    var refresh by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val runtimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { refresh++ }

    fun openSystemFor(p: AuraPermission) =
        openPermissionSystemPage(context, p)

    AuraScreenScaffold(
        title = "Permissions & Integrations",
        subtitle = "Gemini AI, device capabilities, and payment privacy",
        onBack = onNavigateBack,
        modifier = modifier,
    ) {
        val geminiBrain = remember(refresh) { BrainChat.resolve(context) }
        val keyStore = remember(refresh) { ProviderKeyStore(context) }
        val modelLabel = remember(refresh) {
            geminiBrain?.modelId
                ?: keyStore.getSelectedModel(LlmEndpointCatalog.GEMINI_ID)
                ?: LlmEndpointCatalog.GEMINI_DEFAULT_MODEL_ID
        }
        val useLive = remember(refresh) { CompanionConfig(context).useGeminiLive }
        val accessibilityGranted = remember(refresh) {
            PermissionRegistry.byId("accessibility")?.isGranted(context) == true
        }
        val restrictedCount = remember(refresh) {
            runCatching { AppRestrictedApps.get(context).entries.value.size }.getOrDefault(0)
        }

        MonoSectionLabel("AI Engine & Integrations", scheme)
        MonoCardGroup(scheme) {
            IntegrationSummaryRow(
                title = "Gemini AI Gateway",
                status = if (geminiBrain != null) "ENABLED ($modelLabel)" else "NOT CONFIGURED",
                subtitle = "Exclusive reasoning & tool orchestration engine (no external fallbacks).",
                scheme = scheme,
            )
            MonoDivider()
            IntegrationSummaryRow(
                title = "Voice Mode",
                status = if (useLive && geminiBrain != null) "ENABLED (Gemini Live)" else "ENABLED (Gemini Multimodal STT + TTS)",
                subtitle = "Bilingual Tamil, Tanglish & English voice pipeline with standby wake guard.",
                scheme = scheme,
            )
            MonoDivider()
            IntegrationSummaryRow(
                title = "UI Automation & WhatsApp Send",
                status = if (accessibilityGranted) "ENABLED" else "REQUIRES SYSTEM SETTINGS",
                subtitle = "Needed for automatic WhatsApp Send & screen control.",
                scheme = scheme,
            )
            MonoDivider()
            IntegrationSummaryRow(
                title = "Protected Payment & OTP Privacy",
                status = "ENABLED",
                subtitle = "Banking/UPI apps, OTPs, UPI PINs & passwords are blocked from AI context & logs" +
                    if (restrictedCount > 0) " ($restrictedCount custom restricted)" else ".",
                scheme = scheme,
            )
        }

        Spacer(Modifier.height(8.dp))
        MonoSectionLabel("Core — needed for Zara AI to work", scheme)
        MonoCardGroup(scheme) {
            PermissionRegistry.tier1.forEachIndexed { index, p ->
                if (index > 0) MonoDivider()
                val granted = remember(refresh) { p.isGranted(context) }
                PermissionToggleRow(
                    permission = p,
                    granted = granted,
                    icon = permissionIcon(p.id),
                    onRequestRuntime = { runtimeLauncher.launch(it.toTypedArray()) },
                    onOpenSystem = { openSystemFor(p) },
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        MonoSectionLabel("Capabilities — asked when first needed", scheme)
        MonoCardGroup(scheme) {
            PermissionRegistry.tier2.forEachIndexed { index, p ->
                if (index > 0) MonoDivider()
                val granted = remember(refresh) { p.isGranted(context) }
                PermissionToggleRow(
                    permission = p,
                    granted = granted,
                    icon = permissionIcon(p.id),
                    onRequestRuntime = { runtimeLauncher.launch(it.toTypedArray()) },
                    onOpenSystem = { openSystemFor(p) },
                )
            }
        }

        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun IntegrationSummaryRow(
    title: String,
    status: String,
    subtitle: String,
    scheme: MonoScheme,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                color = scheme.textPrimary,
            )
            Text(
                status,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = scheme.textSecondary,
            )
        }
        Spacer(Modifier.height(2.dp))
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = scheme.textSecondary)
    }
}
