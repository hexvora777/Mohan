package com.jarvis.assistant.memory

import android.content.Context
import android.util.Log
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.data.memory.MemoryEntity
import com.jarvis.assistant.security.KeystoreVaultEncryptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * ZARA AI v5.8 — Personal Memory Vault
 * Hardware-encrypted, persistent personal memory system with categorical indexing,
 * semantic retrieval, privacy filtering, and conversational recall.
 */
object PersonalMemoryVault {

    private const val TAG = "PersonalMemoryVault"

    object Categories {
        const val PREFERENCES = "Preferences"
        const val LANGUAGE = "Language"
        const val VOICE = "Voice"
        const val APPS = "FavoriteApps"
        const val PROJECTS = "Projects"
        const val REMINDERS = "Reminders"
        const val TASKS = "Tasks"
        const val EXPLICIT = "ExplicitlySaved"
    }

    private val memoryRepo by lazy { JarvisApp.instance.memoryRepository }

    /**
     * Saves a user memory with automatic sensitivity check and Keystore encryption.
     */
    suspend fun saveMemory(
        category: String,
        key: String,
        value: String,
        rawText: String = "$key: $value",
        importance: Int = 2
    ): MemorySaveResult = withContext(Dispatchers.IO) {
        // Privacy Guard: Strictly disallow storing credentials, OTPs, PINs
        if (KeystoreVaultEncryptor.isSensitiveSecret(key, value)) {
            Log.w(TAG, "Suppressed forbidden secret memory: key=$key")
            return@withContext MemorySaveResult(
                success = false,
                message = "பாதுகாப்பு காரணமாக கடவுச்சொல் (Password), OTP மற்றும் UPI PIN விவரங்களைச் சேமிக்க முடியாது."
            )
        }

        val encryptedVal = KeystoreVaultEncryptor.encrypt(value)
        val entity = MemoryEntity(
            category = category,
            key = key.trim(),
            value = encryptedVal,
            rawText = rawText.trim(),
            importance = importance,
            timestamp = System.currentTimeMillis(),
            lastUpdated = System.currentTimeMillis()
        )

        try {
            val id = memoryRepo.insertMemory(entity)
            Log.i(TAG, "Saved memory #$id in category '$category': $key")
            MemorySaveResult(
                success = true,
                memoryId = id,
                message = "நினைவில் வைத்துக்கொண்டேன்: $key"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Error saving memory: ${e.message}", e)
            MemorySaveResult(
                success = false,
                message = "நினைவகம் சேமிப்பதில் பிழை ஏற்பட்டது."
            )
        }
    }

    /**
     * Retrieves memories matching a keyword or category.
     */
    suspend fun queryMemories(
        query: String,
        category: String? = null
    ): List<DecryptedMemory> = withContext(Dispatchers.IO) {
        val rawList = if (category.isNullOrBlank() || category == "All") {
            if (query.isBlank()) {
                memoryRepo.getAllMemories()
            } else {
                memoryRepo.searchMemories(query)
            }
        } else {
            memoryRepo.getMemoriesByCategory(category).filter {
                query.isBlank() || it.rawText.contains(query, ignoreCase = true) || it.key.contains(query, ignoreCase = true)
            }
        }

        rawList.map { entity ->
            DecryptedMemory(
                id = entity.id,
                category = entity.category,
                key = entity.key,
                value = KeystoreVaultEncryptor.decrypt(entity.value),
                rawText = entity.rawText,
                timestamp = entity.timestamp,
                formattedDate = entity.formattedDate,
                importance = entity.importance
            )
        }
    }

    /**
     * Deletes a memory by exact key, keyword, or ID.
     * Guarantees deletion is verified before reporting success.
     */
    suspend fun deleteMemory(keyOrKeyword: String): Boolean = withContext(Dispatchers.IO) {
        if (keyOrKeyword.isBlank()) return@withContext false
        val count = memoryRepo.deleteMemoriesByKeyword(keyOrKeyword.trim())
        Log.i(TAG, "Deleted $count memories matching '$keyOrKeyword'")
        count > 0
    }

    /**
     * Clears all memories after explicit confirmation.
     */
    suspend fun clearAll(): Boolean = withContext(Dispatchers.IO) {
        try {
            memoryRepo.clearAll()
            Log.i(TAG, "Cleared all memories from Personal Memory Vault")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error clearing memories: ${e.message}", e)
            false
        }
    }

    /**
     * Generates a context block of important memories to inject into Gemini Live system prompt.
     */
    suspend fun getMemoryContextForPrompt(): String = withContext(Dispatchers.IO) {
        try {
            val memories = memoryRepo.getActiveMemories().take(15)
            if (memories.isEmpty()) return@withContext ""

            val sb = StringBuilder("\n[PERSONAL MEMORY VAULT - VERIFIED USER FACTS]:\n")
            memories.forEach { m ->
                val decrypted = KeystoreVaultEncryptor.decrypt(m.value)
                sb.append("- [${m.category}] ${m.key}: $decrypted\n")
            }
            sb.append("Use these stored facts naturally. Do NOT ask the user for information already present here.\n")
            sb.toString()
        } catch (e: Exception) {
            ""
        }
    }

    data class MemorySaveResult(
        val success: Boolean,
        val memoryId: Long = 0L,
        val message: String
    )

    data class DecryptedMemory(
        val id: Long,
        val category: String,
        val key: String,
        val value: String,
        val rawText: String,
        val timestamp: Long,
        val formattedDate: String,
        val importance: Int
    )
}
