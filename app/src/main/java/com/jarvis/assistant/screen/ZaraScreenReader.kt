package com.jarvis.assistant.screen

import android.content.Context
import com.jarvis.assistant.accessibility.ZaraAccessibilityService
import java.util.Locale

/**
 * ZARA AI — Screen Reader
 * Converts screen hierarchy and OCR detections into human-like descriptions
 * in both Tamil and English, highlighting buttons, titles, errors, and input boxes.
 */
object ZaraScreenReader {

    data class ScreenReading(
        val appName: String,
        val packageName: String,
        val mainTitle: String,
        val clickableLabels: List<String>,
        val editableFields: List<String>,
        val errorSnippets: List<String>,
        val englishSummary: String,
        val tamilSummary: String
    )

    suspend fun readScreen(context: Context? = null): ScreenReading {
        val hierarchy = ZaraAccessibilityService.getStructuredHierarchy(maxElements = 100)
        val pkg = hierarchy.packageName
        val appName = resolveAppName(pkg)

        val clickable = mutableListOf<String>()
        val editable = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val allLabels = mutableListOf<String>()

        for (elem in hierarchy.elements) {
            val label = elem.text.ifBlank { elem.contentDescription }
            if (label.isNotBlank()) {
                val sanitized = ScreenPrivacyFilter.sanitizeText(label)
                allLabels.add(sanitized)

                if (elem.isClickable || elem.type == "Button") {
                    clickable.add(sanitized)
                }
                if (elem.isEditable || elem.type == "EditText") {
                    editable.add(sanitized)
                }

                val lower = sanitized.lowercase(Locale.ROOT)
                if (lower.contains("error") || lower.contains("failed") || lower.contains("invalid") ||
                    lower.contains("warning") || lower.contains("பிழை") || lower.contains("தோல்வி")) {
                    errors.add(sanitized)
                }
            }
        }

        val mainTitle = allLabels.firstOrNull() ?: appName

        // English synthesis
        val enSummary = buildString {
            append("You are currently on $appName.")
            if (errors.isNotEmpty()) {
                append(" Notice: There is an alert on screen: \"${errors.first()}\".")
            }
            if (editable.isNotEmpty()) {
                append(" There is an input field for \"${editable.first()}\".")
            }
            if (clickable.isNotEmpty()) {
                val topActions = clickable.distinct().take(4).joinToString(", ")
                append(" Available options include $topActions.")
            }
        }

        // Tamil synthesis
        val taSummary = buildString {
            append("தற்போது $appName செயலியில் உள்ளீர்கள்.")
            if (errors.isNotEmpty()) {
                append(" திரையில் ஒரு எச்சரிக்கை செய்தி உள்ளது: \"${errors.first()}\".")
            }
            if (editable.isNotEmpty()) {
                append(" \"${editable.first()}\" உள்ளிடுவதற்கான இடம் உள்ளது.")
            }
            if (clickable.isNotEmpty()) {
                val topActions = clickable.distinct().take(3).joinToString(", ")
                append(" $topActions போன்ற விருப்பங்கள் உள்ளன.")
            }
        }

        return ScreenReading(
            appName = appName,
            packageName = pkg,
            mainTitle = mainTitle,
            clickableLabels = clickable.distinct().take(10),
            editableFields = editable.distinct().take(5),
            errorSnippets = errors.distinct().take(3),
            englishSummary = enSummary,
            tamilSummary = taSummary
        )
    }

    private fun resolveAppName(packageName: String): String {
        return when {
            packageName.contains("whatsapp") -> "WhatsApp"
            packageName.contains("youtube") -> "YouTube"
            packageName.contains("chrome") -> "Google Chrome"
            packageName.contains("spotify") -> "Spotify"
            packageName.contains("instagram") -> "Instagram"
            packageName.contains("telegram") -> "Telegram"
            packageName.contains("settings") -> "Settings"
            packageName.contains("camera") -> "Camera"
            packageName.contains("gallery") || packageName.contains("photos") -> "Photos"
            packageName.contains("dialer") || packageName.contains("phone") -> "Phone"
            packageName.contains("contacts") -> "Contacts"
            packageName.contains("mms") || packageName.contains("messaging") -> "Messages"
            packageName.isNotBlank() -> packageName.substringAfterLast('.').replaceFirstChar { it.uppercase() }
            else -> "Screen"
        }
    }
}
