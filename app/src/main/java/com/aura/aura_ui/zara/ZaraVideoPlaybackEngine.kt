package com.aura.aura_ui.zara

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.util.Log
import com.aura.aura_ui.accessibility.AuraAccessibilityService
import com.aura.aura_ui.accessibility.ScreenGeometry
import com.aura.aura_ui.accessibility.UIElementData
import com.aura.aura_ui.accessibility.UITreeExtractor
import com.aura.aura_ui.mcp.bridge.AppDeviceBridge
import com.aura.aura_ui.mcp.bridge.AppFilesBridge
import com.aura.aura_ui.mcp.bridge.AppMediaBridge
import com.aura.aura_ui.services.startActivityAsAura
import com.aura.mcp.bridge.FileSearchResult
import com.aura.mcp.bridge.MediaCommand
import com.aura.mcp.bridge.SpecialAccessState
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * End-to-End Video & Media Playback Engine with strict, honest verification.
 *
 * Guarantees ZARA AI NEVER claims a video is playing merely because YouTube or a player
 * activity launched: always separates observable verification into [PlaybackStatus.PLAYING],
 * [PlaybackStatus.SEARCH_ONLY], or [PlaybackStatus.FAILED] using `MediaSessionManager`,
 * `AudioManager.isMusicActive`, and foreground Accessibility player node evidence.
 */
object ZaraVideoPlaybackEngine {

    private const val TAG = "ZaraVideoPlayback"
    internal const val YOUTUBE_PACKAGE = "com.google.android.youtube"

    private val VIDEO_PLAYER_PACKAGES = setOf(
        YOUTUBE_PACKAGE,
        "com.google.android.apps.youtube.music",
        "org.videolan.vlc",
        "com.mxtech.videoplayer.ad",
        "com.mxtech.videoplayer.pro",
        "com.android.chrome",
        "com.google.android.apps.photos",
        "com.vivo.gallery",
        "com.android.gallery3d",
    )

    private val AD_OR_CHROME_TERMS = setOf(
        "sponsored", "ad ·", "visit advertiser", "shop now", "install", "subscribe",
        "notifications", "search youtube", "voice search", "filters", "filter",
        "navigate up", "more options", "create", "library", "subscriptions",
    )

    private val PLAYER_ACTIVE_HINTS = listOf(
        "pause video", "seek bar", "seekbar", "enter fullscreen", "minimize",
        "skip ad", "next video", "previous video", "chapters", "captions",
        "playback speed", "video player", "player_control", "time_bar",
    )

    enum class PlaybackStatus {
        PLAYING,
        PAUSED,
        SELECTED,
        OPENED,
        SEARCHED,
        SEARCH_ONLY,
        FAILED,
    }

    data class PlaybackResult(
        val status: PlaybackStatus,
        val query: String? = null,
        val videoTitle: String? = null,
        val targetPackage: String? = null,
        val targetUrl: String? = null,
        val replyText: String,
        val verificationEvidence: String,
        val needsClarification: Boolean = false,
    )

    /** Pure-JVM playback verdict evaluator shared by runtime polling and unit tests. */
    fun evaluatePlaybackEvidence(
        playbackStatePlaying: Boolean,
        isMusicActive: Boolean,
        uiPlayerActive: Boolean,
        foregroundMatchesPlayer: Boolean,
        searchOrUiOpened: Boolean,
        videoOpened: Boolean = false,
    ): PlaybackStatus = when {
        playbackStatePlaying -> PlaybackStatus.PLAYING
        uiPlayerActive && foregroundMatchesPlayer && isMusicActive -> PlaybackStatus.PLAYING
        videoOpened -> PlaybackStatus.OPENED
        searchOrUiOpened -> PlaybackStatus.SEARCH_ONLY
        else -> PlaybackStatus.FAILED
    }

    /** Pure-JVM non-ad, relevance-scored video result selector for YouTube/screen UI trees. */
    fun selectBestVideoCandidate(
        elements: List<UIElementData>,
        query: String,
        screenWidth: Int,
        screenHeight: Int,
    ): UIElementData? {
        if (elements.isEmpty()) return null
        val qLower = query.lowercase(Locale.ROOT)
        val allowShorts = qLower.contains("short")
        val qTokens = qLower.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }

