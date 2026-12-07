package com.aura.aura_ui.zara

import org.apache.commons.codec.language.DoubleMetaphone
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Universal Action Intent Classification & Phonetic Contact Accuracy Engine.
 *
 * Enforces:
 * 1. Explicit separation across 26 user operations (OPEN != SEND, READ != REPLY, TYPE != SUBMIT,
 *    DOWNLOAD != OPEN Chrome).
 * 2. Phonetic & edit-distance contact ambiguity detection so STT mistakes like "Mohanraj" when the
 *    user holds "Monisha", or "Shanthosh" when "Shanmugam" is intended, trigger clarification rather
 *    than silently opening or messaging the wrong person.
 */
enum class ZaraActionType(val mutatesExternalWorld: Boolean, val isReadOnly: Boolean) {
    OPEN(false, true),
    NAVIGATE(false, true),
    FIND(false, true),
    READ(false, true),
    SEARCH(false, true),
    TYPE(false, false),
    PREPARE(false, false),
    SEND(true, false),
    SUBMIT(true, false),
    SAVE(true, false),
    EDIT(false, false),
    DELETE(true, false),
    SHARE(true, false),
    PLAY(false, false),
    PAUSE(false, false),
    STOP(false, false),
    SCROLL(false, true),
    TAP(false, false),
    SELECT(false, false),
    DOWNLOAD(true, false),
    UPLOAD(true, false),
    BOOK(true, false),
    ORDER(true, false),
    CALL(true, false),
    CANCEL(false, false),
    CONFIRM(false, false),
}

data class ZaraActionContract(
    val actionType: ZaraActionType,
    val prohibitsSubmit: Boolean = false,
    val readOnly: Boolean = actionType.isReadOnly,
    val targetApp: String? = null,
    val targetResource: String? = null,
) {
    /**
     * Validates that a Gemini tool call respects the turn's structural contract:
     * - If user requested TYPE-only ("type pannu, send pannadha"), no SEND / SUBMIT tool may fire.
     * - If user requested READ-only or OPEN-only, external SEND / COMMIT tools may not fire.
     */
    fun violationForTool(toolName: String, targetLabel: String? = null): String? {
        val sendOrSubmitTools = setOf("zara_whatsapp_send", "zara_sms", "notification_action")
        val lowerLabel = targetLabel?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val isCommitTap = lowerLabel in setOf("send", "submit", "post", "publish", "place order", "buy", "delete", "அனுப்பு")
        if (prohibitsSubmit && (toolName in sendOrSubmitTools || isCommitTap)) {
            return "contract_violation: user explicitly asked NOT to send/submit (TYPE-only mode). Prepare text in the field and stop."
        }
        if ((actionType == ZaraActionType.OPEN || actionType == ZaraActionType.READ) &&
            (toolName in sendOrSubmitTools || toolName == "zara_call_contact" || isCommitTap)
        ) {
            return "contract_violation: requested action is ${actionType.name} (read/open only), cannot execute SEND/SUBMIT."
        }
        return null
    }
}

sealed class ContactClarificationOutcome {
    data class ExactMatch(val displayName: String, val phoneNumber: String) : ContactClarificationOutcome()
    data class ConfusableNeedsClarification(
        val spokenText: String,
        val candidates: List<Pair<String, String>>,
        val clarificationQuestion: String,
    ) : ContactClarificationOutcome()
    data object NoMatch : ContactClarificationOutcome()
}

object ZaraSpeechAccuracyEngine {

    private val dm = DoubleMetaphone().apply { maxCodeLen = 6 }

    private val SUBMIT_PROHIBITION_PATTERNS = listOf(
        "send pannadha", "send pannadhe", "send panna vendaam", "send panna vendam",
        "don't send", "do not send", "without sending", "only type", "just type", "type mattum",
        "அனுப்பாத", "அனுப்ப வேண்டாம்", "டைப் மட்டும்",
    )

    private val READ_ONLY_PATTERNS = listOf(
        "padichu sollu", "message padi", "read message", "read email", "read latest",
        "inbox open", "open chat", "chat open pannu", "open instagram", "open youtube",
        "படித்து சொல்லு", "படி", "ஓபன் பண்ணு",
    )

    private val DOWNLOAD_PATTERNS = listOf(
        "download", "question paper", "question papers", "previous year", "டவுன்லோட்", "பதிவிறக்கு",
    )

