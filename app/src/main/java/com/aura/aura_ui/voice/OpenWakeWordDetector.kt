package com.aura.aura_ui.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Background hybrid wake-word detector supporting BOTH **"Hey Zara"** and offline ONNX **"Hey AURA"**
 * (`assets/wakeword/hey_aura.onnx`) via [StandbyWakeListener].
 */
class OpenWakeWordDetector(
    private val context: Context,
    @Suppress("UNUSED_PARAMETER") private val threshold: Float = 0.5f,
) : WakeWordDetector {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val standby = StandbyWakeListener(context, scope, onlyWhenScreenUnlocked = false)
    private var restartJob: Job? = null

    private val _isListening = MutableStateFlow(false)
    override val isListening: StateFlow<Boolean> = _isListening.asStateFlow()
    override val availableKeywords: List<String> = listOf(PHRASE_ZARA, "Hey AURA")

    private var onWakeWordCallback: ((String) -> Unit)? = null

    override fun start() {
        if (_isListening.value) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "Cannot start: RECORD_AUDIO not granted")
            return
        }
        _isListening.value = true
        standby.start { trailing ->
            _isListening.value = false
            val payload = if (!trailing.isNullOrBlank()) "$ZARA_CMD_PREFIX$trailing" else PHRASE_ZARA
            onWakeWordCallback?.invoke(payload)
        }
    }

    override fun stop() {
        _isListening.value = false
        restartJob?.cancel()
        standby.stop()
    }

    override fun setOnWakeWordDetected(callback: (String) -> Unit) {
        onWakeWordCallback = callback
    }

    override fun release() {
        stop()
        onWakeWordCallback = null
        scope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                standby.stopAndAwaitRelease()
                standby.release()
            }
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelChildren()
        }
    }

    companion object {
        private const val TAG = "OpenWakeWord"
        const val PHRASE = "Hey Zara"
        const val PHRASE_ZARA = "Hey Zara"
        const val ZARA_CMD_PREFIX = "ZARA_CMD:"
    }
}
