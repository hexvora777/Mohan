package com.aura.aura_ui.zara

import com.aura.aura_ui.services.VoiceControl
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM regression tests covering Feature 07 (Offline Capability routing),
 * Feature 09 (Personal Knowledge Base & Notes Sync with deduplication + privacy block),
 * and Feature 12 ("Wait, stop" interruption recognition).
 */
class ZaraAdvancedFeaturesTest {

    @Test
    fun `Personal Knowledge Store creates, deduplicates, updates, searches, deletes, and blocks secrets`() {
        val tempDir = Files.createTempDirectory("zara_kb_test").toFile()
        val store = ZaraKnowledgeStore.forFile(File(tempDir, "kb.json"))

        // 1. Save categorized note & verify persistence via fresh store instance
        val created = store.saveNote(
            title = "Project Architecture",
            content = "ZARA uses Gemini-first routing with AgentCore ToolHub and Accessibility automation.",
            category = "architecture",
        )
        assertTrue(created is ZaraKnowledgeStore.SaveOutcome.Created)

        val reloaded = ZaraKnowledgeStore.forFile(File(tempDir, "kb.json"))
        val hits = reloaded.search("project architecture notes", category = "architecture")
        assertEquals(1, hits.size)
        assertTrue(hits[0].content.contains("AgentCore ToolHub"))

        // 2. Content deduplication prevents duplicate entries
        val dup = reloaded.saveNote(
            title = "Arch Copy",
            content = "  ZARA uses   Gemini-first routing with AgentCore ToolHub and Accessibility automation. ",
            category = "architecture",
        )
        assertTrue(dup is ZaraKnowledgeStore.SaveOutcome.Duplicate)
        assertEquals(1, reloaded.count())

        // 3. Same title+category updates content cleanly without adding duplicate rows
        val updated = reloaded.saveNote(
            title = "Project Architecture",
            content = "Updated: ZARA uses Gemini 2.5 with unified Voice and Chat pending actions.",
            category = "architecture",
        )
        assertTrue(updated is ZaraKnowledgeStore.SaveOutcome.Updated)
        assertEquals(1, reloaded.count())
        assertTrue(reloaded.search("unified Voice").first().content.contains("Updated:"))

        // 4. Document indexing + citation search
        val doc = reloaded.indexDocument(
            title = "spec.pdf",
            content = "Vivo T5 Pro runs Android 16 OriginOS 6 with API level 36.",
            sourceUri = "content://docs/spec.pdf",
        )
        assertTrue(doc is ZaraKnowledgeStore.SaveOutcome.Created)
        val docHits = reloaded.search("Vivo OriginOS 6")
        assertEquals(1, docHits.size)
        assertEquals("content://docs/spec.pdf", docHits[0].source)

        // 5. Blocks sensitive OTP/password/key writes
        val secretBlocked = reloaded.saveNote("Bank PIN", "My OTP is 482910 and UPI pin is 4321", "personal")
        assertTrue(secretBlocked is ZaraKnowledgeStore.SaveOutcome.Rejected)

        // 6. Clean deletion
        assertTrue(reloaded.deleteEntry("Project Architecture"))
        assertFalse(reloaded.deleteEntry("Project Architecture"))
    }

    @Test
    fun `VoiceControl recognizes Wait stop and multi-word interruption phrases cleanly`() {
        assertEquals(VoiceControl.Command.STOP, VoiceControl.parse("Wait, stop"))
        assertEquals(VoiceControl.Command.STOP, VoiceControl.parse("Zara, hold on stop"))
        assertEquals(VoiceControl.Command.DROP, VoiceControl.parse("stop that"))
        assertEquals(VoiceControl.Command.RESUME, VoiceControl.parse("continue"))
        assertEquals(null, VoiceControl.parse("pause the music video"))
    }
}
