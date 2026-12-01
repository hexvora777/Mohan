package com.jarvis.assistant.mcp

import org.json.JSONArray
import org.json.JSONObject

/**
 * ZARA AI — In-Process MCP Tool Registry
 * Exposes standardized typed JSON schemas for all Assistant tools
 * conforming to Model Context Protocol specification.
 */
object ZaraToolRegistry {

    data class ToolSchema(
        val name: String,
        val description: String,
        val inputSchema: JSONObject
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("name", name)
            put("description", description)
            put("inputSchema", inputSchema)
        }
    }

    private val toolCatalog = mutableMapOf<String, ToolSchema>()

    init {
        registerTools()
    }

    private fun registerTools() {
        // App Tools
        register(
            name = "launch_app",
            description = "Opens an installed Android app or target package.",
            properties = mapOf("app_name" to prop("string", "Name or package of the application to launch")),
            required = listOf("app_name")
        )

        // Screen Tools
        register(
            name = "capture_screen",
            description = "Captures current display bitmap and returns dimensions, foreground app, and active status.",
            properties = emptyMap()
        )
        register(
            name = "read_screen_elements",
            description = "Reads active accessibility UI hierarchy tree into structured JSON elements.",
            properties = mapOf("max_elements" to prop("integer", "Maximum number of elements to return (default 100)"))
        )
        register(
            name = "ocr_screen",
            description = "Performs on-device Google ML Kit OCR text recognition on the current screen.",
            properties = emptyMap()
        )
        register(
            name = "inspect_screen",
            description = "Produces a multi-modal screen context payload with accessibility nodes, OCR blocks, and conversational summaries.",
            properties = mapOf("include_ocr" to prop("boolean", "Whether to run OCR text recognition alongside tree traversal"))
        )

        // Gesture Tools
        register(
            name = "tap",
            description = "Executes a touch tap at screen coordinate (x, y).",
            properties = mapOf(
                "x" to prop("number", "X pixel coordinate"),
                "y" to prop("number", "Y pixel coordinate")
            ),
            required = listOf("x", "y")
        )
        register(
            name = "double_tap",
            description = "Executes a double-tap gesture at screen coordinate (x, y).",
            properties = mapOf(
                "x" to prop("number", "X pixel coordinate"),
                "y" to prop("number", "Y pixel coordinate")
            ),
            required = listOf("x", "y")
        )
        register(
            name = "long_press",
            description = "Executes a long-press touch at coordinate (x, y).",
            properties = mapOf(
                "x" to prop("number", "X pixel coordinate"),
                "y" to prop("number", "Y pixel coordinate"),
                "duration_ms" to prop("integer", "Duration in milliseconds (default 700ms)")
            ),
            required = listOf("x", "y")
        )
        register(
            name = "scroll",
            description = "Performs vertical or horizontal scrolling.",
            properties = mapOf(
                "direction" to prop("string", "Direction: 'UP', 'DOWN', 'LEFT', or 'RIGHT'"),
                "distance" to prop("string", "Distance: 'SMALL', 'MEDIUM', or 'LARGE'")
            ),
            required = listOf("direction")
        )
        register(
            name = "swipe",
            description = "Performs a smooth swipe from (x1, y1) to (x2, y2).",
            properties = mapOf(
                "x1" to prop("number", "Start X"),
                "y1" to prop("number", "Start Y"),
                "x2" to prop("number", "End X"),
                "y2" to prop("number", "End Y"),
                "duration_ms" to prop("integer", "Duration in ms (default 300ms)")
            ),
            required = listOf("x1", "y1", "x2", "y2")
        )

        // Text & Typing Tools
        register(
            name = "type_text",
            description = "Types text directly into the focused input field via IME or Accessibility.",
            properties = mapOf(
                "text" to prop("string", "Text string to type"),
                "append" to prop("boolean", "Whether to append to existing text or overwrite")
            ),
            required = listOf("text")
        )
        register(
            name = "clear_text",
            description = "Clears all text in the currently focused input field.",
            properties = emptyMap()
        )
        register(
            name = "press_key",
            description = "Presses a key or navigation action: 'back', 'home', 'recents', 'enter', 'notifications'.",
            properties = mapOf("key" to prop("string", "Key action name")),
            required = listOf("key")
        )

        // System & Device Tools
        register(
            name = "set_volume",
            description = "Adjusts device media volume percent or direction.",
            properties = mapOf(
                "action" to prop("string", "'set', 'increase', or 'decrease'"),
                "percentage" to prop("integer", "Target percent (0-100) if action is 'set'")
            ),
            required = listOf("action")
        )
        register(
            name = "set_flashlight",
            description = "Turns device flashlight/torch on or off.",
            properties = mapOf("enabled" to prop("boolean", "True to turn on, false to turn off")),
            required = listOf("enabled")
        )
        register(
            name = "get_notifications",
            description = "Retrieves active device notification summaries.",
            properties = emptyMap()
        )
        register(
            name = "get_device_status",
            description = "Retrieves device battery level, charging state, network connectivity, and storage.",
            properties = emptyMap()
        )
    }

    private fun register(
        name: String,
        description: String,
        properties: Map<String, JSONObject>,
        required: List<String> = emptyList()
    ) {
        val propsObj = JSONObject()
        properties.forEach { (k, v) -> propsObj.put(k, v) }

        val schema = JSONObject().apply {
            put("type", "object")
            put("properties", propsObj)
            if (required.isNotEmpty()) {
                put("required", JSONArray(required))
            }
        }

        toolCatalog[name] = ToolSchema(name, description, schema)
    }

    private fun prop(type: String, desc: String): JSONObject {
        return JSONObject().apply {
            put("type", type)
            put("description", desc)
        }
    }

    fun listTools(): List<ToolSchema> = toolCatalog.values.toList()

    fun listToolsJson(): JSONArray {
        val array = JSONArray()
        toolCatalog.values.forEach { array.put(it.toJson()) }
        return array
    }

    fun getTool(name: String): ToolSchema? = toolCatalog[name]
}
