package com.jarvis.assistant.mcp

import android.content.Context
import android.util.Log
import com.jarvis.assistant.accessibility.ZaraAccessibilityService
import com.jarvis.assistant.action.ZaraActionRouter
import com.jarvis.assistant.keyboard.ZaraKeyboardService
import com.jarvis.assistant.screen.ZaraOCRManager
import com.jarvis.assistant.screen.ZaraScreenCaptureManager
import com.jarvis.assistant.screen.ZaraScreenContext
import org.json.JSONObject

/**
 * ZARA AI — In-Process MCP Tool Executor
 * Dispatches tool execution requests from Gemini Live or MCP clients
 * to the appropriate subsystem.
 */
object ZaraToolExecutor {

    private const val TAG = "ZaraToolExecutor"

    suspend fun executeTool(context: Context, name: String, args: JSONObject): ZaraToolResult {
        Log.i(TAG, "Executing MCP tool '$name' with args: $args")

        return try {
            when (name) {
                // App Tools
                "launch_app" -> {
                    val appName = args.optString("app_name", "")
                    val res = ZaraActionRouter.routeAction(context, "open_app", mapOf("app_name" to appName))
                    ZaraToolResult(isError = !res.success, text = res.messageEnglish, data = res.data)
                }

                // Screen Tools
                "capture_screen" -> {
                    val bitmap = ZaraScreenCaptureManager.captureScreenBitmap(1500L)
                    if (bitmap != null) {
                        ZaraToolResult.success(
                            message = "Captured screen bitmap: ${bitmap.width}x${bitmap.height}",
                            data = mapOf(
                                "width" to bitmap.width,
                                "height" to bitmap.height,
                                "package" to ZaraAccessibilityService.currentPackage.value
                            )
                        )
                    } else {
                        ZaraToolResult.error("Unable to capture screen. Verify Accessibility or Screen Share permissions.")
                    }
                }

                "read_screen_elements" -> {
                    val maxElems = args.optInt("max_elements", 100)
                    val hierarchy = ZaraAccessibilityService.getStructuredHierarchyJson(maxElems)
                    ZaraToolResult.success("Retrieved UI hierarchy", mapOf("hierarchy" to hierarchy))
                }

                "ocr_screen" -> {
                    val bitmap = ZaraScreenCaptureManager.captureScreenBitmap(1500L)
                    if (bitmap != null) {
                        val ocr = ZaraOCRManager.recognizeText(bitmap)
                        ZaraToolResult.success(
                            message = "OCR extracted ${ocr.blocks.size} text blocks",
                            data = mapOf("full_text" to ocr.fullText, "blocks_count" to ocr.blocks.size)
                        )
                    } else {
                        ZaraToolResult.error("Failed to capture screen for OCR")
                    }
                }

                "inspect_screen" -> {
                    val includeOcr = args.optBoolean("include_ocr", false)
                    val screenCtx = ZaraScreenContext.getScreenContextJson(includeOcr)
                    ZaraToolResult.success("Screen context generated", mapOf("context" to screenCtx))
                }

                // Gesture Tools
                "tap" -> {
                    val x = args.optDouble("x", 0.0).toFloat()
                    val y = args.optDouble("y", 0.0).toFloat()
                    val ok = ZaraAccessibilityService.tap(x, y)
                    if (ok) ZaraToolResult.success("Tapped at ($x, $y)")
                    else ZaraToolResult.error("Tap gesture failed at ($x, $y)")
                }

                "double_tap" -> {
                    val x = args.optDouble("x", 0.0).toFloat()
                    val y = args.optDouble("y", 0.0).toFloat()
                    val ok = ZaraAccessibilityService.doubleTap(x, y)
                    if (ok) ZaraToolResult.success("Double-tapped at ($x, $y)")
                    else ZaraToolResult.error("Double-tap failed at ($x, $y)")
                }

                "long_press" -> {
                    val x = args.optDouble("x", 0.0).toFloat()
                    val y = args.optDouble("y", 0.0).toFloat()
                    val duration = args.optLong("duration_ms", 700L)
                    val ok = ZaraAccessibilityService.longPress(x, y, duration)
                    if (ok) ZaraToolResult.success("Long-pressed at ($x, $y) for ${duration}ms")
                    else ZaraToolResult.error("Long-press failed at ($x, $y)")
                }

                "scroll" -> {
                    val dirStr = args.optString("direction", "DOWN").uppercase()
                    val dir = try {
                        ZaraAccessibilityService.ScrollDirection.valueOf(dirStr)
                    } catch (_: Exception) {
                        ZaraAccessibilityService.ScrollDirection.DOWN
                    }
                    val ok = ZaraAccessibilityService.scroll(dir)
                    if (ok) ZaraToolResult.success("Scrolled $dirStr")
                    else ZaraToolResult.error("Scroll failed")
                }

                "swipe" -> {
                    val x1 = args.optDouble("x1", 0.0).toFloat()
                    val y1 = args.optDouble("y1", 0.0).toFloat()
                    val x2 = args.optDouble("x2", 0.0).toFloat()
                    val y2 = args.optDouble("y2", 0.0).toFloat()
                    val duration = args.optLong("duration_ms", 300L)
                    val ok = ZaraAccessibilityService.swipe(x1, y1, x2, y2, duration)
                    if (ok) ZaraToolResult.success("Swiped from ($x1, $y1) to ($x2, $y2)")
                    else ZaraToolResult.error("Swipe failed")
                }

                // Text & Typing Tools
                "type_text" -> {
                    val text = args.optString("text", "")
                    val append = args.optBoolean("append", true)
                    val typed = if (ZaraKeyboardService.isAvailable()) {
                        ZaraKeyboardService.typeText(text, append)
                    } else {
                        ZaraAccessibilityService.typeTextIntoFocused(text, clearFirst = !append)
                    }
                    if (typed) ZaraToolResult.success("Typed text into field")
                    else ZaraToolResult.error("No focused input field available for typing")
                }

                "clear_text" -> {
                    val cleared = if (ZaraKeyboardService.isAvailable()) {
                        ZaraKeyboardService.clearFocusedText()
                    } else {
                        ZaraAccessibilityService.typeTextIntoFocused("", clearFirst = true)
                    }
                    if (cleared) ZaraToolResult.success("Cleared field text")
                    else ZaraToolResult.error("Could not clear text")
                }

                "press_key" -> {
                    val key = args.optString("key", "").lowercase()
                    val ok = when (key) {
                        "back" -> ZaraAccessibilityService.pressBack()
                        "home" -> ZaraAccessibilityService.pressHome()
                        "recents" -> ZaraAccessibilityService.pressRecentApps()
                        "notifications" -> ZaraAccessibilityService.openNotifications()
                        "enter" -> ZaraKeyboardService.sendEnterKey()
                        else -> false
                    }
                    if (ok) ZaraToolResult.success("Pressed key '$key'")
                    else ZaraToolResult.error("Could not press key '$key'")
                }

                // System Tools
                "set_volume" -> {
                    val action = args.optString("action", "set")
                    val pct = if (args.has("percentage")) args.optInt("percentage") else null
                    val res = ZaraActionRouter.routeAction(context, "set_volume", mapOf("action" to action, "percentage" to (pct ?: 50)))
                    ZaraToolResult(isError = !res.success, text = res.messageEnglish)
                }

                "set_flashlight" -> {
                    val enabled = args.optBoolean("enabled", true)
                    val res = ZaraActionRouter.routeAction(context, "set_torch", mapOf("enabled" to enabled))
                    ZaraToolResult(isError = !res.success, text = res.messageEnglish)
                }

                "get_notifications" -> {
                    val res = ZaraActionRouter.routeAction(context, "get_notifications")
                    ZaraToolResult.success(res.messageEnglish)
                }

                "get_device_status" -> {
                    val res = ZaraActionRouter.routeAction(context, "manage_device_control", mapOf("action" to "battery"))
                    ZaraToolResult.success(res.messageEnglish)
                }

                else -> {
                    // Route via 5-tier router
                    val argsMap = mutableMapOf<String, Any>()
                    val keys = args.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        argsMap[k] = args.get(k)
                    }
                    val res = ZaraActionRouter.routeAction(context, name, argsMap)
                    ZaraToolResult(isError = !res.success, text = res.messageEnglish, data = res.data)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error executing MCP tool '$name': ${e.message}")
            ZaraToolResult.error("Execution error: ${e.message}")
        }
    }
}
