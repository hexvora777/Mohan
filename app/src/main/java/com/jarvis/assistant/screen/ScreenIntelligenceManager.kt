package com.jarvis.assistant.screen

import android.view.accessibility.AccessibilityNodeInfo
import com.jarvis.assistant.automation.accessibility.JarvisAccessibilityService
import com.jarvis.assistant.vision.ScreenCaptureManager
import java.util.Locale

/**
 * ZARA AI v5.8 — Screen Intelligence Engine
 *
 * Extracts accessible on-screen text, identifies interactive UI elements, isolates error banners,
 * and generates conversational screen explanations in Tamil and English while strictly protecting user privacy.
 */
object ScreenIntelligenceManager {

    data class ScreenSummary(
        val packageName: String,
        val appName: String,
        val visibleLabels: List<String>,
        val interactiveElements: List<String>,
        val errorSnippets: List<String>,
        val fullText: String,
        val isVisualProjectionActive: Boolean
    )

    fun captureCurrentScreen(): ScreenSummary? {
        val service = JarvisAccessibilityService.instance ?: return null
        val rootNode = service.rootInActiveWindow ?: return null

        val labels = mutableListOf<String>()
        val interactive = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val textCollector = StringBuilder()

        traverseNode(rootNode, labels, interactive, errors, textCollector)

        val pkg = rootNode.packageName?.toString().orEmpty()
        val appName = resolveAppName(pkg)
        val hasMediaProjection = ScreenCaptureManager.getInstance().isScreenShareActive()

        return ScreenSummary(
            packageName = pkg,
            appName = appName,
            visibleLabels = labels.distinct().take(35),
            interactiveElements = interactive.distinct().take(15),
            errorSnippets = errors.distinct().take(5),
            fullText = textCollector.toString().trim(),
            isVisualProjectionActive = hasMediaProjection
        )
    }

    private fun traverseNode(
        node: AccessibilityNodeInfo?,
        labels: MutableList<String>,
        interactive: MutableList<String>,
        errors: MutableList<String>,
        collector: StringBuilder
    ) {
        node ?: return
        if (!ScreenPrivacyFilter.isNodeSecure(node)) return

        val text = node.text?.toString()?.trim()
        val desc = node.contentDescription?.toString()?.trim()
        val content = if (!text.isNullOrBlank()) text else desc

        if (!content.isNullOrBlank()) {
            val clean = ScreenPrivacyFilter.sanitizeText(content)
            labels.add(clean)
            collector.append(clean).append(" • ")

            // Check if clickable / action button
            if (node.isClickable || node.className?.contains("Button", ignoreCase = true) == true) {
                interactive.add(clean)
            }

            // Check if error banner
            val lower = clean.lowercase(Locale.ROOT)
            if (lower.contains("error") || lower.contains("failed") || lower.contains("exception") ||
                lower.contains("invalid") || lower.contains("incorrect") || lower.contains("not found") ||
                lower.contains("பிழை") || lower.contains("தவறு") || lower.contains("தோல்வி")
            ) {
                errors.add(clean)
            }
        }

        for (i in 0 until node.childCount) {
            traverseNode(node.getChild(i), labels, interactive, errors, collector)
        }
    }

    /**
     * Answers "இந்த screen-ல் என்ன இருக்கு?" / "What is on this screen?"
     */
    fun describeScreenForVoice(isTamil: Boolean): String {
        val summary = captureCurrentScreen() ?: return if (isTamil) {
            "தற்போது திரையில் உள்ள தகவல்களை அணுக முடியவில்லை. Accessibility Service இயக்கப்பட்டுள்ளதா என பார்க்கவும்."
        } else {
            "Unable to access on-screen content. Please ensure Zara Accessibility Service is active."
        }

        val app = summary.appName
        val topLabels = summary.visibleLabels.take(4)
        val actions = summary.interactiveElements.take(3)

        return if (isTamil) {
            val sb = StringBuilder("தற்போது திரையில் $app ஆப் திறக்கப்பட்டுள்ளது. ")
            if (topLabels.isNotEmpty()) {
                sb.append("இதில் காணப்படும் முக்கிய தகவல்கள்: ${topLabels.joinToString(", ")}. ")
            }
            if (actions.isNotEmpty()) {
                sb.append("நீங்கள் கிளிக் செய்யக்கூடிய பட்டன்கள்: ${actions.joinToString(", ")}.")
            }
            sb.toString()
        } else {
            val sb = StringBuilder("Currently viewing $app. ")
            if (topLabels.isNotEmpty()) {
                sb.append("Visible content includes: ${topLabels.joinToString(", ")}. ")
            }
            if (actions.isNotEmpty()) {
                sb.append("Interactive buttons: ${actions.joinToString(", ")}.")
            }
            sb.toString()
        }
    }

    /**
     * Answers "இதில் என்ன error வருகிறது?" / "What error is shown here?"
     */
    fun findErrorOnScreen(isTamil: Boolean): String {
        val summary = captureCurrentScreen() ?: return if (isTamil) {
            "திரையை வாசிக்க முடியவில்லை."
        } else {
            "Could not inspect the active screen."
        }

        if (summary.errorSnippets.isNotEmpty()) {
            val err = summary.errorSnippets.first()
            return if (isTamil) {
                "திரையில் காணப்படும் பிழை செய்தி: '$err'."
            } else {
                "The screen displays the following error: '$err'."
            }
        }

        return if (isTamil) {
            "திரையில் எந்தவித பிழை செய்தியும் (Error message) தெளிவாகத் தெரியவில்லை. அனைத்தும் சாதாரணமாக உள்ளது."
        } else {
            "No visible error messages detected on this screen."
        }
    }

    /**
     * Answers "இந்த app-ல் அடுத்ததாக என்ன செய்ய வேண்டும்?"
     */
    fun suggestNextAction(isTamil: Boolean): String {
        val summary = captureCurrentScreen() ?: return if (isTamil) {
            "திரை தகவல்களை பெற முடியவில்லை."
        } else {
            "Unable to inspect screen."
        }

        val primaryActions = summary.interactiveElements.filter { act ->
            val l = act.lowercase()
            l.contains("next") || l.contains("continue") || l.contains("submit") ||
                    l.contains("confirm") || l.contains("save") || l.contains("ok") ||
                    l.contains("அடுத்து") || l.contains("தொடரவும்") || l.contains("சேமி")
        }

        return if (primaryActions.isNotEmpty()) {
            val act = primaryActions.first()
            if (isTamil) "அடுத்ததாக '${act}' பட்டனை கிளிக் செய்ய பரிந்துரைக்கிறேன்."
            else "I suggest tapping the '$act' button to proceed."
        } else {
            if (isTamil) "திரையில் கிடைக்கும் தெரிவுகள்: ${summary.interactiveElements.take(3).joinToString(", ")}."
            else "Available choices on screen: ${summary.interactiveElements.take(3).joinToString(", ")}."
        }
    }

    private fun resolveAppName(pkg: String): String {
        return when {
            pkg.contains("whatsapp") -> "WhatsApp"
            pkg.contains("youtube") -> "YouTube"
            pkg.contains("chrome") -> "Google Chrome"
            pkg.contains("gm") || pkg.contains("email") -> "Gmail"
            pkg.contains("messaging") -> "Messages"
            pkg.contains("dialer") -> "Phone"
            pkg.contains("settings") -> "Settings"
            pkg.contains("instagram") -> "Instagram"
            pkg.contains("telegram") -> "Telegram"
            pkg.isBlank() -> "Screen"
            else -> pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }
        }
    }
}
