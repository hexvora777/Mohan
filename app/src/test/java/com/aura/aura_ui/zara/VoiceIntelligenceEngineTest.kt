package com.aura.aura_ui.zara

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Comprehensive unit & regression test suite for [VoiceIntelligenceEngine] and [VoiceSessionContext],
 * covering Section 16 categories (A-S) and all 10 mandatory ZARA AI voice intelligence regressions.
 */
class VoiceIntelligenceEngineTest {

    @After
    fun tearDown() {
        VoiceSessionContext.shared.clear()
        ZaraDiagnosticTracer.clearForTest()
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Mandatory 10 Regressions
    // ──────────────────────────────────────────────────────────────────────────

    @Test
    fun `regression 01 - YouTube open panni Anirudh songs search pannu preserves full query`() {
        val u = VoiceIntelligenceEngine.analyze("YouTube open panni Anirudh songs search pannu.")
        assertEquals(ZaraIntent.YOUTUBE_SEARCH, u.intent)
        assertEquals(1, u.subTasks.size)
        assertEquals("YouTube", u.targetApplication)
        assertEquals("Anirudh songs", u.searchQuery)
        assertEquals("Anirudh", u.artist)
    }

    @Test
    fun `regression 02 - Mohan-ku call pannu isolates clean contact entity Mohan`() {
        val u = VoiceIntelligenceEngine.analyze("Mohan-ku call pannu.")
        assertEquals(ZaraIntent.PHONE_CALL, u.intent)
        assertEquals("Mohan", u.contactName)
        assertFalse(u.clarificationRequired)
    }

    @Test
    fun `regression 03 - Enakku oru nalla Tamil song suggest pannu is recommendation only`() {
        val u = VoiceIntelligenceEngine.analyze("Enakku oru nalla Tamil song suggest pannu.")
        assertEquals(ZaraIntent.RECOMMEND_MUSIC, u.intent)
        assertEquals(1, u.subTasks.size)
        assertNull(u.targetApplication)
        assertTrue(VoiceFastBrain.isPureConversationalQuery("Enakku oru nalla Tamil song suggest pannu."))
    }

    @Test
    fun `regression 04 - YouTube open pannu opens app without search junk`() {
        val u = VoiceIntelligenceEngine.analyze("YouTube open pannu.")
        assertEquals(ZaraIntent.OPEN_APPLICATION, u.intent)
        assertEquals(1, u.subTasks.size)
        assertEquals("YouTube", u.targetApplication)
        assertNull(u.searchQuery)
    }

    @Test
    fun `regression 05 - Suggest panni atha YouTube-la play pannu builds linked two-step plan`() {
        val u = VoiceIntelligenceEngine.analyze("Enakku oru Tamil song suggest panni atha YouTube-la play pannu.")
        assertTrue(u.hasMultipleTasks())
        assertEquals(listOf(1, 2), u.taskOrder)
        assertEquals(ZaraIntent.RECOMMEND_MUSIC, u.subTasks[0].intent)
        assertEquals(ZaraIntent.YOUTUBE_PLAY, u.subTasks[1].intent)
        assertEquals(1, u.subTasks[1].dependsOnOrder)
        assertFalse(u.clarificationRequired)
        assertFalse(VoiceFastBrain.isPureConversationalQuery("Enakku oru Tamil song suggest panni atha YouTube-la play pannu."))
    }

    @Test
    fun `regression 06 - First settings open pannu athukku apram Bluetooth off pannu`() {
        val u = VoiceIntelligenceEngine.analyze("First settings open pannu, athukku apram Bluetooth off pannu.")
        assertEquals(2, u.subTasks.size)
        assertEquals(listOf(1, 2), u.taskOrder)
        assertEquals(ZaraIntent.OPEN_APPLICATION, u.subTasks[0].intent)
        assertEquals("Settings", u.subTasks[0].entities.targetApplication)
        assertEquals(ZaraIntent.BLUETOOTH_CONTROL, u.subTasks[1].intent)
        assertEquals("off", u.subTasks[1].entities.settingAction)
    }

    @Test
    fun `regression 07 - Athaye YouTube-la play pannu resolves previous recommended song and asks when missing`() {
        // Without context: must request clarification instead of searching literal "Athaye"
        val withoutCtx = VoiceIntelligenceEngine.analyze("Athaye YouTube-la play pannu.", contextSnapshot = null)
        assertEquals(ZaraIntent.YOUTUBE_PLAY, withoutCtx.intent)
        assertTrue(withoutCtx.clarificationRequired)
        assertNull(withoutCtx.songTitle)

        // With active context: resolves exact prior recommended song
        val ctx = VoiceSessionContext(clockMs = { 1_000L })
        ctx.recordUserTurn("Enakku oru nalla Tamil song suggest pannu.")
        ctx.recordAssistantTurn(
            text = "\"Munbe Vaa\" by AR Rahman super-aa irukkum.",
            recommendedSong = "Munbe Vaa AR Rahman",
            recommendedArtist = "AR Rahman",
        )
        val withCtx = VoiceIntelligenceEngine.analyze("Athaye YouTube-la play pannu.", contextSnapshot = ctx.snapshot())
        assertEquals(ZaraIntent.YOUTUBE_PLAY, withCtx.intent)
        assertFalse(withCtx.clarificationRequired)
        assertEquals("Munbe Vaa AR Rahman", withCtx.songTitle)
        assertEquals("AR Rahman", withCtx.artist)
    }

    @Test
    fun `regression 08 - Hey Zara naan sonnadhu purinjucha strips wake phrase and routes to conversation`() {
        val u = VoiceIntelligenceEngine.analyze("Hey Zara, naan sonnadhu purinjucha?")
        assertEquals("Hey Zara, naan sonnadhu purinjucha?", u.originalTranscript)
        assertEquals("naan sonnadhu purinjucha?", u.normalizedText)
        assertEquals(SpokenLanguage.TANGLISH, u.language)
        assertEquals(ZaraIntent.CONVERSATION, u.intent)
        assertTrue(VoiceFastBrain.isPureConversationalQuery("Hey Zara, naan sonnadhu purinjucha?"))
    }

    @Test
    fun `regression 09 - WhatsApp-la Amma-ku message anuppu requests missing message clarification`() {
        val u = VoiceIntelligenceEngine.analyze("WhatsApp-la Amma-ku message anuppu.")
        assertEquals(ZaraIntent.WHATSAPP_MESSAGE, u.intent)
        assertEquals("Amma", u.contactName)
        assertNull(u.messageContent)
        assertTrue(u.clarificationRequired)
        assertNotNull(u.clarificationQuestion)
    }

    @Test
    fun `regression 10 - 9876543210 number-ku call pannu extracts clean digits`() {
        val u = VoiceIntelligenceEngine.analyze("9876543210 number-ku call pannu.")
        assertEquals(ZaraIntent.PHONE_CALL, u.intent)
        assertEquals("9876543210", u.phoneNumber)
        assertFalse(u.clarificationRequired)
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Additional Complex Multi-Intent, Tamil Script, Entities & Context Tests
    // ──────────────────────────────────────────────────────────────────────────

    @Test
    fun `suggest song then open YouTube separates sentence boundary cleanly`() {
        val u = VoiceIntelligenceEngine.analyze("Enakku innikku oru nalla Tamil song suggest pannu. Athukku apram YouTube open pannu.")
        assertEquals(2, u.subTasks.size)
        assertEquals(ZaraIntent.RECOMMEND_MUSIC, u.subTasks[0].intent)
        assertEquals(ZaraIntent.OPEN_APPLICATION, u.subTasks[1].intent)
        assertEquals("YouTube", u.subTasks[1].entities.targetApplication)
    }

    @Test
    fun `call Mohan then message Amma preserves both entities across two subtasks`() {
        val u = VoiceIntelligenceEngine.analyze("Mohan-ku call pannu, apram Amma-ku message anuppu.")
        assertEquals(2, u.subTasks.size)
        assertEquals(ZaraIntent.PHONE_CALL, u.subTasks[0].intent)
        assertEquals("Mohan", u.subTasks[0].entities.contactName)
        assertEquals(ZaraIntent.SMS_MESSAGE, u.subTasks[1].intent)
        assertEquals("Amma", u.subTasks[1].entities.contactName)
        assertTrue(u.subTasks[1].clarificationRequired)
    }

    @Test
    fun `WhatsApp and SMS with explicit body do not require clarification`() {
        val wa = VoiceIntelligenceEngine.analyze("WhatsApp-la Amma-ku Naan veetukku varen nu message anuppu.")
        assertEquals(ZaraIntent.WHATSAPP_MESSAGE, wa.intent)
        assertEquals("Amma", wa.contactName)
        assertEquals("Naan veetukku varen", wa.messageContent)
        assertFalse(wa.clarificationRequired)

        val sms = VoiceIntelligenceEngine.analyze("Priya-ku I will reach in 10 mins nu SMS anuppu.")
        assertEquals(ZaraIntent.SMS_MESSAGE, sms.intent)
        assertEquals("Priya", sms.contactName)
        assertEquals("I will reach in 10 mins", sms.messageContent)
        assertFalse(sms.clarificationRequired)
    }

    @Test
    fun `alarm parsing supports Tanglish morning evening night and Tamil script`() {
        val m = VoiceIntelligenceEngine.analyze("Enakku nalaikku kaalaila 6 manikku alarm vai.")
        assertEquals(ZaraIntent.SET_ALARM, m.intent)
        assertEquals(6, m.subTasks[0].entities.alarmHour)
        assertEquals(0, m.subTasks[0].entities.alarmMinute)
        assertEquals("tomorrow", m.date)
        assertFalse(m.clarificationRequired)

        val night = VoiceIntelligenceEngine.analyze("Rathiri 9:30 manikku alarm vai.")
        assertEquals(ZaraIntent.SET_ALARM, night.intent)
        assertEquals(21, night.subTasks[0].entities.alarmHour)
        assertEquals(30, night.subTasks[0].entities.alarmMinute)

        val noTime = VoiceIntelligenceEngine.analyze("Alarm set pannu.")
        assertEquals(ZaraIntent.SET_ALARM, noTime.intent)
        assertTrue(noTime.clarificationRequired)
    }

    @Test
    fun `language detection distinguishes Tamil, Tanglish, English, and Mixed`() {
        assertEquals(SpokenLanguage.TAMIL, VoiceIntelligenceEngine.detectLanguage("நாளைக்கு காலை ஆறு மணிக்கு அலாரம் வை"))
        assertEquals(SpokenLanguage.TANGLISH, VoiceIntelligenceEngine.detectLanguage("Enakku nalaikku kaalaila alarm vai"))
        assertEquals(SpokenLanguage.ENGLISH, VoiceIntelligenceEngine.detectLanguage("Open YouTube and search for space documentaries"))
        assertEquals(SpokenLanguage.MIXED, VoiceIntelligenceEngine.detectLanguage("YouTube-ல Anirudh பாட்டு போடு"))
    }

    @Test
    fun `Tamil script Athaye follow-up resolves prior recommended song`() {
        val ctx = VoiceSessionContext(clockMs = { 5_000L })
        ctx.recordAssistantTurn(
            text = "\"Kadhal Anukkal\" அருமையான பாடல்!",
            recommendedSong = "Kadhal Anukkal Enthiran",
        )
        val u = VoiceIntelligenceEngine.analyze("அதையே யூடியூப்ல ப்ளே பண்ணு", contextSnapshot = ctx.snapshot())
        assertEquals(ZaraIntent.YOUTUBE_PLAY, u.intent)
        assertEquals("Kadhal Anukkal Enthiran", u.songTitle)
        assertFalse(u.clarificationRequired)
    }

    @Test
    fun `session context expires after TTL and detects acoustic echo contamination`() {
        var now = 1_000L
        val ctx = VoiceSessionContext(clockMs = { now }, contextTtlMs = 60_000L)
        ctx.recordUserTurn("Suggest a Tamil song", "RECOMMEND_MUSIC")
        ctx.recordAssistantTurn("Try \"Vaseegara\" by Bombay Jayashri", recommendedSong = "Vaseegara")

        // Echo within 3.5s is detected as assistant contamination
        now += 1_200L
        assertTrue(ctx.isRecentAssistantContamination("Try Vaseegara by Bombay Jayashri"))
        assertFalse(ctx.isRecentAssistantContamination("Athaye YouTube-la play pannu"))

        // After 10+ minutes (> TTL), stale context clears completely
        now += 120_000L
        assertTrue(ctx.snapshot().isEmpty())
        assertNull(ctx.snapshot().lastRecommendedSong)
    }

    @Test
    fun `song title extraction handles quotes and by-artist patterns`() {
        assertEquals(
            "Munbe Vaa",
            VoiceSessionContext.extractRecommendedSongTitle("I suggest \"Munbe Vaa\" (AR Rahman)!"),
        )
        assertEquals(
            "Why This Kolaveri Di Dhanush",
            VoiceSessionContext.extractRecommendedSongTitle("Listen to Why This Kolaveri Di by Dhanush"),
        )
    }

    @Test
    fun `edge-preserving query extraction keeps internal stopwords in song and video titles`() {
        val u1 = VoiceIntelligenceEngine.analyze("Play In the End")
        assertEquals(ZaraIntent.MUSIC_PLAYBACK, u1.intent)
        assertEquals("In the End", u1.songTitle)

        val u2 = VoiceIntelligenceEngine.analyze("In the End song play pannu")
        assertEquals(ZaraIntent.MUSIC_PLAYBACK, u2.intent)
        assertEquals("In the End", u2.songTitle)

        val u3 = VoiceIntelligenceEngine.analyze("Play Beat It")
        assertEquals(ZaraIntent.MUSIC_PLAYBACK, u3.intent)
        assertEquals("Beat It", u3.songTitle)

        val u4 = VoiceIntelligenceEngine.analyze("Send Me On My Way play pannu")
        assertEquals(ZaraIntent.MUSIC_PLAYBACK, u4.intent)
        assertEquals("Send Me On My Way", u4.songTitle)

        val u5 = VoiceIntelligenceEngine.analyze("Play Date song play pannu")
        assertEquals(ZaraIntent.MUSIC_PLAYBACK, u5.intent)
        assertEquals("Play Date", u5.songTitle)
    }

    @Test
    fun `anti-hijack guards protect calls volume apps media transport and unhyphenated Tanglish`() {
        assertEquals(ZaraIntent.CONVERSATION, VoiceIntelligenceEngine.analyze("தமிழ்ல பேசு").intent)

        val rev = VoiceIntelligenceEngine.analyze("YouTube-la phone review video play pannu")
        assertEquals(ZaraIntent.YOUTUBE_PLAY, rev.intent)
        assertEquals("phone review video", rev.searchQuery)

        val bass = VoiceIntelligenceEngine.analyze("YouTube-la high sound bass song play pannu")
        assertEquals(ZaraIntent.YOUTUBE_PLAY, bass.intent)
        assertEquals("high sound bass", bass.searchQuery)

        val cod = VoiceIntelligenceEngine.analyze("Call of Duty open pannu")
        assertEquals(ZaraIntent.OPEN_APPLICATION, cod.intent)
        assertEquals("Call of Duty", cod.targetApplication)

        val pauseYt = VoiceIntelligenceEngine.analyze("YouTube video pause pannu")
        assertEquals(ZaraIntent.MEDIA_CONTROL, pauseYt.intent)
        assertEquals("pause", pauseYt.subTasks[0].entities.mediaAction)

        val callUnhyphenated = VoiceIntelligenceEngine.analyze("Amma ku call pannu")
        assertEquals(ZaraIntent.PHONE_CALL, callUnhyphenated.intent)
        assertEquals("Amma", callUnhyphenated.contactName)
        assertEquals(SpokenLanguage.TANGLISH, callUnhyphenated.language)

        assertEquals(SpokenLanguage.TANGLISH, VoiceIntelligenceEngine.detectLanguage("Seri nandri"))

        val ctx = VoiceSessionContext(clockMs = { 5_000L })
        ctx.recordAssistantTurn("Try \"Vaseegara\"", recommendedSong = "Vaseegara")
        val athaye = VoiceIntelligenceEngine.analyze("Athaye podu", contextSnapshot = ctx.snapshot())
        assertEquals(ZaraIntent.YOUTUBE_PLAY, athaye.intent)
        assertEquals("Vaseegara", athaye.songTitle)

        val bareOpen = VoiceIntelligenceEngine.analyze("Open pannu")
        assertEquals(ZaraIntent.OPEN_APPLICATION, bareOpen.intent)
        assertTrue(bareOpen.clarificationRequired)

        val localVid = VoiceIntelligenceEngine.analyze("Play local video")
        assertEquals(ZaraIntent.VIDEO_PLAY, localVid.intent)
        assertEquals("local", localVid.otherEntities["video_source"])

        val vlcVid = VoiceIntelligenceEngine.analyze("VLC-la video play pannu")
        assertEquals(ZaraIntent.VIDEO_PLAY, vlcVid.intent)
        assertEquals("local", vlcVid.otherEntities["video_source"])

        val galleryOpen = VoiceIntelligenceEngine.analyze("Gallery open pannu")
        assertEquals(ZaraIntent.OPEN_APPLICATION, galleryOpen.intent)
        assertEquals("Gallery", galleryOpen.targetApplication)
    }

    // ──────────────────────────────────────────────────────────────────────────
    // Phase 1 Autonomous Audit & Self-Repair Regression Suite
    // ──────────────────────────────────────────────────────────────────────────

    @Test
    fun `phase1 - ZARA WhatsApp open panni Monisha sis-ku message pannu strips wake word and preserves clean contact`() {
        val u = VoiceIntelligenceEngine.analyze("ZARA WhatsApp open panni Monisha sis-ku message pannu.")
        assertEquals(ZaraIntent.WHATSAPP_MESSAGE, u.intent)
        assertEquals(1, u.subTasks.size)
        assertEquals("Monisha sis", u.contactName)
        assertNull(u.messageContent)
        assertTrue(u.clarificationRequired)
    }

    @Test
    fun `phase1 - wake prefix never corrupts Sara-ku call pannu or Play Zara Zara`() {
        val sara = VoiceIntelligenceEngine.analyze("Sara-ku call pannu")
        assertEquals(ZaraIntent.PHONE_CALL, sara.intent)
        assertEquals("Sara", sara.contactName)

        val zaraSong = VoiceIntelligenceEngine.analyze("Play Zara Zara")
        assertEquals(ZaraIntent.MUSIC_PLAYBACK, zaraSong.intent)
        assertEquals("Zara Zara", zaraSong.songTitle)
    }

    @Test
    fun `phase1 - clause segmentation respects abbreviations quotes and 3-plus sequences`() {
        val alarmAndWifi = VoiceIntelligenceEngine.analyze("Set alarm at 7 p.m. and then turn off wifi")
        assertEquals(2, alarmAndWifi.subTasks.size)
        assertEquals(ZaraIntent.SET_ALARM, alarmAndWifi.subTasks[0].intent)
        assertEquals(19, alarmAndWifi.subTasks[0].entities.alarmHour)
        assertEquals(0, alarmAndWifi.subTasks[0].entities.alarmMinute)
        assertEquals(ZaraIntent.WIFI_CONTROL, alarmAndWifi.subTasks[1].intent)
        assertEquals("off", alarmAndWifi.subTasks[1].entities.settingAction)

        val abbrYt = VoiceIntelligenceEngine.analyze("Play A.R. Rahman songs on YouTube and lower volume")
        assertEquals(2, abbrYt.subTasks.size)
        assertEquals(ZaraIntent.YOUTUBE_PLAY, abbrYt.subTasks[0].intent)
        assertTrue(abbrYt.subTasks[0].entities.searchQuery?.contains("Rahman", ignoreCase = true) == true)
        assertEquals(ZaraIntent.VOLUME_CONTROL, abbrYt.subTasks[1].intent)

        val quotedMsg = VoiceIntelligenceEngine.analyze("Send \"Hi. Hello.\" to Amma on WhatsApp and open YouTube")
        assertEquals(2, quotedMsg.subTasks.size)
        assertEquals(ZaraIntent.WHATSAPP_MESSAGE, quotedMsg.subTasks[0].intent)
        assertEquals("Amma", quotedMsg.subTasks[0].entities.contactName)
        assertEquals("Hi. Hello.", quotedMsg.subTasks[0].entities.messageContent)
        assertEquals(ZaraIntent.OPEN_APPLICATION, quotedMsg.subTasks[1].intent)
        assertEquals("YouTube", quotedMsg.subTasks[1].entities.targetApplication)

        val threeComma = VoiceIntelligenceEngine.analyze("WiFi off pannu, Bluetooth on pannu, torch on pannu")
        assertEquals(3, threeComma.subTasks.size)
        assertEquals(listOf(ZaraIntent.WIFI_CONTROL, ZaraIntent.BLUETOOTH_CONTROL, ZaraIntent.FLASHLIGHT_CONTROL), threeComma.subTasks.map { it.intent })

        val threePanni = VoiceIntelligenceEngine.analyze("WiFi off panni Bluetooth on panni torch on pannu")
        assertEquals(3, threePanni.subTasks.size)
        assertEquals(listOf(ZaraIntent.WIFI_CONTROL, ZaraIntent.BLUETOOTH_CONTROL, ZaraIntent.FLASHLIGHT_CONTROL), threePanni.subTasks.map { it.intent })
    }

    @Test
    fun `phase1 - next song, Dont Stop Me Now, Watch Dogs, cancel alarm, emergency dial and navigation`() {
        val nextSong = VoiceIntelligenceEngine.analyze("Next song")
        assertEquals(ZaraIntent.MEDIA_CONTROL, nextSong.intent)
        assertEquals("next", nextSong.subTasks[0].entities.mediaAction)

        val dontStop = VoiceIntelligenceEngine.analyze("Play Don't Stop Me Now")
        assertEquals(ZaraIntent.MUSIC_PLAYBACK, dontStop.intent)
        assertEquals("Don't Stop Me Now", dontStop.songTitle)

        val watchDogs = VoiceIntelligenceEngine.analyze("Play Watch Dogs trailer on YouTube")
        assertEquals(ZaraIntent.YOUTUBE_PLAY, watchDogs.intent)

        val cancelAlarm = VoiceIntelligenceEngine.analyze("Cancel alarm")
        assertEquals(ZaraIntent.SHOW_ALARMS, cancelAlarm.intent)

        val lookup = VoiceIntelligenceEngine.analyze("Monisha phone number sollu")
        assertEquals(ZaraIntent.CONTACT_LOOKUP, lookup.intent)
        assertEquals("Monisha", lookup.contactName)

        val emergency = VoiceIntelligenceEngine.analyze("Call 100")
        assertEquals(ZaraIntent.PHONE_CALL, emergency.intent)
        assertEquals("100", emergency.phoneNumber)

        val nav = VoiceIntelligenceEngine.analyze("Directions to Madurai")
        assertEquals(ZaraIntent.NAVIGATION, nav.intent)
        assertEquals("Madurai", nav.subTasks[0].entities.location)
    }
}
