package com.aura.aura_ui.agent.conversation

import android.content.Context
import com.aura.aura_ui.agent.llm.LlmEndpointCatalog
import com.aura.aura_ui.mcp.bridge.ProviderKeyStore

/**
 * BYOK + opt-in gate for Gemini Live. The Gemini key is reused from ProviderKeyStore (AES-256, never
 * logged); when a Gemini key is configured, Gemini Live defaults ON unless the user explicitly
 * selects on-device voice in Settings. Never falls back silently on runtime API/network errors.
 */
class CompanionConfig(context: Context) {
    private val app = context.applicationContext
    private val keys = ProviderKeyStore(app)
    private val prefs = app.getSharedPreferences("aura_companion_prefs", Context.MODE_PRIVATE)
    private val voicePrefs = app.getSharedPreferences("aura_voice_settings", Context.MODE_PRIVATE)
    // Master voice-mode switch, shared with AuraOverlayService which reads the same
    // key to decide Gemini Live vs classic on-device TTS/STT.
    private val settingsPrefs = app.getSharedPreferences("aura_settings", Context.MODE_PRIVATE)

    fun byokKey(): String? = keys.getKey(LlmEndpointCatalog.GEMINI_ID)

    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, !byokKey().isNullOrBlank())
        set(v) { prefs.edit().putBoolean(KEY_ENABLED, v).apply() }

    /**
     * True ⇒ voice runs through Gemini Live; false ⇒ on-device speech. Defaults true whenever a
     * Gemini API key is configured unless explicitly toggled to on-device by the user.
     */
    var useGeminiLive: Boolean
        get() = if (settingsPrefs.contains(KEY_USE_GEMINI_LIVE)) {
            settingsPrefs.getBoolean(KEY_USE_GEMINI_LIVE, false)
        } else {
            !byokKey().isNullOrBlank()
        }
        set(v) { settingsPrefs.edit().putBoolean(KEY_USE_GEMINI_LIVE, v).apply() }

    fun voice(): String = voicePrefs.getString("gemini_live_voice", "Achird") ?: "Achird"

    companion object {
        private const val KEY_ENABLED = "companion_enabled"
        private const val KEY_USE_GEMINI_LIVE = "use_gemini_live"
    }
}
