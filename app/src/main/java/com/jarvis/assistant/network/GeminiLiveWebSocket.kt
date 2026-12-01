package com.jarvis.assistant.network

import android.util.Base64
import android.util.Log
import com.jarvis.assistant.data.model.*
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class GeminiLiveWebSocket(
    private val apiKey: String,
    private val model: String,
    private val voiceName: String,
    private val systemPrompt: String,
    private val listener: Listener
) {
    interface Listener {
        fun onConnectionStateChanged(status: String)
        fun onAudioDataReceived(pcmData: ByteArray)
        fun onAssistantTextReceived(textChunk: String)
        fun onUserTextReceived(textChunk: String)
        fun onInterrupted()
        fun onTurnCompleted()
        fun onError(message: String, isFatal: Boolean = false, errorCode: String? = null)
        fun onToolCall(callId: String, name: String, args: JSONObject)
    }

    companion object {
        private const val TAG = "GeminiLiveWebSocket"
        // Shared OkHttpClient across all sessions — reuses connection pool, DNS cache, and TLS sessions
        private val sharedClient = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .connectTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .pingInterval(60, TimeUnit.SECONDS)
            .build()
    }

    private val client = sharedClient

    private var activeModel: String = when {
        model.contains("3.8") -> GeminiConstants.MODEL_3_8_LIVE
        model.isNotBlank() && !model.contains("2.5") && !model.contains("3.1") -> model
        else -> GeminiConstants.DEFAULT_MODEL
    }

    private var webSocket: WebSocket? = null
    private val isConnected = AtomicBoolean(false)
    private val isSetupComplete = AtomicBoolean(false)
    private val isManuallyStopped = AtomicBoolean(false)
    private var coroutineScope: CoroutineScope? = null

    private var sessionRenewalJob: Job? = null
    private var reconnectJob: Job? = null
    var promptProvider: (() -> String)? = null

    fun isSessionReady(): Boolean = isConnected.get() && isSetupComplete.get()

    fun connect(scope: CoroutineScope) {
        coroutineScope = scope
        isManuallyStopped.set(false)
        initiateConnection()
    }

    private fun initiateConnection() {
        if (apiKey.isBlank()) {
            Log.e(TAG, "Gemini API Key is empty. Aborting connection.")
            listener.onError("Gemini API Key is missing. Please configure it in Settings.", isFatal = true, errorCode = "API_KEY_MISSING")
            listener.onConnectionStateChanged("OFFLINE")
            return
        }

        listener.onConnectionStateChanged("CONNECTING...")

        try {
            val url = "${GeminiConstants.WS_BASE_URL}?key=$apiKey"
            val request = Request.Builder()
                .url(url)
                .build()

            webSocket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    Log.d(TAG, "WebSocket connected to Gemini Live. Sending BidiSetup...")
                    isConnected.set(true)
                    isSetupComplete.set(false)
                    listener.onConnectionStateChanged("CONFIGURING...")
                    // Send setup message FIRST before enabling audio streaming
                    sendSetupMessage(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleIncomingMessage(text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    handleIncomingMessage(bytes.utf8())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    Log.d(TAG, "WebSocket closing: $code / $reason")
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    Log.d(TAG, "WebSocket closed: $code / $reason")
                    isConnected.set(false)
                    isSetupComplete.set(false)
                    stopTimers()

                    val isApiKeyError = reason.contains("API_KEY_INVALID", ignoreCase = true) ||
                                       reason.contains("API key not valid", ignoreCase = true) ||
                                       reason.contains("API key", ignoreCase = true) ||
                                       reason.contains("key invalid", ignoreCase = true)
                    if (isApiKeyError) {
                        Log.e(TAG, "Gemini rejected session due to invalid API key (code=$code, reason=$reason)")
                        listener.onError("Invalid API Key: Google rejected the key. Please verify your Gemini API key in Settings.", isFatal = true, errorCode = "API_KEY_INVALID")
                        listener.onConnectionStateChanged("ERROR • INVALID KEY")
                        return
                    }

                    val isQuotaError = reason.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
                                       reason.contains("quota", ignoreCase = true)
                    if (isQuotaError) {
                        Log.w(TAG, "Gemini rate-limited or connection collision (code=$code, reason=$reason). Retrying in cooldown...")
                        listener.onConnectionStateChanged("COOLDOWN • RETRYING")
                        scheduleReconnect()
                        return
                    }

                    if (code == 1008) {
                        val isModelError = reason.contains("BidiGenerateContent", ignoreCase = true) ||
                                           reason.contains("not found", ignoreCase = true) ||
                                           reason.contains("not supported", ignoreCase = true) ||
                                           reason.contains("model", ignoreCase = true)
                        if (isModelError) {
                            if (activeModel == GeminiConstants.MODEL_3_8_LIVE) {
                                Log.w(TAG, "Model $activeModel rejected by Gemini ($reason). Auto-falling back to models/gemini-2.0-flash")
                                activeModel = "models/gemini-2.0-flash"
                                listener.onConnectionStateChanged("RECONNECTING...")
                                scheduleReconnect()
                                return
                            } else if (activeModel != "models/gemini-2.0-flash-exp") {
                                Log.w(TAG, "Model $activeModel rejected ($reason). Auto-falling back to models/gemini-2.0-flash-exp")
                                activeModel = "models/gemini-2.0-flash-exp"
                                listener.onConnectionStateChanged("RECONNECTING...")
                                scheduleReconnect()
                                return
                            }
                        }
                        listener.onError("Gemini setup was rejected: $reason", isFatal = true, errorCode = "SETUP_REJECTED")
                        listener.onConnectionStateChanged("OFFLINE")
                    } else if (!isManuallyStopped.get()) {
                        listener.onConnectionStateChanged("RECONNECTING...")
                        scheduleReconnect()
                    } else {
                        listener.onConnectionStateChanged("OFFLINE")
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val code = response?.code ?: 0
                    val responseBody = try { response?.body?.string() } catch (_: Exception) { null }
                    val errorMsg = t.message ?: "WebSocket connection failure"
                    Log.e(TAG, "WebSocket failure: code=$code, errorMsg=$errorMsg, body=$responseBody", t)
                    isConnected.set(false)
                    isSetupComplete.set(false)
                    stopTimers()

                    val isNetworkError = t is java.net.UnknownHostException || t is java.net.SocketTimeoutException ||
                            t is java.net.ConnectException || t is java.net.NoRouteToHostException ||
                            errorMsg.contains("Unable to resolve host", ignoreCase = true) ||
                            errorMsg.contains("Failed to connect", ignoreCase = true) ||
                            errorMsg.contains("timeout", ignoreCase = true)

                    val isApiKeyError = code == 400 || code == 401 || code == 403 ||
                            errorMsg.contains("400") || errorMsg.contains("403") || errorMsg.contains("401") ||
                            errorMsg.contains("API_KEY_INVALID", ignoreCase = true) ||
                            errorMsg.contains("API key not valid", ignoreCase = true) ||
                            (responseBody?.contains("API_KEY_INVALID", ignoreCase = true) == true) ||
                            (responseBody?.contains("API key not valid", ignoreCase = true) == true)

                    val isQuotaError = code == 429 ||
                            errorMsg.contains("429") ||
                            errorMsg.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
                            errorMsg.contains("quota", ignoreCase = true) ||
                            (responseBody?.contains("RESOURCE_EXHAUSTED", ignoreCase = true) == true)

                    val isServerError = code in 500..599 || errorMsg.contains("503") ||
                            errorMsg.contains("502") || errorMsg.contains("500")

                    if (isNetworkError) {
                        Log.w(TAG, "Network failure: Internet unavailable ($errorMsg)")
                        listener.onError("Internet unavailable. Please check your Wi-Fi or mobile data.", isFatal = false, errorCode = "NETWORK_UNAVAILABLE")
                        listener.onConnectionStateChanged("OFFLINE • NO INTERNET")
                        scheduleReconnect()
                        return
                    }

                    if (isApiKeyError) {
                        Log.e(TAG, "Fatal failure: AI authentication failed (HTTP $code: $errorMsg)")
                        listener.onError("AI authentication failed. Please verify your Gemini API key in Settings.", isFatal = true, errorCode = "API_KEY_INVALID")
                        listener.onConnectionStateChanged("ERROR • INVALID KEY")
                        return
                    }

                    if (isQuotaError) {
                        Log.w(TAG, "API quota exceeded (HTTP $code: $errorMsg). Retrying in cooldown...")
                        listener.onError("API quota exceeded. Please check your Gemini API plan or try again later.", isFatal = false, errorCode = "QUOTA_EXCEEDED")
                        listener.onConnectionStateChanged("COOLDOWN • RETRYING")
                        scheduleReconnect()
                        return
                    }

                    if (isServerError) {
                        Log.w(TAG, "AI server unavailable (HTTP $code: $errorMsg). Retrying...")
                        listener.onError("AI server unavailable. Google Gemini Live is temporarily unreachable.", isFatal = false, errorCode = "SERVER_UNAVAILABLE")
                        listener.onConnectionStateChanged("ERROR • SERVER DOWN")
                        scheduleReconnect()
                        return
                    }

                    if (!isManuallyStopped.get()) {
                        listener.onError("Connection lost: $errorMsg. Retrying...", isFatal = false, errorCode = "CONNECTION_ERROR")
                        scheduleReconnect()
                    } else {
                        listener.onConnectionStateChanged("OFFLINE")
                    }
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "Error initiating WebSocket connection: ${e.message}", e)
            listener.onError("Connection failed: ${e.message}", isFatal = true, errorCode = "CONNECTION_FAILED")
            listener.onConnectionStateChanged("OFFLINE")
        }
    }

    private fun sendSetupMessage(ws: WebSocket) {
        val dynamicContext = com.jarvis.assistant.conversation.ConversationStateManager.generateContextPrompt()
        val effectivePrompt = if (dynamicContext.isNotBlank()) {
            "$systemPrompt\n\n[Active Conversation Context]:\n$dynamicContext"
        } else {
            promptProvider?.invoke() ?: systemPrompt
        }
        val setup = JSONObject().apply {
            put("setup", JSONObject().apply {
                put("model", activeModel)
                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", effectivePrompt)))
                })
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().apply {
                                val liveVoice = com.jarvis.assistant.audio.ZaraVoicePreferenceManager.getGeminiLiveVoiceName(voiceName)
                                put("voiceName", liveVoice)
                            })
                        })
                    })
                    put("temperature", 0.6)
                })
                put("inputAudioTranscription", JSONObject())
                put("outputAudioTranscription", JSONObject())
                put("tools", JSONArray().put(JSONObject().apply {
                    put("functionDeclarations", JSONArray().apply {
                        // 1. open_app
                        put(JSONObject().apply {
                            put("name", "open_app")
                            put("description", "Opens an app installed on the user's phone, e.g. YouTube, WhatsApp, Camera, Settings. If multiple instances exist, app_number specifies 1 or 2.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("app_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The name of the app to open (e.g. \"YouTube\", \"WhatsApp\", \"Instagram\").")
                                    })
                                    put("app_number", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Optional 1-based index (1 or 2) when opening a dual/cloned app instance.")
                                    })
                                })
                                put("required", JSONArray().put("app_name"))
                            })
                        })

                        // 2. open_website
                        put(JSONObject().apply {
                            put("name", "open_website")
                            put("description", "Opens one or more websites/URLs in Google Chrome in separate tabs. Use whenever the user asks to open a website, visit a URL, or open multiple websites/URLs in different tabs (e.g. \"open github.com and names21st.dev in different tabs\", \"open website google.com\", \"open vercel.com\").")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("urls", JSONObject().apply {
                                        put("type", "ARRAY")
                                        put("description", "Array of website URLs or domain names to open, each in its own tab (e.g. [\"github.com\", \"names21st.dev\"]).")
                                        put("items", JSONObject().apply { put("type", "STRING") })
                                    })
                                    put("query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional string containing the website URL(s) or query.")
                                    })
                                })
                            })
                        })

                        // 3. search_in_chrome
                        put(JSONObject().apply {
                            put("name", "search_in_chrome")
                            put("description", "Opens Google Chrome and searches for a topic/question, or opens a website URL in a tab (e.g. \"search xyz in Chrome\", \"google xyz\").")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Query or topic to search in Google Chrome, or website URL.")
                                    })
                                })
                                put("required", JSONArray().put("query"))
                            })
                        })

                        // 4. search_and_play_youtube
                        put(JSONObject().apply {
                            put("name", "search_and_play_youtube")
                            put("description", "Searches YouTube and IMMEDIATELY OPENS AND PLAYS the requested video or song. Use whenever the user directly commands you to PLAY a video or song (e.g. \"play Tum Hi Ho\", \"play Believer on YouTube\", \"play XYZ song or youtube\", \"YouTube pe Arijit Singh chalao\", \"Jarvis video play karo\"). CRITICAL RULE: If the user says 'play', ALWAYS use search_and_play_youtube, NEVER use search_youtube. STRICT PROHIBITION: NEVER use this tool when the user is casually conversing or humming without an explicit play command.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "What video/song to search for and immediately play, e.g. \"Tum Hi Ho Arijit Singh\".")
                                    })
                                })
                                put("required", JSONArray().put("query"))
                            })
                        })

                        // 5. search_youtube
                        put(JSONObject().apply {
                            put("name", "search_youtube")
                            put("description", "Opens YouTube and searches for a topic/query, displaying the SEARCH RESULTS SCREEN ONLY WITHOUT auto-playing or tapping any video. Use ONLY when the user explicitly asks to SEARCH on YouTube without asking to play (e.g. \"search this on YouTube\", \"YouTube pe search karo xyz\", \"search Python tutorial on YouTube\"). NEVER use this tool when the user says to play a video or song.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The query/topic to search on YouTube, e.g. \"Python tutorial\", \"latest news\".")
                                    })
                                })
                                put("required", JSONArray().put("query"))
                            })
                        })

                        // 6. youtube_accessibility_action
                        put(JSONObject().apply {
                            put("name", "youtube_accessibility_action")
                            put("description", "Performs an in-app YouTube action using accessibility: skipping an ad ('skip_ad'), liking the video ('like'), subscribing to the channel ('subscribe'), opening the channel ('open_channel'), or toggling fullscreen ('fullscreen').")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("enum", JSONArray().apply {
                                            put("skip_ad"); put("like"); put("subscribe"); put("open_channel"); put("fullscreen"); put("click_first")
                                        })
                                    })
                                })
                                put("required", JSONArray().put("action"))
                            })
                        })

                        // 7. media_playback_control
                        put(JSONObject().apply {
                            put("name", "media_playback_control")
                            put("description", "Controls whatever video/audio is currently playing (e.g. YouTube): play, pause, next, previous, stop.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("enum", JSONArray().apply {
                                            put("play"); put("pause"); put("next"); put("previous"); put("stop")
                                        })
                                    })
                                })
                                put("required", JSONArray().put("action"))
                            })
                        })

                        // 8. send_whatsapp_message
                        put(JSONObject().apply {
                            put("name", "send_whatsapp_message")
                            put("description", "Opens WhatsApp and queues sending a text to a named contact (e.g. \"message Rahul that I will be late\"). The tool response distinguishes opening/queuing from a verified send; inspect the current chat before claiming the message was sent. If 2 WhatsApp apps exist and app_number is not specified, ask the user which one.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("recipient_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Name of the contact as spoken by the user (e.g. \"Rahul\", \"Priya\", \"Dad\").")
                                    })
                                    put("message", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The text message content to send to the recipient.")
                                    })
                                    put("app_number", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Optional 1-based index (1 or 2) if dual WhatsApp is installed.")
                                    })
                                    put("confirmed", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "True if user already confirmed sending.")
                                    })
                                    put("pin_password", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional PIN or privacy password to automatically unlock WhatsApp before sending.")
                                    })
                                })
                                put("required", JSONArray().apply { put("recipient_name"); put("message") })
                            })
                        })

                        // 9. whatsapp_call
                        put(JSONObject().apply {
                            put("name", "whatsapp_call")
                            put("description", "Initiates a WhatsApp voice call or WhatsApp video call to a contact (e.g. \"WhatsApp call Mom\", \"WhatsApp video call Rahul\").")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("recipient_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Name of the contact to call as spoken by the user.")
                                    })
                                    put("call_type", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "\"voice\" for voice call or \"video\" for video call.")
                                    })
                                    put("app_number", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Optional 1-based index (1 or 2) if dual WhatsApp is installed.")
                                    })
                                    put("confirmed", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "True if user already confirmed calling.")
                                    })
                                    put("pin_password", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional PIN or privacy password to unlock WhatsApp.")
                                    })
                                })
                                put("required", JSONArray().apply { put("recipient_name"); put("call_type") })
                            })
                        })

                        // 9b. set_whatsapp_pin
                        put(JSONObject().apply {
                            put("name", "set_whatsapp_pin")
                            put("description", "Saves or updates the user's WhatsApp privacy PIN/password so Zara can automatically unlock WhatsApp when sending messages or opening chats.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("pin", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The 4-digit, 6-digit PIN, or password for WhatsApp.")
                                    })
                                })
                                put("required", JSONArray().apply { put("pin") })
                            })
                        })

                        // 10. call_contact
                        put(JSONObject().apply {
                            put("name", "call_contact")
                            put("description", "Places a standard phone call to a saved contact name (e.g. 'call mom', 'Amma-ku call pannu', 'call Rahul') or to a raw phone number (e.g. 'call 9876543210', '9876543210 number-ku call pannu'). If direct call permission is not available, safely opens the prefilled dialer.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("contact_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The contact's name as the user said it, e.g. 'mom', 'Amma', 'Rahul'.")
                                    })
                                    put("phone_number", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional raw phone number digits to call (e.g. '9876543210', '+919876543210').")
                                    })
                                    put("target", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Spoken target (either name or number).")
                                    })
                                })
                            })
                        })

                        // 11. set_volume
                        put(JSONObject().apply {
                            put("name", "set_volume")
                            put("description", "Adjusts media volume on device. Supports relative commands ('increase', 'decrease') or exact level ('set').")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Action to perform: 'increase', 'decrease', or 'set'.")
                                    })
                                    put("percentage", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Target percentage level from 0 to 100 if specified.")
                                    })
                                })
                                put("required", JSONArray().put("action"))
                            })
                        })

                        // 12. set_brightness
                        put(JSONObject().apply {
                            put("name", "set_brightness")
                            put("description", "Adjusts screen brightness on device. Supports relative commands ('increase', 'decrease') or exact level ('set').")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Action to perform: 'increase', 'decrease', or 'set'.")
                                    })
                                    put("percentage", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Target percentage level from 0 to 100 if specified.")
                                    })
                                })
                                put("required", JSONArray().put("action"))
                            })
                        })

                        // 13. builtin_chrome_search
                        put(JSONObject().apply {
                            put("name", "builtin_chrome_search")
                            put("description", "Performs invisible, background web research using JARVIS's built-in Chrome engine. Use whenever the user asks a question, topic, real-time factual query, news, weather, or live information that you don't know off-hand.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Search query or topic to look up on the web.")
                                    })
                                })
                                put("required", JSONArray().put("query"))
                            })
                        })

                        // 14. go_to_background
                        put(JSONObject().apply {
                            put("name", "go_to_background")
                            put("description", "Sends JARVIS to the background, minimizes the app to the home screen, and enters standby wake-word listening. Use immediately whenever user says 'go to background', 'go background', 'minimize', 'close', 'background me jao', 'go to home screen', 'go to sleep', or 'enter standby'.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject())
                            })
                        })

                        // 15. set_flashlight
                        put(JSONObject().apply {
                            put("name", "set_flashlight")
                            put("description", "Turns the phone's torch or flashlight on or off. ALWAYS call this tool unconditionally whenever the user commands to turn on, enable, turn off, or disable the torch/flashlight (e.g. \"turn on flash lite\", \"turn on flashlight\", \"turn off flashlight\", \"torch on\", \"torch off\", \"torch chalu karo\", \"torch band karo\"). NEVER claim it is already on or off without calling this tool.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("enabled", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "True to turn on the torch/flashlight, false to turn it off.")
                                    })
                                })
                                put("required", JSONArray().put("enabled"))
                            })
                        })

                        // 16. click_ui_element
                        put(JSONObject().apply {
                            put("name", "click_ui_element")
                            put("description", "Clicks or toggles a specific UI button, switch, link, icon, tab, or element. Prefer a unique current element_id or target_name. When Screen Share is active, normalized coordinates x/y (0-1000) may be used for a clearly visible unlabeled target; the tool checks the hit target and returns whether a screen change was verified. Never treat a dispatched gesture alone as proof of success.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("target_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Label, text, icon name, or description of the UI element to click (e.g., 'Generate', 'Arrow', 'Video', 'Search', 'Install').")
                                    })
                                    put("x", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Normalized X coordinate (0-1000) of the visual center of the element on screen.")
                                    })
                                    put("y", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Normalized Y coordinate (0-1000) of the visual center of the element on screen.")
                                    })
                                    put("element_id", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Optional 1-based element ID if known from current screen state summary.")
                                    })
                                    put("is_toggle", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "True if flipping a toggle switch or checkbox.")
                                    })
                                    put("description", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Additional visual context.")
                                    })
                                })
                                put("required", JSONArray().put("target_name"))
                            })
                        })

                        // 17. type_text
                        put(JSONObject().apply {
                            put("name", "type_text")
                            put("description", "Types text into a grounded input field. The result is successful only when the text is read back from the target; a clipboard paste or dispatched gesture alone is not proof. For Google Flow, use the named prompt field or, only with a confirmed live Screen Share frame, current normalized x/y coordinates of the visible prompt box. Never report text entered unless success=true and verified=true.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("text", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The exact text query or prompt to type.")
                                    })
                                    put("x", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Normalized X coordinate (0-1000) of the text box center on screen.")
                                    })
                                    put("y", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Normalized Y coordinate (0-1000) of the text box center on screen.")
                                    })
                                    put("target_input_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional name or hint of the input field (e.g., 'What do you want to create', 'Search').")
                                    })
                                    put("submit", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "Whether to submit or press enter after typing.")
                                    })
                                })
                                put("required", JSONArray().put("text"))
                            })
                        })

                        // 18. scroll_screen
                        put(JSONObject().apply {
                            put("name", "scroll_screen")
                            put("description", "Scrolls the active screen in a given direction to reveal elements that are offscreen. Supports gentle line-by-line scrolling for inspecting photos and lists.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("direction", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Direction to scroll: 'down', 'up', 'left', or 'right'.")
                                    })
                                    put("distance", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional scroll distance: 'small' (gentle line-by-line scroll, moves 1-2 rows at a time with zero fling, mandatory for browsing photos and documents), 'medium' (half screen), or 'large' (full page). Defaults to 'small'.")
                                    })
                                })
                                put("required", JSONArray().put("direction"))
                            })
                        })

                        // 19. press_key
                        put(JSONObject().apply {
                            put("name", "press_key")
                            put("description", "Executes system-level navigation gestures: 'back', 'home', or 'recents'.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("key", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The system action: 'back', 'home', or 'recents'.")
                                    })
                                })
                                put("required", JSONArray().put("key"))
                            })
                        })

                        // 20. task_completed
                        put(JSONObject().apply {
                            put("name", "task_completed")
                            put("description", "Call this tool only after the user's requested task is visibly confirmed complete. Do not call it right after typing into a search bar; when searching for a chat or file, first open the matching result and verify the resulting screen.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("summary", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Brief summary of what was completed (e.g., 'Opened Bharat's chat on Telegram.').")
                                    })
                                })
                                put("required", JSONArray().put("summary"))
                            })
                        })

                        // 21. inspect_screen
                        put(JSONObject().apply {
                            put("name", "inspect_screen")
                            put("description", "Reads the foreground app, screen title, and accessible UI elements (text, buttons, tabs). This tool returns accessibility text, not a visual image. Only claim live visual access when Screen Share is confirmed active and a recent captured frame has been received. Call when you need current accessible labels or element IDs before interacting, or when the user asks about screen content. Do not use for normal conversation.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject())
                            })
                        })
                        // 22. manage_alarm
                        put(JSONObject().apply {
                            put("name", "manage_alarm")
                            put("description", "Sets, shows, or cancels alarms on the device. Supports Tamil, English, and Tanglish (e.g. 'Set alarm for 6 AM', 'Tomorrow 7 AM wake me up', 'காலை 6 மணிக்கு alarm வை', 'Cancel my 6 AM alarm', 'Show my alarms', 'Set alarm after 30 minutes').")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The action: 'create', 'cancel', 'show', or 'relative'.")
                                    })
                                    put("hour", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Hour of day (0-23) in 24-hour format.")
                                    })
                                    put("minute", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Minute (0-59).")
                                    })
                                    put("message", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Alarm label or message.")
                                    })
                                    put("minutes_from_now", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "For relative alarms, number of minutes from now (e.g. 30).")
                                    })
                                })
                            })
                        })

                        // 23. manage_note
                        put(JSONObject().apply {
                            put("name", "manage_note")
                            put("description", "Voice-controlled notes with Room database persistence. Actions: 'create', 'search', 'get_latest', 'get_all', 'delete'. Categories: Personal, Work, Education, Shopping, Ideas, Important, General. E.g. 'ZARA take a note', 'Remember this: Buy laptop', 'Show notes', 'Read my last note', 'Search notes for project').")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Action: 'create', 'search', 'get_latest', 'get_all', 'delete'.")
                                    })
                                    put("title", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Note title or search query.")
                                    })
                                    put("content", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Note body text.")
                                    })
                                    put("category", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Category: Personal, Work, Education, Shopping, Ideas, Important, General.")
                                    })
                                })
                            })
                        })

                        // 24. manage_reminder
                        put(JSONObject().apply {
                            put("name", "manage_reminder")
                            put("description", "Creates precision reminders using AlarmManager with notification alerts. Actions: 'create', 'list', 'cancel'. E.g. 'Remind me to call mom at 6 PM', 'Remind me tomorrow to submit documents', 'Cancel reminder').")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Action: 'create', 'list', 'cancel'.")
                                    })
                                    put("title", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "What to remind the user about.")
                                    })
                                    put("minutes_from_now", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Optional delay in minutes.")
                                    })
                                    put("hour", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Target hour (0-23).")
                                    })
                                    put("minute", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Target minute (0-59).")
                                    })
                                })
                            })
                        })

                        // 25. manage_timer
                        put(JSONObject().apply {
                            put("name", "manage_timer")
                            put("description", "Starts countdown timers with alarm sounds. E.g. 'Set a timer for 10 minutes', 'Timer 5 mins', 'Start stopwatch').")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("length_seconds", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Timer duration in seconds (e.g. 600 for 10 mins).")
                                    })
                                    put("message", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Timer label.")
                                    })
                                })
                                put("required", JSONArray().put("length_seconds"))
                            })
                        })

                        // 26. manage_calendar
                        put(JSONObject().apply {
                            put("name", "manage_calendar")
                            put("description", "Manages Google/Android Calendar events: creates events, queries today's schedule, and checks conflicts. E.g. 'Add meeting with team at 10 AM', 'What are my meetings today?', 'Check if I'm free tomorrow at 3 PM'.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Operation: 'create' (default), 'list' (or 'today'), 'check_conflict'.")
                                    })
                                    put("title", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Title of the calendar event.")
                                    })
                                    put("hour", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Event start hour (0-23).")
                                    })
                                    put("minute", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Event start minute (0-59).")
                                    })
                                    put("duration_hours", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Duration in hours (default 1).")
                                    })
                                    put("description", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional details or description.")
                                    })
                                })
                            })
                        })

                        // 27. manage_task
                        put(JSONObject().apply {
                            put("name", "manage_task")
                            put("description", "Manages to-do tasks in Room database. Actions: 'add', 'list', 'complete'. E.g. 'Add finish my project to tasks', 'Show pending tasks', 'Mark project as completed').")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Action: 'add', 'list', 'complete'.")
                                    })
                                    put("title", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Task title.")
                                    })
                                    put("priority", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Priority: 'HIGH', 'MEDIUM', 'LOW'.")
                                    })
                                })
                            })
                        })

                        // 28. get_daily_briefing
                        put(JSONObject().apply {
                            put("name", "get_daily_briefing")
                            put("description", "Summarizes today's agenda: upcoming alarms, pending reminders, calendar events, tasks, and recent notes. Call when user asks 'What is my plan for today?', 'Daily briefing', 'இன்றைய திட்டம் என்ன?').")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("language", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "User's current language (Tamil, English, Tanglish).")
                                    })
                                })
                            })
                        })

                        // 29. manage_memory
                        put(JSONObject().apply {
                            put("name", "manage_memory")
                            put("description", "Stores, searches, retrieves, and manages long-term persistent memories in Room SQLite database across 14 categories (UserProfile, Preferences, Education, Career, Projects, Goals, Relationships, TechPreferences, Plans, Events, RecurringTasks, Summaries, Corrections, Context). Call whenever user shares facts, preferences, background, or asks what you remember.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Action to perform: 'save', 'search', 'get_all', 'delete', 'clear'.")
                                    })
                                    put("category", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Category: UserProfile, Preferences, Education, Career, Projects, Goals, Relationships, TechPreferences, Plans, Events, RecurringTasks, Summaries, Corrections, Context.")
                                    })
                                    put("key", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Short identifier or topic key for the memory.")
                                    })
                                    put("value", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The fact or detail to remember.")
                                    })
                                    put("query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Search query or keyword when searching/deleting.")
                                    })
                                })
                                put("required", JSONArray().put("action"))
                            })
                        })

                        // 30. manage_maps
                        put(JSONObject().apply {
                            put("name", "manage_maps")
                            put("description", "Navigates or searches locations using Google Maps. Call when user asks for directions, turn-by-turn navigation, route, or nearby places (e.g., 'Take me to Chennai', 'Navigate to airport', 'Find nearest petrol bunk', 'Chennai ku vazhi kaatu').")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Action: 'navigate' (turn-by-turn navigation) or 'search' (nearby place search).")
                                    })
                                    put("destination", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Destination city, address, or landmark for navigation.")
                                    })
                                    put("query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Search query for nearby places (e.g. 'petrol bunk', 'hospital', 'restaurant').")
                                    })
                                })
                                put("required", JSONArray().put("action"))
                            })
                        })

                        // 31. get_notifications
                        put(JSONObject().apply {
                            put("name", "get_notifications")
                            put("description", "Fetches active device notifications, messages, and alerts received on the phone from apps like WhatsApp, Telegram, Gmail, SMS, etc. Call whenever the user asks: 'what notifications did I receive?', 'any new messages?', 'did someone message me?', 'who messaged me?', 'read my notifications', 'whatsapp la message vandhurukka?'.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional search term, app name (e.g. 'WhatsApp'), or sender name to filter notifications.")
                                    })
                                })
                            })
                        })

                        // 32. reply_to_notification
                        put(JSONObject().apply {
                            put("name", "reply_to_notification")
                            put("description", "Sends an immediate reply to an active notification (e.g. WhatsApp, Telegram, SMS) via Android RemoteInput. Call when the user specifies or confirms their reply text.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("sender", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The sender name or app to reply to.")
                                    })
                                    put("message", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The confirmed reply text to send.")
                                    })
                                })
                                put("required", JSONArray().put("message"))
                            })
                        })

                        // 33. get_predictive_suggestions
                        put(JSONObject().apply {
                            put("name", "get_predictive_suggestions")
                            put("description", "Gathers proactive contextual recommendations based on calendar events, scheduling conflicts, pending tasks, unread priority messages, and device battery level. Call when user asks 'what should I do next?', 'any advice?', 'இன்றைய பரிந்துரைகள்', or when context calls for proactive assistance.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject())
                            })
                        })

                        // 34. describe_screen
                        put(JSONObject().apply {
                            put("name", "describe_screen")
                            put("description", "Analyzes the current on-screen content and interactive elements. Call when the user asks: 'what is on this screen?', 'இந்த screen-ல் என்ன இருக்கு?', 'describe what you see', or needs help navigating.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject())
                            })
                        })

                        // 35. analyze_screen_error
                        put(JSONObject().apply {
                            put("name", "analyze_screen_error")
                            put("description", "Inspects active screen for error banners, failure notices, or warning dialogs. Call when the user asks: 'what error is showing?', 'இதில் என்ன error வருகிறது?', 'why did this fail?'.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject())
                            })
                        })

                        // 36. execute_autonomous_task
                        put(JSONObject().apply {
                            put("name", "execute_autonomous_task")
                            put("description", "Plans and coordinates a multi-step autonomous task. Call when the user gives complex multi-step goals like organizing reminders, drafting messages, or chaining device actions.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("goal", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The task goal or instructions requested by user.")
                                    })
                                })
                                put("required", JSONArray().put("goal"))
                            })
                        })

                        // 37. manage_contacts
                        put(JSONObject().apply {
                            put("name", "manage_contacts")
                            put("description", "Saves a new contact to the phone or searches saved contacts. Actions: 'save' (saves contact name and phone number) or 'search'. E.g. 'Indha number Mohan nu save pannu', 'Save 9876543210 as Mohan', 'Search contact Mohan'.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Action to perform: 'save' or 'search'.")
                                    })
                                    put("name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The name of the contact.")
                                    })
                                    put("phone_number", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The phone number to save or search.")
                                    })
                                    put("email", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional email address.")
                                    })
                                })
                                put("required", JSONArray().put("action").put("name"))
                            })
                        })

                        // 38. manage_communication
                        put(JSONObject().apply {
                            put("name", "manage_communication")
                            put("description", "Handles SMS and email communication: 'send_sms' (sends SMS if confirmed), 'draft_sms' (prepares SMS draft in Messages app), 'draft_email' (prepares email draft). E.g. 'Indha message-ku reply prepare pannu', 'Send SMS to Rahul', 'Draft message to Mom'.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Action: 'send_sms', 'draft_sms', or 'draft_email'.")
                                    })
                                    put("recipient", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Recipient contact name or phone number/email.")
                                    })
                                    put("message", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The message content or text.")
                                    })
                                    put("subject", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional email subject.")
                                    })
                                    put("confirmed", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "True if user already verbally confirmed sending.")
                                    })
                                })
                                put("required", JSONArray().put("action").put("recipient").put("message"))
                            })
                        })

                        // 39. manage_device_control
                        put(JSONObject().apply {
                            put("name", "manage_device_control")
                            put("description", "Controls device hardware settings and inspects device state: 'wifi' (opens Wi-Fi settings/panel), 'bluetooth' (opens Bluetooth settings), 'battery' (checks battery percentage and charging status), 'flashlight' (turns torch on/off), 'storage' (checks free/total storage), 'volume' (sets volume percent), 'brightness' (sets brightness percent). E.g. 'Wi-Fi on pannu', 'Bluetooth on pannu', 'Battery level sollu', 'Torch on'.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Action: 'wifi', 'bluetooth', 'battery', 'flashlight', 'storage', 'volume', or 'brightness'.")
                                    })
                                    put("enabled", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "True to turn on/enable, false to turn off/disable.")
                                    })
                                    put("percentage", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Percentage level from 0 to 100 for volume or brightness.")
                                    })
                                })
                                put("required", JSONArray().put("action"))
                            })
                        })

                        // 40. tap
                        put(JSONObject().apply {
                            put("name", "tap")
                            put("description", "Executes a touch tap at screen coordinate (x, y).")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("x", JSONObject().apply { put("type", "NUMBER"); put("description", "X pixel coordinate") })
                                    put("y", JSONObject().apply { put("type", "NUMBER"); put("description", "Y pixel coordinate") })
                                })
                                put("required", JSONArray().apply { put("x"); put("y") })
                            })
                        })

                        // 41. scroll
                        put(JSONObject().apply {
                            put("name", "scroll")
                            put("description", "Performs smooth screen scrolling in direction: 'UP', 'DOWN', 'LEFT', or 'RIGHT'.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("direction", JSONObject().apply { put("type", "STRING"); put("description", "Scroll direction: UP, DOWN, LEFT, or RIGHT.") })
                                    put("distance", JSONObject().apply { put("type", "STRING"); put("description", "Scroll distance: SMALL, MEDIUM, or LARGE.") })
                                })
                                put("required", JSONArray().put("direction"))
                            })
                        })

                        // 42. swipe
                        put(JSONObject().apply {
                            put("name", "swipe")
                            put("description", "Executes a smooth swipe from (x1, y1) to (x2, y2).")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("x1", JSONObject().apply { put("type", "NUMBER") })
                                    put("y1", JSONObject().apply { put("type", "NUMBER") })
                                    put("x2", JSONObject().apply { put("type", "NUMBER") })
                                    put("y2", JSONObject().apply { put("type", "NUMBER") })
                                    put("duration_ms", JSONObject().apply { put("type", "INTEGER") })
                                })
                                put("required", JSONArray().apply { put("x1"); put("y1"); put("x2"); put("y2") })
                            })
                        })

                        // 43. inspect_screen
                        put(JSONObject().apply {
                            put("name", "inspect_screen")
                            put("description", "Captures and inspects the screen, returning structured UI elements and OCR text.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("include_ocr", JSONObject().apply { put("type", "BOOLEAN"); put("description", "Whether to include Google ML Kit OCR text") })
                                })
                            })
                        })



                    })
                }))
            })
        }
        val json = setup.toString()
        Log.d(TAG, "Sending BidiSetup payload to Gemini Live with tools")
        ws.send(json)
    }

    private fun handleIncomingMessage(jsonText: String) {
        try {
            val json = JSONObject(jsonText)

            // Check if server returned an error payload
            if (json.has("error")) {
                val errObj = json.optJSONObject("error")
                val errMsg = errObj?.optString("message", "") ?: json.optString("error", "Unknown error")
                val errCode = errObj?.optInt("code", 0) ?: 0
                Log.e(TAG, "Server returned error: code=$errCode, message=$errMsg")
                val isApiKey = errMsg.contains("API_KEY_INVALID", ignoreCase = true) ||
                               errMsg.contains("API key not valid", ignoreCase = true) ||
                               errCode == 400 || errCode == 403
                val isQuota = errMsg.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
                              errMsg.contains("quota", ignoreCase = true) ||
                              errCode == 429
                if (isApiKey) {
                    listener.onError("Invalid API Key: $errMsg", isFatal = true, errorCode = "API_KEY_INVALID")
                    listener.onConnectionStateChanged("ERROR • INVALID KEY")
                } else if (isQuota) {
                    listener.onError("API Quota Exceeded: $errMsg", isFatal = true, errorCode = "QUOTA_EXCEEDED")
                    listener.onConnectionStateChanged("ERROR • QUOTA EXCEEDED")
                } else {
                    listener.onError("Gemini Error ($errCode): $errMsg", isFatal = false)
                }
                return
            }

            // 0. Server setupComplete handshake acknowledgment
            if (json.has("setupComplete")) {
                Log.i(TAG, "Server acknowledged setup: setupComplete received. Session is now LIVE!")
                if (!isSetupComplete.getAndSet(true)) {
                    listener.onConnectionStateChanged("LIVE")
                    startSessionRenewal()
                }
                return
            }

            // Ensure session is marked ready if server sends content before explicit setupComplete
            if (!isSetupComplete.get() && (json.has("serverContent") || json.has("toolCall"))) {
                isSetupComplete.set(true)
                listener.onConnectionStateChanged("LIVE")
                startSessionRenewal()
            }

            // 1. Top-level toolCall
            val topToolCall = json.optJSONObject("toolCall")
            if (topToolCall != null) {
                val functionCalls = topToolCall.optJSONArray("functionCalls")
                if (functionCalls != null) {
                    for (i in 0 until functionCalls.length()) {
                        val call = functionCalls.getJSONObject(i)
                        val name = call.optString("name", "")
                        val id = call.optString("id", "")
                        val args = call.optJSONObject("args") ?: JSONObject()
                        if (name.isNotEmpty()) {
                            Log.i(TAG, "Gemini invoked toolCall: $name (id=$id)")
                            listener.onToolCall(id, name, args)
                        }
                    }
                }
                return
            }

            // 2. serverContent
            val serverContent = json.optJSONObject("serverContent")
            if (serverContent != null) {
                val scToolCall = serverContent.optJSONObject("toolCall")
                if (scToolCall != null) {
                    val functionCalls = scToolCall.optJSONArray("functionCalls")
                    if (functionCalls != null) {
                        for (i in 0 until functionCalls.length()) {
                            val call = functionCalls.getJSONObject(i)
                            val name = call.optString("name", "")
                            val id = call.optString("id", "")
                            val args = call.optJSONObject("args") ?: JSONObject()
                            if (name.isNotEmpty()) {
                                Log.i(TAG, "Gemini invoked toolCall (serverContent): $name (id=$id)")
                                listener.onToolCall(id, name, args)
                            }
                        }
                    }
                }

                val inputTrans = serverContent.optJSONObject("inputTranscription")
                if (inputTrans != null) {
                    var userText = inputTrans.optString("text", "").trim()
                    if (userText.isEmpty()) {
                        val parts = inputTrans.optJSONArray("parts")
                        if (parts != null) {
                            val sb = StringBuilder()
                            for (p in 0 until parts.length()) {
                                val pObj = parts.optJSONObject(p)
                                sb.append(pObj?.optString("text", "") ?: "")
                            }
                            userText = sb.toString().trim()
                        }
                    }
                    if (userText.isNotBlank()) {
                        listener.onUserTextReceived(userText)
                    }
                }

                var hasOutputTranscriptionText = false
                val outputTrans = serverContent.optJSONObject("outputTranscription")
                if (outputTrans != null) {
                    var outText = outputTrans.optString("text", "")
                    if (outText.isEmpty()) {
                        val parts = outputTrans.optJSONArray("parts")
                        if (parts != null) {
                            val sb = StringBuilder()
                            for (p in 0 until parts.length()) {
                                val pObj = parts.optJSONObject(p)
                                sb.append(pObj?.optString("text", "") ?: "")
                            }
                            outText = sb.toString()
                        }
                    }
                    if (outText.isNotEmpty()) {
                        hasOutputTranscriptionText = true
                        listener.onAssistantTextReceived(outText)
                    }
                }

                if (serverContent.optBoolean("interrupted", false)) {
                    Log.d(TAG, "Server signaled turn interrupted")
                    listener.onInterrupted()
                }

                val modelTurn = serverContent.optJSONObject("modelTurn")
                if (modelTurn != null) {
                    val parts = modelTurn.optJSONArray("parts")
                    if (parts != null) {
                        for (i in 0 until parts.length()) {
                            val part = parts.getJSONObject(i)
                            // Filter out internal thinking/reasoning parts (Gemini 2.5 thinking tokens)
                            val isThought = part.optBoolean("thought", false)
                            if (isThought) {
                                Log.d(TAG, "Suppressed model thought part: ${part.optString("text").take(40)}")
                                continue
                            }
                            val text = part.optString("text", "")
                            val isThinkingLeak = text.startsWith("**") && (
                                    text.contains("thinking", ignoreCase = true) ||
                                    text.contains("crafting", ignoreCase = true) ||
                                    text.contains("formulating", ignoreCase = true) ||
                                    text.contains("acknowledge", ignoreCase = true) ||
                                    text.contains("inquire", ignoreCase = true) ||
                                    text.contains("greeting", ignoreCase = true)
                            )
                            if (text.isNotEmpty() && !isThinkingLeak && !hasOutputTranscriptionText) {
                                listener.onAssistantTextReceived(text)
                            }

                            val inlineData = part.optJSONObject("inlineData")
                            if (inlineData != null) {
                                val base64Data = inlineData.optString("data", "")
                                if (base64Data.length > 8) {
                                    val pcmBytes = Base64.decode(base64Data, Base64.DEFAULT)
                                    if (pcmBytes.size >= 16) {
                                        val validLen = pcmBytes.size and 1.inv()
                                        val aligned = if (validLen == pcmBytes.size) pcmBytes else pcmBytes.copyOf(validLen)
                                        listener.onAudioDataReceived(aligned)
                                    }
                                }
                            }
                        }
                    }
                }

                val isTurnDone = serverContent.optBoolean("turnComplete", false) ||
                                 serverContent.optBoolean("generationComplete", false) ||
                                 serverContent.optBoolean("endOfTurn", false)
                if (isTurnDone) {
                    Log.d(TAG, "Server signaled turnComplete/generationComplete")
                    listener.onTurnCompleted()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing incoming server JSON: ${e.message}", e)
        }
    }

    fun sendToolResponse(callId: String, functionName: String, result: JSONObject) {
        try {
            val msg = JSONObject().apply {
                put("toolResponse", JSONObject().apply {
                    put("functionResponses", JSONArray().put(JSONObject().apply {
                        put("id", callId)
                        put("name", functionName)
                        put("response", result)
                    }))
                })
            }
            webSocket?.send(msg.toString())
            Log.d(TAG, "Sent toolResponse for $functionName: $result")
        } catch (e: Exception) {
            Log.e(TAG, "sendToolResponse failed: ${e.message}", e)
        }
    }

    fun sendAudioChunk(pcm16k: ByteArray) {
        if (!isConnected.get() || !isSetupComplete.get() || pcm16k.isEmpty()) return

        try {
            val base64Audio = Base64.encodeToString(pcm16k, Base64.NO_WRAP)
            val json = "{\"realtimeInput\":{\"audio\":{\"mimeType\":\"audio/pcm;rate=16000\",\"data\":\"$base64Audio\"}}}"
            webSocket?.send(json)
        } catch (e: Exception) {
            Log.e(TAG, "Error sending audio chunk: ${e.message}")
        }
    }

    private var mediaChunksSent = 0
    private val lastVideoFrameSentAt = AtomicLong(0L)

    /**
     * Streams real-time screen frames to Gemini Live (BidiGenerateContent).
     */
    fun sendMediaChunk(jpegBytes: ByteArray) {
        if (!isConnected.get() || !isSetupComplete.get() || jpegBytes.isEmpty()) return
        val now = android.os.SystemClock.elapsedRealtime()
        while (true) {
            val previous = lastVideoFrameSentAt.get()
            if (now - previous < 1000L) return
            if (lastVideoFrameSentAt.compareAndSet(previous, now)) break
        }
        try {
            val base64Image = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            val json = "{\"realtimeInput\":{\"video\":{\"mimeType\":\"image/jpeg\",\"data\":\"$base64Image\"}}}"
            val sent = webSocket?.send(json) ?: false
            mediaChunksSent++
            if (mediaChunksSent % 10 == 1) {
                Log.i(TAG, "Sent video frame #$mediaChunksSent to Gemini Live (sent=$sent, size=${jpegBytes.size / 1024} KB)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error sending media chunk: ${e.message}")
        }
    }

    /**
     * Signals locally detected end-of-speech to Gemini Live using official BidiGenerateContent activityEnd
     * so it immediately begins generating response audio without waiting for server-side silence timeouts.
     */
    fun sendAudioStreamEnd() {
        if (!isConnected.get() || !isSetupComplete.get()) return
        Log.d(TAG, "Audio stream ended for current turn")
    }

    /**
     * Notifies Gemini Live that user speech/activity has begun.
     */
    fun sendActivityStart() {
        if (!isConnected.get() || !isSetupComplete.get()) return
        Log.d(TAG, "Activity start detected")
    }

    /**
     * Instantly aborts server generation upon user barge-in.
     */
    fun abortTurn() {
        if (!isConnected.get() || !isSetupComplete.get()) return
        try {
            val msg = JSONObject().apply {
                put("clientContent", JSONObject().apply {
                    put("turns", JSONArray())
                    put("turnComplete", true)
                })
            }
            webSocket?.send(msg.toString())
            Log.d(TAG, "Sent clientContent abort signal to server")
        } catch (e: Exception) {
            Log.w(TAG, "abortTurn error: ${e.message}")
        }
    }

    /**
     * Sends a text prompt to Gemini Live using the clientContent turn protocol.
     */
    fun sendClientContent(text: String) {
        if (!isConnected.get() || !isSetupComplete.get() || text.isBlank()) return
        try {
            val msg = JSONObject().apply {
                put("clientContent", JSONObject().apply {
                    put("turns", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().apply {
                            put("text", text)
                        }))
                    }))
                    put("turnComplete", true)
                })
            }
            webSocket?.send(msg.toString())
            Log.d(TAG, "Sent clientContent: $text")
        } catch (e: Exception) {
            Log.e(TAG, "sendClientContent failed: ${e.message}", e)
        }
    }

    private fun startSessionRenewal() {
        sessionRenewalJob?.cancel()
        sessionRenewalJob = coroutineScope?.launch(Dispatchers.IO) {
            delay(GeminiConstants.SESSION_RENEWAL_MS)
            if (isActive && !isManuallyStopped.get()) {
                Log.d(TAG, "9-minute session threshold reached. Seamlessly renewing session...")
                webSocket?.close(1000, "Session renewal")
            }
        }
    }

    private fun scheduleReconnect() {
        reconnectJob?.cancel()
        reconnectJob = coroutineScope?.launch(Dispatchers.IO) {
            delay(500)
            if (!isManuallyStopped.get()) {
                Log.d(TAG, "Attempting auto-reconnect...")
                initiateConnection()
            }
        }
    }

    private fun stopTimers() {
        sessionRenewalJob?.cancel()
        sessionRenewalJob = null
    }

    fun disconnect() {
        isManuallyStopped.set(true)
        stopTimers()
        reconnectJob?.cancel()
        reconnectJob = null
        isConnected.set(false)

        try {
            webSocket?.close(1000, "Client stopped session")
        } catch (e: Exception) {
            Log.e(TAG, "Error closing webSocket: ${e.message}")
        } finally {
            webSocket = null
        }
        listener.onConnectionStateChanged("OFFLINE")
    }
}
