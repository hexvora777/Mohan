package com.aura.aura_ui.zara

import java.util.Locale
import java.util.regex.Pattern

enum class SpokenLanguage { TAMIL, TANGLISH, ENGLISH, MIXED }

enum class ZaraIntent {
    CONVERSATION,
    QUESTION_ANSWER,
    RECOMMEND_MUSIC,
    YOUTUBE_SEARCH,
    YOUTUBE_PLAY,
    VIDEO_PLAY,
    VIDEO_CONTINUE,
    MUSIC_PLAYBACK,
    MEDIA_CONTROL,
    PHONE_CALL,
    CONTACT_LOOKUP,
    WHATSAPP_MESSAGE,
    SMS_MESSAGE,
    WEB_SEARCH,
    OPEN_APPLICATION,
    DEVICE_SETTINGS,
    BLUETOOTH_CONTROL,
    WIFI_CONTROL,
    FLASHLIGHT_CONTROL,
    VOLUME_CONTROL,
    SET_ALARM,
    SET_TIMER,
    SHOW_ALARMS,
    CALENDAR_EVENT,
    REMINDER,
    NOTIFICATION_READ,
    DEVICE_STATUS,
    TIME_DATE,
    CREATOR_IDENTITY,
    NAVIGATION,
    DOWNLOAD_FILE,
    SCREEN_AUTOMATION,
    STANDBY,
    GREETING_THANKS,
    UNKNOWN,
}

data class ExtractedEntities(
    val contactName: String? = null,
    val phoneNumber: String? = null,
    val songTitle: String? = null,
    val artist: String? = null,
    val searchQuery: String? = null,
    val targetApplication: String? = null,
    val messageContent: String? = null,
    val date: String? = null,
    val time: String? = null,
    val location: String? = null,
    val settingName: String? = null,
    val settingAction: String? = null,
    val mediaAction: String? = null,
    val alarmHour: Int? = null,
    val alarmMinute: Int? = null,
    val durationSeconds: Int? = null,
    val otherEntities: Map<String, String> = emptyMap(),
) {
    fun toDiagnosticMap(): Map<String, String> = buildMap {
        contactName?.let { put("contact_name", it) }
        phoneNumber?.let { put("phone_number", it) }
        songTitle?.let { put("song_title", it) }
        artist?.let { put("artist", it) }
        searchQuery?.let { put("search_query", it) }
        targetApplication?.let { put("target_application", it) }
        messageContent?.let { put("message_content", it) }
        date?.let { put("date", it) }
        time?.let { put("time", it) }
        location?.let { put("location", it) }
        settingName?.let { put("setting_name", it) }
        settingAction?.let { put("setting_action", it) }
        mediaAction?.let { put("media_action", it) }
        alarmHour?.let { put("alarm_hour", it.toString()) }
        alarmMinute?.let { put("alarm_minute", it.toString()) }
        durationSeconds?.let { put("duration_seconds", it.toString()) }
        otherEntities.forEach { (k, v) -> put(k, v) }
    }
}

data class VoiceSubTask(
    val order: Int,
    val rawClause: String,
    val normalizedClause: String,
    val intent: ZaraIntent,
    val action: String,
    val entities: ExtractedEntities,
    val dependsOnOrder: Int? = null,
    val clarificationRequired: Boolean = false,
    val clarificationReason: String? = null,
    val confidence: Float = 1.0f,
)

data class VoiceUnderstanding(
    val originalTranscript: String,
    val finalTranscript: String,
    val language: SpokenLanguage,
    val normalizedText: String,
    val conversationContext: String,
    val intent: ZaraIntent,
    val subTasks: List<VoiceSubTask>,
    val taskOrder: List<Int>,
    val action: String,
    val targetApplication: String? = null,
    val contactName: String? = null,
    val phoneNumber: String? = null,
    val searchQuery: String? = null,
    val artist: String? = null,
    val songTitle: String? = null,
    val messageContent: String? = null,
    val date: String? = null,
    val time: String? = null,
    val location: String? = null,
    val otherEntities: Map<String, String> = emptyMap(),
    val confidence: Float = 1.0f,
    val clarificationRequired: Boolean = false,
    val clarificationQuestion: String? = null,
) {
    fun hasMultipleTasks(): Boolean = subTasks.size > 1
}

/**
 * Unified NLU, Clause Segmentation, Multi-Intent Task Planner, Coreference Resolver &
 * Global Entity Extractor for ZARA AI across Tamil, Tanglish, English, and Code-Mixed speech.
 *
 * Pure JVM (no Android runtime required), so every rule and regression case runs directly on JVM.
 */
object VoiceIntelligenceEngine {

    private val TAMIL_UNICODE_REGEX = Regex("[\\u0B80-\\u0BFF]")

    private val TANGLISH_MARKERS = setOf(
        "pannu", "panni", "pannittu", "panna", "panra", "pannunga", "pannava", "podu", "podunga",
        "sollu", "sollunga", "vai", "vainga", "anuppu", "anuppunga", "thira", "thedu",
        "kaattu", "kattu", "eduthu", "kudu", "kudunga", "po", "ponga", "vaa", "vanga",
        "enakku", "ennakku", "ennaku", "nalla", "oru", "intha", "indha", "antha", "andha",
        "athu", "ithu", "atha", "athaye", "athai", "ithaye", "athukku", "adhukku",
        "apram", "appram", "appuram", "modhala", "mothala", "innikku", "nalaikku",
        "kaalaila", "kalaila", "rathiri", "saayangaalam", "madhiyam", "manikku", "mani",
        "paattu", "pattu", "padal", "purinjucha", "purinjidha", "puriyala", "sonnadhu", "sonnathu",
        "epdi", "eppadi", "evlo", "evalavu", "irukka", "irukku", "irukkinga", "venum", "mudiyuma",
        "mudiyumaa", "mudiyaadha", "aaguthu", "aagala", "vendam", "kitta", "padi", "padichu",
        "solra", "pothum", "podhum", "enna", "yaaru", "yaru", "seri", "seringa", "vanakkam",
        "nandri", "machan", "bro", "aama", "aamam", "illa", "illai", "thodaru", "niruthu", "nillu",
        "paru", "kelu", "pesu", "youtubela", "whatsappla",
    )

    private val POLITE_REQUEST_LATIN_REGEX = Regex(
        "(?i)\\b(?:mudiyuma|mudiyumaa|mudiyumaanu|mudiyaadha|mudiyum|can\\s+you|could\\s+you|would\\s+you|will\\s+you|kudunga|tharuviya|taruma)\\b",
    )

    private val POLITE_REQUEST_TA_REGEX = Regex(
        "(?:^|\\s)(?:முடியுமா|முடியாதா|முடியும்|கொடுங்க|தருவியா)(?=\\s|$|[,.!?-])",
    )

    private val KNOWN_APPS = linkedMapOf(
        "youtube" to "YouTube",
        "யூடியூப்" to "YouTube",
        "whatsapp" to "WhatsApp",
        "watsapp" to "WhatsApp",
        "வாட்ஸ்அப்" to "WhatsApp",
        "settings" to "Settings",
        "செட்டிங்ஸ்" to "Settings",
        "chrome" to "Chrome",
        "குரோம்" to "Chrome",
        "google" to "Google",
        "கூகுள்" to "Google",
        "spotify" to "Spotify",
        "camera" to "Camera",
        "கேமரா" to "Camera",
        "gallery" to "Gallery",
        "கேலரி" to "Gallery",
        "maps" to "Maps",
        "google maps" to "Maps",
        "மேப்ஸ்" to "Maps",
        "chatgpt" to "ChatGPT",
        "claude" to "Claude",
        "gemini" to "Gemini",
        "perplexity" to "Perplexity",
        "instagram" to "Instagram",
        "telegram" to "Telegram",
        "facebook" to "Facebook",
        "play store" to "Play Store",
        "clock" to "Clock",
        "calendar" to "Calendar",
        "calculator" to "Calculator",
        "gmail" to "Gmail",
        "phone" to "Phone",
        "contacts" to "Contacts",
        "messages" to "Messages",
        "files" to "Files",
    )

    private val PRONOUN_MEDIA_REF_REGEX = Regex(
        "(?i)\\b(?:athaye|athaiye|atha|athai|athu|adhu|adhae|adhaye|athuku|that\\s+song|that\\s+video|that\\s+music|that\\s+one|this\\s+song|this\\s+video|indha\\s+video|intha\\s+video|intha\\s+song|indha\\s+song|same\\s+song|same\\s+video|same\\s+one)\\b" +
            "|(?:^|\\s)(?:அதையே|அதை|அதே|அது|இந்தப்?\\s*(?:பாட்டு|வீடியோ)|அந்தப்?\\s*(?:பாட்டு|வீடியோ))(?:(?=\\s|$|[,.!?-])|$)",
    )

    private val STANDALONE_MEDIA_PRONOUNS = setOf(
        "it", "that", "this", "this one", "that one", "previous", "last",
        "athu", "ithu", "atha", "athaye", "adhu", "adhaye", "video", "song",
    )

    private val MEDIA_SUGGEST_WORDS = listOf(
        "suggest", "recommend", "recommendation", "best", "nalla", "good",
        "பரிந்துரை", "சஜஸ்ட்", "நல்ல",
    )

    private val MEDIA_NOUN_WORDS = listOf(
        "song", "songs", "music", "paattu", "pattu", "paatu", "track", "melody", "album",
        "பாட்டு", "பாடல்", "மியூசிக்", "சாங்",
    )

    private val VIDEO_NOUN_WORDS = listOf(
        "video", "videos", "clip", "reel", "reels", "shorts", "movie", "trailer", "comedy",
        "வீடியோ", "வீடியோஸ்", "ரிலீஸ்", "படம்", "காமெடி",
    )

    private val HARD_SEQ_SPLIT_REGEX = Regex(
        "(?<!\\d)\\.(?!\\d)\\s*|;\\s*" +
            "|\\b(?:athukku\\s+apram|adhukku\\s+apram|athukku\\s+appuram|adhukku\\s+appuram|athukapram|athukkappuram|athukappuram|athuku\\s+apram|adhuku\\s+apram|athuku\\s+appuram|athukku\\s+piragu|and\\s+then|after\\s+that)\\b" +
            "|(?:,\\s*)?\\b(?:apram|appram|appuram|piragu|pinbu|then)\\b" +
            "|(?:அதுக்கு\\s+அப்புறம்|அதுக்கப்புறம்|அதற்குப்\\s+பிறகு|அதன்\\s+பிறகு|அப்புறம்|பிறகு|பின்பு)",
        RegexOption.IGNORE_CASE,
    )

    private val PARTICIPLE_SPLIT_REGEX = Regex(
        "(?i)(?:\\s+panni\\s+|\\s+pannittu\\s+|\\s+pannitu\\s+|\\s+panna\\s+|\\s+பண்ணிட்டு\\s+|\\s+பண்ணி\\s+|\\s+and\\s+)",
    )

    private val LEADING_ORDER_MARKERS = Regex(
        "(?i)^(?:firstly|first|secondly|second|then|finally|modhala|mothala|mudhalil|முதல்ல|முதலில்|அடுத்து|(?:next(?!\\s+(?:song|songs|music|paattu|pattu|video|videos|track|episode|one|பாட்டு|வீடியோ)\\b)))\\s*[,:-]*\\s+",
    )

    private val TRAILING_CASE_SUFFIX_REGEX = Regex(
        "(?i)(?:-(?:ukku|kku|ku|kitta|la|il|oda|udaiya|ai|yai)|(?:ukku|kku))$",
    )

