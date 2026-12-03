package com.aura.aura_ui.zara

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * ZARA AI — Single Voice Output Arbiter.
 *
 * Guarantees that only one speech engine (Android TTS, Piper neural speech, or Gemini Live PCM)
 * holds the active speaker channel at any instant so replies never overlap or double-speak.
 */
object ZaraVoiceArbiter {

    enum class Channel { NONE, TTS, PIPER, GEMINI_LIVE }

    private val lock = ReentrantLock()
    private val generationCounter = AtomicLong(0L)
    private var activePreemptor: (() -> Unit)? = null

    @Volatile
    var activeChannel: Channel = Channel.NONE
        private set

    fun acquire(channel: Channel, onPreempt: () -> Unit = {}): Long {
        val prevPreemptor: (() -> Unit)?
        val token: Long
        lock.withLock {
            prevPreemptor = if (activeChannel != Channel.NONE && activeChannel != channel) {
                activePreemptor
            } else {
                null
            }
            activeChannel = channel
            activePreemptor = onPreempt
            token = generationCounter.incrementAndGet()
        }
        // Invoke outside lock to prevent lock-inversion deadlocks with TTS/AudioTrack/LiveVoice.
        if (prevPreemptor != null) {
            runCatching { prevPreemptor.invoke() }
        }
        return token
    }

    fun release(token: Long, channel: Channel) = lock.withLock {
        if (generationCounter.get() == token && activeChannel == channel) {
            generationCounter.incrementAndGet()
            activeChannel = Channel.NONE
            activePreemptor = null
        }
    }

    fun isCurrent(token: Long): Boolean = generationCounter.get() == token

    fun clearAll() = lock.withLock {
        generationCounter.incrementAndGet()
        activeChannel = Channel.NONE
        activePreemptor = null
    }
}
