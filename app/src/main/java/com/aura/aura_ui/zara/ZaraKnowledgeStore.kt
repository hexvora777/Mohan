package com.aura.aura_ui.zara

import android.content.Context
import com.aura.aura_ui.agentcore.SecretPatterns
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * Persistent, categorized Personal Knowledge Base & Notes Store for ZARA AI (Feature 09).
 *
 * - Stores user-approved personal notes and indexed local document excerpts on disk using
 *   atomic write + verification readback.
 * - Enforces SHA-256 content & normalized title deduplication so duplicate notes or re-indexed
 *   documents are merged cleanly rather than duplicated.
 * - Blocks passwords, PINs, OTPs, keys, and financial credentials via [SecretPatterns].
 * - Pure-JVM testable via [forFile] without requiring Android runtime components.
 */
class ZaraKnowledgeStore internal constructor(private val storageFile: File) {

    @Serializable
    data class KnowledgeEntry(
        val id: String,
        val kind: String, // "note" | "document"
        val title: String,
        val content: String,
        val category: String = "general",
        val source: String = "user",
        val createdAtMs: Long,
        val updatedAtMs: Long,
        val contentHash: String,
    )

    @Serializable
    private data class StoreSnapshot(
        val version: Int = 1,
        val entries: List<KnowledgeEntry> = emptyList(),
    )

    sealed class SaveOutcome {
        data class Created(val entry: KnowledgeEntry) : SaveOutcome()
        data class Updated(val entry: KnowledgeEntry) : SaveOutcome()
        data class Duplicate(val entry: KnowledgeEntry) : SaveOutcome()
        data class Rejected(val reason: String) : SaveOutcome()
    }

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    @Synchronized
    fun saveNote(
        title: String,
        content: String,
        category: String = "general",
        source: String = "user",
    ): SaveOutcome = upsertEntry(
        kind = KIND_NOTE,
        title = title,
        content = content,
        category = category,
        source = source,
    )

    @Synchronized
    fun indexDocument(
        title: String,
        content: String,
        sourceUri: String,
        category: String = "documents",
    ): SaveOutcome = upsertEntry(
        kind = KIND_DOCUMENT,
        title = title,
        content = content.take(MAX_DOC_CHARS),
        category = category,
        source = sourceUri,
    )

    @Synchronized
    fun updateNote(
        targetIdOrTitle: String,
        newContent: String,
        newCategory: String? = null,
    ): SaveOutcome {
        val cleanContent = newContent.trim()
        if (cleanContent.isBlank()) return SaveOutcome.Rejected("Note content cannot be blank.")
        if (SecretPatterns.containsSecret(cleanContent)) {
            return SaveOutcome.Rejected("Cannot store passwords, PINs, OTPs, API keys, or card numbers in notes.")
        }
        val entries = loadInternal().toMutableList()
        val key = targetIdOrTitle.trim().lowercase(Locale.ROOT)
        val idx = entries.indexOfFirst {
            it.id.equals(key, ignoreCase = true) || it.title.trim().lowercase(Locale.ROOT) == key
        }
        if (idx < 0) return SaveOutcome.Rejected("No saved note found matching '$targetIdOrTitle'.")
        val now = System.currentTimeMillis()
        val existing = entries[idx]
        val hash = sha256("${existing.kind}|${existing.title.trim().lowercase(Locale.ROOT)}|$cleanContent")
        val updated = existing.copy(
            content = cleanContent,
            category = newCategory?.trim()?.lowercase(Locale.ROOT)?.ifBlank { existing.category } ?: existing.category,
            updatedAtMs = now,
            contentHash = hash,
        )
        entries[idx] = updated
        if (!persistAndVerify(entries)) {
            return SaveOutcome.Rejected("Failed to persist updated note to storage.")
        }
        return SaveOutcome.Updated(updated)
    }

    @Synchronized
    fun deleteEntry(targetIdOrTitle: String): Boolean {
        val entries = loadInternal().toMutableList()
        val key = targetIdOrTitle.trim().lowercase(Locale.ROOT)
        val removed = entries.removeAll {
            it.id.equals(key, ignoreCase = true) || it.title.trim().lowercase(Locale.ROOT) == key
        }
        return removed && persistAndVerify(entries)
    }

