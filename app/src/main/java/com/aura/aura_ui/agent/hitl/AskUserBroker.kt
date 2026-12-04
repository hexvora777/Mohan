package com.aura.aura_ui.agent.hitl

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * One in-flight question the agent is waiting on. [options] are tap-to-answer
 * chips (0–4); the UI always adds an "Other…" free-text affordance on top.
 */
data class PendingQuestion(
    val id: String,
    val question: String,
    val options: List<String>,
)

sealed interface AskUserAnswer {
    /** The user tapped an option or typed a free-text answer. */
    data class Answered(val text: String) : AskUserAnswer

    /** The user explicitly closed the question without answering. */
    data object Dismissed : AskUserAnswer

    /** No answer arrived within the deadline. */
    data object Timeout : AskUserAnswer

    /** A question was already pending — questions never stack. */
    data object Busy : AskUserAnswer
}

/**
 * HITL rendezvous between the agent loop (suspends in [ask]) and whatever UI
 * is showing (observes [pending], calls [answer]/[dismiss]).
 *
 * Deliberately UI-agnostic: the overlay chat renders chips, the Live voice
 * plane speaks the question, a notification can mirror it — all against this
 * one StateFlow. Single-question discipline: the agent is sequential, so a
 * second concurrent [ask] gets [AskUserAnswer.Busy] instead of clobbering the
 * first (and the model is told not to stack questions).
 */
class AskUserBroker {

    private val _pending = MutableStateFlow<PendingQuestion?>(null)
    val pending: StateFlow<PendingQuestion?> = _pending.asStateFlow()

    private var deferred: CompletableDeferred<AskUserAnswer>? = null

    /**
     * True while the phone is locked; set by `AuraOverlayService`. [answer] refuses then.
     * - Why: the card is an accessibility overlay and the notification has buttons, and both can
     *   show over the lock screen. Whoever holds a locked phone is not known to be the user, so
     *   no chip, button or spoken word may approve a step until it is unlocked.
     */
    @Volatile
    var isLocked: () -> Boolean = { false }
    private val seq = AtomicLong(0)

    suspend fun ask(question: String, options: List<String>, timeoutMs: Long): AskUserAnswer {
        val d = CompletableDeferred<AskUserAnswer>()
        val q = PendingQuestion("q${seq.incrementAndGet()}", question, options)
        synchronized(this) {
            if (deferred != null) return AskUserAnswer.Busy
            deferred = d
            _pending.value = q
        }
        return try {
            withTimeoutOrNull(timeoutMs) { d.await() } ?: AskUserAnswer.Timeout
        } finally {
            synchronized(this) {
                if (deferred === d) {
                    deferred = null
                    _pending.value = null
                }
            }
        }
    }

    /** UI answer path. False when [id] is stale (question already resolved/replaced) or the phone is locked. */
    fun answer(id: String, text: String): Boolean = synchronized(this) {
        if (isLocked()) return false
        val q = _pending.value ?: return false
        if (q.id != id) return false
        deferred?.complete(AskUserAnswer.Answered(text)) ?: return false
        true
    }

    /** UI close-without-answer path. */
    fun dismiss(id: String) {
        synchronized(this) {
            val q = _pending.value ?: return
            if (q.id != id) return
            deferred?.complete(AskUserAnswer.Dismissed)
        }
    }

    /** Run teardown: resolve anything still waiting so the agent never hangs. */
    fun cancelAll() {
        synchronized(this) {
            deferred?.complete(AskUserAnswer.Dismissed)
            _actionState.value = _actionState.value?.let {
                if (it.status == PendingActionStatus.PENDING_CONFIRMATION) {
                    it.copy(status = PendingActionStatus.CANCELLED)
                } else {
                    it
                }
            }
        }
    }

    private val _actionState = MutableStateFlow<PendingActionRecord?>(null)
    val actionState: StateFlow<PendingActionRecord?> = _actionState.asStateFlow()

    @Synchronized
    fun beginAction(
        threadId: String,
        actionType: String,
        recipient: String,
        targetApp: String,
        messageContent: String,
        selectedTool: String,
        ttlMs: Long = 120_000L,
    ): PendingActionRecord {
        val now = System.currentTimeMillis()
        val record = PendingActionRecord(
            requestId = "act_${seq.incrementAndGet()}",
            conversationId = threadId,
            actionType = actionType,
            recipient = recipient,
            targetApp = targetApp,
            messageContent = messageContent,
            selectedTool = selectedTool,
            createdAtMs = now,
            expiresAtMs = now + ttlMs,
            status = PendingActionStatus.PENDING_CONFIRMATION,
        )
        _actionState.value = record
        return record
    }

    @Synchronized
    fun markActionConfirmed(requestId: String? = null): PendingActionRecord? {
        val current = _actionState.value ?: return null
        if (requestId != null && current.requestId != requestId) return null
        val now = System.currentTimeMillis()
        if (now > current.expiresAtMs) {
            _actionState.value = current.copy(status = PendingActionStatus.EXPIRED)
            return null
        }
        if (current.status != PendingActionStatus.PENDING_CONFIRMATION) return null
        return current.copy(status = PendingActionStatus.CONFIRMED).also { _actionState.value = it }
    }