        var best: UIElementData? = null
        var bestScore = Int.MIN_VALUE

        for (el in elements) {
            if (!el.isEnabled) continue
            val b = el.bounds
            val width = (b.right - b.left).coerceAtLeast(0)
            val height = (b.bottom - b.top).coerceAtLeast(0)
            if (width < (screenWidth * 0.25f) || height < 48) continue
            if (screenHeight > 0 && (b.centerY < screenHeight * 0.14f || b.centerY > screenHeight * 0.88f)) {
                continue
            }
            if (!el.isClickable && el.actions.none { it.equals("click", ignoreCase = true) }) {
                continue
            }

            val combined = "${el.text.orEmpty()} ${el.contentDescription.orEmpty()} ${el.viewId.orEmpty()}".trim()
            if (combined.length < 3) continue
            val lower = combined.lowercase(Locale.ROOT)

            if (AD_OR_CHROME_TERMS.any { lower.contains(it) }) continue
            if (!allowShorts && lower.startsWith("shorts")) continue
            if (lower == "home" || lower == "you" || lower == "all" || lower == "videos") continue

            var score = 10
            for (tok in qTokens) {
                if (lower.contains(tok)) score += 30
            }
            if (Regex("\\b\\d+:\\d{2}\\b").containsMatchIn(lower) ||
                lower.contains("views") ||
                lower.contains("ago") ||
                lower.contains("minutes") ||
                lower.contains("seconds")
            ) {
                score += 20
            }
            if (width >= screenWidth * 0.65f && height >= 120) score += 10
            // Slight natural tie-breaker toward upper search results
            score -= (b.top / 120)

            if (score > bestScore) {
                bestScore = score
                best = el
            }
        }
        return best
    }

    /** Pure-JVM detector for active video player UI controls in a screen node list. */
    fun isVideoPlayerActiveInUi(
        elements: List<UIElementData>,
        foregroundPackage: String?,
        expectedPackages: Set<String> = VIDEO_PLAYER_PACKAGES,
    ): Boolean {
        if (foregroundPackage != null && foregroundPackage !in expectedPackages) return false
        return elements.any { el ->
            val blob = "${el.text.orEmpty()} ${el.contentDescription.orEmpty()} ${el.viewId.orEmpty()}"
                .lowercase(Locale.ROOT)
            PLAYER_ACTIVE_HINTS.any { hint -> blob.contains(hint) }
        }
    }

    /** Search YouTube ONLY (no autoplay click), always returning [PlaybackStatus.SEARCH_ONLY] or [PlaybackStatus.FAILED]. */
    suspend fun searchYouTubeOnly(
        context: Context,
        query: String,
        tamil: Boolean,
    ): PlaybackResult {
        val clean = query.trim()
        if (clean.isEmpty()) {
            val q = if (tamil) "YouTube-ல என்ன search பண்ணணும்னு சொல்லுங்க." else "What would you like me to search on YouTube?"
            return PlaybackResult(PlaybackStatus.FAILED, replyText = q, verificationEvidence = "empty_query", needsClarification = true)
        }
        val launched = launchYouTubeSearchIntent(context, clean)
        return if (launched) {
            val reply = if (tamil) {
                "YouTube-ல '$clean' search பண்ணி open பண்ணிருக்கேன்."
            } else {
                "Opened YouTube search results for '$clean'."
            }
            PlaybackResult(
                status = PlaybackStatus.SEARCH_ONLY,
                query = clean,
                targetPackage = resolveYouTubeTargetPackage(context),
                targetUrl = searchUrlFor(clean),
                replyText = reply,
                verificationEvidence = "search_intent_launched",
            )
        } else {
            PlaybackResult(
                status = PlaybackStatus.FAILED,
                query = clean,
                replyText = if (tamil) "YouTube open பண்ண முடியல." else "Could not open YouTube search.",
                verificationEvidence = "search_intent_failed",
            )
        }
    }

    /**
     * Open YouTube search for [query] and, when Accessibility is enabled, locate & tap a
     * matching non-ad video result, then verify observable playback via `MediaSessionManager`,
     * `AudioManager.isMusicActive`, and foreground UI player state.
     */
    suspend fun playYouTubeQuery(
        context: Context,
        query: String,
        tamil: Boolean,
    ): PlaybackResult {
        val clean = query.trim()
        if (clean.isEmpty()) {
            val q = if (tamil) "எந்த video அல்லது song play பண்ணணும்னு சொல்லுங்க." else "Which video or song would you like me to play?"
            return PlaybackResult(PlaybackStatus.FAILED, replyText = q, verificationEvidence = "empty_query", needsClarification = true)
        }

        val launched = launchYouTubeSearchIntent(context, clean)
        if (!launched) {
            return PlaybackResult(
                status = PlaybackStatus.FAILED,
                query = clean,
                replyText = if (tamil) "YouTube open பண்ண முடியல." else "Could not open YouTube on this device.",
                verificationEvidence = "launch_failed",
            )
        }

        val svc = AuraAccessibilityService.instance
        if (svc == null) {
            delay(500L)
            val snap = verifyPlaybackState(context, expectedPackage = YOUTUBE_PACKAGE, searchOpened = true)
            return if (snap.status == PlaybackStatus.PLAYING) {
                PlaybackResult(
                    status = PlaybackStatus.PLAYING,
                    query = clean,
                    videoTitle = snap.activeTitle ?: clean,
                    targetPackage = snap.activePackage ?: YOUTUBE_PACKAGE,
                    targetUrl = searchUrlFor(clean),
                    replyText = if (tamil) {
                        "YouTube-ல '${snap.activeTitle ?: clean}' இப்போ play ஆகுது."
                    } else {
                        "Playing '${snap.activeTitle ?: clean}' on YouTube."
                    },
                    verificationEvidence = snap.evidence,
                )
            } else {
                val honestReply = if (tamil) {
                    "YouTube-ல '$clean' search open பண்ணிருக்கேன் — ஆனா direct-ஆ video play ஆகல (Accessibility service off-ஆ இருக்கு). நீங்க screen-ல இருக்கிற video-வை tap பண்ணி play பண்ணுங்க."
                } else {
                    "I opened YouTube search results for '$clean', but direct autoplay requires tapping a video (or enabling ZARA Accessibility access)."
                }
                PlaybackResult(
                    status = PlaybackStatus.SEARCH_ONLY,
                    query = clean,
                    targetPackage = resolveYouTubeTargetPackage(context),
                    targetUrl = searchUrlFor(clean),
                    replyText = honestReply,
                    verificationEvidence = "accessibility_unavailable_search_only",
                )
            }
        }

        // Wait cleanly for YouTube search results list to render before inspecting Accessibility nodes.
        val deviceBridge = AppDeviceBridge(context)
        var bestNode: UIElementData? = null
        var attempt = 0
        while (attempt < 6 && bestNode == null) {
            delay(if (attempt == 0) 900L else 350L)
            val fg = deviceBridge.foregroundPackage()
            if (fg == YOUTUBE_PACKAGE || fg == "com.android.chrome") {
                val (sw, sh) = ScreenGeometry.realSizePx(svc)
                val elements = runCatching { UITreeExtractor(svc).getUIElements() }.getOrDefault(emptyList())
                bestNode = selectBestVideoCandidate(elements, clean, sw, sh)
            }
            attempt++
        }

        if (bestNode == null) {
            val snap = verifyPlaybackState(context, expectedPackage = YOUTUBE_PACKAGE, searchOpened = true)
            val reply = if (snap.status == PlaybackStatus.PLAYING) {
                if (tamil) "YouTube-ல '${snap.activeTitle ?: clean}' play ஆகுது." else "Playing '${snap.activeTitle ?: clean}' on YouTube."
            } else {
                if (tamil) {
                    "YouTube-ல '$clean' search open பண்ணிருக்கேன், ஆனா matching video auto-select ஆகல — நீங்க list-ல இருந்து விரும்பின video-வை tap பண்ணுங்க."
                } else {
                    "Opened YouTube search results for '$clean', but couldn't confirm a matching video automatically. Please tap the video you want."
                }
            }
            return PlaybackResult(
                status = snap.status,
                query = clean,
                videoTitle = snap.activeTitle,
                targetPackage = snap.activePackage ?: YOUTUBE_PACKAGE,
                targetUrl = searchUrlFor(clean),
                replyText = reply,
                verificationEvidence = if (snap.status == PlaybackStatus.PLAYING) snap.evidence else "no_matching_video_node",
            )
        }

        val tapped = runCatching { svc.tapAwait(bestNode.bounds.centerX, bestNode.bounds.centerY) }.getOrDefault(false)
        if (!tapped) {
            return PlaybackResult(
                status = PlaybackStatus.SEARCH_ONLY,
                query = clean,
                targetPackage = YOUTUBE_PACKAGE,
                targetUrl = searchUrlFor(clean),
                replyText = if (tamil) {
                    "YouTube-ல '$clean' search open பண்ணிருக்கேன், ஆனா video tap ஆகல — screen-ல நீங்க tap பண்ணி play பண்ணுங்க."
                } else {
                    "Opened YouTube search for '$clean', but tapping the result didn't register. Please select a video on screen."
                },
                verificationEvidence = "tap_failed_search_only",
            )
        }

        // Poll observable playback evidence up to ~2.2 seconds after tapping.
        var verified = VerificationSnapshot(PlaybackStatus.OPENED, null, YOUTUBE_PACKAGE, "unverified_after_tap")
        for (poll in 0 until 6) {
            delay(360L)
            verified = verifyPlaybackState(context, expectedPackage = YOUTUBE_PACKAGE, searchOpened = true, videoOpened = true)
            if (verified.status == PlaybackStatus.PLAYING) break
        }

        val chosenLabel = verified.activeTitle
            ?: bestNode.text?.takeIf { it.isNotBlank() }
            ?: clean
        return if (verified.status == PlaybackStatus.PLAYING) {
            PlaybackResult(
                status = PlaybackStatus.PLAYING,
                query = clean,
                videoTitle = chosenLabel,
                targetPackage = verified.activePackage ?: YOUTUBE_PACKAGE,
                targetUrl = searchUrlFor(clean),
                replyText = if (tamil) {
                    "YouTube-ல '$chosenLabel' இப்போ play ஆகுது."
                } else {
                    "Now playing '$chosenLabel' on YouTube."
                },
                verificationEvidence = verified.evidence,
            )
        } else {
            PlaybackResult(
                status = PlaybackStatus.OPENED,
                query = clean,
                videoTitle = chosenLabel,
                targetPackage = verified.activePackage ?: YOUTUBE_PACKAGE,
                targetUrl = searchUrlFor(clean),
                replyText = if (tamil) {
                    "YouTube-ல '$chosenLabel' open பண்ணிருக்கேன், ஆனா playback start ஆச்சான்னு confirm ஆகல (ad அல்லது user tap தேவைப்படலாம்)."
                } else {
                    "Opened '$chosenLabel' in YouTube, but couldn't confirm playback started yet (an ad or tap may be needed)."
                },
                verificationEvidence = verified.evidence,
            )
        }
    }

    /** Handle `"Indha video open panni play pannu"` across on-screen Accessibility cards or prior context. */
    suspend fun playCurrentOrReferencedVideo(
        context: Context,
        snapshot: VoiceSessionContext.ContextSnapshot,
        tamil: Boolean,
    ): PlaybackResult {
        val svc = AuraAccessibilityService.instance
        if (svc != null) {
            val fg = AppDeviceBridge(context).foregroundPackage()
            if (fg != null && fg in VIDEO_PLAYER_PACKAGES) {
                val (sw, sh) = ScreenGeometry.realSizePx(svc)
                val elements = runCatching { UITreeExtractor(svc).getUIElements() }.getOrDefault(emptyList())
                if (isVideoPlayerActiveInUi(elements, fg)) {
                    val media = AppMediaBridge(context)
                    if (media.accessState() == SpecialAccessState.ENABLED) {
                        media.sendCommand(fg, MediaCommand.PLAY)
                    }
                    delay(400L)
                    val ver = verifyPlaybackState(context, expectedPackage = fg, searchOpened = false)
                    if (ver.status == PlaybackStatus.PLAYING) {
                        return PlaybackResult(
                            status = PlaybackStatus.PLAYING,
                            videoTitle = ver.activeTitle ?: snapshot.lastVideoTitle ?: snapshot.lastVideoQuery,
                            targetPackage = fg,
                            replyText = if (tamil) "இப்போ screen-ல இருக்கிற video play ஆகுது." else "Playing the current video on screen.",
                            verificationEvidence = ver.evidence,
                        )
                    }
                }
                val queryHint = snapshot.lastVideoQuery?.takeIf { it.isNotBlank() } ?: snapshot.lastVideoTitle
                val candidate = if (!queryHint.isNullOrBlank()) {
                    selectBestVideoCandidate(elements, queryHint, sw, sh)
                } else {
                    null
                }
                if (candidate != null && runCatching { svc.tapAwait(candidate.bounds.centerX, candidate.bounds.centerY) }.getOrDefault(false)) {
                    delay(900L)
                    val ver = verifyPlaybackState(context, expectedPackage = fg, searchOpened = true, videoOpened = true)
                    val label = ver.activeTitle ?: candidate.text?.takeIf { it.isNotBlank() } ?: "video"
                    return PlaybackResult(
                        status = ver.status,
                        query = snapshot.lastVideoQuery,
                        videoTitle = label,
                        targetPackage = fg,
                        replyText = if (ver.status == PlaybackStatus.PLAYING) {
                            if (tamil) "'$label' video இப்போ play ஆகுது." else "Now playing '$label'."
                        } else {
                            if (tamil) "Screen-ல இருக்கிற '$label' open பண்ணிருக்கேன், playback confirm ஆகல." else "Opened '$label', but couldn't confirm playback started."
                        },
                        verificationEvidence = ver.evidence,
                    )
                }
            }
        }

        val fallbackQuery = snapshot.lastVideoTitle
            ?: snapshot.lastVideoQuery
            ?: snapshot.lastRecommendedSong
            ?: snapshot.lastSearchQuery
        return if (!fallbackQuery.isNullOrBlank()) {
            playYouTubeQuery(context, fallbackQuery, tamil)
        } else {
            val clarifyMsg = if (tamil) {
                "எந்த video open பண்ணி play பண்ணணும்னு சொல்லுங்க (தலைப்பு அல்லது app name)."
            } else {
                "Which video would you like me to open and play?"
            }
            PlaybackResult(
                status = PlaybackStatus.FAILED,
                replyText = clarifyMsg,
                verificationEvidence = "missing_video_target",
                needsClarification = true,
            )
        }
    }

    /** Handle `"Previous video continue pannu"` by resuming active media session or reopening last video. */
    suspend fun continuePreviousVideo(
        context: Context,
        snapshot: VoiceSessionContext.ContextSnapshot,
        tamil: Boolean,
    ): PlaybackResult {
        val bridge = AppMediaBridge(context)
        if (bridge.accessState() == SpecialAccessState.ENABLED) {
            val sessions = runCatching { bridge.activeSessions() }.getOrDefault(emptyList())
            val preferred = sessions.firstOrNull { it.packageName in VIDEO_PLAYER_PACKAGES } ?: sessions.firstOrNull()
            if (preferred != null) {
                if (preferred.playbackState == "playing") {
                    val title = preferred.title ?: snapshot.lastVideoTitle ?: "previous video"
                    return PlaybackResult(
                        status = PlaybackStatus.PLAYING,
                        videoTitle = title,
                        targetPackage = preferred.packageName,
                        replyText = if (tamil) "'$title' ஏற்கனவே play ஆகுது." else "'$title' is already playing.",
                        verificationEvidence = "media_session_already_playing:${preferred.packageName}",
                    )
                }
                val cmdRes = bridge.sendCommand(preferred.packageName, MediaCommand.PLAY)
                if (cmdRes.success) {
                    delay(500L)
                    val snap = verifyPlaybackState(context, expectedPackage = preferred.packageName, searchOpened = false)
                    if (snap.status == PlaybackStatus.PLAYING) {
                        val title = snap.activeTitle ?: preferred.title ?: snapshot.lastVideoTitle ?: "previous video"
                        return PlaybackResult(
                            status = PlaybackStatus.PLAYING,
                            videoTitle = title,
                            targetPackage = preferred.packageName,
                            replyText = if (tamil) "'$title' continue பண்ணிட்டேன், இப்போ play ஆகுது." else "Resumed '$title' — now playing.",
                            verificationEvidence = snap.evidence,
                        )
                    }
                }
            }
        }

        val lastUrl = snapshot.lastVideoUrl
        if (!lastUrl.isNullOrBlank() && lastUrl.contains("/watch")) {
            val watchOk = runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(lastUrl)).apply {
                    if (isPackageInstalled(context, YOUTUBE_PACKAGE)) setPackage(YOUTUBE_PACKAGE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivityAsAura(intent)
                true
            }.getOrDefault(false)
            if (watchOk) {
                delay(900L)
                val snap = verifyPlaybackState(context, expectedPackage = YOUTUBE_PACKAGE, searchOpened = true)
                val label = snap.activeTitle ?: snapshot.lastVideoTitle ?: "previous video"
                return PlaybackResult(
                    status = snap.status,
                    query = snapshot.lastVideoQuery,
                    videoTitle = label,
                    targetPackage = YOUTUBE_PACKAGE,
                    targetUrl = lastUrl,
                    replyText = if (snap.status == PlaybackStatus.PLAYING) {
                        if (tamil) "முந்தைய video '$label' இப்போ play ஆகுது." else "Resumed your previous video '$label'."
                    } else {
                        if (tamil) "முந்தைய video page open பண்ணிருக்கேன்; play button-ஐ tap பண்ணுங்க." else "Reopened your previous video, though playback hasn't started yet."
                    },
                    verificationEvidence = snap.evidence,
                )
            }
        }

        val lastTopic = snapshot.lastVideoTitle
            ?: snapshot.lastVideoQuery
            ?: snapshot.lastMediaTitle
            ?: snapshot.lastRecommendedSong
            ?: snapshot.lastSearchQuery
        if (!lastTopic.isNullOrBlank()) {
            return playYouTubeQuery(context, lastTopic, tamil)
        }

        return PlaybackResult(
            status = PlaybackStatus.FAILED,
            replyText = if (tamil) {
                "முன்னாடி பார்த்த அல்லது pause-ல இருக்கிற video எதுவும் கிடைக்கல. எந்த video play பண்ணணும்னு சொல்லுங்க?"
            } else {
                "I couldn't find a paused or recent video to resume. Which video should I play?"
            },
            verificationEvidence = "no_previous_video_found",
            needsClarification = true,
        )
    }

    /** Find and play a local device video file (e.g., Gallery/Downloads/VLC/MX Player) with honest reporting. */
    suspend fun playLocalVideo(
        context: Context,
        query: String?,
        preferredPlayerApp: String?,
        tamil: Boolean,
    ): PlaybackResult {
        val filesBridge = AppFilesBridge(context)
        val search = filesBridge.findFiles(query?.takeIf { it.isNotBlank() }, kind = "video", limit = 5)
        if (search.status == FileSearchResult.STATUS_PERMISSION_DENIED) {
            return PlaybackResult(
                status = PlaybackStatus.FAILED,
                query = query,
                replyText = if (tamil) {
                    "Device-ல இருக்கிற videos எடுக்க Media/Storage permission தேவை. Settings-ல allow பண்ணுங்க."
                } else {
                    "Media storage permission is needed to find and play local videos on this device."
                },
                verificationEvidence = "media_permission_denied",
            )
        }
        val first = search.files.firstOrNull()
            ?: return PlaybackResult(
                status = PlaybackStatus.FAILED,
                query = query,
                replyText = if (tamil) {
                    "இந்த phone-ல matching local video எதுவும் கிடைக்கல."
                } else {
                    "I couldn't find a matching local video file on your phone."
                },
                verificationEvidence = "no_local_video_found",
            )

        val pkg = preferredPlayerPackage(context, preferredPlayerApp)
        val launched = if (pkg != null) {
            runCatching {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(Uri.parse(first.uri), first.mimeType)
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivityAsAura(intent)
                true
            }.getOrDefault(false)
        } else {
            filesBridge.openFile(first.uri).success
        }

        if (!launched) {
            return PlaybackResult(
                status = PlaybackStatus.FAILED,
                query = query,
                videoTitle = first.displayName,
                replyText = if (tamil) "'${first.displayName}' video open பண்ண முடியல." else "Could not open '${first.displayName}'.",
                verificationEvidence = "local_open_failed",
            )
        }

        delay(800L)
        val snap = verifyPlaybackState(context, expectedPackage = pkg, searchOpened = true, videoOpened = true)
        return PlaybackResult(
            status = snap.status,
            query = query,
            videoTitle = first.displayName,
            targetPackage = snap.activePackage ?: pkg,
            replyText = if (snap.status == PlaybackStatus.PLAYING) {
                if (tamil) "'${first.displayName}' video இப்போ play ஆகுது." else "Now playing '${first.displayName}'."
            } else {
                if (tamil) "'${first.displayName}' video file open பண்ணிருக்கேன் — playback start ஆச்சான்னு confirm ஆகல." else "Opened '${first.displayName}', though active playback wasn't confirmed yet."
            },
            verificationEvidence = snap.evidence,
        )
    }

    private data class VerificationSnapshot(
        val status: PlaybackStatus,
        val activeTitle: String?,
        val activePackage: String?,
        val evidence: String,
    )

    private suspend fun verifyPlaybackState(
        context: Context,
        expectedPackage: String?,
        searchOpened: Boolean,
        videoOpened: Boolean = false,
    ): VerificationSnapshot {
        val svc = AuraAccessibilityService.instance
        val fgPkg = if (svc != null) AppDeviceBridge(context).foregroundPackage() else null

        val bridge = AppMediaBridge(context)
        var sessionPlaying = false
        var activeTitle: String? = null
        var activePackage: String? = expectedPackage
        if (bridge.accessState() == SpecialAccessState.ENABLED) {
            val sessions = runCatching { bridge.activeSessions() }.getOrDefault(emptyList())
            val matched = if (expectedPackage != null) {
                sessions.firstOrNull { it.packageName == expectedPackage }
            } else {
                sessions.firstOrNull { it.packageName == fgPkg && it.playbackState == "playing" }
                    ?: sessions.firstOrNull { it.packageName in VIDEO_PLAYER_PACKAGES && it.playbackState == "playing" }
                    ?: sessions.firstOrNull { it.packageName in VIDEO_PLAYER_PACKAGES }
            }
            if (matched != null) {
                activePackage = matched.packageName
                activeTitle = matched.title?.takeIf { it.isNotBlank() }
                sessionPlaying = matched.playbackState == "playing"
            }
        }

        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val isMusicActive = runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)

        val uiElements = if (svc != null) runCatching { UITreeExtractor(svc).getUIElements() }.getOrDefault(emptyList()) else emptyList()
        val uiPlayerActive = isVideoPlayerActiveInUi(uiElements, fgPkg)
        val fgMatches = fgPkg != null && (expectedPackage == null || fgPkg == expectedPackage || fgPkg in VIDEO_PLAYER_PACKAGES)

        val status = evaluatePlaybackEvidence(
            playbackStatePlaying = sessionPlaying,
            isMusicActive = isMusicActive,
            uiPlayerActive = uiPlayerActive,
            foregroundMatchesPlayer = fgMatches,
            searchOrUiOpened = searchOpened,
            videoOpened = videoOpened,
        )
        val evidence = "sessionPlaying=$sessionPlaying,isMusicActive=$isMusicActive,uiPlayer=$uiPlayerActive,fg=${fgPkg ?: "unknown"}"
        Log.i(TAG, "verifyPlayback -> status=$status ($evidence)")
        return VerificationSnapshot(status, activeTitle, activePackage, evidence)
    }

    private fun launchYouTubeSearchIntent(context: Context, query: String): Boolean {
        val ytUri = Uri.parse(searchUrlFor(query))
        val ytPkg = resolveYouTubeTargetPackage(context)
        val targeted = if (ytPkg != null) {
            Intent(Intent.ACTION_VIEW, ytUri).apply {
                setPackage(ytPkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else null
        return (targeted != null && runCatching { context.startActivityAsAura(targeted) }.isSuccess) ||
            runCatching { context.startActivityAsAura(Intent(Intent.ACTION_VIEW, ytUri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }

    private fun resolveYouTubeTargetPackage(context: Context): String? =
        if (isPackageInstalled(context, YOUTUBE_PACKAGE)) YOUTUBE_PACKAGE else null

    private fun preferredPlayerPackage(context: Context, appName: String?): String? {
        val candidates = when (appName?.lowercase(Locale.ROOT)) {
            "vlc" -> listOf("org.videolan.vlc")
            "mx", "mx player" -> listOf("com.mxtech.videoplayer.ad", "com.mxtech.videoplayer.pro")
            else -> emptyList()
        }
        return candidates.firstOrNull { isPackageInstalled(context, it) }
    }

    private fun isPackageInstalled(context: Context, packageName: String): Boolean = runCatching {
        context.packageManager.getPackageInfo(packageName, 0)
        true
    }.getOrDefault(false)

    private fun searchUrlFor(query: String): String =
        "https://www.youtube.com/results?search_query=${Uri.encode(query)}"

    /** Execute and verify playback transport controls (pause/resume/play/next/previous/stop). */
    suspend fun controlMediaPlayback(
        context: Context,
        commandName: String,
        tamil: Boolean,
    ): PlaybackResult {
        val bridge = AppMediaBridge(context)
        val cmd = when (commandName.lowercase(Locale.ROOT).trim()) {
            "pause" -> MediaCommand.PAUSE
            "play", "resume" -> MediaCommand.PLAY
            "next", "skip" -> MediaCommand.NEXT
            "previous", "prev", "back" -> MediaCommand.PREVIOUS
            "stop" -> MediaCommand.STOP
            else -> return PlaybackResult(
                status = PlaybackStatus.FAILED,
                replyText = if (tamil) "தெரியாத media command: $commandName" else "Unknown media command: $commandName",
                verificationEvidence = "unknown_media_command:$commandName",
            )
        }
        val opResult = runCatching { bridge.sendCommand(null, cmd) }.getOrNull()
            ?: return PlaybackResult(
                status = PlaybackStatus.FAILED,
                replyText = if (tamil) "Media control இயங்கல." else "Media control unavailable.",
                verificationEvidence = "media_bridge_error",
            )
        if (!opResult.success) {
            return PlaybackResult(
                status = PlaybackStatus.FAILED,
                replyText = opResult.error ?: if (tamil) "Active media session கிடைக்கல." else "No active media session found.",
                verificationEvidence = opResult.error ?: "media_command_failed",
            )
        }
        delay(220L)
        val snap = verifyPlaybackState(context, expectedPackage = null, searchOpened = true)
        val isPauseCmd = cmd == MediaCommand.PAUSE || cmd == MediaCommand.STOP
        val amPlaying = runCatching { (context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.isMusicActive == true }.getOrDefault(false)
        val finalStatus = when {
            isPauseCmd && !amPlaying -> PlaybackStatus.PAUSED
            !isPauseCmd && (snap.status == PlaybackStatus.PLAYING || amPlaying) -> PlaybackStatus.PLAYING
            isPauseCmd -> PlaybackStatus.PAUSED
            else -> snap.status
        }
        val reply = when (finalStatus) {
            PlaybackStatus.PAUSED -> if (tamil) "Media pause பண்ணிட்டேன்." else "Paused media playback."
            PlaybackStatus.PLAYING -> if (tamil) "Media இப்போ play ஆகுது." else "Resumed media playback."
            else -> if (tamil) "Media command ($commandName) அனுப்பிட்டேன்." else "Sent media command ($commandName)."
        }
        return PlaybackResult(
            status = finalStatus,
            videoTitle = snap.activeTitle,
            targetPackage = snap.activePackage,
            replyText = reply,
            verificationEvidence = "${snap.evidence},cmd=${cmd.name}",
        )
    }
}
