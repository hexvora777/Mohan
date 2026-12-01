package com.aura.aura_ui.agentcore

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Mohan AI — Intelligent Single Confirmation Manager
 *
 * Implements a centralized, risk-based confirmation policy with duplicate execution protection:
 *
 * 1. Category A (No confirmation needed):
 *    - Open apps, tell time, battery status, volume, flashlight, general Q&A, web search.
 *    -> Executes immediately without asking.
 *
 * 2. Category B (Single confirmation):
 *    - WhatsApp messages, SMS, emails, notification replies, consequential external actions.
 *    -> Asks EXACTLY ONCE in natural colloquial Tamil/Tanglish/English:
 *       "Rahul-kku WhatsApp message send pannava?" / "Should I send this message to Rahul?"
 *    -> User says YES ("yes", "ama", "sari", "send pannu", "kandippa", "ok", "go ahead") -> Executes.
 *    -> User says NO ("no", "illai", "vendaam", "cancel", "stop", "don't send") -> Cancels.
 *
 * 3. Category C (Strong confirmation):
 *    - Deleting important files, factory reset, financial actions.
 *
 * 4. Idempotency Protection:
 *    - 30-second TTL Idempotency Cache prevents duplicate tool executions and retries.
 */
object IntelligentConfirmationManager {

    private const val TAG = "MohanConfirmManager"

    enum class RiskCategory {
        CATEGORY_A_NO_CONFIRMATION,     // Direct execution
        CATEGORY_B_SINGLE_CONFIRMATION, // Ask once, execute on confirmation
        CATEGORY_C_STRONG_CONFIRMATION  // Strong explicit confirmation
    }

    enum class ConfirmationStatus {
        PENDING,
        AUTHORIZED,
        CANCELLED,
        EXPIRED
    }

    data class PendingAction(
        val actionId: String = UUID.randomUUID().toString(),
        val actionType: String,
        val recipient: String,
        val phoneNumber: String? = null,
        val content: String,
        val spokenPrompt: String,
        val authToken: String = "AUTH_" + UUID.randomUUID().toString().take(8),
        val replyAction: Any? = null,
        val createdAt: Long = System.currentTimeMillis(),
        val expiresAt: Long = System.currentTimeMillis() + 60_000L,
        var status: ConfirmationStatus = ConfirmationStatus.PENDING
    )

    sealed class ConfirmationResult {
        data class AwaitingConfirmation(val action: PendingAction, val spokenPrompt: String) : ConfirmationResult()
        data class Authorized(val action: PendingAction) : ConfirmationResult()
        data class Cancelled(val action: PendingAction) : ConfirmationResult()
        data class AlreadyExecuted(val actionKey: String) : ConfirmationResult()
        object Expired : ConfirmationResult()
        object NoPendingAction : ConfirmationResult()
    }

    private val _activeAction = MutableStateFlow<PendingAction?>(null)
    val activeAction: StateFlow<PendingAction?> = _activeAction.asStateFlow()

    // 30-second TTL Idempotency cache: actionKey -> timestamp
    private val recentlyExecutedActions = ConcurrentHashMap<String, Long>()
    private const val IDEMPOTENCY_WINDOW_MS = 30_000L

    fun classifyAction(actionType: String): RiskCategory {
        return when (actionType.uppercase()) {
            "OPEN_APP", "LAUNCH_APP", "TELL_TIME", "GET_BATTERY", "FLASHLIGHT",
            "SET_VOLUME", "MEDIA_CONTROL", "SEARCH_WEB", "INFORMATIONAL", "GENERAL_QA" ->
                RiskCategory.CATEGORY_A_NO_CONFIRMATION

            "WHATSAPP_MESSAGE", "SEND_WHATSAPP", "WHATSAPP", "SEND_SMS", "SMS",
            "NOTIFICATION_REPLY", "SEND_EMAIL", "EMAIL", "SHARE_LOCATION" ->
                RiskCategory.CATEGORY_B_SINGLE_CONFIRMATION

            "DELETE_FILE", "FACTORY_RESET", "FINANCIAL_TRANSACTION", "MAKE_PURCHASE" ->
                RiskCategory.CATEGORY_C_STRONG_CONFIRMATION

            else -> RiskCategory.CATEGORY_A_NO_CONFIRMATION
        }
    }

    fun isRecentlyExecuted(actionType: String, recipient: String, content: String): Boolean {
        cleanupExpiredIdempotency()
        val key = buildFingerprint(actionType, recipient, content)
        val execTime = recentlyExecutedActions[key] ?: return false
        return (System.currentTimeMillis() - execTime) < IDEMPOTENCY_WINDOW_MS
    }

    fun markExecuted(actionType: String, recipient: String, content: String) {
        val key = buildFingerprint(actionType, recipient, content)
        recentlyExecutedActions[key] = System.currentTimeMillis()
        _activeAction.value = null
        Log.i(TAG, "Marked action as EXECUTED with idempotency key: $key")
    }

