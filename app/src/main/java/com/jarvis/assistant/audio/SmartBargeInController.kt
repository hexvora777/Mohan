package com.jarvis.assistant.audio

import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.background.JarvisConversationService

/**
 * ZARA AI v5.8 — Smart Barge-In Controller
 *
 * Provides real-time microphone energy monitoring, human voice isolation,
 * adaptive thresholding, and zero-latency turn interruption during assistant playback.
 */
object SmartBargeInController {

    private const val TAG = "SmartBargeInController"

    private const val HEADSET_THRESHOLD = 0.20f
    private const val SPEAKER_THRESHOLD = 0.45f
    private const val HEADSET_FRAMES = 5
    private const val SPEAKER_FRAMES = 10
    private const val ECHO_DECAY_WINDOW_MS = 250L

    private var consecutiveVoicedFrames = 0
    private var lastPlaybackEndTime = 0L

    fun notifyPlaybackEnded() {
        lastPlaybackEndTime = System.currentTimeMillis()
        consecutiveVoicedFrames = 0
    }

    /**
     * Inspects incoming microphone audio chunk during assistant playback.
     * Returns true if user voice barge-in was triggered and speech was aborted.
     */
    fun processFrameDuringPlayback(
        service: JarvisConversationService,
        chunk: ByteArray,
        amplitude: Float,
        frequencyData: AudioFrequencyData,
        hasHeadset: Boolean
    ): Boolean {
        val prefs = (service.applicationContext as? JarvisApp)?.preferences
            ?: JarvisApp.instance.preferences

        if (!prefs.isSmartBargeInEnabled) {
            consecutiveVoicedFrames = 0
            return false
        }

        val now = System.currentTimeMillis()

        // 1. Acoustic Echo Decay Protection (AEDP)
        if (now - lastPlaybackEndTime < ECHO_DECAY_WINDOW_MS) {
            consecutiveVoicedFrames = 0
            return false
        }

        // 2. Adaptive threshold selection
        val threshold = if (hasHeadset) HEADSET_THRESHOLD else SPEAKER_THRESHOLD
        val requiredFrames = if (hasHeadset) HEADSET_FRAMES else SPEAKER_FRAMES

        // 3. Human voice pitch & formant validation (70-450Hz range)
        val isHumanVoice = AudioUtils.isHumanVoice(frequencyData)

        if (amplitude > threshold && isHumanVoice) {
            consecutiveVoicedFrames++
            if (consecutiveVoicedFrames >= requiredFrames) {
                Log.i(TAG, "Smart Barge-In triggered: amp=$amplitude, frames=$consecutiveVoicedFrames, headset=$hasHeadset")
                consecutiveVoicedFrames = 0
                service.handleBargeInInterruption(chunk, now)
                return true
            }
        } else {
            consecutiveVoicedFrames = 0
        }

        return false
    }

    fun reset() {
        consecutiveVoicedFrames = 0
    }
}
