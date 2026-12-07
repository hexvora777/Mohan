package com.aura.aura_ui.zara.call

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.aura.aura_ui.agent.memory.UserProfileStore
import com.aura.aura_ui.voice.GeminiVoiceCatalog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.Locale

/**
 * Persistent settings store for ZARA AI Call Assistant (17 user-controlled toggles & policies).
 * Reads ZARA's selected Gemini voice from `aura_voice_settings` so voice identity stays consistent.
 */
object ZaraCallConfigStore {

    private const val PREFS = "zara_call_assistant_prefs"
    private const val VOICE_PREFS = "aura_voice_settings"
    private const val KEY_GEMINI_LIVE_VOICE = "gemini_live_voice"
    private const val DEFAULT_VOICE = GeminiVoiceCatalog.DEFAULT_VOICE

    private const val K_ENABLED = "call_ai_enabled"
    private const val K_TEMP_DISABLED = "call_ai_temp_disabled"
    private const val K_MODE = "call_ai_mode"
    private const val K_ADAPTIVE_LANG = "call_ai_adaptive_lang"
    private const val K_VOICE_ID = "call_ai_voice_id"
    private const val K_ANSWER_DELAY = "call_ai_answer_delay_sec"
    private const val K_CALLER_INTRO = "call_ai_caller_intro"
    private const val K_LIVE_TRANSCRIPT = "call_ai_live_transcript"
    private const val K_SAVE_SUMMARY = "call_ai_save_summary"
    private const val K_SAVE_TRANSCRIPT = "call_ai_save_transcript"
    private const val K_AUDIO_ROUTE = "call_ai_audio_route"
    private const val K_TAKEOVER_SHORTCUT = "call_ai_takeover_shortcut"
    private const val K_EXCLUDED_CONTACTS = "call_ai_excluded_contacts"
    private const val K_UNKNOWN_POLICY = "call_ai_unknown_policy"
    private const val K_OWNER_NAME = "call_ai_owner_name"
    private const val K_OWNER_NOTES = "call_ai_owner_notes"

    private val _config = MutableStateFlow(ZaraCallConfig())
    val config: StateFlow<ZaraCallConfig> = _config.asStateFlow()

    fun get(context: Context): ZaraCallConfig {
        val app = context.applicationContext
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val vp = app.getSharedPreferences(VOICE_PREFS, Context.MODE_PRIVATE)
        val sharedVoice = GeminiVoiceCatalog.normalize(vp.getString(KEY_GEMINI_LIVE_VOICE, DEFAULT_VOICE))
        val rawCallVoice = p.getString(K_VOICE_ID, null)?.takeIf { GeminiVoiceCatalog.isSupported(it) }
        val effectiveVoice = rawCallVoice?.let(GeminiVoiceCatalog::normalize) ?: sharedVoice
        val profileName = runCatching { UserProfileStore(app).load().name?.trim() }.getOrNull().orEmpty()
        val loaded = ZaraCallConfig(
            enabled = p.getBoolean(K_ENABLED, true),
            temporarilyDisabled = p.getBoolean(K_TEMP_DISABLED, false),
            callMode = runCatching {
                CallHandlingMode.valueOf(p.getString(K_MODE, CallHandlingMode.BOTH_ALL_INCOMING.name)!!)
            }.getOrDefault(CallHandlingMode.BOTH_ALL_INCOMING),
            adaptiveLanguage = p.getBoolean(K_ADAPTIVE_LANG, true),
            selectedVoiceId = effectiveVoice,
            answerDelaySeconds = p.getInt(K_ANSWER_DELAY, 5).coerceIn(0, 20),
            callerIntroductionEnabled = p.getBoolean(K_CALLER_INTRO, true),
            liveTranscriptEnabled = p.getBoolean(K_LIVE_TRANSCRIPT, true),
            saveCallSummary = p.getBoolean(K_SAVE_SUMMARY, true),
            saveFullTranscript = p.getBoolean(K_SAVE_TRANSCRIPT, false),
            audioRoutePreference = runCatching {
                CallAudioRoutePreference.valueOf(p.getString(K_AUDIO_ROUTE, CallAudioRoutePreference.SPEAKERPHONE_ASSISTED.name)!!)
            }.getOrDefault(CallAudioRoutePreference.SPEAKERPHONE_ASSISTED),
            humanTakeoverShortcutEnabled = p.getBoolean(K_TAKEOVER_SHORTCUT, true),
            excludedContacts = p.getStringSet(K_EXCLUDED_CONTACTS, emptySet()).orEmpty().toSet(),
            emergencyAlwaysExcluded = true,
            unknownCallerPolicy = runCatching {
                UnknownCallerPolicy.valueOf(p.getString(K_UNKNOWN_POLICY, UnknownCallerPolicy.AI_ANSWER.name)!!)
            }.getOrDefault(UnknownCallerPolicy.AI_ANSWER),
            ownerPreferredName = p.getString(K_OWNER_NAME, null)?.takeIf { it.isNotBlank() }
                ?: profileName.ifBlank { "Mohan" },
            approvedOwnerNotes = p.getString(K_OWNER_NOTES, "").orEmpty(),
        )
        _config.value = loaded
        return loaded
    }

