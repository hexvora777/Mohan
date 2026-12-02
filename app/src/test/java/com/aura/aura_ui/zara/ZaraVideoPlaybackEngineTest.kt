package com.aura.aura_ui.zara

import com.aura.aura_ui.accessibility.BoundsData
import com.aura.aura_ui.accessibility.UIElementData
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Automated unit & simulated UI-tree tests covering [ZaraVideoPlaybackEngine] and NLU routing
 * for all 5 video scenarios, non-ad candidate ranking, player detection, and honest playback
 * evidence evaluation.
 */
class ZaraVideoPlaybackEngineTest {

    @After
    fun tearDown() {
        VoiceSessionContext.shared.clear()
    }

    private fun uiNode(
        text: String? = null,
        desc: String? = null,
        viewId: String? = null,
        pkg: String = "com.google.android.youtube",
        left: Int = 24,
        top: Int = 360,
        right: Int = 1056,
        bottom: Int = 780,
        clickable: Boolean = true,
        enabled: Boolean = true,
        actions: List<String> = emptyList(),
    ): UIElementData {
        val w = (right - left).coerceAtLeast(0)
        val h = (bottom - top).coerceAtLeast(0)
        return UIElementData(
            text = text,
            contentDescription = desc,
            bounds = BoundsData(
                left = left,
                top = top,
                right = right,
                bottom = bottom,
                centerX = left + w / 2,
                centerY = top + h / 2,
                width = w,
                height = h,
            ),
            className = "android.view.ViewGroup",
            isClickable = clickable,
            isScrollable = false,
            isEditable = false,
            isEnabled = enabled,
            isFocused = false,
            actions = actions,
            packageName = pkg,
            viewId = viewId,
        )
    }

    @Test
    fun `all 5 required video scenarios route cleanly with separated slots and queries`() {
        // 1. "YouTube-la oru Tamil comedy video play pannu."
        val s1 = VoiceIntelligenceEngine.analyze("YouTube-la oru Tamil comedy video play pannu.")
        assertEquals(ZaraIntent.YOUTUBE_PLAY, s1.intent)
        assertEquals("YouTube", s1.targetApplication)
        assertEquals("Tamil comedy video", s1.searchQuery)

        // 2. "Anirudh new video play pannu."
        val s2 = VoiceIntelligenceEngine.analyze("Anirudh new video play pannu.")
        assertEquals(ZaraIntent.VIDEO_PLAY, s2.intent)
        assertEquals("Anirudh new video", s2.searchQuery)
        assertEquals("Anirudh", s2.artist)

        // 3. "Indha video open panni play pannu."
        val ctx = VoiceSessionContext(clockMs = { 10_000L })
        ctx.recordAssistantTurn(
            text = "Opened Naan Ready",
            videoQuery = "Naan Ready",
            videoTitle = "Naan Ready Leo Video",
            videoUrl = "https://www.youtube.com/watch?v=test",
        )
        val s3 = VoiceIntelligenceEngine.analyze("Indha video open panni play pannu.", contextSnapshot = ctx.snapshot())
        assertEquals(ZaraIntent.VIDEO_PLAY, s3.intent)
        assertEquals(1, s3.subTasks.size)
        assertEquals("context_or_screen", s3.otherEntities["video_ref"])
        assertEquals("Naan Ready Leo Video", s3.searchQuery)

        // 4. "YouTube-la Naan Ready video search panni play pannu."
        val s4 = VoiceIntelligenceEngine.analyze("YouTube-la Naan Ready video search panni play pannu.")
        assertEquals(ZaraIntent.YOUTUBE_PLAY, s4.intent)
        assertEquals(1, s4.subTasks.size)
        assertEquals("Naan Ready video", s4.searchQuery)

        // 5. "Previous video continue pannu." (distinct from lastRecommendedSong!)
        ctx.recordAssistantTurn(
            text = "Try listening to Vaseegara",
            recommendedSong = "Vaseegara",
        )
        val s5 = VoiceIntelligenceEngine.analyze("Previous video continue pannu.", contextSnapshot = ctx.snapshot())
        assertEquals(ZaraIntent.VIDEO_CONTINUE, s5.intent)
        assertEquals("Naan Ready Leo Video", s5.searchQuery)
    }