    fun classifyActionContract(rawInput: String): ZaraActionContract {
        val lower = rawInput.lowercase(Locale.ROOT).trim()
        val prohibitsSubmit = SUBMIT_PROHIBITION_PATTERNS.any { lower.contains(it) }
        val isTypeCommand = (lower.contains("type") || lower.contains("draft") || lower.contains("prepare") || lower.contains("டைப்")) &&
            (prohibitsSubmit || (!lower.contains("send") && !lower.contains("anuppu") && !lower.contains("அனுப்பு")))
        val isDownload = DOWNLOAD_PATTERNS.any { lower.contains(it) }
        val hasCommitCue = lower.contains("send") || lower.contains("anuppu") || lower.contains("reply") ||
            lower.contains("delete") || lower.contains("book") || lower.contains("order") ||
            lower.contains("அனுப்பு") || lower.contains("கால்")
        val isRead = READ_ONLY_PATTERNS.any { lower.contains(it) } && !hasCommitCue
        val isPureOpen = (lower.startsWith("open ") || lower.endsWith(" open pannu") || lower.endsWith(" open pannunga") ||
            lower.contains(" open ") || lower.contains("launch ")) &&
            !hasCommitCue && !isDownload && !isTypeCommand &&
            !lower.contains("search") && !lower.contains("play") && !lower.contains("call")

        val action = when {
            isDownload -> ZaraActionType.DOWNLOAD
            prohibitsSubmit || isTypeCommand -> ZaraActionType.TYPE
            isRead && (lower.contains("padi") || lower.contains("read") || lower.contains("படி")) -> ZaraActionType.READ
            isPureOpen || isRead -> ZaraActionType.OPEN
            lower.contains("send") || lower.contains("anuppu") || lower.contains("அனுப்பு") -> ZaraActionType.SEND
            lower.contains("call") || lower.contains("dial") || lower.contains("கால்") -> ZaraActionType.CALL
            lower.contains("search") || lower.contains("தேடு") -> ZaraActionType.SEARCH
            else -> ZaraActionType.SEARCH
        }
        return ZaraActionContract(
            actionType = action,
            prohibitsSubmit = prohibitsSubmit || action == ZaraActionType.TYPE,
            readOnly = action.isReadOnly,
        )
    }

    /**
     * Checks a spoken contact token against saved contacts without silently picking an unrequested
     * high-frequency name (prevents "Monisha" -> "Mohanraj" or "Shanmugam" -> "Shanthosh" confusion).
     */
    fun checkContactAmbiguity(
        spokenName: String,
        savedContacts: List<Pair<String, String>>,
        tamil: Boolean,
    ): ContactClarificationOutcome {
        val query = spokenName.trim().lowercase(Locale.ROOT)
        if (query.isBlank() || savedContacts.isEmpty()) return ContactClarificationOutcome.NoMatch

        val exact = savedContacts.filter { (name, _) ->
            name.trim().lowercase(Locale.ROOT) == query ||
                name.trim().lowercase(Locale.ROOT).split(Regex("\\s+")).contains(query)
        }
        if (exact.size == 1) {
            return ContactClarificationOutcome.ExactMatch(exact[0].first, exact[0].second)
        }
        if (exact.size > 1) {
            val names = exact.take(3).joinToString(", ") { it.first }
            val q = if (tamil) "$names — இதுல யாரைத் தேர்வு செய்யணும்?" else "Multiple contacts match $spokenName ($names). Which one?"
            return ContactClarificationOutcome.ConfusableNeedsClarification(spokenName, exact.take(4), q)
        }

        val queryPhonetic = phoneticKey(query)
        val confusable = savedContacts.mapNotNull { entry ->
            val cand = entry.first.trim().lowercase(Locale.ROOT)
            val candFirst = cand.substringBefore(' ')
            val dist = levenshtein(query, candFirst)
            val maxLen = max(query.length, candFirst.length).coerceAtLeast(1)
            val sim = 1.0 - dist.toDouble() / maxLen.toDouble()
            val candPhonetic = phoneticKey(candFirst)
            val phonMatch = queryPhonetic.isNotEmpty() && (
                queryPhonetic == candPhonetic ||
                    (queryPhonetic.length >= 2 && candPhonetic.length >= 2 && queryPhonetic.take(2) == candPhonetic.take(2) && sim >= 0.30)
                )
            val sharedPrefix = query.take(2) == candFirst.take(2) && sim >= 0.30
            if (phonMatch || sim >= 0.50 || sharedPrefix) entry to sim else null
        }.sortedByDescending { it.second }.map { it.first }.distinctBy { it.first }.take(3)

        if (confusable.isNotEmpty()) {
            val c1 = confusable[0].first
            val q = if (confusable.size >= 2) {
                if (tamil) "${confusable[0].first}-வா, ${confusable[1].first}-வா?" else "Did you mean ${confusable[0].first} or ${confusable[1].first}?"
            } else {
                if (tamil) "$c1-வா சொன்னீங்க?" else "Did you mean $c1?"
            }
            return ContactClarificationOutcome.ConfusableNeedsClarification(spokenName, confusable, q)
        }
        return ContactClarificationOutcome.NoMatch
    }

    private fun phoneticKey(word: String): String =
        runCatching { dm.encode(word.replace(Regex("[^a-zA-Z]"), "")) }.getOrNull().orEmpty()

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        return prev[b.length]
    }
}
