package com.aura.aura_ui

import android.app.Application
import com.aura.aura_ui.audio.RecordableVoiceStore
import com.aura.aura_ui.remote.DeviceRegistry
import com.aura.aura_ui.remote.RemoteGateManager
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.google.firebase.installations.FirebaseInstallations
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class AuraApplication : Application() {

    @Inject lateinit var remoteGateManager: RemoteGateManager
    @Inject lateinit var deviceRegistry: DeviceRegistry

    override fun onCreate() {
        super.onCreate()
        instance = this

        // Ensure FirebaseApp has a safe offline fallback to prevent IllegalStateException
        runCatching {
            if (com.google.firebase.FirebaseApp.getApps(this).isEmpty()) {
                val options = com.google.firebase.FirebaseOptions.Builder()
                    .setApplicationId("1:000000000000:android:0000000000000000000000")
                    .setApiKey("AIzaSyFakeKeyForLocalOfflineUse1234567")
                    .setProjectId("zara-ai-offline")
                    .build()
                com.google.firebase.FirebaseApp.initializeApp(this, options)
            }
        }

        com.aura.aura_ui.ui.theme.AppearanceStore.hydrate(this)
        com.aura.aura_ui.zara.ZaraConfigStore.hydrate(this)
        // Before anything can log an event: applies the diagnostics switch to Analytics/Crashlytics.
        runCatching { com.aura.aura_ui.data.preferences.DiagnosticsStore.hydrate(this) }
        // Before anything starts: the last kill switch / block / version verdict, from disk, so a
        // blocked install stays blocked from its first instant (see GateEnforcer).
        runCatching { RemoteGateManager.hydrate(this) }
        val appScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        runCatching { com.aura.aura_ui.remote.GateEnforcer.watch(this, appScope) }
        // Hydrated here rather than lazily in composition: the audio players read it statically,
        // and a service-started process (boot, quick-settings tile) never runs a Compose screen.
        runCatching { RecordableVoiceStore.hydrate(this) }
        runCatching { com.aura.aura_ui.data.preferences.ReadScreenImageStore.hydrate(this) }
        // After a swipe from recents (ColorOS kills the whole process), Android restarts our sticky
        // services one at a time ~20 s apart, with backoff — the wake word was measured coming back
        // after 81–480 s. Whichever component brings the process back up restarts it right away.
        runCatching {
            if (getSharedPreferences("aura_settings", MODE_PRIVATE).getBoolean("wake_word_enabled", false)) {
                com.aura.aura_ui.services.WakeWordListeningService.start(this)
            }
        }
        // First remote-gate fetch at process start; the foreground service keeps it
        // fresh on a 15-min ticker. refresh() never throws.
        appScope.launch {
            runCatching { remoteGateManager.refresh() }
        }
        appScope.launch {
            runCatching { deviceRegistry.reportLaunch() }
        }
        // Scheduled tasks and digests run from a periodic worker; enqueue it whichever way the
        // process came up, not only when the chat screen is opened.
        appScope.launch {
            runCatching { com.aura.aura_ui.agentcore.AgentCore.get(this@AuraApplication).start() }
        }
        // Firebase's own anonymous per-install ID, safe-guarded against missing project
        runCatching {
            FirebaseInstallations.getInstance().id.addOnSuccessListener { id ->
                runCatching { FirebaseCrashlytics.getInstance().setCustomKey("installation_id", id) }
            }
        }
    }

    companion object {
        lateinit var instance: AuraApplication
            private set
    }
}
