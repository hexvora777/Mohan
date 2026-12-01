package com.jarvis.assistant.mcp

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * ZARA AI — In-Process MCP Server
 * Conforms to Model Context Protocol specification for AI tool servers.
 * Handles `initialize`, `tools/list`, and `tools/call` JSON-RPC messages.
 */
object ZaraMCPServer {

    private const val TAG = "ZaraMCPServer"
    const val SERVER_NAME = "zara-assistant-mcp-server"
    const val SERVER_VERSION = "1.0.0"

    suspend fun handleJsonRpc(context: Context, requestJson: String): String {
        return try {
            val req = JSONObject(requestJson)
            val id = if (req.has("id")) req.get("id") else null
            val method = req.optString("method", "")
            val params = req.optJSONObject("params") ?: JSONObject()

            val response = JSONObject().apply {
                put("jsonrpc", "2.0")
                if (id != null) put("id", id)
            }

            when (method) {
                "initialize" -> {
                    response.put("result", JSONObject().apply {
                        put("protocolVersion", "2024-11-05")
                        put("serverInfo", JSONObject().apply {
                            put("name", SERVER_NAME)
                            put("version", SERVER_VERSION)
                        })
                        put("capabilities", JSONObject().apply {
                            put("tools", JSONObject())
                        })
                    })
                }

                "tools/list" -> {
                    response.put("result", JSONObject().apply {
                        put("tools", ZaraToolRegistry.listToolsJson())
                    })
                }

                "tools/call" -> {
                    val name = params.optString("name", "")
                    val args = params.optJSONObject("arguments") ?: JSONObject()
                    val result = ZaraToolExecutor.executeTool(context, name, args)
                    response.put("result", result.toJson())
                }

                else -> {
                    response.put("error", JSONObject().apply {
                        put("code", -32601)
                        put("message", "Method '$method' not found")
                    })
                }
            }

            response.toString()
        } catch (e: Exception) {
            Log.e(TAG, "Error handling MCP JSON-RPC: ${e.message}")
            JSONObject().apply {
                put("jsonrpc", "2.0")
                put("error", JSONObject().apply {
                    put("code", -32700)
                    put("message", "Parse error: ${e.message}")
                })
            }.toString()
        }
    }
}