    fun update(context: Context, transform: (ZaraCallConfig) -> ZaraCallConfig): ZaraCallConfig {
        val current = get(context)
        val transformed = transform(current)
        val normalizedVoice = GeminiVoiceCatalog.normalize(transformed.selectedVoiceId)
        val next = transformed.copy(
            selectedVoiceId = normalizedVoice,
            emergencyAlwaysExcluded = true,
            approvedOwnerNotes = ZaraCallPolicyLogic.redactSensitiveCallText(transformed.approvedOwnerNotes),
            answerDelaySeconds = transformed.answerDelaySeconds.coerceIn(0, 20),
        )
        // Keep Voice Settings & Call Assistant synchronized to the same Gemini Live voice.
        context.applicationContext.getSharedPreferences(VOICE_PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_GEMINI_LIVE_VOICE, normalizedVoice).apply()
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            putBoolean(K_ENABLED, next.enabled)
            putBoolean(K_TEMP_DISABLED, next.temporarilyDisabled)
            putString(K_MODE, next.callMode.name)
            putBoolean(K_ADAPTIVE_LANG, next.adaptiveLanguage)
            putString(K_VOICE_ID, next.selectedVoiceId)
            putInt(K_ANSWER_DELAY, next.answerDelaySeconds)
            putBoolean(K_CALLER_INTRO, next.callerIntroductionEnabled)
            putBoolean(K_LIVE_TRANSCRIPT, next.liveTranscriptEnabled)
            putBoolean(K_SAVE_SUMMARY, next.saveCallSummary)
            putBoolean(K_SAVE_TRANSCRIPT, next.saveFullTranscript)
            putString(K_AUDIO_ROUTE, next.audioRoutePreference.name)
            putBoolean(K_TAKEOVER_SHORTCUT, next.humanTakeoverShortcutEnabled)
            putStringSet(K_EXCLUDED_CONTACTS, next.excludedContacts)
            putString(K_UNKNOWN_POLICY, next.unknownCallerPolicy.name)
            putString(K_OWNER_NAME, next.ownerPreferredName)
            putString(K_OWNER_NOTES, next.approvedOwnerNotes)
        }.apply()
        _config.value = next
        return next
    }
}

/**
 * Encrypted Call Summary & Transcript History store (never persists raw audio).
 */
object ZaraCallHistoryStore {

    private const val TAG = "ZaraCallHistory"
    private const val STORE_NAME = "zara_call_history_enc"
    private const val KEY_RECORDS = "call_summary_records_v1"
    private const val MAX_RECORDS = 80

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val _history = MutableStateFlow<List<CallSummaryRecord>>(emptyList())
    val history: StateFlow<List<CallSummaryRecord>> = _history.asStateFlow()

    fun list(context: Context): List<CallSummaryRecord> {
        val records = readList(openPrefs(context))
        _history.value = records
        return records
    }

    fun saveRecord(context: Context, raw: CallSummaryRecord, saveTranscript: Boolean) {
        val sanitized = raw.copy(
            callerName = raw.callerName.ifBlank { "Unknown Caller" },
            summary = ZaraCallPolicyLogic.redactSensitiveCallText(raw.summary),
            messageCaptured = raw.messageCaptured?.let(ZaraCallPolicyLogic::redactSensitiveCallText),
            callbackRequested = raw.callbackRequested?.let(ZaraCallPolicyLogic::redactSensitiveCallText),
            transcriptLines = if (saveTranscript) {
                raw.transcriptLines.map { t -> t.copy(text = ZaraCallPolicyLogic.redactSensitiveCallText(t.text)) }
            } else {
                emptyList()
            },
        )
        val prefs = openPrefs(context)
        val updated = (listOf(sanitized) + readList(prefs).filterNot { it.callId == sanitized.callId }).take(MAX_RECORDS)
        prefs.edit().putString(KEY_RECORDS, json.encodeToString(updated)).apply()
        _history.value = updated
    }

    fun deleteRecord(context: Context, callId: String) {
        val prefs = openPrefs(context)
        val updated = readList(prefs).filterNot { it.callId == callId }
        prefs.edit().putString(KEY_RECORDS, json.encodeToString(updated)).apply()
        _history.value = updated
    }

    fun clearAllHistory(context: Context) {
        openPrefs(context).edit().remove(KEY_RECORDS).apply()
        _history.value = emptyList()
    }

    private fun readList(prefs: SharedPreferences): List<CallSummaryRecord> {
        val raw = prefs.getString(KEY_RECORDS, null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<CallSummaryRecord>>(raw) }.getOrDefault(emptyList())
    }

    private fun openPrefs(context: Context): SharedPreferences {
        val app = context.applicationContext
        return runCatching {
            val masterKey = MasterKey.Builder(app).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            EncryptedSharedPreferences.create(
                app,
                STORE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }.getOrElse { ex ->
            Log.w(TAG, "EncryptedSharedPreferences unavailable, falling back to private prefs: ${ex.message}")
            app.getSharedPreferences("${STORE_NAME}_fallback", Context.MODE_PRIVATE)
        }
    }
}
