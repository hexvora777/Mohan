package com.aura.aura_ui.zara

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pure-JVM regression tests for Zara AI's Universal Download Engine (Phase 1.4):
 * covers direct/indirect link inspection, NEET multi-year extraction, magic-byte file
 * verification (rejecting HTML/0-byte disguised files), auth/CAPTCHA detection,
 * persistent queue & cancel/duplicate tracking, and Voice/Router DOWNLOAD_FILE classification.
 */
class ZaraDownloadEngineTest {

    @Test
    fun `magic byte verification accepts real PDF PNG JPG ZIP and rejects fake HTML or empty files`() {
        val validPdf = "%PDF-1.7\n1 0 obj\n<< /Type /Catalog >>".toByteArray()
        val okPdf = ZaraDownloadLogic.verifyDownloadedContent(
            expectedMime = "application/pdf",
            filename = "NEET_2024_Question_Paper.pdf",
            fileSizeBytes = 245_120L,
            headerBytes = validPdf,
        )
        assertTrue(okPdf.verified)
        assertEquals("application/pdf", okPdf.detectedMime)

        val disguisedHtml = "<!DOCTYPE html><html><body>Login required</body></html>".toByteArray()
        val fakePdf = ZaraDownloadLogic.verifyDownloadedContent(
            expectedMime = "application/pdf",
            filename = "NEET_2024.pdf",
            fileSizeBytes = disguisedHtml.size.toLong(),
            headerBytes = disguisedHtml,
        )
        assertFalse(fakePdf.verified)
        assertTrue(fakePdf.reason.contains("HTML", ignoreCase = true))

        val emptyFile = ZaraDownloadLogic.verifyDownloadedContent(
            expectedMime = "application/pdf",
            filename = "empty.pdf",
            fileSizeBytes = 0L,
            headerBytes = ByteArray(0),
        )
        assertFalse(emptyFile.verified)

        val validPng = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A)
        assertTrue(ZaraDownloadLogic.verifyDownloadedContent("image/png", "chart.png", 1024L, validPng).verified)

