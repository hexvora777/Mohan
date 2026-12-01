package com.jarvis.assistant.mcp

import org.json.JSONArray
import org.json.JSONObject

/**
 * ZARA AI — Standardized MCP Tool Result
 * Conforms to Model Context Protocol (MCP) tool response format.
 */
data class ZaraToolResult(
    val isError: Boolean = false,
    val text: String,
    val data: Map<String, Any> = emptyMap()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("isError", isError)
        val contentArray = JSONArray().apply {
            put(JSONObject().apply {
                put("type", "text")
                put("text", text)
            })
        }
        put("content", contentArray)
        if (data.isNotEmpty()) {
            put("data", JSONObject(data))
        }
    }

    companion object {
        fun success(message: String, data: Map<String, Any> = emptyMap()): ZaraToolResult =
            ZaraToolResult(isError = false, text = message, data = data)

        fun error(message: String, data: Map<String, Any> = emptyMap()): ZaraToolResult =
            ZaraToolResult(isError = true, text = message, data = data)
    }
}