    @Synchronized
    fun search(query: String, category: String? = null, limit: Int = 8): List<KnowledgeEntry> {
        val entries = loadInternal()
        val catFilter = category?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
        val filtered = if (catFilter == null) entries else entries.filter { it.category.equals(catFilter, ignoreCase = true) }
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isBlank()) {
            return filtered.sortedByDescending { it.updatedAtMs }.take(limit)
        }
        val tokens = q.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }
        return filtered.mapNotNull { entry ->
            val t = entry.title.lowercase(Locale.ROOT)
            val c = entry.content.lowercase(Locale.ROOT)
            val cat = entry.category.lowercase(Locale.ROOT)
            val src = entry.source.lowercase(Locale.ROOT)
            var score = 0
            if (t.contains(q)) score += 12
            if (c.contains(q)) score += 8
            if (cat.contains(q) || src.contains(q)) score += 4
            for (tok in tokens) {
                if (t.contains(tok)) score += 5
                if (c.contains(tok)) score += 2
                if (cat == tok) score += 4
            }
            if (score > 0) entry to score else null
        }
            .sortedWith(compareByDescending<Pair<KnowledgeEntry, Int>> { it.second }.thenByDescending { it.first.updatedAtMs })
            .take(limit)
            .map { it.first }
    }

    @Synchronized
    fun listEntries(category: String? = null): List<KnowledgeEntry> =
        search(query = "", category = category, limit = 50)

    @Synchronized
    fun count(): Int = loadInternal().size

    private fun upsertEntry(
        kind: String,
        title: String,
        content: String,
        category: String,
        source: String,
    ): SaveOutcome {
        val cleanTitle = title.trim().ifBlank { content.trim().lineSequence().firstOrNull().orEmpty().take(48) }
        val cleanContent = content.trim()
        val cleanCategory = category.trim().lowercase(Locale.ROOT).ifBlank { "general" }
        val cleanSource = source.trim().ifBlank { "user" }
        if (cleanContent.isBlank()) return SaveOutcome.Rejected("Content cannot be empty.")
        if (SecretPatterns.containsSecret("$cleanTitle\n$cleanContent")) {
            return SaveOutcome.Rejected("Security policy blocks saving OTPs, PINs, passwords, keys, or card numbers.")
        }

        val normHash = sha256("$kind|${normalKey(cleanContent)}")
        val entries = loadInternal().toMutableList()
        entries.firstOrNull { it.contentHash == normHash }?.let { dup ->
            return SaveOutcome.Duplicate(dup)
        }

        val now = System.currentTimeMillis()
        val titleIdx = entries.indexOfFirst {
            it.kind == kind &&
                it.title.trim().equals(cleanTitle, ignoreCase = true) &&
                it.category.equals(cleanCategory, ignoreCase = true)
        }
        return if (titleIdx >= 0) {
            val updated = entries[titleIdx].copy(
                content = cleanContent,
                source = cleanSource,
                updatedAtMs = now,
                contentHash = normHash,
            )
            entries[titleIdx] = updated
            if (!persistAndVerify(entries)) {
                SaveOutcome.Rejected("Failed to persist note update.")
            } else {
                SaveOutcome.Updated(updated)
            }
        } else {
            val created = KnowledgeEntry(
                id = UUID.randomUUID().toString().take(8),
                kind = kind,
                title = cleanTitle,
                content = cleanContent,
                category = cleanCategory,
                source = cleanSource,
                createdAtMs = now,
                updatedAtMs = now,
                contentHash = normHash,
            )
            entries += created
            if (entries.size > MAX_ENTRIES) {
                entries.sortByDescending { it.updatedAtMs }
                while (entries.size > MAX_ENTRIES) entries.removeLast()
            }
            if (!persistAndVerify(entries)) {
                SaveOutcome.Rejected("Failed to save note to storage.")
            } else {
                SaveOutcome.Created(created)
            }
        }
    }

    private fun loadInternal(): List<KnowledgeEntry> {
        if (!storageFile.exists()) return emptyList()
        return runCatching {
            json.decodeFromString<StoreSnapshot>(storageFile.readText(Charsets.UTF_8)).entries
        }.getOrDefault(emptyList())
    }

    private fun persistAndVerify(entries: List<KnowledgeEntry>): Boolean = runCatching {
        storageFile.parentFile?.mkdirs()
        val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
        val payload = json.encodeToString(StoreSnapshot(version = 1, entries = entries))
        tmp.writeText(payload, Charsets.UTF_8)
        if (!tmp.renameTo(storageFile)) {
            storageFile.writeText(payload, Charsets.UTF_8)
            tmp.delete()
        }
        storageFile.exists() && loadInternal().size == entries.size
    }.getOrDefault(false)

    private fun normalKey(text: String): String =
        text.lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").trim()

    private fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val KIND_NOTE = "note"
        const val KIND_DOCUMENT = "document"
        private const val MAX_DOC_CHARS = 12_000
        private const val MAX_ENTRIES = 250

        @Volatile
        private var instance: ZaraKnowledgeStore? = null

        fun get(context: Context): ZaraKnowledgeStore = instance ?: synchronized(this) {
            instance ?: ZaraKnowledgeStore(
                File(context.applicationContext.filesDir, "zara_knowledge/knowledge_base.json"),
            ).also { instance = it }
        }

        fun forFile(file: File): ZaraKnowledgeStore = ZaraKnowledgeStore(file)
    }
}