    /** Analyze an utterance into a complete structured multi-intent [VoiceUnderstanding]. */
    fun analyze(
        originalTranscript: String,
        finalTranscript: String = originalTranscript,
        contextSnapshot: VoiceSessionContext.ContextSnapshot? = null,
        tamilConfigured: Boolean = true,
    ): VoiceUnderstanding {
        val raw = finalTranscript.trim().ifEmpty { originalTranscript.trim() }
        val lang = detectLanguage(raw)
        val wakeStripped = ZaraTamilCommandEngine.stripLeadingWakePhrase(raw)
            .ifBlank { raw }
            .replace(Regex("\\s+"), " ")
            .trim()

        val rawClauses = segmentClauses(wakeStripped)
        val tasks = mutableListOf<VoiceSubTask>()

        var producedSongInPlan: Boolean = false
        var producedActionInPlan: String? = null

        rawClauses.forEachIndexed { idx, clause ->
            val cleanClause = clause.replace(LEADING_ORDER_MARKERS, "").trim()
            if (cleanClause.isBlank()) return@forEachIndexed

            val order = tasks.size + 1
            var classified = classifyClause(
                rawClause = cleanClause,
                order = order,
                contextSnapshot = contextSnapshot,
                tamilConfigured = tamilConfigured,
                priorTaskProducedSong = producedSongInPlan,
                priorOrder = tasks.lastOrNull()?.order,
            )

            // Propagate "Athaye / atha" dependency inside multi-task plans
            if ((classified.intent == ZaraIntent.YOUTUBE_PLAY || classified.intent == ZaraIntent.VIDEO_PLAY) &&
                classified.entities.songTitle == null &&
                classified.entities.searchQuery == null &&
                producedSongInPlan &&
                classified.dependsOnOrder != null
            ) {
                // Resolved dynamically during execution from Task 1's output
                classified = classified.copy(clarificationRequired = false, clarificationReason = null)
            }

            if (classified.intent == ZaraIntent.RECOMMEND_MUSIC) {
                producedSongInPlan = true
            }
            producedActionInPlan = classified.action
            tasks.add(classified)
        }

        if (tasks.isEmpty()) {
            val fallbackIntent = if (ZaraTamilCommandEngine.tryGreetingOrThanks(wakeStripped, wakeStripped.lowercase(Locale.ROOT), tamil = tamilConfigured) != null) {
                ZaraIntent.GREETING_THANKS
            } else {
                ZaraIntent.CONVERSATION
            }
            tasks.add(
                VoiceSubTask(
                    order = 1,
                    rawClause = wakeStripped,
                    normalizedClause = wakeStripped.lowercase(Locale.ROOT),
                    intent = fallbackIntent,
                    action = fallbackIntent.name.lowercase(Locale.ROOT),
                    entities = ExtractedEntities(),
                    confidence = 0.7f,
                ),
            )
        }

        val primary = tasks.first()
        val combinedEntities = mergePrimaryEntities(tasks)
        val needsClarification = tasks.firstOrNull { it.clarificationRequired }
        val question = needsClarification?.let { buildClarificationQuestion(it, lang, tamilConfigured) }
        val contextSummary = buildString {
            contextSnapshot?.lastUserUtterance?.let { append("prev_user=${it.take(80)}") }
            contextSnapshot?.lastRecommendedSong?.let {
                if (isNotEmpty()) append("; ")
                append("last_song=$it")
            }
            contextSnapshot?.lastContactName?.let {
                if (isNotEmpty()) append("; ")
                append("last_contact=$it")
            }
        }

        return VoiceUnderstanding(
            originalTranscript = originalTranscript,
            finalTranscript = raw,
            language = lang,
            normalizedText = wakeStripped,
            conversationContext = contextSummary,
            intent = primary.intent,
            subTasks = tasks,
            taskOrder = tasks.map { it.order },
            action = primary.action,
            targetApplication = combinedEntities.targetApplication,
            contactName = combinedEntities.contactName,
            phoneNumber = combinedEntities.phoneNumber,
            searchQuery = combinedEntities.searchQuery,
            artist = combinedEntities.artist,
            songTitle = combinedEntities.songTitle,
            messageContent = combinedEntities.messageContent,
            date = combinedEntities.date,
            time = combinedEntities.time,
            location = combinedEntities.location,
            otherEntities = combinedEntities.otherEntities,
            confidence = tasks.map { it.confidence }.average().toFloat(),
            clarificationRequired = needsClarification != null,
            clarificationQuestion = question,
        )
    }

    fun detectLanguage(text: String): SpokenLanguage {
        val clean = text.trim()
        if (clean.isEmpty()) return SpokenLanguage.ENGLISH
        val hasTamil = TAMIL_UNICODE_REGEX.containsMatchIn(clean)
        val hasLatin = Regex("[A-Za-z]").containsMatchIn(clean)
        val words = clean.lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
        val hasTanglish = words.any { it in TANGLISH_MARKERS } ||
            Regex("(?i)[a-z]+-(?:ku|kku|ukku|la|il|oda|ai)\\b").containsMatchIn(clean) ||
            Regex("(?i)\\b[a-z0-9]+\\s+(?:ku|kku|ukku|kitta|oda)\\b").containsMatchIn(clean)

        return when {
            hasTamil && hasLatin -> SpokenLanguage.MIXED
            hasTamil -> SpokenLanguage.TAMIL
            hasTanglish -> SpokenLanguage.TANGLISH
            else -> SpokenLanguage.ENGLISH
        }
    }

    /**
     * Segment an utterance into ordered executable clauses without corrupting container actions
     * like `"YouTube open panni Anirudh songs search pannu"` or `"WhatsApp open panni Amma-ku hi anuppu"`.
     */
    internal fun containsMediaPronoun(text: String): Boolean {
        if (PRONOUN_MEDIA_REF_REGEX.containsMatchIn(text)) return true
        val stripped = extractSearchOrMediaQuery(text, preserveSongsPlural = false)?.lowercase(Locale.ROOT)
        return stripped != null && stripped in STANDALONE_MEDIA_PRONOUNS
    }

    internal fun segmentClauses(text: String): List<String> {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return emptyList()

        // Protect quoted spans ("Hi. How are you?") and abbreviations (p.m., a.m., A.R., Dr., Mr.)
        // before splitting on periods or sequence connectors.
        val protectedSpans = mutableListOf<String>()
        fun mask(src: String, regex: Regex): String = regex.replace(src) { mr ->
            val token = "__ZPROT${protectedSpans.size}__"
            protectedSpans += mr.value
            token
        }
        fun restore(src: String): String {
            var res = src
            for (idx in protectedSpans.indices.reversed()) {
                res = res.replace("__ZPROT${idx}__", protectedSpans[idx])
            }
            return res
        }

        val withMaskedQuotes = mask(clean, Regex("[\"“'‘][^\"”'’]{1,240}[\"”'’]"))
        val safeClean = mask(
            withMaskedQuotes,
            Regex("(?i)(?:\\b(?:a\\.m|p\\.m|mr|mrs|ms|dr|prof|st|jr|sr|vs|etc)\\.|(?:\\b[a-z]\\.){2,})"),
        )

        // Protect unquoted "Now and Then" / "... and then ... nu message" bodies from premature HARD split
        val stage1 = HARD_SEQ_SPLIT_REGEX.split(safeClean)
            .map { restore(it).trim(' ', ',', '.', ';', '!', '?') }
            .filter { it.isNotBlank() }

        // Merge back accidental splits:
        // 1) bare trailing nouns ("song", "video", "nu", "endru")
        // 2) cross-sentence reported message bodies after an incomplete messaging clause
        //    ("WhatsApp open panni Monisha sis-ku message anuppu. Happy birthday nu.")
        val mergedStage1 = mutableListOf<String>()
        for (chunk in stage1) {
            val low = chunk.lowercase(Locale.ROOT)
            val prev = mergedStage1.lastOrNull()
            if (prev != null && low in setOf("song", "songs", "video", "videos", "nu", "endru")) {
                mergedStage1[mergedStage1.lastIndex] = "$prev and then $chunk"
            } else if (prev != null && shouldMergeTrailingMessageQuote(prev, chunk)) {
                mergedStage1[mergedStage1.lastIndex] = "$prev $chunk"
            } else {
                mergedStage1 += chunk
            }
        }

        // Next split 2+ comma-separated distinct actions ("Settings open pannu, Bluetooth off pannu, alarm 7 AM vai")
        val stage2 = mutableListOf<String>()
        for (chunk in mergedStage1) {
            val commaParts = chunk.split(Regex("\\s*,\\s*")).filter { it.isNotBlank() }
            if (commaParts.size >= 2) {
                var acc = commaParts[0]
                for (i in 1 until commaParts.size) {
                    val nxt = commaParts[i]
                    if (isIndependentClause(acc) && isIndependentClause(nxt)) {
                        stage2.add(acc)
                        acc = nxt
                    } else {
                        acc = "$acc, $nxt"
                    }
                }
                stage2.add(acc)
            } else {
                stage2.add(chunk)
            }
        }

        // Examine ALL `panni` / `pannittu` / `and` connectors in each chunk (do not stop after 1st match)
        val out = mutableListOf<String>()
        for (chunk in stage2) {
            var didSplit = false
            for (m in PARTICIPLE_SPLIT_REGEX.findAll(chunk)) {
                val left = chunk.substring(0, m.range.first).trim()
                val right = chunk.substring(m.range.last + 1).trim()
                if (left.isNotBlank() && right.isNotBlank() && shouldSplitParticiple(left, right)) {
                    out.addAll(segmentClauses(left))
                    out.addAll(segmentClauses(right))
                    didSplit = true
                    break
                }
            }
            if (!didSplit) {
                out.add(chunk)
            }
        }
        return out.filter { it.isNotBlank() }
    }

