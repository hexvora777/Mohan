package com.jarvis.assistant.action

import java.util.concurrent.atomic.AtomicReference

/**
 * ZARA AI — Conversation Context Manager
 *
 * Maintains conversational context across multiple turns:
 * - Last mentioned contact name and phone number
 * - Last mentioned application
 * - Last mentioned message draft
 * - Active pending confirmation action
 */
object ZaraConversationContextManager {

    data class ConversationContext(
        val lastContactName: String? = null,
        val lastPhoneNumber: String? = null,
        val lastAppName: String? = null,
        val lastDraftMessage: String? = null,
        val lastNotificationSender: String? = null,
        val pendingConfirmation: PendingAction? = null,
        val timestampMs: Long = System.currentTimeMillis()
    )

    data class PendingAction(
        val capabilityId: ZaraCapabilityRegistry.CapabilityId,
        val target: String,
        val payload: String,
        val promptTamil: String,
        val promptEnglish: String,
        val timestampMs: Long = System.currentTimeMillis()
    )

    private val currentContext = AtomicReference(ConversationContext())

    fun updateContext(
        contactName: String? = null,
        phoneNumber: String? = null,
        appName: String? = null,
        draftMessage: String? = null,
        notificationSender: String? = null
    ) {
        currentContext.updateAndGet { prev ->
            prev.copy(
                lastContactName = contactName ?: prev.lastContactName,
                lastPhoneNumber = phoneNumber ?: prev.lastPhoneNumber,
                lastAppName = appName ?: prev.lastAppName,
                lastDraftMessage = draftMessage ?: prev.lastDraftMessage,
                lastNotificationSender = notificationSender ?: prev.lastNotificationSender,
                timestampMs = System.currentTimeMillis()
            )
        }
    }

    fun setPendingConfirmation(action: PendingAction?) {
        currentContext.updateAndGet { it.copy(pendingConfirmation = action, timestampMs = System.currentTimeMillis()) }
    }

    fun getPendingConfirmation(): PendingAction? {
        val action = currentContext.get().pendingConfirmation ?: return null
        if (System.currentTimeMillis() - action.timestampMs > 120_000L) { // 2 min TTL
            setPendingConfirmation(null)
            return null
        }
        return action
    }

    fun getLastContactName(): String? = currentContext.get().lastContactName

    fun getLastPhoneNumber(): String? = currentContext.get().lastPhoneNumber

    fun getLastAppName(): String? = currentContext.get().lastAppName

    fun clear() {
        currentContext.set(ConversationContext())
    }
}
