package com.aura.aura_ui.presentation.screens

import android.content.Context
import androidx.lifecycle.ViewModel
import com.aura.aura_ui.agent.conversation.CompanionConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class CompanionUiState(
    /** true ⇒ Gemini Live is the active voice mode; false ⇒ classic TTS/STT. Exactly one is always on. */
    val liveMode: Boolean = false,
    val hasKey: Boolean = false,
    /** Gemini Live voice (e.g. "Achird"). */
    val liveVoice: String = "Achird",
    /** Classic TTS voice display name (e.g. "Aria"). */
    val classicVoice: String = "Aria",
    /** Primary language mode (true = Tamil / Tanglish first). */
    val tamilPrimary: Boolean = true,
    /** Vivo Origin Island capsule toggle. */
    val originIslandEnabled: Boolean = true,
    /** 3D Glowing Orb toggle. */
    val orbEnabled: Boolean = true,
    /** Offline instant Tamil command fast-path toggle. */
    val directTamilCommandsEnabled: Boolean = true,
)

/**
 * Settings → Voice: the voice-mode selector + Zara AI Tamil & Hardware features.
 */
class CompanionViewModel(context: Context) : ViewModel() {
    private val app = context.applicationContext
    private val config = CompanionConfig(app)
    private val profileStore = com.aura.aura_ui.agent.memory.UserProfileStore(app)
    private val voicePrefs =
        app.getSharedPreferences("aura_voice_settings", android.content.Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(CompanionUiState())
    val state: StateFlow<CompanionUiState> = _state.asStateFlow()

    init { refresh() }

    fun refresh() {
        val hasKey = config.byokKey() != null
        // Guard: without a key, Gemini Live cannot run — force classic mode.
        val liveMode = config.useGeminiLive && hasKey
        _state.value = CompanionUiState(
            liveMode = liveMode,
            hasKey = hasKey,
            liveVoice = config.voice(),
            classicVoice = com.aura.aura_ui.voice.LocalVoices.byId(
                voicePrefs.getString("selected_voice_id", null),
            ).name,
            tamilPrimary = com.aura.aura_ui.zara.ZaraConfigStore.isTamilPrimary(app),
            originIslandEnabled = com.aura.aura_ui.zara.ZaraConfigStore.isOriginIslandEnabled(app),
            orbEnabled = com.aura.aura_ui.zara.ZaraConfigStore.isOrbEnabled(app),
            directTamilCommandsEnabled = com.aura.aura_ui.zara.ZaraConfigStore.isDirectCommandsEnabled(app),
        )
    }

    /**
     * Select the voice mode. `live = true` needs a saved key; the companion's BYOK-direct
     * path is enabled in lock-step so [CompanionConfig.enabled] and `useGeminiLive` never drift.
     */
    fun setLiveMode(live: Boolean) {
        val effectiveLive = live && config.byokKey() != null
        config.useGeminiLive = effectiveLive
        config.enabled = effectiveLive
        refresh()
    }

    fun setTamilPrimary(tamilFirst: Boolean) {
        profileStore.setLanguages(
            if (tamilFirst) listOf("Tamil", "Tanglish", "English")
            else listOf("English", "Tamil"),
        )
        refresh()
    }

    fun setOriginIslandEnabled(enabled: Boolean) {
        com.aura.aura_ui.zara.ZaraConfigStore.setOriginIslandEnabled(app, enabled)
        if (!enabled) com.aura.aura_ui.island.OriginIslandController.cancel(app)
        refresh()
    }

    fun setOrbEnabled(enabled: Boolean) {
        com.aura.aura_ui.zara.ZaraConfigStore.setOrbEnabled(app, enabled)
        refresh()
    }

    fun setDirectTamilCommandsEnabled(enabled: Boolean) {
        com.aura.aura_ui.zara.ZaraConfigStore.setDirectCommandsEnabled(app, enabled)
        refresh()
    }
}