    @Synchronized
    fun markActionDenied(requestId: String? = null) {
        val current = _actionState.value ?: return
        if (requestId != null && current.requestId != requestId) return
        _actionState.value = current.copy(status = PendingActionStatus.DENIED)
    }

    @Synchronized
    fun markActionExecuting(requestId: String? = null): PendingActionRecord? {
        val current = _actionState.value ?: return null
        if (requestId != null && current.requestId != requestId) return null
        if (current.status == PendingActionStatus.COMPLETED || current.status == PendingActionStatus.DENIED) return null
        return current.copy(status = PendingActionStatus.EXECUTING).also { _actionState.value = it }
    }

    @Synchronized
    fun markActionVerifying(requestId: String? = null) {
        val current = _actionState.value ?: return
        if (requestId != null && current.requestId != requestId) return
        _actionState.value = current.copy(status = PendingActionStatus.VERIFYING)
    }

    @Synchronized
    fun markActionCompleted(evidence: String, requestId: String? = null) {
        val current = _actionState.value ?: return
        if (requestId != null && current.requestId != requestId) return
        _actionState.value = current.copy(
            status = PendingActionStatus.COMPLETED,
            verificationResult = evidence,
        )
    }

    @Synchronized
    fun markActionFailed(reason: String, cancelled: Boolean = false, requestId: String? = null) {
        val current = _actionState.value ?: return
        if (requestId != null && current.requestId != requestId) return
        _actionState.value = current.copy(
            status = if (cancelled) PendingActionStatus.CANCELLED else PendingActionStatus.FAILED,
            verificationResult = reason,
        )
    }

    companion object {
        /** Process-wide instance shared by the agent loop, overlay UI, and Live plane. */
        val shared = AskUserBroker()
    }
}

enum class PendingActionStatus {
    PENDING_CONFIRMATION,
    CONFIRMED,
    DENIED,
    EXECUTING,
    VERIFYING,
    COMPLETED,
    CANCELLED,
    FAILED,
    EXPIRED,
}

data class PendingActionRecord(
    val requestId: String,
    val conversationId: String,
    val actionType: String,
    val recipient: String,
    val targetApp: String,
    val messageContent: String,
    val selectedTool: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val status: PendingActionStatus,
    val verificationResult: String? = null,
)

/**
 * Formats pending HITL questions for TTS voice prompts.
 *
 * - For send/action confirmation cards (`Send / Edit / Cancel` or `Allow / Deny`), never reads all
 *   button labels aloud — asks one concise question (`Should I send this message?` /
 *   `இந்த மெசேஜை அனுப்பவா?`), while leaving all buttons visible on the card and voice-selectable.
 */
object QuestionSpeechFormatter {

    private val ACTION_CARD_OPTIONS = setOf("send", "approve", "allow", "edit", "cancel", "deny")

    fun format(pending: PendingQuestion, prefersTamil: Boolean): String {
        val q = pending.question.trim()
        val isActionCard = pending.options.isNotEmpty() &&
            pending.options.any { it.trim().lowercase() in ACTION_CARD_OPTIONS } &&
            pending.options.all {
                val lower = it.trim().lowercase()
                lower in ACTION_CARD_OPTIONS || lower.startsWith("allow in") || lower.startsWith("send, don't ask")
            }

        if (isActionCard) {
            if (q.endsWith("Send it?", ignoreCase = true)) {
                val summary = q.dropLast("Send it?".length)
                    .trim()
                    .replace(Regex("\\s+"), " ")
                return if (prefersTamil) {
                    if (summary.isNotEmpty()) "$summary — இந்த மெசேஜை அனுப்பவா?" else "இந்த மெசேஜை அனுப்பவா?"
                } else {
                    if (summary.isNotEmpty()) "$summary Should I send this message?" else "Should I send this message?"
                }
            }
            return if (prefersTamil && q.equals("Send?", ignoreCase = true)) {
                "இந்த மெசேஜை அனுப்பவா?"
            } else {
                q
            }
        }

        if (pending.options.isEmpty()) {
            if (prefersTamil && q == "What message would you like to send instead?") {
                return "அதற்கு பதிலாக என்ன மெசேஜ் அனுப்பணும்?"
            }
            return q
        }

        return buildString {
            append(q)
            if (prefersTamil) {
                append(" — ")
                append(
                    pending.options.mapIndexed { i, opt ->
                        if (i == pending.options.lastIndex && pending.options.size > 1) "அல்லது $opt" else opt
                    }.joinToString(", "),
                )
                append(" சொல்லுங்கள்.")
            } else {
                append(" You can say ")
                append(
                    pending.options.mapIndexed { i, opt ->
                        if (i == pending.options.lastIndex && pending.options.size > 1) "or $opt" else opt
                    }.joinToString(", "),
                )
                append(".")
            }
        }
    }
}
