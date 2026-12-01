package com.aura.aura_ui.zara

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.aura.aura_ui.conversation.ConversationPhase

/**
 * ZARA AI — Interactive 3D WebGL Particle Orb Visualizer inside AURA Compose UI.
 *
 * Loads `assets/orb.html` + `assets/three.min.js` on a transparent WebView and streams live voice
 * amplitude and phase (`LISTENING`, `THINKING`, `RESPONDING`, `IDLE`) directly to the 3D shader.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ZaraOrbVisualizer(
    phase: ConversationPhase,
    amplitude: Float = 0f,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val webView = remember {
        WebView(context).apply {
            setBackgroundColor(AndroidColor.TRANSPARENT)
            setLayerType(WebView.LAYER_TYPE_HARDWARE, null)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                allowFileAccess = true
            }
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    runCatching {
                        view?.evaluateJavascript(
                            "window.ZaraOrb && (window.ZaraOrb.setTheme('light'), window.ZaraOrb.setState('idle'));",
                            null,
                        )
                    }
                }
            }
            loadUrl("file:///android_asset/orb.html")
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { webView.destroy() }
        }
    }

    val stateName = when (phase) {
        ConversationPhase.LISTENING -> "listening"
        ConversationPhase.THINKING -> "thinking"
        ConversationPhase.RESPONDING -> "speaking"
        ConversationPhase.IDLE,
        ConversationPhase.ERROR,
        -> "idle"
    }
    val level = amplitude.coerceIn(0f, 1f)

    AndroidView(
        factory = { webView },
        update = { view ->
            runCatching {
                view.evaluateJavascript(
                    "window.ZaraOrb && (window.ZaraOrb.setState('$stateName'), window.ZaraOrb.setExternalAudio($level, ${level * 0.85f}, ${level * 0.65f}));",
                    null,
                )
            }
        },
        modifier = modifier,
    )
}