    fun stageAction(
        actionType: String,
        recipient: String,
        content: String,
        phoneNumber: String? = null,
        replyAction: Any? = null,
        language: String = "auto"
    ): ConfirmationResult {
        cleanupExpiredIdempotency()

        if (isRecentlyExecuted(actionType, recipient, content)) {
            Log.w(TAG, "Blocked duplicate action staging: $actionType for $recipient")
            return ConfirmationResult.AlreadyExecuted("$actionType:$recipient")
        }

        val existing = _activeAction.value
        if (existing != null && existing.status == ConfirmationStatus.PENDING &&
            existing.actionType.equals(actionType, ignoreCase = true) &&
            existing.recipient.equals(recipient.trim(), ignoreCase = true) &&
            existing.content == content.trim() &&
            System.currentTimeMillis() < existing.expiresAt
        ) {
            return ConfirmationResult.AwaitingConfirmation(existing, existing.spokenPrompt)
        }

        val spokenPrompt = formatSpokenPrompt(actionType, recipient.trim(), content.trim(), language)

        val action = PendingAction(
            actionType = actionType,
            recipient = recipient.trim(),
            phoneNumber = phoneNumber?.trim(),
            content = content.trim(),
            spokenPrompt = spokenPrompt,
            replyAction = replyAction
        )

        _activeAction.value = action
        Log.i(TAG, "Staged single confirmation [${action.actionId}]: '$spokenPrompt'")
        return ConfirmationResult.AwaitingConfirmation(action, spokenPrompt)
    }

    fun handleUserVoiceTurn(userSpeech: String): ConfirmationResult {
        val action = _activeAction.value ?: return ConfirmationResult.NoPendingAction
        val now = System.currentTimeMillis()

        if (now > action.expiresAt) {
            _activeAction.value = null
            return ConfirmationResult.Expired
        }

        val input = userSpeech.lowercase().trim()

        val isCancel = input in setOf(
            "no", "nope", "cancel", "stop", "don't send", "dont send", "abort",
            "illai", "illa", "vendaam", "vendam", "cancel pannu", "pannatha",
            "nahi", "mat bhejo", "ruko"
        ) || input.startsWith("no ") || input.startsWith("don't ") || input.startsWith("dont ")

        if (isCancel) {
            action.status = ConfirmationStatus.CANCELLED
            _activeAction.value = null
            return ConfirmationResult.Cancelled(action)
        }

        val isConfirm = input in setOf(
            "yes", "yeah", "yep", "sure", "ok", "okay", "send", "send it", "go ahead", "confirm",
            "ama", "aama", "aamanga", "sari", "seri", "send pannu", "send pannunga", "kandippa", "pannu",
            "theek hai", "haan", "bhejo", "bhej do"
        ) || input.startsWith("yes ") || input.startsWith("yes,") || input.contains("send it") || input.contains("send pannu")

        if (isConfirm) {
            action.status = ConfirmationStatus.AUTHORIZED
            return ConfirmationResult.Authorized(action)
        }

        val isNewCommand = input.startsWith("open ") || input.startsWith("what ") || input.startsWith("who ") ||
                input.startsWith("how ") || input.startsWith("turn ") || input.startsWith("play ")
        if (isNewCommand) {
            _activeAction.value = null
            return ConfirmationResult.NoPendingAction
        }

        return ConfirmationResult.AwaitingConfirmation(action, action.spokenPrompt)
    }

    fun hasPendingConfirmation(): Boolean {
        val a = _activeAction.value ?: return false
        if (System.currentTimeMillis() > a.expiresAt) {
            _activeAction.value = null
            return false
        }
        return a.status == ConfirmationStatus.PENDING
    }

    fun clearPending() {
        _activeAction.value = null
    }

    private fun formatSpokenPrompt(actionType: String, recipient: String, content: String, language: String): String {
        return when (actionType.uppercase()) {
            "WHATSAPP", "WHATSAPP_MESSAGE", "SEND_WHATSAPP" -> {
                "$recipient-kku WhatsApp message send pannava?"
            }
            "NOTIFICATION_REPLY" -> {
                "$recipient-kku reply send pannava?"
            }
            "SMS", "SEND_SMS" -> {
                "$recipient-kku SMS send pannava?"
            }
            else -> {
                "Should I proceed with $actionType for $recipient?"
            }
        }
    }

    private fun buildFingerprint(actionType: String, recipient: String, content: String): String {
        return "${actionType.uppercase()}:${recipient.trim().lowercase()}:${content.trim().lowercase()}"
    }

    private fun cleanupExpiredIdempotency() {
        val now = System.currentTimeMillis()
        recentlyExecutedActions.entries.removeIf { (now - it.value) > IDEMPOTENCY_WINDOW_MS }
    }
}