    private fun shouldMergeTrailingMessageQuote(prevChunk: String, nextChunk: String): Boolean {
        val prevLower = prevChunk.lowercase(Locale.ROOT)
        val hasMsgCue = containsAny(
            prevLower,
            "whatsapp", "watsapp", "sms", "message", "msg", "text", "anuppu", "anuppunga", "send",
            "வாட்ஸ்அப்", "மெசேஜ்", "அனுப்பு",
        )
        if (!hasMsgCue) return false

        val nextTrim = nextChunk.trim()
        val nextLower = nextTrim.lowercase(Locale.ROOT)
        val isQuotedOrReported = Regex("(?i)(?:\\s+(?:nu|endru|என்று)|(?:^|\\s)(?:னு|என்று)|\\u0BCD\\u0BA9\\u0BC1)[.!?]*$").containsMatchIn(nextLower) ||
            Regex("(?i)^(?:saying|that)\\s+\\S+").containsMatchIn(nextLower) ||
            (nextTrim.startsWith("\"") && nextTrim.endsWith("\""))
        if (!isQuotedOrReported) return false

        // Do not swallow genuine follow-on device/app commands or another recipient
        val startsWithSequentialOrAppCommand = Regex(
            "^(?:apram|appram|appuram|piragu|pinbu|then|next|athukku|adhukku|youtube|youtubela|whatsapp|bluetooth|wifi|wi-fi|torch|flashlight|alarm|timer|settings|அப்புறம்|பிறகு|அடுத்து|யூடியூப்)\\b",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(nextTrim)
        val looksLikeNewCommandWithRecipient = hasRecipientCaseMarker(nextLower) && (
            !isQuotedOrReported ||
                containsAny(nextLower, "call", "dial", "message", "msg", "sms", "whatsapp", "anuppu", "send", "கால்", "அழை", "மெசேஜ்", "அனுப்பு")
            )
        if (startsWithSequentialOrAppCommand || looksLikeNewCommandWithRecipient) return false
        if (!isQuotedOrReported && isIndependentClause(nextChunk)) return false

        val channel = if (containsAny(prevLower, "whatsapp", "watsapp", "வாட்ஸ்அப்")) "whatsapp" else "sms"
        val (_, existingBody) = extractMessageEntities(prevChunk, channel)
        return existingBody.isNullOrBlank()
    }

    private fun shouldSplitParticiple(left: String, right: String): Boolean {
        if (!isIndependentClause(left) || !isIndependentClause(right)) return false
        val leftLower = left.lowercase(Locale.ROOT)
        val rightLower = right.lowercase(Locale.ROOT)

        // Fuse same-container search/open + play/search:
        // - "YouTube open panni Anirudh songs search pannu"
        // - "YouTube-la Vadivelu comedy search panni play pannu"
        // - "Indha video open panni play pannu"
        val rightIsPureDeviceAction = containsAny(
            rightLower,
            "bluetooth", "wifi", "wi-fi", "settings", "alarm", "timer", "call", "torch", "flashlight", "message", "sms", "whatsapp",
        )
        if (!rightIsPureDeviceAction) {
            val leftOpensOrSearchesContainer = containsAny(leftLower, "open", "launch", "search", "find", "திற", "ஓபன்", "தேடு", "தேடி") &&
                containsAny(leftLower, "youtube", "youtubela", "யூடியூப்", "chrome", "google", "spotify", "browser", "video", "videos", "வீடியோ", "song", "paattu")
            val rightOperatesInsideContainer = containsAny(
                rightLower,
                "search", "find", "play", "watch", "listen", "song", "songs", "music", "paattu", "pattu", "video",
                "தேடு", "பாட்டு", "போடு", "ப்ளே", "பிளே", "பாரு",
            )
            if (leftOpensOrSearchesContainer && rightOperatesInsideContainer) return false

            val leftHasDemonstrativeVideoOrSong = containsAny(leftLower, "video", "வீடியோ", "song", "paattu", "movie", "clip") &&
                containsAny(leftLower, "open", "launch", "திற", "ஓபன்")
            if (leftHasDemonstrativeVideoOrSong && rightOperatesInsideContainer) return false
        }

        // Fuse same-container messaging: "WhatsApp open panni Monisha sis-ku message pannu"
        val leftOpensMsgApp = containsAny(leftLower, "open", "launch", "திற", "ஓபன்") &&
            containsAny(leftLower, "whatsapp", "வாட்ஸ்அப்", "messages", "sms", "telegram") &&
            !containsAny(leftLower, "bluetooth", "wifi", "alarm", "torch")
        val rightSendsMsg = containsAny(rightLower, "message", "msg", "sms", "text", "anuppu", "send", "sollu", "அனுப்பு") &&
            !containsAny(rightLower, "bluetooth", "wifi", "alarm", "timer", "torch", "flashlight", "youtube")
        if (leftOpensMsgApp && rightSendsMsg) return false

        return true
    }

    private fun isIndependentClause(text: String): Boolean {
        val l = text.lowercase(Locale.ROOT)
        return containsAny(
            l,
            "open", "launch", "close", "call", "dial", "phone", "message", "msg", "sms", "text", "send", "anuppu", "anuppunga",
            "search", "find", "play", "watch", "suggest", "recommend", "set", "alarm", "timer", "off", "on", "disable", "enable",
            "settings", "bluetooth", "wifi", "wi-fi", "torch", "flashlight", "volume", "battery", "storage", "weather",
            "pause", "stop", "resume", "mute", "skip", "next", "navigate", "remind", "reminder", "read", "notification", "notifications", "number",
            "pannu", "pannunga", "podu", "podunga", "vai", "vainga", "thira", "kaattu", "sollu", "sollunga", "padi", "paaru", "paarunga",
            "திற", "ஓபன்", "கால்", "போன்", "அனுப்பு", "மெசேஜ்", "தேடு", "போடு", "சொல்லு", "வை", "ஆன்", "ஆஃப்", "பண்ணு", "ப்ளே", "பிளே", "பாரு",
        )
    }

    private fun classifyClause(
        rawClause: String,
        order: Int,
        contextSnapshot: VoiceSessionContext.ContextSnapshot?,
        tamilConfigured: Boolean,
        priorTaskProducedSong: Boolean,
        priorOrder: Int?,
    ): VoiceSubTask {
        val lower = rawClause.lowercase(Locale.ROOT)

        val mentionsYoutube = Regex("(?i)\\b(?:youtubela|youtube-la|youtube)\\b").containsMatchIn(lower) ||
            containsAny(lower, "யூடியூப்ல", "யூடியூபில்", "யூடியூப்")
        val mentionsVideoWord = containsAny(lower, *VIDEO_NOUN_WORDS.toTypedArray()) ||
            containsAny(lower, "vlc", "mx player", "gallery", "local video", "downloaded")
        val mentionsMusicWord = containsAny(lower, *MEDIA_NOUN_WORDS.toTypedArray()) || containsAny(lower, "spotify")
        val mentionsMediaDomain = mentionsYoutube || mentionsVideoWord || mentionsMusicWord

        // 1. Standby / Creator / Time-Date / Greetings
        if (ZaraTamilCommandEngine.isStandbyVoiceCommand(rawClause, lower)) {
            return sub(order, rawClause, lower, ZaraIntent.STANDBY, "enter_standby", ExtractedEntities())
        }
        if (ZaraTamilCommandEngine.tryCreatorIdentityQuestion(lower, tamilConfigured) != null) {
            return sub(order, rawClause, lower, ZaraIntent.CREATOR_IDENTITY, "answer_creator_identity", ExtractedEntities())
        }
        if (ZaraTamilCommandEngine.tryTimeDateReply(lower, tamilConfigured) != null) {
            return sub(order, rawClause, lower, ZaraIntent.TIME_DATE, "read_time_date", ExtractedEntities())
        }
        if (ZaraTamilCommandEngine.tryGreetingOrThanks(rawClause, lower, tamilConfigured) != null) {
            return sub(order, rawClause, lower, ZaraIntent.GREETING_THANKS, "greet_or_acknowledge", ExtractedEntities())
        }

        // 2. Meta conversation / context check ("Hey Zara, naan sonnadhu purinjucha?") — avoid matching search topics like "understand relativity"
        if (!mentionsMediaDomain &&
            containsAny(lower, "purinjucha", "purinjitha", "puriyutha", "understand", "did you get", "what did i say", "sonnadhu", "sonnathu")
        ) {
            return sub(order, rawClause, lower, ZaraIntent.CONVERSATION, "conversational_context_check", ExtractedEntities(), confidence = 0.96f)
        }

        // 3. Music Recommendation WITHOUT immediate search/playback in same clause
        val mentionsSuggest = (containsAny(lower, "suggest", "recommend", "recommendation", "பரிந்துரை", "சஜஸ்ட்") ||
            (containsAny(lower, *MEDIA_SUGGEST_WORDS.toTypedArray()) && !containsAny(lower, "play", "watch", "listen", "podu", "போடு", "ப்ளே", "பிளே"))) &&
            containsAny(lower, *MEDIA_NOUN_WORDS.toTypedArray()) &&
            !containsAny(lower, "youtube", "youtubela", "யூடியூப்", "spotify")
        if (mentionsSuggest) {
            val moodOrLang = buildMap {
                if (containsAny(lower, "tamil", "தமிழ்")) put("language", "Tamil")
                if (containsAny(lower, "melody", "soft", "love", "sad", "kuthu", "fast", "folk")) {
                    val m = listOf("melody", "soft", "love", "sad", "kuthu", "fast", "folk").first { lower.contains(it) }
                    put("mood", m)
                }
            }
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.RECOMMEND_MUSIC,
                "recommend_music",
                ExtractedEntities(otherEntities = moodOrLang),
                confidence = 0.96f,
            )
        }

        // 4. Device Controls (Bluetooth, Wi-Fi, Flashlight, Volume, Battery, Storage)
        if (containsAny(lower, "bluetooth", "புளூடூத்")) {
            val action = when {
                containsAny(lower, "off", "disable", "stop", "close", "ஆஃப்", "அணை", "நிறுத்து") -> "off"
                containsAny(lower, "on", "enable", "start", "ஆன்") -> "on"
                else -> "open"
            }
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.BLUETOOTH_CONTROL,
                "bluetooth_$action",
                ExtractedEntities(targetApplication = "Settings", settingName = "bluetooth", settingAction = action),
            )
        }
        if (containsAny(lower, "wi-fi", "wifi", "வைஃபை")) {
            val action = when {
                containsAny(lower, "off", "disable", "ஆஃப்") -> "off"
                containsAny(lower, "on", "enable", "ஆன்") -> "on"
                else -> "open"
            }
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.WIFI_CONTROL,
                "wifi_$action",
                ExtractedEntities(targetApplication = "Settings", settingName = "wifi", settingAction = action),
            )
        }
        if (containsAny(lower, "torch", "flashlight", "flash light", "விளக்கு", "டார்ச்", "ஃப்ளாஷ்") &&
            containsAny(lower, "on", "off", "start", "stop", "close", "podu", "vai", "ஆன்", "ஆஃப்", "போடு", "அணை")
        ) {
            val off = containsAny(lower, "off", "stop", "close", "disable", "ஆஃப்", "நிறுத்து", "அணை", "moodu")
            val act = if (off) "off" else "on"
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.FLASHLIGHT_CONTROL,
                "flashlight_$act",
                ExtractedEntities(settingName = "flashlight", settingAction = act),
            )
        }
        val explicitVolumeIntent = (containsAny(lower, "volume", "வால்யூம்") &&
            (containsAny(lower, "up", "down", "increase", "decrease", "raise", "reduce", "lower", "mute", "silent", "full", "max", "high", "low", "kootu", "kammi", "kurai", "ethi", "அதிகம்", "குறை", "ம்யூட்", "ஏத்து") ||
                Regex("(?:volume|\\bto\\b|\\bby\\b)\\s*\\d{1,3}", RegexOption.IGNORE_CASE).containsMatchIn(lower))) ||
            (!mentionsMediaDomain && containsAny(lower, "sound", "சத்தம்") &&
                containsAny(lower, "up", "down", "increase", "decrease", "mute", "silent", "full", "max", "high", "low", "kootu", "kammi", "kurai", "ethi", "அதிகம்", "குறை", "ம்யூட்", "ஏத்து"))
        if (explicitVolumeIntent) {
            return sub(order, rawClause, lower, ZaraIntent.VOLUME_CONTROL, "adjust_volume", ExtractedEntities(settingName = "volume"))
        }
        if ((containsAny(lower, "battery", "பேட்டரி", "சார்ஜ்", "charge") &&
                containsAny(lower, "evlo", "evalavu", "level", "percent", "percentage", "status", "sollu", "check", "what", "irukku", "எவ்வளவு", "சொல்லு")) ||
            (containsAny(lower, "storage", "சேமிப்பகம்", "memory", "space") &&
                containsAny(lower, "evlo", "evalavu", "free", "space", "sollu", "check", "status", "what", "எவ்வளவு", "சொல்லு"))
        ) {
            return sub(order, rawClause, lower, ZaraIntent.DEVICE_STATUS, "read_device_status", ExtractedEntities())
        }

        // 5. Alarm / Timer
        if (containsAny(lower, "alarm", "அலாரம்")) {
            if (containsAny(lower, "show", "list", "kaattu", "எத்தனை", "காட்டு")) {
                return sub(order, rawClause, lower, ZaraIntent.SHOW_ALARMS, "show_alarms", ExtractedEntities())
            }
            if (containsAny(lower, "cancel", "delete", "remove", "off", "turn off", "disable", "நிறுத்து", "ரத்து")) {
                return sub(order, rawClause, lower, ZaraIntent.SHOW_ALARMS, "manage_alarms", ExtractedEntities())
            }
            val parsed = parseAlarmEntities(lower)
            val needsTime = parsed.alarmHour == null
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.SET_ALARM,
                "set_alarm",
                parsed,
                clarificationRequired = needsTime,
                clarificationReason = if (needsTime) "missing_alarm_time" else null,
            )
        }
        if (containsAny(lower, "timer", "டைமர்")) {
            val secs = parseTimerSeconds(lower)
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.SET_TIMER,
                "set_timer",
                ExtractedEntities(durationSeconds = secs),
                clarificationRequired = secs == null,
                clarificationReason = if (secs == null) "missing_timer_duration" else null,
            )
        }

        // 6. WhatsApp / SMS Messaging (guarded against reads, calls, bare "SMS open pannu", or media titles)
        val mentionsWhatsapp = containsAny(lower, "whatsapp", "watsapp", "வாட்ஸ்அப்")
        val mentionsExplicitMsgNoun = containsAny(lower, "message", "msg", "sms", "மெசேஜ்")
        val mentionsMessageVerb = containsAny(lower, "message", "msg", "sms", "text", "anuppu", "send", "மெசேஜ்", "அனுப்பு")
        val isBareSmsAppOpen = !mentionsWhatsapp &&
            containsAny(lower, "sms", "messages") &&
            containsAny(lower, "open", "launch", "திற", "ஓபன்") &&
            !containsAny(lower, "anuppu", "send", "to", "அனுப்பு") &&
            !hasRecipientCaseMarker(lower)
        val isMessagingCallOrRead = containsAny(lower, "missed call", "notification", "read", "படிக்க", "படி") ||
            (mentionsWhatsapp && containsAny(lower, "call", "video call", "voice call", "கால்"))
        val blockMediaSendHijack = !mentionsWhatsapp && !mentionsExplicitMsgNoun &&
            (mentionsMediaDomain || containsAny(lower, "play", "watch", "listen", "podu", "file", "photo", "pdf"))
        if (mentionsWhatsapp &&
            !isMessagingCallOrRead &&
            (mentionsMessageVerb || hasRecipientCaseMarker(lower))
        ) {
            val (recipient, msgBody) = extractMessageEntities(rawClause, "whatsapp")
            val missingRecipient = recipient.isNullOrBlank()
            val missingBody = msgBody.isNullOrBlank()
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.WHATSAPP_MESSAGE,
                "send_whatsapp_message",
                ExtractedEntities(
                    targetApplication = "WhatsApp",
                    contactName = recipient?.takeUnless { isDigitsOnly(it) },
                    phoneNumber = recipient?.takeIf { isDigitsOnly(it) },
                    messageContent = msgBody,
                ),
                clarificationRequired = missingRecipient || missingBody,
                clarificationReason = when {
                    missingRecipient -> "missing_recipient"
                    missingBody -> "missing_message_content"
                    else -> null
                },
            )
        }
        if (mentionsMessageVerb &&
            !mentionsWhatsapp &&
            !isBareSmsAppOpen &&
            !blockMediaSendHijack &&
            !isMessagingCallOrRead
        ) {
            val (recipient, msgBody) = extractMessageEntities(rawClause, "sms")
            val missingRecipient = recipient.isNullOrBlank()
            val missingBody = msgBody.isNullOrBlank()
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.SMS_MESSAGE,
                "send_sms_message",
                ExtractedEntities(
                    targetApplication = "Messages",
                    contactName = recipient?.takeUnless { isDigitsOnly(it) },
                    phoneNumber = recipient?.takeIf { isDigitsOnly(it) },
                    messageContent = msgBody,
                ),
                clarificationRequired = missingRecipient || missingBody,
                clarificationReason = when {
                    missingRecipient -> "missing_recipient"
                    missingBody -> "missing_message_content"
                    else -> null
                },
            )
        }

        // 7a. Contact Number Lookup ("Monisha phone number sollu", "Find Priya's number")
        val asksContactNumber = containsAny(lower, "number", "phone number", "contact number", "நம்பர்", "காண்டாக்ட்") &&
            containsAny(lower, "what", "find", "sollu", "sollunga", "tell", "check", "kaattu", "kattu", "look up", "enna", "சொல்லு", "காட்டு", "என்ன") &&
            !containsAny(lower, "call", "dial", "ring", "call of duty", "கால்", "அழை", "கூப்பிடு", "கூப்டு", "message", "whatsapp")
        if (asksContactNumber) {
            val contact = extractCleanContactEntity(rawClause)
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.CONTACT_LOOKUP,
                "lookup_contact",
                ExtractedEntities(contactName = contact),
                clarificationRequired = contact.isNullOrBlank(),
                clarificationReason = if (contact.isNullOrBlank()) "missing_contact_name" else null,
                confidence = 0.94f,
            )
        }

        // 7b. Phone Call (guarded against phone reviews, games like Call of Duty, media titles, or "தமிழ்ல பேசு")
        val isExplicitVideoCall = containsAny(lower, "video call", "வீடியோ கால்")
        val explicitlyTalkingToAssistant = containsAny(
            lower,
            "தமிழ்ல", "இங்கிலீஷ்", "tamil", "english", "zara", "en kooda", "என்கூட", "என் கூட",
        )
        val nonCallPhonePhrase = (mentionsMediaDomain && !isExplicitVideoCall) ||
            containsAny(
                lower,
                "review", "unboxing", "price", "specs", "specification", "camera", "battery", "storage",
                "call of duty", "open", "launch", "settings", "missed call", "history", "log",
                "notification", "reminder", "வந்த கால்",
            )
        val bareSpeakVerb = containsAny(lower, "பேசு", "பேசணும்", "pesu", "pesanum")
        val hasDirectCallVerb = containsAny(lower, "call", "dial", "ring", "கால்", "போன்", "அழை", "கூப்பிடு", "கூப்டு") ||
            Regex("(?i)\\b(kal|kaal|cal|fone)\\b").containsMatchIn(lower) ||
            (Regex("(?i)\\bphone\\b").containsMatchIn(lower) &&
                (hasRecipientCaseMarker(lower) ||
                    containsAny(lower, "pannu", "pannunga", "panni", "number") ||
                    ZaraTamilCommandEngine.extractPhoneNumberFromUtterance(rawClause, minDigits = 3) != null)) ||
            (bareSpeakVerb && !explicitlyTalkingToAssistant && hasRecipientCaseMarker(lower))
        if (hasDirectCallVerb && !nonCallPhonePhrase) {
            val phone = ZaraTamilCommandEngine.extractPhoneNumberFromUtterance(rawClause, minDigits = 3)
            val contact = if (phone == null) extractCleanContactEntity(rawClause) else null
            val missing = phone == null && contact.isNullOrBlank()
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.PHONE_CALL,
                "place_phone_call",
                ExtractedEntities(contactName = contact, phoneNumber = phone),
                clarificationRequired = missing,
                clarificationReason = if (missing) "missing_call_target" else null,
                confidence = if (!missing) 0.97f else 0.7f,
            )
        }

        // 8. Notifications / Video Continue / Media Transport / YouTube / Video & Music Playback
        if (containsAny(lower, "notification", "notifications", "நோட்டிபிகேஷன்")) {
            return sub(order, rawClause, lower, ZaraIntent.NOTIFICATION_READ, "read_notifications", ExtractedEntities())
        }

        val isPlayVerb = containsAny(
            lower,
            "play", "watch", "hear", "listen", "podu", "paadu", "podunga", "paru", "paaru", "kelu",
            "ப்ளே", "பிளே", "போடு", "போடுங்க", "பாரு", "கேளு",
        )
        val isExplicitSearchVerb = containsAny(lower, "search", "find", "தேடு", "தேடி")
        val hasPlayOrSearchVerb = isPlayVerb || isExplicitSearchVerb
        val isFactualMediaQuestion = (Regex("^(?:what|why|how|who|when|where|tell\\s+me\\s+about|explain|do\\s+you\\s+know|i\\s+like|i\\s+love|enna|epdi|eppadi|என்ன|எப்படி|யார்|ஏன்)\\b").containsMatchIn(lower) ||
            containsAny(lower, "about", "meaning", "lyrics", "yesterday")) &&
            !hasPlayOrSearchVerb && !containsAny(lower, "open", "launch", "திற", "ஓபன்")
        val isExplicitContinueVerb = containsAny(lower, "continue", "again", "thodaru", "marupadiyum", "மறுபடியும்", "தொடரு", "மீண்டும்") ||
            (containsAny(lower, "resume") && containsAny(lower, "previous", "last", "munnadi", "that", "போன", "முன்னாடி"))

        // 8a. Previous Video Continuation ("Previous video continue pannu")
        if ((mentionsVideoWord || mentionsYoutube || containsAny(lower, "watching", "பாத்த", "பார்த்த", "clip", "film")) &&
            isExplicitContinueVerb &&
            !containsAny(lower, "pause", "stop", "skip", "next", "mute")
        ) {
            val prevVideo = contextSnapshot?.lastVideoTitle ?: contextSnapshot?.lastVideoQuery
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.VIDEO_CONTINUE,
                "video_continue",
                ExtractedEntities(
                    targetApplication = if (mentionsYoutube) "YouTube" else null,
                    searchQuery = prevVideo,
                    songTitle = prevVideo,
                    otherEntities = buildMap {
                        contextSnapshot?.lastVideoUrl?.let { put("video_url", it) }
                    },
                ),
                confidence = 0.96f,
            )
        }

        // 8b. Media Transport Controls (guarded against titles like "Play Don't Stop Me Now song" or "Play Next to You song")
        val looksLikeQuotedOrTitledMedia = Regex("^(?:play|listen\\s+to)\\s+(?:don'?t\\s+stop|next\\s+to)\\b", RegexOption.IGNORE_CASE).containsMatchIn(lower) ||
            Regex("[\"“'‘][^\"”'’]{2,}[\"”'’]").containsMatchIn(rawClause)
        val hasTransportVerb = !looksLikeQuotedOrTitledMedia &&
            (containsAny(lower, "pause", "stop", "resume", "next", "previous", "skip", "mute") ||
                (mentionsMediaDomain && containsAny(lower, "நிறுத்து", "பாஸ்", "அடுத்த", "முந்தைய")))
        val hasMediaTransportNoun = mentionsMusicWord || mentionsVideoWord || mentionsYoutube ||
            containsAny(lower, "media", "playback", "audio")
        if ((hasMediaTransportNoun && hasTransportVerb) ||
            (!looksLikeQuotedOrTitledMedia &&
                containsAny(lower, "pause music", "pause song", "stop music", "stop song", "next song", "previous song", "skip song", "resume music"))
        ) {
            val mAction = when {
                containsAny(lower, "pause", "பாஸ்") -> "pause"
                containsAny(lower, "stop", "நிறுத்து") -> "stop"
                containsAny(lower, "next", "skip", "அடுத்த") -> "next"
                containsAny(lower, "previous", "back", "முந்தைய") -> "previous"
                else -> "play"
            }
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.MEDIA_CONTROL,
                "media_$mAction",
                ExtractedEntities(
                    targetApplication = if (mentionsYoutube) "YouTube" else null,
                    mediaAction = mAction,
                ),
                confidence = 0.96f,
            )
        }

        val hasPronounMediaRef = containsMediaPronoun(lower)
        val mentionsExplicitVideoNoun = containsAny(lower, *VIDEO_NOUN_WORDS.toTypedArray())
        val mentionsThirdPartyMediaPlatform = containsAny(
            lower,
            "spotify", "jiosaavn", "saavn", "gaana", "wynk", "netflix", "prime video", "hotstar",
            "instagram", "youtube music", "apple music", "ஸ்பாட்டிஃபை",
        )
        val isLocalVideoCue = (mentionsExplicitVideoNoun || containsAny(lower, "vlc", "mx player")) &&
            containsAny(lower, "local", "downloaded", "download", "gallery", "vlc", "mx player", "files", "storage", "device", "கேலரி") &&
            (mentionsExplicitVideoNoun || isPlayVerb) && !isFactualMediaQuestion

        // 8c. YouTube Search / Play / Open / Pronoun / Contextual Video
        if (mentionsYoutube && !mentionsThirdPartyMediaPlatform && !isFactualMediaQuestion) {
            val cleanQuery = extractSearchOrMediaQuery(rawClause, preserveSongsPlural = true)
            // Pure "YouTube open pannu" without search/play/pronoun -> OPEN_APPLICATION("YouTube")
            if (cleanQuery.isNullOrBlank() && !hasPlayOrSearchVerb && !hasPronounMediaRef) {
                return sub(
                    order,
                    rawClause,
                    lower,
                    ZaraIntent.OPEN_APPLICATION,
                    "open_application",
                    ExtractedEntities(targetApplication = "YouTube"),
                    confidence = 0.98f,
                )
            }
            if (mentionsExplicitVideoNoun && hasPronounMediaRef && cleanQuery.isNullOrBlank() && !isExplicitSearchVerb) {
                val resolvedVideo = contextSnapshot?.lastVideoTitle ?: contextSnapshot?.lastVideoQuery ?: contextSnapshot?.lastRecommendedSong
                return sub(
                    order,
                    rawClause,
                    lower,
                    ZaraIntent.VIDEO_PLAY,
                    "video_play_referenced",
                    ExtractedEntities(
                        targetApplication = "YouTube",
                        searchQuery = resolvedVideo,
                        songTitle = resolvedVideo,
                        otherEntities = mapOf("video_ref" to "context_or_screen"),
                    ),
                    confidence = 0.95f,
                )
            }
            if (hasPronounMediaRef && cleanQuery.isNullOrBlank()) {
                val depOrder = if (priorTaskProducedSong) priorOrder else null
                val resolvedSong = if (depOrder == null) {
                    contextSnapshot?.lastRecommendedSong ?: contextSnapshot?.lastVideoTitle ?: contextSnapshot?.lastVideoQuery ?: contextSnapshot?.lastSearchQuery
                } else null
                val resolvedArtist = if (depOrder == null) contextSnapshot?.lastRecommendedArtist else null
                val missingContext = depOrder == null && resolvedSong.isNullOrBlank()
                return sub(
                    order,
                    rawClause,
                    lower,
                    ZaraIntent.YOUTUBE_PLAY,
                    "youtube_play_referenced",
                    ExtractedEntities(
                        targetApplication = "YouTube",
                        songTitle = resolvedSong,
                        artist = resolvedArtist,
                        searchQuery = resolvedSong,
                        otherEntities = mapOf("pronoun_ref" to "previous_song"),
                    ),
                    dependsOnOrder = depOrder,
                    clarificationRequired = missingContext,
                    clarificationReason = if (missingContext) "missing_referenced_song" else null,
                    confidence = 0.95f,
                )
            }
            if (!cleanQuery.isNullOrBlank()) {
                val artistGuess = inferArtistFromQuery(cleanQuery)
                // "search panni play pannu" fuses into PLAY; only pure "search" without play verb stays YOUTUBE_SEARCH
                val isSearchOnly = isExplicitSearchVerb && !isPlayVerb
                return sub(
                    order,
                    rawClause,
                    lower,
                    if (isSearchOnly) ZaraIntent.YOUTUBE_SEARCH else ZaraIntent.YOUTUBE_PLAY,
                    if (isSearchOnly) "youtube_search" else "youtube_play",
                    ExtractedEntities(
                        targetApplication = "YouTube",
                        searchQuery = cleanQuery,
                        songTitle = if (!isSearchOnly) cleanQuery else null,
                        artist = artistGuess,
                    ),
                    confidence = 0.97f,
                )
            }
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.YOUTUBE_PLAY,
                "youtube_play",
                ExtractedEntities(targetApplication = "YouTube"),
                clarificationRequired = true,
                clarificationReason = if (mentionsExplicitVideoNoun) "missing_video_query" else "missing_song_query",
                confidence = 0.85f,
            )
        }

        // 8d. Direct Video Playback without "YouTube" (requires explicit play/search/pronoun/local intent; leave third-party platforms to AgentCore)
        if ((mentionsExplicitVideoNoun || isLocalVideoCue) &&
            !mentionsThirdPartyMediaPlatform &&
            !isFactualMediaQuestion &&
            (hasPlayOrSearchVerb || (hasPronounMediaRef && containsAny(lower, "play", "open", "launch", "podu", "paru", "திற", "ஓபன்", "போடு", "ப்ளே")) || isLocalVideoCue)
        ) {
            val cleanQuery = extractSearchOrMediaQuery(rawClause, preserveSongsPlural = true)
            if (isLocalVideoCue) {
                val playerApp = detectKnownApp(lower)
                return sub(
                    order,
                    rawClause,
                    lower,
                    ZaraIntent.VIDEO_PLAY,
                    "video_play_local",
                    ExtractedEntities(
                        targetApplication = playerApp,
                        searchQuery = cleanQuery,
                        songTitle = cleanQuery,
                        otherEntities = mapOf("video_source" to "local"),
                    ),
                    confidence = 0.95f,
                )
            }
            if (hasPronounMediaRef && cleanQuery.isNullOrBlank()) {
                val depOrder = if (priorTaskProducedSong) priorOrder else null
                val resolvedVideo = if (depOrder == null) {
                    contextSnapshot?.lastVideoTitle ?: contextSnapshot?.lastVideoQuery ?: contextSnapshot?.lastRecommendedSong
                } else null
                return sub(
                    order,
                    rawClause,
                    lower,
                    ZaraIntent.VIDEO_PLAY,
                    "video_play_referenced",
                    ExtractedEntities(
                        searchQuery = resolvedVideo,
                        songTitle = resolvedVideo,
                        otherEntities = mapOf("video_ref" to "context_or_screen"),
                    ),
                    dependsOnOrder = depOrder,
                    confidence = 0.95f,
                )
            }
            if (!cleanQuery.isNullOrBlank()) {
                val isSearchOnly = isExplicitSearchVerb && !isPlayVerb
                return sub(
                    order,
                    rawClause,
                    lower,
                    if (isSearchOnly) ZaraIntent.YOUTUBE_SEARCH else ZaraIntent.VIDEO_PLAY,
                    if (isSearchOnly) "youtube_search" else "video_play",
                    ExtractedEntities(
                        targetApplication = "YouTube",
                        searchQuery = cleanQuery,
                        songTitle = cleanQuery,
                        artist = inferArtistFromQuery(cleanQuery),
                    ),
                    confidence = 0.96f,
                )
            }
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.VIDEO_PLAY,
                "video_play",
                ExtractedEntities(),
                clarificationRequired = true,
                clarificationReason = "missing_video_query",
                confidence = 0.84f,
            )
        }

        // 8e. Direct Song / Pronoun Playback without "YouTube" ("Athaye podu", "In the End song play pannu", "Play Beat It", "Send Me On My Way play pannu")
        val implicitPlaySongPrefix = (Regex("(?i)^(?:play|listen\\s+to)\\s+.{2,}").containsMatchIn(lower) ||
            (isPlayVerb && (containsAny(lower, "podu", "போடு", "ப்ளே", "பிளே", "pannu", "pannunga", "panra") ||
                Regex("(?i)\\b(?:play|listen|hear)\\s*$").containsMatchIn(lower)))) &&
            !containsAny(lower, "play store", "google play", "game", "cricket", "football", "chess", "ludo", "free fire", "bgmi", "pubg")
        if (!mentionsThirdPartyMediaPlatform && !isFactualMediaQuestion &&
            ((mentionsMusicWord && hasPlayOrSearchVerb) || (hasPronounMediaRef && isPlayVerb) || implicitPlaySongPrefix)
        ) {
            val cleanQuery = extractSearchOrMediaQuery(rawClause, preserveSongsPlural = true)
            if (hasPronounMediaRef && cleanQuery.isNullOrBlank()) {
                val depOrder = if (priorTaskProducedSong) priorOrder else null
                val resolved = if (depOrder == null) {
                    contextSnapshot?.lastRecommendedSong ?: contextSnapshot?.lastVideoTitle ?: contextSnapshot?.lastVideoQuery ?: contextSnapshot?.lastSearchQuery
                } else null
                val missing = depOrder == null && resolved.isNullOrBlank()
                return sub(
                    order,
                    rawClause,
                    lower,
                    ZaraIntent.YOUTUBE_PLAY,
                    "media_play_referenced",
                    ExtractedEntities(
                        targetApplication = "YouTube",
                        songTitle = resolved,
                        artist = if (depOrder == null) contextSnapshot?.lastRecommendedArtist else null,
                        searchQuery = resolved,
                        otherEntities = mapOf("pronoun_ref" to "previous_media"),
                    ),
                    dependsOnOrder = depOrder,
                    clarificationRequired = missing,
                    clarificationReason = if (missing) "missing_referenced_song" else null,
                    confidence = 0.93f,
                )
            }
            if (!cleanQuery.isNullOrBlank()) {
                return sub(
                    order,
                    rawClause,
                    lower,
                    ZaraIntent.MUSIC_PLAYBACK,
                    "play_music",
                    ExtractedEntities(
                        targetApplication = "YouTube",
                        songTitle = cleanQuery,
                        searchQuery = cleanQuery,
                        artist = inferArtistFromQuery(cleanQuery),
                    ),
                    confidence = 0.93f,
                )
            }
            if (mentionsMusicWord && isPlayVerb) {
                return sub(
                    order,
                    rawClause,
                    lower,
                    ZaraIntent.MUSIC_PLAYBACK,
                    "play_music",
                    ExtractedEntities(),
                    clarificationRequired = true,
                    clarificationReason = "missing_song_query",
                    confidence = 0.84f,
                )
            }
        }

        // 9b. Universal File / Document / Question Paper Download (including "Chrome poi <X> download pannu")
        if (containsAny(lower, "download", "question paper", "question papers", "previous year paper", "டவுன்லோட்", "பதிவிறக்கு", "பதிவிறக்கம்")) {
            val q = extractDownloadQuery(rawClause)
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.DOWNLOAD_FILE,
                "download_file",
                ExtractedEntities(
                    targetApplication = detectKnownApp(lower),
                    searchQuery = q,
                ),
                clarificationRequired = q.isNullOrBlank(),
                clarificationReason = if (q.isNullOrBlank()) "missing_download_query" else null,
                confidence = 0.96f,
            )
        }

        // 10. Simple App Launch ("Settings open pannu", "Play Store open pannu", "Open Chrome", or bare "Open pannu")
        val isFileOpenRequest = containsAny(lower, "pdf", "file", "files", "document", "doc", "resume", "photo", "screenshot", "image", "invoice") &&
            !containsAny(lower, "google files", "files app")
        val hasAppPlayExclusion = containsAny(lower, "play") && !containsAny(lower, "play store", "google play")
        if (!isFileOpenRequest &&
            !hasAppPlayExclusion &&
            containsAny(lower, "open", "launch", "start", "திற", "ஓபன்", "திறக்க") &&
            !containsAny(lower, "search", "find", "type", "book", "order", "message", "தேடு")
        ) {
            val matchedApp = detectKnownApp(lower) ?: extractAppNameCandidate(rawClause)
            if (!matchedApp.isNullOrBlank()) {
                return sub(
                    order,
                    rawClause,
                    lower,
                    ZaraIntent.OPEN_APPLICATION,
                    "open_application",
                    ExtractedEntities(targetApplication = matchedApp),
                    confidence = 0.94f,
                )
            }
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.OPEN_APPLICATION,
                "open_application",
                ExtractedEntities(),
                clarificationRequired = true,
                clarificationReason = "missing_app_name",
                confidence = 0.80f,
            )
        }

        // 11. Web Search
        if (containsAny(lower, "search", "google", "web search", "தேடு") &&
            !containsAny(lower, "youtube", "யூடியூப்", "play", "song")
        ) {
            val q = extractWebSearchQuery(rawClause)
            return sub(
                order,
                rawClause,
                lower,
                ZaraIntent.WEB_SEARCH,
                "web_search",
                ExtractedEntities(searchQuery = q),
                clarificationRequired = q.isNullOrBlank(),
                clarificationReason = if (q.isNullOrBlank()) "missing_search_query" else null,
            )
        }

        // 12. Reminders / Calendar / Navigation
        if (containsAny(lower, "remind", "reminder", "நினைவூட்டு", "ரிமைண்டர்")) {
            return sub(order, rawClause, lower, ZaraIntent.REMINDER, "create_reminder", ExtractedEntities())
        }
        if (containsAny(lower, "calendar", "meeting", "event", "schedule", "மீட்டிங்")) {
            return sub(order, rawClause, lower, ZaraIntent.CALENDAR_EVENT, "add_calendar_event", ExtractedEntities())
        }
        if (containsAny(lower, "navigate", "route", "directions to", "way to", "வழி காட்டு")) {
            val loc = extractNavigationDestination(rawClause)
            return sub(order, rawClause, lower, ZaraIntent.NAVIGATION, "navigate", ExtractedEntities(targetApplication = "Maps", location = loc))
        }

        // 13. Screen Automation (explicit screen interaction / other apps like Spotify/Swiggy/etc.) vs Conversational QA
        val requiresAgentTools = containsAny(
            lower,
            "screen", "tap", "click", "scroll", "swipe", "type", "screenshot", "file", "pdf", "photo",
            "book", "order", "uber", "rapido", "ola", "swiggy", "zomato", "spotify", "weather", "மழை", "வானிலை",
        )
        return if (requiresAgentTools) {
            sub(
                order,
                rawClause,
                lower,
                ZaraIntent.SCREEN_AUTOMATION,
                "agent_tool_execution",
                ExtractedEntities(targetApplication = detectKnownApp(lower)),
                confidence = 0.85f,
            )
        } else {
            sub(
                order,
                rawClause,
                lower,
                if (lower.contains("?") || containsAny(lower, "what", "why", "how", "who", "when", "where", "enna", "epdi", "eppadi", "yaaru", "yaru", "என்ன", "எப்படி", "யார்", "ஏன்")) {
                    ZaraIntent.QUESTION_ANSWER
                } else {
                    ZaraIntent.CONVERSATION
                },
                "conversational_reply",
                ExtractedEntities(),
                confidence = 0.90f,
            )
        }
    }

    /** Extract clean contact name from a call clause ("Mohan-ku call pannu" -> "Mohan"). */
    internal fun extractCleanContactEntity(clause: String): String? {
        val variants = ZaraTamilCommandEngine.extractCallTargetVariants(clause)
        val nonContactWords = setOf(
            "number", "contact", "call", "phone", "dial", "someone", "somebody", "anyone",
            "person", "friend", "yarukku", "yaarukku", "mudiyuma", "mudiyumaa", "mudiyaadha",
            "யாருக்கு", "முடியுமா",
        )
        val picked = variants.firstOrNull { candidate ->
            val low = candidate.trim().lowercase(Locale.ROOT)
            low.isNotBlank() && low !in nonContactWords
        } ?: return null
        return cleanTrailingCaseMarkers(picked)
    }

    private fun stripPoliteRequestFillers(text: String): String =
        text.replace(POLITE_REQUEST_LATIN_REGEX, " ")
            .replace(POLITE_REQUEST_TA_REGEX, " ")

    private fun cleanTrailingCaseMarkers(raw: String): String =
        raw.trim()
            .replace(TRAILING_CASE_SUFFIX_REGEX, "")
            .replace(Regex("[-,:.!?]+$"), "")
            .trim()
            .takeIf { it.isNotBlank() } ?: raw.trim()

    /**
     * Extract clean YouTube/media query preserving internal stopwords and titles like
     * `"In the End"`, `"Beat It"`, `"Send Me On My Way"`, `"Play Date"`, and `"Anirudh songs"`.
     */
    internal fun extractSearchOrMediaQuery(clean: String, preserveSongsPlural: Boolean = true): String? {
        val rawNoWake = stripPoliteRequestFillers(ZaraTamilCommandEngine.stripLeadingWakePhrase(clean)).trim()
        // Explicit quotes protect any title verbatim ("In the End", "Play Date", "Zara Zara", etc.)
        val quoted = Regex("[\"“'‘]([^\"”'’]{2,160})[\"”'’]").find(rawNoWake)?.groupValues?.getOrNull(1)?.trim()
        if (!quoted.isNullOrBlank()) {
            return quoted
        }

        val hadTrailingCommandVerb = Regex(
            "(?i)(?:\\b(?:open|launch|start|search|find|play|watch|hear|listen|pannu|panni|pannittu|pannitu|panna|pannunga|panra|panren|podu|podunga|paadu|paru|paaru|paarunga|kelu|kattu|kaattu|kaatu|sollu)\\b|(?:ஓபன்|திறந்து|திற|பண்ணிட்டு|பண்ணி|பண்ணுங்க|பண்ணு|பண்ண|போடுங்க|போடு|தேடி|தேடு|கேளு|பாரு|பாருங்க|ப்ளே|பிளே))\\s*[,.!?-]*$",
        ).containsMatchIn(rawNoWake)

        var s = rawNoWake
            .replace(Regex("(?i)\\b(?:youtubela|youtube-la|youtube\\s+la|youtube|in\\s+youtube|on\\s+youtube|from\\s+youtube|phone-la|phone\\s+la)\\b"), " ")
            .replace(Regex("(?:^|\\s)(?:யூடியூப்ல|யூடியூபில்|யூடியூப்)(?=\\s|$|[,.!?-])"), " ")
            .replace(Regex("(?i)\\b(song|songs|video|videos|paattu|pattu|music)-(?:va|aa|a|ya)\\b"), "$1")
            // Strip Tanglish/Tamil discourse verbs & particles (never strip interior English stopwords or "zara" inside titles!)
            .replace(
                Regex("(?i)\\b(?:panni|pannittu|pannitu|panna|pannu|pannunga|panra|panren|podu|podunga|paadu|paru|paaru|paarunga|kelu|kattu|kaattu|kaatu|sollu|nu|oru|ethavathu|konjam|ippo|ipo|marupadiyum|thodaru|right\\s+now|please|pls)\\b"),
                " ",
            )
            .replace(
                Regex("(?:^|\\s)(?:ஓபன்|திறந்து|திற|பண்ணிட்டு|பண்ணி|பண்ணுங்க|பண்ணு|பண்ண|போடுங்க|போடு|தேடி|தேடு|கேளு|பாரு|பாருங்க|ப்ளே|பிளே|இந்த|அந்த|இது|அது|அதையே|அதை|ஒரு|ஏதாவது|கொஞ்சம்|இப்போ|மீண்டும்|மறுபடியும்|தொடரு|எனக்கு|இல்|ல)(?=\\s|$|[,.!?-])"),
                " ",
            )
            .replace(Regex("\\s*[,.:;!?-]+\\s*"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        // Strip ONE leading framing action (so "Play Play Date" -> "Play Date", "Play Watch Dogs" -> "Watch Dogs")
        val leadingActionRegex = if (hadTrailingCommandVerb) {
            Regex("^(?:open|launch|start|search(?:\\s+for)?|find|watch|hear|listen(?:\\s+to)?|look\\s+up)\\b\\s*", RegexOption.IGNORE_CASE)
        } else {
            Regex("^(?:open|launch|start|search(?:\\s+for)?|find|play|watch|hear|listen(?:\\s+to)?|look\\s+up)\\b\\s*", RegexOption.IGNORE_CASE)
        }
        s = s.replace(leadingActionRegex, "")
            .replace(Regex("^(?:the\\s+(?:song|video)|this|that|intha|indha|antha|andha|ithu|athu|atha|athaye|enakku|ennakku|ennaku|local|downloaded|vlc|mx\\s+player|gallery|for)\\b\\s*", RegexOption.IGNORE_CASE), "")
            .trim()

        val trailingFramingRegex = Regex("\\s*\\b(?:open|launch|search|find|play|watch|hear|listen|la|-la|il|in|on|this|that|intha|indha|antha|andha|again|marupadiyum|for\\s+me|bro|machan)$", RegexOption.IGNORE_CASE)
        var prev: String
        do {
            prev = s
            s = s.replace(trailingFramingRegex, "")
                .replace(Regex("\\s+"), " ")
                .trim()
        } while (s != prev && s.isNotEmpty())

        // Also trim residual "-va" / "-a" case ending if attached to a movie/song title ("Leo-va" -> "Leo")
        s = s.replace(Regex("(?i)-(?:va|aa|a|ya)$"), "").trim()

        if (!preserveSongsPlural) {
            s = s.replace(Regex("(?i)\\b(?:song|songs|music|paattu|pattu|paatu)\\b"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        } else {
            // If trailing singular media filler follows a specific title like "Leo song" -> "Leo",
            // keep plural "Anirudh songs" and single generic modifiers like "Tamil song" / "Love song"!
            val singularTail = Regex("^(?!songs?$)(.+?)\\s+(?:song|paattu|pattu|paatu|பாட்டு|பாடல்)$", RegexOption.IGNORE_CASE).matchEntire(s)
            if (singularTail != null) {
                val head = singularTail.groupValues[1].trim()
                if (head.lowercase(Locale.ROOT) !in setOf("tamil", "hindi", "english", "telugu", "malayalam", "love", "sad", "melody", "happy", "new", "latest")) {
                    s = head
                }
            }
        }

        val lower = s.lowercase(Locale.ROOT)
        if (lower in setOf(
                "song", "songs", "music", "paattu", "pattu", "paatu", "video", "videos", "track", "audio",
                "பாட்டு", "பாடல்", "மியூசிக்", "வீடியோ", "வீடியோஸ்",
                "it", "that", "this", "athu", "ithu", "atha", "athaye", "next", "previous", "again", "marupadiyum", "மீண்டும்", "மறுபடியும்",
            )
        ) {
            return null
        }
        return s.takeIf { it.length >= 2 }
    }

    private fun inferArtistFromQuery(query: String): String? {
        val modifier = "(?:new|latest|best|top|hit|all|old|recent)"
        val noun = "(?:songs?|hits?|melodies|bgm|playlist|videos?|clips?|trailers?)"
        val m = Regex("^([A-Za-z][A-Za-z.'-]{1,24}(?:\\s+[A-Za-z]{1,20})??)(?:\\s+$modifier)*\\s+$noun\\b", RegexOption.IGNORE_CASE)
            .find(query.trim()) ?: return null
        val candidate = m.groupValues[1].trim()
        val lowerCand = candidate.lowercase(Locale.ROOT)
        if (lowerCand in setOf("tamil", "hindi", "english", "telugu", "malayalam", "comedy", "sad", "love", "melody", "local") ||
            lowerCand.startsWith("tamil ")
        ) {
            return null
        }
        return candidate.takeIf { it.length >= 2 }
    }

    internal fun extractMessageEntities(clause: String, channel: String): Pair<String?, String?> {
        // 1. Extract quoted content first if present
        val quoted = Regex("[\"“'‘]([^\"”'’]{1,240})[\"”'’]").find(clause)
        val explicitQuotedBody = quoted?.groupValues?.getOrNull(1)?.trim()

        val withoutQuotes = (if (quoted != null) clause.removeRange(quoted.range) else clause)
            .let { ZaraTamilCommandEngine.stripLeadingWakePhrase(it) }
            // Strip leading container-open phrasing ("WhatsApp open panni Monisha sis-ku message pannu" -> "Monisha sis-ku message pannu")
            .replace(
                Regex("(?i)^(?:.*\\b)?(?:whatsapp|watsapp|messages?|sms|telegram|வாட்ஸ்அப்)(?:\\s*-?\\s*(?:la|il|in|on))?\\s+(?:open|launch|start|திற|ஓபன்)\\s*(?:panni|pannittu|pannitu|panna|pannu|pannunga|பண்ணிட்டு|பண்ணி)?\\s*"),
                "",
            )
            .replace(Regex("(?i)^(?:please|pls|enakku|ennakku|ennaku|இந்த|அந்த|எனக்கு)\\s+"), "")
            .trim()

        // 2. Find explicit phone-number, dative Tanglish/Tamil, English "to <Name>", or imperative "<Verb> <Name>"
        var recipient: String? = null
        val digitRecipientMatch = Regex(
            "(?i)\\b((?:\\+?\\d[\\d\\s-]{5,15}\\d))(?:\\s*number)?(?:\\s*-\\s*(?:ukku|kku|ku|kitta)|\\s+(?:ukku|kku|ku|kitta))\\b",
        ).find(withoutQuotes)
        val ignoredKuWords = setOf(
            "enakku", "ennakku", "ennaku", "athukku", "adhukku", "ithukku", "idhukku",
            "ethukku", "edukku", "naalaikku", "nalaikku", "innaikku", "innikku", "manikku",
        )
        val tanglishRecipientMatch = Regex(
            "(?i)\\b([A-Za-z][A-Za-z0-9\\s]{0,28}?)(?:-(?:ukku|kku|ku|kitta)|\\s+(?:ukku|kku|ku|kitta))\\b",
        ).findAll(withoutQuotes).firstOrNull { mr ->
            val raw = mr.groupValues[1].trim().lowercase(Locale.ROOT)
            raw.split(Regex("\\s+")).lastOrNull() !in ignoredKuWords
        }
        val ignoredTamilDatives = setOf("என", "இன்னை", "இன்னி", "நாளை", "அது", "இது", "எது")
        val tamilRecipientMatch = Regex("([\\u0B80-\\u0BFF]{2,20})(?:வுக்கு|ுக்கு|க்கு|கிட்ட)(?=\\s|$)")
            .findAll(withoutQuotes)
            .firstOrNull { mr -> mr.groupValues[1].trim() !in ignoredTamilDatives }
        val toRecipientMatch = Regex(
            "(?i)\\bto\\s+([A-Za-z][A-Za-z0-9\\s]{1,24}?)(?=\\s+(?:on|via|about|that|nu|saying|message|msg|sms|whatsapp|hi|hello)|\$)",
        ).find(withoutQuotes)
        val directVerbRecipientMatch = Regex(
            "(?i)^(?:message|text|sms|whatsapp)\\s+([A-Za-z][A-Za-z0-9\\s]{1,24}?)(?=\\s+(?:on|via|that|nu|saying)|\$|\\s+[a-z0-9\"“'‘])",
        ).find(withoutQuotes)

        val matchEndIndex: Int
        when {
            digitRecipientMatch != null -> {
                recipient = digitRecipientMatch.groupValues[1].filter { it.isDigit() }
                matchEndIndex = digitRecipientMatch.range.last + 1
            }
            tanglishRecipientMatch != null -> {
                recipient = cleanTrailingCaseMarkers(tanglishRecipientMatch.groupValues[1])
                matchEndIndex = tanglishRecipientMatch.range.last + 1
            }
            tamilRecipientMatch != null -> {
                val stem = tamilRecipientMatch.groupValues[1].trim()
                val rawHit = tamilRecipientMatch.value
                recipient = if (rawHit.contains("ுக்கு") && !rawHit.contains("வுக்கு") && stem.length >= 2) {
                    // Preserve virama candidate cleanly; contact lookup tries both stem & stem+virama
                    stem + "\u0BCD"
                } else {
                    stem
                }
                matchEndIndex = tamilRecipientMatch.range.last + 1
            }
            toRecipientMatch != null -> {
                recipient = cleanTrailingCaseMarkers(toRecipientMatch.groupValues[1])
                matchEndIndex = toRecipientMatch.range.last + 1
            }
            directVerbRecipientMatch != null -> {
                recipient = cleanTrailingCaseMarkers(directVerbRecipientMatch.groupValues[1])
                matchEndIndex = directVerbRecipientMatch.range.last + 1
            }
            else -> matchEndIndex = 0
        }

        // Clean accidental app/command/filler tokens from recipient ("open panni Monisha sis" -> "Monisha sis")
        recipient = recipient
            ?.replace(
                Regex("(?i)\\b(?:whatsapp|watsapp|whatsapp-la|whatsappa|messages?|msg|sms|text|number|open|launch|start|panni|pannittu|pannitu|panna|pannu|pannunga|send|anuppu|to|on|in|for|apram|first|please|pls|hey|zara|aura|enakku|ennakku|வாட்ஸ்அப்|வாட்ஸ்அப்ல|ஓபன்|திற|பண்ணி|பண்ணிட்டு|எனக்கு)\\b"),
                " ",
            )
            ?.replace(Regex("^(?i)(?:la|-la)\\s+"), " ")
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.takeIf { it.length >= 2 }

        if (!explicitQuotedBody.isNullOrBlank()) {
            return recipient to explicitQuotedBody
        }

        // 3. Extract unquoted Tanglish `... nu message anuppu` or English `saying ...` body after recipient
        val afterRecipient = if (matchEndIndex > 0 && matchEndIndex < withoutQuotes.length) {
            withoutQuotes.substring(matchEndIndex).trim()
        } else {
            ""
        }
        val nuBody = Regex("(?i)^(.+?)\\s+(?:nu|endru|என்று|னு)\\s*(?:$channel|whatsapp|message|msg|sms|text|anuppu|anuppunga|send|podu|pannu|pannunga|மெசேஜ்|அனுப்பு|பண்ணு|போடு)?")
            .find(afterRecipient)?.groupValues?.getOrNull(1)?.let(::stripLeadingMessageCommandPrefixes)
            ?.takeIf { it.isNotBlank() && !isPureMessageCommandWord(it) }
        val englishSayingBody = Regex("(?i)^(?:(?:on|via)\\s+(?:whatsapp|sms|messages)\\s+)?(?:saying|that)\\s+(.+?)\$")
            .find(afterRecipient)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf { it.isNotBlank() && !isPureMessageCommandWord(it) }
        val trailingDirectBody = if (nuBody == null && englishSayingBody == null && afterRecipient.isNotBlank()) {
            stripLeadingMessageCommandPrefixes(afterRecipient)
                .replace(Regex("(?i)(?:\\s+(?:nu|endru|என்று|னு)|(?<=\\u0BCD)\\u0BA9\\u0BC1)[.!?]*$"), "")
                .trim()
                .takeIf { it.isNotBlank() && !isPureMessageCommandWord(it) }
        } else {
            null
        }

        return recipient to (nuBody ?: englishSayingBody ?: trailingDirectBody)
    }

    /**
     * Repeatedly strips leading channel/command tokens and separator punctuation (`"SMS anuppu: hi"` -> `"hi"`,
     * `"message anuppu Happy birthday"` -> `"Happy birthday"`), stopping immediately once an explicit colon
     * or real body text is reached so words inside the actual message body remain intact.
     */
    private fun stripLeadingMessageCommandPrefixes(raw: String): String {
        var cur = raw.trim()
        val channelOrVerbPrefix = Regex(
            "(?i)^(?:(?:on|via|in)\\s+(?:whatsapp|watsapp|sms|messages)|whatsapp(?:-?(?:la|il))?|watsapp|messages?|msg|sms|text|send|anuppu|anuppunga|podu|pannu|pannunga|sollu|sollunga|saying|that|oru|indha|intha|எஸ்எம்எஸ்|வாட்ஸ்அப்|மெசேஜ்|அனுப்பு|சொல்லு|பண்ணு|போடு)(?=\\s|$|[:,;\\-])\\s*",
        )
        var consumedExplicitColon = false
        while (cur.isNotEmpty() && !consumedExplicitColon) {
            val m = channelOrVerbPrefix.find(cur) ?: break
            var rest = cur.substring(m.range.last + 1).trimStart()
            if (rest.startsWith(':') || rest.startsWith('—') || rest.startsWith(" - ")) {
                rest = rest.trimStart(':', '-', '—', ' ')
                consumedExplicitColon = true
            }
            cur = rest
        }
        return cur.trim()
    }

    private fun isPureMessageCommandWord(s: String): Boolean {
        val cleaned = s.lowercase(Locale.ROOT)
            .replace(Regex("(?i)\\b(?:oru|intha|indha|on|via|message|msg|sms|text|whatsapp|watsapp|anuppu|anuppunga|send|podu|pannu|pannunga|panna|panni)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return cleaned.isBlank()
    }

    private fun parseAlarmEntities(lower: String): ExtractedEntities {
        val date = when {
            containsAny(lower, "tomorrow", "nalaikku", "naalaikku", "நாளைக்கு", "நாளை") -> "tomorrow"
            containsAny(lower, "today", "innikku", "innaikku", "இன்னைக்கு", "இன்று") -> "today"
            else -> null
        }

        // Guard against relative durations like "In 20 minutes set alarm" being misread as 20:00 clock hour
        val p = Pattern.compile("(\\d{1,2})(?:[:.](\\d{2}))?\\s*(am|pm|a\\.m\\.?|p\\.m\\.?|manikku|mani|மணிக்கு|மணி)?")
        val m = p.matcher(lower)
        if (!m.find()) {
            return ExtractedEntities(targetApplication = "Clock", date = date)
        }
        val minute = m.group(2)?.toIntOrNull() ?: 0
        val merRaw = m.group(3)?.lowercase(Locale.ROOT).orEmpty().replace(".", "")
        if (m.group(2) == null && merRaw.isEmpty() &&
            Regex("(?i)\\b(?:in\\s+)?\\d+\\s*(?:min|mins|minute|minutes|நிமிடம்|நிமிஷம்|hour|hours|hr|hrs)\\b").containsMatchIn(lower)
        ) {
            return ExtractedEntities(targetApplication = "Clock", date = date)
        }
        var hour = m.group(1)?.toIntOrNull() ?: return ExtractedEntities(targetApplication = "Clock", date = date)

        val isMorning = merRaw == "am" || containsAny(lower, "kaalaila", "kalaila", "morning", "காலை", "காலையில")
        val isEveningNight = merRaw == "pm" || containsAny(lower, "saayangaalam", "evening", "night", "rathiri", "raathiri", "pm", "மாலை", "இரவு", "ராத்திரி", "madhiyam", "afternoon")

        if (isEveningNight && hour in 1..11) hour += 12
        if (isMorning && hour == 12) hour = 0
        if (hour !in 0..23 || minute !in 0..59) {
            return ExtractedEntities(targetApplication = "Clock", date = date)
        }
        val formattedTime = String.format(Locale.US, "%02d:%02d", hour, minute)
        return ExtractedEntities(
            targetApplication = "Clock",
            date = date,
            time = formattedTime,
            alarmHour = hour,
            alarmMinute = minute,
        )
    }

    private fun parseTimerSeconds(lower: String): Int? {
        val matches = Regex("(\\d+)\\s*(sec|second|seconds|min|mins|minute|minutes|hour|hours|hr|hrs|நிமிடம்|நிமிஷம்|செகண்ட்|மணி)").findAll(lower).toList()
        if (matches.isEmpty()) return null
        var total = 0
        for (m in matches) {
            val n = m.groupValues[1].toIntOrNull() ?: continue
            val unit = m.groupValues[2].lowercase(Locale.ROOT)
            total += when {
                unit.startsWith("h") || unit.contains("மணி") -> n * 3600
                unit.startsWith("m") || unit.contains("நிமி") -> n * 60
                else -> n
            }
        }
        return total.takeIf { it > 0 }?.coerceIn(1, 86_400)
    }

    private fun detectKnownApp(lower: String): String? =
        KNOWN_APPS.entries
            .sortedByDescending { it.key.length }
            .firstOrNull { (k, _) ->
                if (k == "google" &&
                    Regex("(?i)\\bgoogle\\s+(?:pay|wallet|authenticator|meet|photos|drive|docs|sheets|play|clock|files|translate)\\b")
                        .containsMatchIn(lower)
                ) {
                    return@firstOrNull false
                }
                if (k == "phone" && Regex("(?i)\\bphone\\s*-?\\s*(?:la|il)\\b").containsMatchIn(lower)) {
                    return@firstOrNull false
                }
                if (k.any { it in '\u0B80'..'\u0BFF' }) {
                    lower.contains(k)
                } else {
                    Regex("\\b${Regex.escape(k)}\\b").containsMatchIn(lower)
                }
            }?.value

    private fun extractAppNameCandidate(rawClause: String): String? {
        val cleaned = stripPoliteRequestFillers(ZaraTamilCommandEngine.stripLeadingWakePhrase(rawClause))
            .replace(Regex("(?i)\\b(?:phone-la|phone\\s+la|open|launch|start|run|app|pannu|panna|pannunga|panra|pls|please|ippo|first|settings|la|-la)\\b"), " ")
            .replace(Regex("(?:^|\\s)(?:ஓபன்|திற|திறக்க|பண்ணு|ஆப்)(?=\\s|$)"), " ")
            .replace(Regex("\\s*[,.!?-]+\\s*"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return cleaned.takeIf { it.length in 2..40 }
    }

    private fun extractDownloadQuery(rawClause: String): String? =
        stripPoliteRequestFillers(rawClause)
            .replace(
                Regex(
                    "(?i)\\b(?:chrome|google|browser|poi|poyi|poittu|open|panni|pannu|panna|pannunga|download|pdf|file|files|in|on|from|into|the|a|an)\\b",
                ),
                " ",
            )
            .replace(Regex("(?:டவுன்லோட்|பதிவிறக்கு|பதிவிறக்கம்|குரோம்|போய்|பண்ணு|ஓபன்)"), " ")
            .replace(Regex("\\s*[,.!?]+\\s*"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .takeIf { it.length >= 2 }

    private fun extractWebSearchQuery(rawClause: String): String? =
        stripPoliteRequestFillers(rawClause)
            .replace(Regex("(?i)\\b(?:google-la|google|web|search|find|look\\s+up|pannu|panna|panni|for|about|in|on|the|what\\s+is)\\b"), " ")
            .replace(Regex("(?:தேடி|தேடு|கூகுள்|பண்ணு|என்ன)"), " ")
            .replace(Regex("\\s*[,.!?-]+\\s*"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .takeIf { it.length >= 2 }

    private fun extractNavigationDestination(rawClause: String): String? =
        rawClause
            .replace(Regex("(?i)\\b(?:navigate|route|directions?|way|maps|google\\s+maps|to|for|open|panni|kaattu|pannu|po)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .takeIf { it.length >= 2 }

    private fun hasRecipientCaseMarker(lower: String): Boolean {
        val ignoredKuWords = setOf(
            "enakku", "ennakku", "ennaku", "athukku", "adhukku", "ithukku", "idhukku",
            "ethukku", "edukku", "naalaikku", "nalaikku", "innaikku", "innikku", "manikku",
        )
        val unhyphenated = Regex("(?i)\\b([a-z0-9]{2,})\\s+(?:ku|kku|ukku|kitta)\\b").find(lower)
            ?.groupValues?.getOrNull(1)
        val hyphenated = Regex("(?i)\\b([a-z0-9]{2,})-(?:ku|kku|ukku|kitta)\\b").find(lower)
            ?.groupValues?.getOrNull(1)
        return (hyphenated != null && hyphenated !in ignoredKuWords) ||
            (unhyphenated != null && unhyphenated !in ignoredKuWords) ||
            Regex("[\\u0B80-\\u0BFF]+(?:ுக்கு|க்கு|கிட்ட)").containsMatchIn(lower)
    }

    private fun isDigitsOnly(text: String): Boolean = text.filter { it.isDigit() }.length >= 7

    private fun mergePrimaryEntities(tasks: List<VoiceSubTask>): ExtractedEntities {
        val first = tasks.first().entities
        return ExtractedEntities(
            contactName = first.contactName ?: tasks.firstNotNullOfOrNull { it.entities.contactName },
            phoneNumber = first.phoneNumber ?: tasks.firstNotNullOfOrNull { it.entities.phoneNumber },
            songTitle = first.songTitle ?: tasks.firstNotNullOfOrNull { it.entities.songTitle },
            artist = first.artist ?: tasks.firstNotNullOfOrNull { it.entities.artist },
            searchQuery = first.searchQuery ?: tasks.firstNotNullOfOrNull { it.entities.searchQuery },
            targetApplication = first.targetApplication ?: tasks.firstNotNullOfOrNull { it.entities.targetApplication },
            messageContent = first.messageContent ?: tasks.firstNotNullOfOrNull { it.entities.messageContent },
            date = first.date ?: tasks.firstNotNullOfOrNull { it.entities.date },
            time = first.time ?: tasks.firstNotNullOfOrNull { it.entities.time },
            location = first.location ?: tasks.firstNotNullOfOrNull { it.entities.location },
            settingName = first.settingName ?: tasks.firstNotNullOfOrNull { it.entities.settingName },
            settingAction = first.settingAction ?: tasks.firstNotNullOfOrNull { it.entities.settingAction },
            mediaAction = first.mediaAction ?: tasks.firstNotNullOfOrNull { it.entities.mediaAction },
            alarmHour = first.alarmHour ?: tasks.firstNotNullOfOrNull { it.entities.alarmHour },
            alarmMinute = first.alarmMinute ?: tasks.firstNotNullOfOrNull { it.entities.alarmMinute },
            durationSeconds = first.durationSeconds ?: tasks.firstNotNullOfOrNull { it.entities.durationSeconds },
            otherEntities = tasks.flatMap { it.entities.otherEntities.entries }.associate { it.key to it.value },
        )
    }

    private fun buildClarificationQuestion(
        task: VoiceSubTask,
        lang: SpokenLanguage,
        tamilPrimary: Boolean,
    ): String {
        val ta = tamilPrimary || lang == SpokenLanguage.TAMIL || lang == SpokenLanguage.MIXED || lang == SpokenLanguage.TANGLISH
        val contact = task.entities.contactName
        return when (task.clarificationReason) {
            "missing_message_content" -> when {
                task.intent == ZaraIntent.WHATSAPP_MESSAGE && !contact.isNullOrBlank() ->
                    if (ta) "$contact-க்கு WhatsApp-ல என்ன message அனுப்பணும்?" else "What WhatsApp message should I send to $contact?"
                !contact.isNullOrBlank() ->
                    if (ta) "$contact-க்கு என்ன message அனுப்பணும்?" else "What message should I send to $contact?"
                else ->
                    if (ta) "என்ன message அனுப்பணும்னு சொல்லுங்க." else "What message would you like to send?"
            }
            "missing_recipient" ->
                if (ta) "யாருக்கு message அனுப்பணும்?" else "Who would you like to message?"
            "missing_call_target" ->
                if (ta) "யாருக்கு அல்லது எந்த number-க்கு call பண்ணணும்?" else "Who would you like to call?"
            "missing_referenced_song" ->
                if (ta) "எந்த song play பண்ணணும்னு சொல்லுங்க." else "Which song would you like me to play?"
            "missing_video_query" ->
                if (ta) "எந்த video play பண்ணணும்னு சொல்லுங்க." else "Which video would you like me to play?"
            "missing_song_query" ->
                if (ta) "எந்த song play பண்ணணும்னு சொல்லுங்க." else "Which song would you like me to play?"
            "missing_app_name" ->
                if (ta) "எந்த app open பண்ணணும்னு சொல்லுங்க." else "Which app would you like me to open?"
            "missing_alarm_time" ->
                if (ta) "எத்தனை மணிக்கு alarm வைக்கணும்?" else "What time should I set the alarm for?"
            "missing_search_query" ->
                if (ta) "எதை search பண்ணணும்னு சொல்லுங்க." else "What would you like me to search for?"
            else ->
                if (ta) "கொஞ்சம் clear-ஆ சொல்லுங்க." else "Could you clarify what you'd like me to do?"
        }
    }

    private fun sub(
        order: Int,
        rawClause: String,
        lowerClause: String,
        intent: ZaraIntent,
        action: String,
        entities: ExtractedEntities,
        dependsOnOrder: Int? = null,
        clarificationRequired: Boolean = false,
        clarificationReason: String? = null,
        confidence: Float = 0.94f,
    ): VoiceSubTask = VoiceSubTask(
        order = order,
        rawClause = rawClause,
        normalizedClause = lowerClause,
        intent = intent,
        action = action,
        entities = entities,
        dependsOnOrder = dependsOnOrder,
        clarificationRequired = clarificationRequired,
        clarificationReason = clarificationReason,
        confidence = confidence,
    )

    private fun containsAny(haystack: String, vararg needles: String): Boolean =
        needles.any { n ->
            if (n.any { it in '\u0B80'..'\u0BFF' } || ' ' in n) {
                haystack.contains(n)
            } else {
                Regex("\\b${Regex.escape(n)}\\b").containsMatchIn(haystack)
            }
        }
}
