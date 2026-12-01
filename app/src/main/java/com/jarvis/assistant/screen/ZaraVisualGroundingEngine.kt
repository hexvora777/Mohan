package com.jarvis.assistant.screen

import android.graphics.Point
import android.graphics.Rect
import android.util.Log
import com.jarvis.assistant.accessibility.ZaraAccessibilityService
import java.util.Locale

/**
 * ZARA AI — Visual Grounding Engine
 * Fuses Accessibility Node bounds with ML Kit OCR bounding boxes
 * to find the precise screen coordinates for any UI element, icon, or text.
 */
object ZaraVisualGroundingEngine {

    private const val TAG = "ZaraVisualGrounding"

    data class GroundedTarget(
        val query: String,
        val found: Boolean,
        val source: Source,
        val text: String,
        val bounds: Rect,
        val center: Point,
        val confidence: Float
    ) {
        enum class Source {
            ACCESSIBILITY_NODE,
            OCR_TEXT,
            NOT_FOUND
        }
    }

    suspend fun groundTarget(query: String): GroundedTarget {
        val cleanQuery = query.trim().lowercase(Locale.ROOT)
        if (cleanQuery.isBlank()) {
            return notFound(query)
        }

        // Tier 1: Search Accessibility Tree (fastest, most reliable)
        val hierarchy = ZaraAccessibilityService.getStructuredHierarchy(maxElements = 150)
        val a11yMatch = hierarchy.elements.firstOrNull {
            it.id.equals(cleanQuery, ignoreCase = true) ||
            it.resourceId.endsWith("/$cleanQuery", ignoreCase = true) ||
            it.text.equals(cleanQuery, ignoreCase = true) ||
            it.contentDescription.equals(cleanQuery, ignoreCase = true)
        } ?: hierarchy.elements.firstOrNull {
            it.text.lowercase(Locale.ROOT).contains(cleanQuery) ||
            it.contentDescription.lowercase(Locale.ROOT).contains(cleanQuery)
        }

        if (a11yMatch != null) {
            Log.i(TAG, "Grounded '$query' via Accessibility Tree: [${a11yMatch.id}] at ${a11yMatch.center}")
            return GroundedTarget(
                query = query,
                found = true,
                source = GroundedTarget.Source.ACCESSIBILITY_NODE,
                text = a11yMatch.text.ifBlank { a11yMatch.contentDescription },
                bounds = a11yMatch.bounds,
                center = a11yMatch.center,
                confidence = 0.98f
            )
        }

        // Tier 2: Search via Screen Capture + ML Kit OCR
        val bitmap = ZaraScreenCaptureManager.captureScreenBitmap(1500L)
        if (bitmap != null) {
            val ocrResult = ZaraOCRManager.recognizeText(bitmap)
            val ocrMatch = ocrResult.blocks.firstOrNull {
                it.text.equals(cleanQuery, ignoreCase = true)
            } ?: ocrResult.blocks.firstOrNull {
                it.text.lowercase(Locale.ROOT).contains(cleanQuery)
            }

            if (ocrMatch != null) {
                Log.i(TAG, "Grounded '$query' via ML Kit OCR: '${ocrMatch.text}' at ${ocrMatch.center}")
                return GroundedTarget(
                    query = query,
                    found = true,
                    source = GroundedTarget.Source.OCR_TEXT,
                    text = ocrMatch.text,
                    bounds = ocrMatch.bounds,
                    center = ocrMatch.center,
                    confidence = 0.85f
                )
            }
        }

        Log.w(TAG, "Could not ground target '$query' on screen")
        return notFound(query)
    }

    private fun notFound(query: String): GroundedTarget {
        return GroundedTarget(
            query = query,
            found = false,
            source = GroundedTarget.Source.NOT_FOUND,
            text = "",
            bounds = Rect(),
            center = Point(0, 0),
            confidence = 0f
        )
    }
}
