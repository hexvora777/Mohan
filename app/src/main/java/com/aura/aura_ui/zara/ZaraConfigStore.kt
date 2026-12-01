package com.aura.aura_ui.zara

import android.content.Context
import com.aura.aura_ui.agent.memory.UserProfileStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shared Zara AI feature toggles layered onto AURA UI.
 *
 * Keeps the user's preferences for Zara's 3D Glowing Orb, Vivo Origin Island Dynamic Capsule,
 * and instant offline Tamil/Tanglish command routing in `aura_settings`.
 */
object ZaraConfigStore {

    private const val PREFS = "aura_settings"
    private const val KEY_ORB_ENABLED = "zara_orb_enabled"
    private const val KEY_ORIGIN_ISLAND_ENABLED = "zara_origin_island_enabled"
    private const val KEY_TAMIL_DIRECT_COMMANDS = "zara_tamil_direct_commands"

    private val _orbEnabled = MutableStateFlow(true)
    val orbEnabled: StateFlow<Boolean> = _orbEnabled.asStateFlow()

    private val _originIslandEnabled = MutableStateFlow(true)
    val originIslandEnabled: StateFlow<Boolean> = _originIslandEnabled.asStateFlow()

    private val _directCommandsEnabled = MutableStateFlow(true)
    val directCommandsEnabled: StateFlow<Boolean> = _directCommandsEnabled.asStateFlow()

    fun hydrate(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        _orbEnabled.value = prefs.getBoolean(KEY_ORB_ENABLED, true)
        _originIslandEnabled.value = prefs.getBoolean(KEY_ORIGIN_ISLAND_ENABLED, true)
        _directCommandsEnabled.value = prefs.getBoolean(KEY_TAMIL_DIRECT_COMMANDS, true)
    }

    fun isOrbEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ORB_ENABLED, true)

    fun setOrbEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ORB_ENABLED, enabled).apply()
        _orbEnabled.value = enabled
    }

    fun isOriginIslandEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ORIGIN_ISLAND_ENABLED, true)

    fun setOriginIslandEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ORIGIN_ISLAND_ENABLED, enabled).apply()
        _originIslandEnabled.value = enabled
    }

    fun isDirectCommandsEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_TAMIL_DIRECT_COMMANDS, true)

    fun setDirectCommandsEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_TAMIL_DIRECT_COMMANDS, enabled).apply()
        _directCommandsEnabled.value = enabled
    }

    /** True when the user's primary or active spoken language includes Tamil / Tanglish. */
    fun prefersTamil(context: Context): Boolean {
        val langs = runCatching { UserProfileStore(context).load().languages }.getOrDefault(listOf("Tamil", "Tanglish"))
        return langs.isEmpty() || langs.any { it.equals("Tamil", ignoreCase = true) || it.equals("Tanglish", ignoreCase = true) }
    }

    /** True when Tamil is specifically the default (first) language. */
    fun isTamilPrimary(context: Context): Boolean {
        val first = runCatching { UserProfileStore(context).load().languages.firstOrNull() }.getOrNull()
        return first == null || first.equals("Tamil", ignoreCase = true) || first.equals("Tanglish", ignoreCase = true)
    }
}
