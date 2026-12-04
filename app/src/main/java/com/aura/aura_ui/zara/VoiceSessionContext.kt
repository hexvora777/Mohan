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
        val lastVideoQuery: String? = null,
        val lastVideoTitle: String? = null,
        val lastVideoUrl: String? = null,
        val lastMediaApp: String? = null,
        val lastMediaTitle: String? = null,
    ) {
        fun isEmpty(): Boolean =
            recentTurns.isEmpty() &&
                lastRecommendedSong == null &&
                lastVideoQuery == null &&
                lastVideoTitle == null &&
                lastMediaTitle == null &&
                lastContactName == null &&
                lastSearchQuery == null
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
    private var lastVideoQuery: String? = null
    private var lastVideoTitle: String? = null
    private var lastVideoUrl: String? = null
    private var lastMediaApp: String? = null
    private var lastMediaTitle: String? = null
    private var pendingClarification: PendingClarification? = null
    private var pendingFollowUpTasks: List<VoiceSubTask> = emptyList()

    fun snapshot(): ContextSnapshot = synchronized(lock) {
        pruneIfExpiredLocked()
        val lastUser = turns.lastOrNull { it.role == "user" }?.text
        val lastAsst = turns.lastOrNull { it.role == "assistant" }?.text
        val ids = buildList {
            if (turns.isNotEmpty()) add("turns:${turns.size}")
            lastRecommendedSong?.let { add("song:${it.take(32)}") }
            lastVideoTitle?.let { add("video:${it.take(32)}") }
                ?: lastVideoQuery?.let { add("videoq:${it.take(32)}") }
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
            lastVideoQuery = lastVideoQuery,
            lastVideoTitle = lastVideoTitle,
            lastVideoUrl = lastVideoUrl,
            lastMediaApp = lastMediaApp,
            lastMediaTitle = lastMediaTitle,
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
        videoQuery: String? = null,
        videoTitle: String? = null,
        videoUrl: String? = null,
        mediaApp: String? = null,
        mediaTitle: String? = null,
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
        videoQuery?.trim()?.takeIf { it.isNotEmpty() }?.let { lastVideoQuery = it }
        videoTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { lastVideoTitle = it }
        videoUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { lastVideoUrl = it }
        mediaApp?.trim()?.takeIf { it.isNotEmpty() }?.let { lastMediaApp = it }
        mediaTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { lastMediaTitle = it }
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

    fun peekPendingClarification(): PendingClarification? = synchronized(lock) {
        pruneIfExpiredLocked()
        pendingClarification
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
        val now = clockMs()
        val recentAssistant = turns.lastOrNull { it.role == "assistant" } ?: return@synchronized false
        if (now - recentAssistant.timestampMs > windowMs) return@synchronized false
        pruneIfExpiredLocked()
        isLikelyEchoContamination(
            heardText = heardText,
            spokenText = recentAssistant.text,
            hasPendingClarification = pendingClarification != null,
        )
    }

    fun clear() = synchronized(lock) {
        resetAllLocked()
    }

    private fun resetAllLocked() {
        turns.clear()
        lastActivityAtMs = 0L
        lastRecommendedSong = null
        lastRecommendedArtist = null
        lastSearchQuery = null
        lastContactName = null
        lastOpenedApp = null
        lastActionSummary = null
        lastVideoQuery = null
        lastVideoTitle = null
        lastVideoUrl = null
        lastMediaApp = null
        lastMediaTitle = null
        pendingClarification = null
        pendingFollowUpTasks = emptyList()
    }

    private fun pruneIfExpiredLocked() {
        val now = clockMs()
        if (lastActivityAtMs > 0L && now - lastActivityAtMs > contextTtlMs) {
            resetAllLocked()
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
        private const val MAX_TURNS = 16
        const val DEFAULT_CONTEXT_TTL_MS = 10 * 60_000L
        private const val CLARIFICATION_TTL_MS = 2 * 60_000L
        private const val ECHO_WINDOW_MS = 3_500L

        private val PROTECTED_SHORT_ANSWERS = setOf(
            "yes", "no", "ok", "okay", "yeah", "yep", "nope", "sure",
            "allow", "approve", "approved", "send", "send it", "edit", "change", "changes", "deny",
            "continue", "resume", "cancel", "stop", "call", "play", "open",
            "seri", "seringa", "sari", "aama", "aamam", "aamanga", "illa", "illai", "illanga",
            "anuppu", "anuppunga", "maathu", "maathunga", "vendam",
            "podu", "pannu", "pannunga", "vidu", "pothum", "niruthu",
            "ஆமா", "ஆமாம்", "ஆமாங்க", "இல்ல", "இல்லை", "இல்லங்க", "சரி", "சரிங்க",
            "போதும்", "நிறுத்து", "அனுப்பு", "அனுப்புங்க", "மாத்து", "மாத்துங்க", "வேண்டாம்",
        )

        /** Shared singleton backing active voice sessions across AuraOverlayService & Engine helpers. */
        val shared = VoiceSessionContext()

        /**
         * Shared self-echo discriminator for [VoiceLoop] and [VoiceSessionContext].
         * Exempts valid short answers ("Yes", "No", "ஆமா", "இல்ல", "Continue", "Seri") and
         * short replies during active clarification so prompts don't silence real user input.
         */
        fun isLikelyEchoContamination(
            heardText: String,
            spokenText: String,
            hasPendingClarification: Boolean = false,
        ): Boolean {
            if (spokenText.isBlank()) return false
            val norm = { t: String ->
                t.lowercase(Locale.ROOT)
                    .replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s]+"), " ")
                    .replace(Regex("\\s+"), " ")
                    .trim()
            }
            val h = norm(heardText)
            val s = norm(spokenText)
            if (h.length < 2 || s.isBlank()) return false
            if (h in PROTECTED_SHORT_ANSWERS) return false

            val hWords = h.split(' ').filter { it.isNotEmpty() }
            if (hasPendingClarification && hWords.size <= 4 && h.length < 28) {
                return h.length >= 18 && s.contains(h)
            }
            if (hWords.size == 1 && h.length < 10) {
                return false
            }
            if (h.length >= 10 && s.contains(h)) return true
            val contentWords = hWords.filter { it.length >= 2 }
            val sWords = s.split(' ').toSet()
            return contentWords.size >= 3 && contentWords.all { it in sWords }
        }

        /**
         * Best-effort extraction of a clean song title from a ZARA song recommendation reply so
         * follow-ups like `"Athaye YouTube-la play pannu"` resolve cleanly to the actual suggested
         * song (never returning apostrophe contractions or falling back to a random hardcoded title).
         */
        fun extractRecommendedSongTitle(reply: String): String? {
            val clean = reply.replace(Regex("[*#`~]+"), " ").replace(Regex("\\s+"), " ").trim()
            if (clean.isEmpty()) return null
            // 1. Double-quoted title first: "Munbe Vaa"
            val doubleQuoted = Regex("[\"“]([^\"”]{2,60})[\"”]")
                .find(clean)?.groupValues?.getOrNull(1)?.trim()
                ?.takeIf { !isGenericSongWord(it) }
            if (!doubleQuoted.isNullOrBlank()) return doubleQuoted
            // 2. Standalone single-quoted title (avoid catching apostrophe contractions like "It's ... you'll")
            val singleQuoted = Regex("(?:^|[\\s:(—-])['‘]([^'’]{2,60})['’](?=[\\s.,)!?]|$)")
                .find(clean)?.groupValues?.getOrNull(1)?.trim()
                ?.takeIf { !isGenericSongWord(it) }
            if (!singleQuoted.isNullOrBlank()) return singleQuoted
            // 3. "Song - Artist" / "Song by Artist" pattern
            val byArtist = Regex("([A-Za-z0-9][A-Za-z0-9\\s&-]{1,56})\\s+(?:by|from)\\s+([A-Za-z0-9][A-Za-z0-9\\s.&-]{1,30})", RegexOption.IGNORE_CASE)
                .find(clean)
            if (byArtist != null) {
                val song = byArtist.groupValues[1].trim()
                    .replace(
                        Regex(
                            "(?i)^(?:.*\\b(?:try|suggest(?:ing)?|recommend(?:ing)?|listen(?:ing)?\\s+to|listen|play(?:ing)?|check\\s+out|how\\s+about)\\s+)+",
                        ),
                        "",
                    )
                    .trim()
                val tailWords = song.split(' ').filter { it.isNotBlank() }.takeLast(4).joinToString(" ")
                val artist = byArtist.groupValues[2].trim().trimEnd('.', ',', '!', '?')
                val combined = "$tailWords $artist".trim()
                if (tailWords.isNotBlank() && !isGenericSongWord(tailWords)) return combined
            }
            // 4. Dash/colon suggestion: "... suggest பண்றேன் — Title (Artist)" or "Try Title - Artist"
            val dashOrColon = Regex("(?:—|:|\\s-\\s)\\s*([A-Za-z\\u0B80-\\u0BFF][A-Za-z0-9\\u0B80-\\u0BFF\\s&-]{1,44}?)(?:\\s*[-–]\\s*[A-Za-z0-9.\\s]{2,28}|\\s*\\([^)]{2,40}\\))")
                .find(clean)?.groupValues?.getOrNull(1)?.trim()
                ?.takeIf { !isGenericSongWord(it) }
            if (!dashOrColon.isNullOrBlank()) return dashOrColon
            // 5. Unquoted Tanglish/Tamil song noun framing: "Try Vaseegara song" / "Vaseegara பாடல்"
            val unquotedSong = Regex("(?:try|listen\\s+to|பண்றேன்|கேளுங்க|பாருங்க)[:\\s—-]*([A-Za-z\\u0B80-\\u0BFF][A-Za-z0-9\\u0B80-\\u0BFF\\s&-]{1,40}?)\\s+(?:song|paattu|பாடல்|பாட்டு)\\b", RegexOption.IGNORE_CASE)
                .find(clean)?.groupValues?.getOrNull(1)?.trim()
                ?.takeIf { !isGenericSongWord(it) }
            if (!unquotedSong.isNullOrBlank()) return unquotedSong
            return null
        }

        private fun isGenericSongWord(text: String): Boolean {
            val low = text.lowercase(Locale.ROOT).trim()
            return low in setOf("song", "songs", "tamil", "tamil song", "nalla", "good", "good song", "nalla tamil song", "தமிழ்", "பாட்டு", "பாடல்", "music")
        }
    }
}