    @Test
    fun `selectBestVideoCandidate skips sponsored ads, shorts, chrome and picks relevant video`() {
        val nodes = listOf(
            // Chrome top button (too high)
            uiNode(text = "Home", top = 1900, bottom = 2050),
            // Sponsored ad above results
            uiNode(
                desc = "Sponsored • Buy Best Comedy Headphones Online • Shop Now",
                top = 340,
                bottom = 680,
            ),
            // Shorts shelf
            uiNode(
                desc = "Shorts Funny Clip - 15 seconds",
                top = 700,
                bottom = 980,
            ),
            // Weak generic result higher up
            uiNode(
                desc = "Daily Vlog Episode 14 - 8:10 - 12K views",
                top = 1000,
                bottom = 1320,
            ),
            // Relevant match lower down
            uiNode(
                desc = "Vadivelu Best Tamil Comedy Video Scenes - 14:25 - 2.1M views - 1 year ago",
                top = 1350,
                bottom = 1720,
            ),
        )

        val picked = ZaraVideoPlaybackEngine.selectBestVideoCandidate(
            elements = nodes,
            query = "Tamil comedy video",
            screenWidth = 1080,
            screenHeight = 2400,
        )
        assertNotNull(picked)
        assertTrue(picked!!.contentDescription!!.contains("Vadivelu Best Tamil Comedy Video"))
    }

    @Test
    fun `selectBestVideoCandidate returns null when only sponsored or disabled nodes exist`() {
        val nodes = listOf(
            uiNode(desc = "Sponsored Ad Offer", top = 400, bottom = 750),
            uiNode(desc = "Shorts trending", top = 800, bottom = 1100),
            uiNode(desc = "Valid Video", top = 400, bottom = 750, clickable = false, enabled = false),
        )
        assertNull(
            ZaraVideoPlaybackEngine.selectBestVideoCandidate(nodes, "comedy video", 1080, 2400),
        )
    }

    @Test
    fun `evaluatePlaybackEvidence never falsely claims PLAYING from background music alone`() {
        // Spotify active in background (isMusicActive = true), but YouTube only opened search list (uiPlayerActive = false)
        assertEquals(
            ZaraVideoPlaybackEngine.PlaybackStatus.SEARCH_ONLY,
            ZaraVideoPlaybackEngine.evaluatePlaybackEvidence(
                playbackStatePlaying = false,
                isMusicActive = true,
                uiPlayerActive = false,
                foregroundMatchesPlayer = true,
                searchOrUiOpened = true,
            ),
        )

        // Real YouTube MediaSession playing -> PLAYING
        assertEquals(
            ZaraVideoPlaybackEngine.PlaybackStatus.PLAYING,
            ZaraVideoPlaybackEngine.evaluatePlaybackEvidence(
                playbackStatePlaying = true,
                isMusicActive = true,
                uiPlayerActive = false,
                foregroundMatchesPlayer = true,
                searchOrUiOpened = true,
            ),
        )

        // Player controls visible in YouTube foreground UI + audio active -> PLAYING
        assertEquals(
            ZaraVideoPlaybackEngine.PlaybackStatus.PLAYING,
            ZaraVideoPlaybackEngine.evaluatePlaybackEvidence(
                playbackStatePlaying = false,
                isMusicActive = true,
                uiPlayerActive = true,
                foregroundMatchesPlayer = true,
                searchOrUiOpened = true,
            ),
        )

        // UI & launch failed -> FAILED
        assertEquals(
            ZaraVideoPlaybackEngine.PlaybackStatus.FAILED,
            ZaraVideoPlaybackEngine.evaluatePlaybackEvidence(
                playbackStatePlaying = false,
                isMusicActive = false,
                uiPlayerActive = false,
                foregroundMatchesPlayer = false,
                searchOrUiOpened = false,
            ),
        )
    }

    @Test
    fun `isVideoPlayerActiveInUi checks foreground package and player controls`() {
        val controls = listOf(
            uiNode(desc = "Pause video", viewId = "com.google.android.youtube:id/player_control_play_pause_replay_button"),
        )
        assertTrue(ZaraVideoPlaybackEngine.isVideoPlayerActiveInUi(controls, "com.google.android.youtube"))
        assertFalse(ZaraVideoPlaybackEngine.isVideoPlayerActiveInUi(controls, "com.android.launcher"))
    }
}
