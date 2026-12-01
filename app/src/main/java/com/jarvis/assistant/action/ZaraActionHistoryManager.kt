package com.jarvis.assistant.action

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * ZARA AI — Action History Manager
 *
 * Maintains a thread-safe audit trail of planned, validated, executed,
 * and verified Android actions.
 */
object ZaraActionHistoryManager {

    data class HistoryEntry(
        val timestampMs: Long = System.currentTimeMillis(),
        val capability: ZaraCapabilityRegistry.CapabilityId,
        val status: ZaraCapabilityRegistry.ExecutionStatus,
        val target: String,
        val summary: String,
        val isVerified: Boolean
    ) {
        val formattedTime: String
            get() = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestampMs))
    }

    private const val MAX_HISTORY = 100
    private val history = ConcurrentLinkedDeque<HistoryEntry>()

    fun record(
        capability: ZaraCapabilityRegistry.CapabilityId,
        status: ZaraCapabilityRegistry.ExecutionStatus,
        target: String,
        summary: String,
        isVerified: Boolean
    ) {
        val entry = HistoryEntry(
            capability = capability,
            status = status,
            target = target,
            summary = summary,
            isVerified = isVerified
        )
        history.addFirst(entry)
        while (history.size > MAX_HISTORY) {
            history.removeLast()
        }
    }

    fun getRecentHistory(limit: Int = 10): List<HistoryEntry> {
        return history.take(limit)
    }

    fun clear() {
        history.clear()
    }
}
