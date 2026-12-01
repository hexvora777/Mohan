package com.jarvis.assistant.dualinterface

import android.content.Context
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.data.preferences.AppPreferences

/**
 * ZARA AI — Interface Settings Manager
 *
 * Manages configuration and preferences for Vivo Origin Island system integration.
 */
class InterfaceSettingsManager(private val context: Context) {

    private val preferences: AppPreferences
        get() = (context.applicationContext as? JarvisApp)?.preferences
            ?: JarvisApp.instance.preferences

    // -------------------------------------------------------------------------
    // Vivo Origin Island Settings
    // -------------------------------------------------------------------------
    var isOriginIslandEnabled: Boolean
        get() = preferences.isIslandEnabled
        set(value) {
            preferences.isIslandEnabled = value
        }

    var isIslandShowTaskProgress: Boolean
        get() = preferences.isIslandShowTaskProgress
        set(value) {
            preferences.isIslandShowTaskProgress = value
        }

    var isIslandMusicEnabled: Boolean
        get() = preferences.isIslandMusicEnabled
        set(value) {
            preferences.isIslandMusicEnabled = value
        }

    fun resetIslandSettings() {
        preferences.isIslandEnabled = true
        preferences.isIslandShowTaskProgress = true
        preferences.isIslandMusicEnabled = true
    }
}
