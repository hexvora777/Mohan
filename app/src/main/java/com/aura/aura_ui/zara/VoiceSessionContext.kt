package com.aura.aura_ui.zara

import java.util.Locale

/**
 * Shared conversational context & slot memory for ZARA AI.
 *
 * Bridges ALL execution lanes (direct commands, multi-task plans, `VoiceFastBrain` QA, `AgentCore`,
 * and `LiveVoice`) so follow-ups like `"Athaye YouTube-la play pannu"` or
 * `"Hey Zara, naan sonnadhu purinjucha?"` resolve cleanly without mixing stale expired conversations
 * or Zara's own spoken replies.
 */
class VoiceSessionContext(
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val contextTtlMs: Long = DEFAULT_CONTEXT_TTL_MS,
) {
    data class ConversationTurn(
        val role: String, // "user" | "assistant"
        val text: String,
        val intent: String? = null,
        val timestampMs: Long,
    )

    data class PendingClarification(
        val task: VoiceSubTask,
        val originalUtterance: String,
        val question: String,
        val createdAtMs: Long,
    )

    data class ContextSnapshot(
        val recentTurns: List<ConversationTurn>,
        val lastUserUtterance: String?,
        val lastAssistantReply: String?,
        val lastRecommendedSong: String?,
        val lastRecommendedArtist: String?,
        val lastSearchQuery: String?,
        val lastContactName: String?,
        val lastOpenedApp: String?,
        val lastActionSummary: String?,
        val pendingClarification: PendingClarification?,
        val contextIds: List<String>,
    ) {
        fun isEmpty(): Boolean =
            recentTurns.isEmpty() && lastRecommendedSong == null && lastContactName == null && lastSearchQuery == null
    }

    private val lock = Any()
    private val turns = ArrayDeque<ConversationTurn>(MAX_TURNS + 2)
    private var lastActivityAtMs: Long = 0L
    private var lastRecommendedSong: String? = null
    private var lastRecommendedArtist: String? = null
    private var lastSearchQuery: String? = null
    private var lastContactName: String? = null
    private var lastOpenedApp: String? = null
    private var lastActionSummary: String? = null
    private var pendingClarification: PendingClarification? = null
    private var pendingFollowUpTasks: List<VoiceSubTask> = emptyList()

    fun snapshot(): ContextSnapshot = synchronized(lock) {
        pruneIfExpiredLocked()
        val lastUser = turns.lastOrNull { it.role == "user" }?.text
        val lastAsst = turns.lastOrNull { it.role == "assistant" }?.text
        val ids = buildList {
            if (turns.isNotEmpty()) add("turns:${turns.size}")
            lastRecommendedSong?.let { add("song:${it.take(32)}") }
            lastContactName?.let { add("contact:${it.take(24)}") }
            lastOpenedApp?.let { add("app:${it.take(24)}") }
            pendingClarification?.let { add("clarify:${it.task.intent.name}") }
        }
        ContextSnapshot(
            recentTurns = turns.toList(),
            lastUserUtterance = lastUser,
            lastAssistantReply = lastAsst,
            lastRecommendedSong = lastRecommendedSong,
            lastRecommendedArtist = lastRecommendedArtist,
            lastSearchQuery = lastSearchQuery,
            lastContactName = lastContactName,
            lastOpenedApp = lastOpenedApp,
            lastActionSummary = lastActionSummary,
            pendingClarification = pendingClarification,
            contextIds = ids,
        )
    }

    fun recordUserTurn(text: String, intent: String? = null) = synchronized(lock) {
        val clean = text.trim()
        if (clean.isEmpty()) return@synchronized
        pruneIfExpiredLocked()
        val now = clockMs()
        lastActivityAtMs = now
        // Suppress accidental duplicate insertion within 2 seconds.
        val last = turns.lastOrNull()
        if (last != null && last.role == "user" && last.text.equals(clean, ignoreCase = true) && now - last.timestampMs < 2_000L) {
            return@synchronized
        }
        turns.addLast(ConversationTurn(role = "user", text = clean, intent = intent, timestampMs = now))
        while (turns.size > MAX_TURNS) turns.removeFirst()
    }

    fun recordAssistantTurn(
        text: String,
        recommendedSong: String? = null,
        recommendedArtist: String? = null,
        searchQuery: String? = null,
        contactName: String? = null,
        openedApp: String? = null,
        actionSummary: String? = null,
    ) = synchronized(lock) {
        val clean = text.trim()
        if (clean.isEmpty()) return@synchronized
        val now = clockMs()
        lastActivityAtMs = now
        val last = turns.lastOrNull()
        if (last != null && last.role == "assistant" && last.text.equals(clean, ignoreCase = true) && now - last.timestampMs < 2_000L) {
            return@synchronized
        }
        turns.addLast(ConversationTurn(role = "assistant", text = clean, timestampMs = now))
        while (turns.size > MAX_TURNS) turns.removeFirst()

        recommendedSong?.trim()?.takeIf { it.isNotEmpty() }?.let { lastRecommendedSong = it }
        recommendedArtist?.trim()?.takeIf { it.isNotEmpty() }?.let { lastRecommendedArtist = it }
        searchQuery?.trim()?.takeIf { it.isNotEmpty() }?.let { lastSearchQuery = it }
        contactName?.trim()?.takeIf { it.isNotEmpty() }?.let { lastContactName = it }
        openedApp?.trim()?.takeIf { it.isNotEmpty() }?.let { lastOpenedApp = it }
        actionSummary?.trim()?.takeIf { it.isNotEmpty() }?.let { lastActionSummary = it }
    }

    fun setPendingClarification(
        task: VoiceSubTask,
        originalUtterance: String,
        question: String,
        remainingTasks: List<VoiceSubTask> = emptyList(),
    ) = synchronized(lock) {
        val now = clockMs()
        lastActivityAtMs = now
        pendingClarification = PendingClarification(task, originalUtterance, question, now)
        pendingFollowUpTasks = remainingTasks
    }

    fun consumePendingClarification(): Pair<PendingClarification, List<VoiceSubTask>>? = synchronized(lock) {
        pruneIfExpiredLocked()
        val p = pendingClarification ?: return@synchronized null
        val rem = pendingFollowUpTasks
        pendingClarification = null
        pendingFollowUpTasks = emptyList()
        p to rem
    }

    fun clearPendingClarification() = synchronized(lock) {
        pendingClarification = null
        pendingFollowUpTasks = emptyList()
    }

    /** True if [heardText] is likely an acoustic echo of Zara's very recent speech output. */
    fun isRecentAssistantContamination(heardText: String, windowMs: Long = ECHO_WINDOW_MS): Boolean = synchronized(lock) {
        val cleanHeard = normalizeForEcho(heardText)
        if (cleanHeard.length < 3) return@synchronized false
        val now = clockMs()
        val recentAssistant = turns.lastOrNull { it.role == "assistant" } ?: return@synchronized false
        if (now - recentAssistant.timestampMs > windowMs) return@synchronized false
        val cleanSpoken = normalizeForEcho(recentAssistant.text)
        if (cleanSpoken.isBlank()) return@synchronized false
        if (cleanSpoken.contains(cleanHeard)) return@synchronized true
        val hWords = cleanHeard.split(' ').filter { it.length >= 2 }
        val sWords = cleanSpoken.split(' ').toSet()
        hWords.isNotEmpty() && hWords.all { it in sWords }
    }

    fun clear() = synchronized(lock) {
        turns.clear()
        lastActivityAtMs = 0L
        lastRecommendedSong = null
        lastRecommendedArtist = null
        lastSearchQuery = null
        lastContactName = null
        lastOpenedApp = null
        lastActionSummary = null
        pendingClarification = null
        pendingFollowUpTasks = emptyList()
    }

    private fun pruneIfExpiredLocked() {
        val now = clockMs()
        if (lastActivityAtMs > 0L && now - lastActivityAtMs > contextTtlMs) {
            turns.clear()
            lastRecommendedSong = null
            lastRecommendedArtist = null
            lastSearchQuery = null
            lastContactName = null
            lastOpenedApp = null
            lastActionSummary = null
            pendingClarification = null
            pendingFollowUpTasks = emptyList()
            lastActivityAtMs = 0L
        } else {
            // Clarifications expire sooner (2 minutes) if user moves on.
            pendingClarification?.let { p ->
                if (now - p.createdAtMs > CLARIFICATION_TTL_MS) {
                    pendingClarification = null
                    pendingFollowUpTasks = emptyList()
                }
            }
        }
    }

    private fun normalizeForEcho(text: String): String =
        text.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    companion object {
        private const val MAX_TURNS = 12
        const val DEFAULT_CONTEXT_TTL_MS = 10 * 60_000L
        private const val CLARIFICATION_TTL_MS = 2 * 60_000L
        private const val ECHO_WINDOW_MS = 3_500L

        /** Shared singleton backing active voice sessions across AuraOverlayService & Engine helpers. */
        val shared = VoiceSessionContext()

        /**
         * Best-effort extraction of a clean "Title - Artist" / song name from a ZARA song
         * recommendation reply so follow-ups like `"Athaye YouTube-la play pannu"` resolve cleanly.
         */
        fun extractRecommendedSongTitle(reply: String): String? {
            val clean = reply.replace(Regex("[*#`~]+"), " ").replace(Regex("\\s+"), " ").trim()
            if (clean.isEmpty()) return null
            // Look for quoted title first: "Munbe Vaa", 'Why This Kolaveri Di'
            val quoted = Regex("[\"“'‘]([^\"”'’]{2,60})[\"”'’]").find(clean)?.groupValues?.getOrNull(1)?.trim()
            if (!quoted.isNullOrBlank()) return quoted
            // Look for "Song - Artist" / "Song by Artist" pattern inside the first sentence
            val byArtist = Regex("([A-Za-z0-9][A-Za-z0-9\\s'&-]{1,42})\\s+(?:by|from)\\s+([A-Za-z0-9][A-Za-z0-9\\s.&-]{1,30})", RegexOption.IGNORE_CASE)
                .find(clean)
            if (byArtist != null) {
                val song = byArtist.groupValues[1].trim()
                val tailWords = song.split(' ').takeLast(4).joinToString(" ")
                return "$tailWords ${byArtist.groupValues[2].trim()}".trim()
            }
            return null
        }
    }
}
