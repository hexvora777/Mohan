package com.jarvis.assistant.screen

import com.jarvis.assistant.accessibility.ZaraAccessibilityService
import org.json.JSONArray
import org.json.JSONObject

/**
 * ZARA AI — Multi-modal Screen Context Generator
 * Produces structured JSON screen contexts for Gemini Live WebSocket,
 * Autonomous Task Planner, and in-process MCP tools.
 */
object ZaraScreenContext {

    suspend fun getScreenContextJson(includeOcr: Boolean = false): JSONObject {
        val hierarchy = ZaraAccessibilityService.getStructuredHierarchy(maxElements = 120)
        val reading = ZaraScreenReader.readScreen()

        val root = JSONObject().apply {
            put("package", hierarchy.packageName)
            put("activity", hierarchy.activityName)
            put("app_name", reading.appName)
            put("timestamp", hierarchy.timestamp)
            put("screen_width", hierarchy.screenWidth)
            put("screen_height", hierarchy.screenHeight)
            put("english_summary", reading.englishSummary)
            put("tamil_summary", reading.tamilSummary)
            put("clickable_elements", JSONArray(reading.clickableLabels))
            put("editable_fields", JSONArray(reading.editableFields))
            if (reading.errorSnippets.isNotEmpty()) {
                put("error_alerts", JSONArray(reading.errorSnippets))
            }

            val elementsArray = JSONArray()
            hierarchy.elements.forEach { elem ->
                elementsArray.put(elem.toJson())
            }
            put("elements", elementsArray)
        }

        if (includeOcr) {
            val bitmap = ZaraScreenCaptureManager.captureScreenBitmap(1200L)
            if (bitmap != null) {
                val ocr = ZaraOCRManager.recognizeText(bitmap)
                val ocrArray = JSONArray()
                ocr.blocks.forEach { block ->
                    ocrArray.put(JSONObject().apply {
                        put("text", block.text)
                        put("bounds", JSONArray().apply {
                            put(block.bounds.left)
                            put(block.bounds.top)
                            put(block.bounds.right)
                            put(block.bounds.bottom)
                        })
                        put("center", JSONArray().apply {
                            put(block.center.x)
                            put(block.center.y)
                        })
                    })
                }
                root.put("ocr_blocks", ocrArray)
                root.put("ocr_full_text", ocr.fullText)
            }
        }

        return root
    }
}