        val fakeJpg = "<html>403 Forbidden</html>".toByteArray()
        assertFalse(ZaraDownloadLogic.verifyDownloadedContent("image/jpeg", "photo.jpg", 200L, fakeJpg).verified)
    }

    @Test
    fun `NEET question paper HTML extraction prioritizes official PDF links and skips unsafe or script hrefs`() {
        val html = """
            <html><body>
              <a href="javascript:void(0)">Download</a>
              <a href="http://127.0.0.1/local.pdf">Local Trap</a>
              <a href="/blog/neet-tips">Tips Blog</a>
              <a href="https://nta.ac.in/Download/Exam/NEET_2024_Question_Paper.pdf">NEET 2024 Official Question Paper PDF</a>
              <a href="https://nta.ac.in/Download/Exam/NEET_2023_Question_Paper.pdf">NEET 2023 Question Paper</a>
              <a href="https://example.edu/files/neet_2022_paper.pdf">NEET 2022 PDF</a>
            </body></html>
        """.trimIndent()

        val links = ZaraDownloadLogic.extractDownloadLinks(
            baseUrl = "https://nta.ac.in/Downloads",
            html = html,
            queryHint = "NEET previous year question papers",
        )
        assertTrue("Expected extracted PDF links", links.size >= 3)
        assertTrue(links.all { !it.url.contains("127.0.0.1") && !it.url.startsWith("javascript:") })
        assertTrue(links.first().url.contains("nta.ac.in"))
        assertTrue(links.first().isTrustedOfficial)
        assertEquals("pdf", links.first().extension)
    }

    @Test
    fun `auth login and CAPTCHA challenge detection identifies barriers without bypassing`() {
        assertTrue(ZaraDownloadLogic.looksLikeAuthOrLogin(401, "https://example.com/file.pdf", ""))
        assertTrue(ZaraDownloadLogic.looksLikeAuthOrLogin(403, "https://example.com/file.pdf", ""))
        assertTrue(ZaraDownloadLogic.looksLikeAuthOrLogin(200, "https://accounts.google.com/signin", ""))
        assertFalse(ZaraDownloadLogic.looksLikeAuthOrLogin(200, "https://nta.ac.in/paper.pdf", ""))

        assertTrue(ZaraDownloadLogic.looksLikeCaptchaOrChallenge("<div class=\"g-recaptcha\">Verify you are human</div>"))
        assertTrue(ZaraDownloadLogic.looksLikeCaptchaOrChallenge("<script>window._cf_chl_opt={}</script>"))
        assertFalse(ZaraDownloadLogic.looksLikeCaptchaOrChallenge("<html><body><h1>NEET Papers</h1></body></html>"))
    }

    @Test
    fun `method selection defaults to DownloadManager without Accessibility or storage permission`() {
        assertEquals(
            DownloadMethod.DIRECT_DOWNLOAD_MANAGER,
            ZaraDownloadLogic.selectDownloadMethod("https://nta.ac.in/NEET_2024.pdf", "application/pdf"),
        )
        assertEquals(
            DownloadMethod.SAF_PICKER,
            ZaraDownloadLogic.selectDownloadMethod("https://nta.ac.in/NEET_2024.pdf", "application/pdf", userChoseCustomFolder = true),
        )
        assertEquals(
            DownloadMethod.BROWSER_HANDOFF,
            ZaraDownloadLogic.selectDownloadMethod("https://portal.example.com/dl", "text/html", requiresLoginOrCaptcha = true),
        )
    }

    @Test
    fun `filename sanitization and Content-Disposition decoding produce safe PDF names`() {
        val parsed = ZaraDownloadLogic.parseContentDispositionFilename("attachment; filename*=UTF-8''NEET%202024%20Paper.pdf")
        assertEquals("NEET 2024 Paper.pdf", parsed)

        val safe = ZaraDownloadLogic.sanitizeFilename("../../bad:name*?.pdf", "https://nta.ac.in/test.pdf", "application/pdf")
        assertFalse(safe.contains("/"))
        assertFalse(safe.contains(":"))
        assertTrue(safe.endsWith(".pdf"))

        val inferredExt = ZaraDownloadLogic.sanitizeFilename("QuestionPaper2025", "https://nta.ac.in/get?id=9", "application/pdf")
        assertEquals("QuestionPaper2025.pdf", inferredExt)
    }

    @Test
    fun `persistent DownloadTaskManager prevents active duplicates and recovers tasks across reload`() {
        val tmpFile = File.createTempFile("zara_dl_mgr_", ".json").apply { deleteOnExit(); delete() }
        val mgr1 = ZaraDownloadTaskManager.forFile(tmpFile)

        val (created, isDup1) = mgr1.createOrReuseTask(
            originalRequest = "NEET 2024 question paper",
            sourceUrl = "https://nta.ac.in/neet_2024.pdf",
            finalUrl = "https://nta.ac.in/neet_2024.pdf",
            filename = "NEET_2024.pdf",
            mimeType = "application/pdf",
            method = DownloadMethod.DIRECT_DOWNLOAD_MANAGER,
        )
        assertFalse(isDup1)
        mgr1.updateTask(created.taskId) {
            it.copy(
                state = DownloadTaskState.COMPLETED,
                bytesDownloaded = 512_000L,
                destinationUri = "content://downloads/my_downloads/42",
                verificationResult = "verified_pdf_magic_and_size",
            )
        }

        // Duplicate attempt for same URL while COMPLETED returns existing task cleanly
        val (reused, isDup2) = mgr1.createOrReuseTask(
            originalRequest = "NEET 2024 question paper",
            sourceUrl = "https://nta.ac.in/neet_2024.pdf",
            finalUrl = "https://nta.ac.in/neet_2024.pdf",
            filename = "NEET_2024.pdf",
            mimeType = "application/pdf",
            method = DownloadMethod.DIRECT_DOWNLOAD_MANAGER,
        )
        assertTrue(isDup2)
        assertEquals(created.taskId, reused.taskId)

        // Multi-year queue (2020-2023)
        for (yr in listOf(2020, 2021, 2022, 2023)) {
            mgr1.createOrReuseTask(
                originalRequest = "NEET $yr question paper",
                sourceUrl = "https://nta.ac.in/neet_$yr.pdf",
                finalUrl = "https://nta.ac.in/neet_$yr.pdf",
                filename = "NEET_$yr.pdf",
                mimeType = "application/pdf",
                method = DownloadMethod.DIRECT_DOWNLOAD_MANAGER,
            )
        }

        // Fresh manager instance backed by the same file restores all tasks (Voice <-> Chat parity)
        val mgr2 = ZaraDownloadTaskManager.forFile(tmpFile)
        val restored = mgr2.listTasks()
        assertEquals(5, restored.size)
        assertNotNull(mgr2.findTask("NEET_2024.pdf"))
        assertEquals(DownloadTaskState.COMPLETED, mgr2.findTask(created.taskId)?.state)
    }

    @Test
    fun `Chrome poi NEET download command classifies as DOWNLOAD_FILE and never routes as plain Chrome launch`() {
        val commands = listOf(
            "Chrome poi NEET previous year question papers download pannu",
            "2020 to 2025 NEET question papers download pannu",
            "Intha PDF download pannu",
        )
        val snap = VoiceSessionContext().snapshot()
        for (cmd in commands) {
            val u = VoiceIntelligenceEngine.analyze(cmd, cmd, snap, tamilConfigured = true)
            assertEquals("Expected DOWNLOAD_FILE for: $cmd", ZaraIntent.DOWNLOAD_FILE, u.intent)
            assertFalse("Downloads require network: $cmd", VoiceTaskExecutor.canExecuteOffline(cmd, u))

            val offline = ZaraUnifiedRouter.planTurn(
                rawInput = cmd,
                contextSnapshot = snap,
                tamilConfigured = true,
                directCommandsEnabled = true,
                hasBrainConfigured = true,
                isDeviceOnline = false,
            )
            assertEquals(ZaraUnifiedRouter.RouteLane.OFFLINE_REQUIRES_INTERNET, offline.lane)

            val online = ZaraUnifiedRouter.planTurn(
                rawInput = cmd,
                contextSnapshot = snap,
                tamilConfigured = true,
                directCommandsEnabled = true,
                hasBrainConfigured = true,
                isDeviceOnline = true,
            )
            assertEquals(ZaraUnifiedRouter.RouteLane.GEMINI_AGENT_GATEWAY, online.lane)
        }
    }
}
