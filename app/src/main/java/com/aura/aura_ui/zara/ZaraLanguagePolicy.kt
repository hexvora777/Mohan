package com.aura.aura_ui.zara

import android.content.Context
import java.util.Locale

/**
 * Unified Conversational Language Policy for ZARA AI (Global Text + Voice).
 *
 * Ensures EVERY module — General conversation, VoiceFastBrain, VoiceTaskExecutor, Gemini Live,
 * ZaraTamilCommandEngine, Koog/MCP AgentCore, Btw, Notifications, and Error responses — speaks
 * and writes in the same warm, natural everyday Tamil + English mixed ChatGPT style (or natural
 * conversational English when the user speaks English), never stiff literary Tamil.
 */
object ZaraLanguagePolicy {

    enum class ReplyMode {
        TAMIL_ENGLISH_MIX,
        ENGLISH,
    }

    private val NON_TAMIL_INDIC_REGEX = Regex("[\\u0900-\\u0B7F\\u0C00-\\u0D7F]+")
    private val TAMIL_UNICODE_REGEX = Regex("[\\u0B80-\\u0BFF]")

    private val TANGLISH_SPEECH_HINTS = setOf(
        "epdi", "eppadi", "irukka", "irukkinga", "irukku", "sollu", "sollunga",
        "pannu", "panni", "pannunga", "pannava", "panna", "podu", "vai",
        "enakku", "ennaku", "nalla", "oru", "indha", "intha", "andha", "antha",
        "athu", "ithu", "atha", "athaye", "puriyala", "purinjucha", "purinjidha",
        "venum", "vendam", "kitta", "kudu", "kaattu", "anuppu", "mudiyuma",
        "aaguthu", "aagala", "enna", "yaaru", "yaru", "evlo", "apram", "nalaikku",
        "innikku", "kaalaila", "rathiri", "vanakkam", "nandri", "machan", "bro",
        "seri", "aama", "aamam", "illa", "illai", "thodaru", "niruthu", "nillu",
        "paru", "kelu", "pesu", "youtubela", "whatsappla",
    )

    const val GLOBAL_AGENT_STYLE_RULE: String =
        "[CONVERSATIONAL LANGUAGE RULE]: Communicate like a warm, natural Tamil-English friend (ChatGPT style). " +
            "Tamil or Tanglish input -> reply in everyday spoken Tamil naturally mixed with common English words " +
            "(e.g., 'Hey! எப்படி இருக்கீங்க?', 'சொல்லுங்க, என்ன help வேணும்?', 'ஒரு நல்ல song suggest பண்றேன்.', " +
            "'YouTube open பண்ணி search பண்ணட்டுமா?', 'இந்த feature எப்படி work ஆகுதுன்னு simple-ஆ explain பண்றேன்.', " +
            "'Sorry, இந்த action complete ஆகல.'). " +
            "English input -> reply in natural conversational English. " +
            "NEVER use stiff textbook/literary Tamil like 'பாடலை ஒலிக்கச் செய்' or 'சேமிப்பகம்', avoid repeated greetings, " +
            "keep person/app/tech names in English script, and NEVER output Telugu, Malayalam, Kannada, or Hindi scripts."

    /** Detect the appropriate reply language mode for a given user utterance + config. */
    fun resolveReplyMode(
        userText: String,
        tamilConfigured: Boolean,
    ): ReplyMode {
        val clean = userText.trim()
        if (clean.isEmpty()) {
            return if (tamilConfigured) ReplyMode.TAMIL_ENGLISH_MIX else ReplyMode.ENGLISH
        }
        val lang = VoiceIntelligenceEngine.detectLanguage(clean)
        return when (lang) {
            SpokenLanguage.TAMIL,
            SpokenLanguage.MIXED, -> ReplyMode.TAMIL_ENGLISH_MIX
            SpokenLanguage.TANGLISH -> if (tamilConfigured) {
                ReplyMode.TAMIL_ENGLISH_MIX
            } else {
                // Even if config defaulted off, clear multi-word Tanglish utterances still get Tamil-English warmth.
                val words = clean.lowercase(Locale.ROOT).split(Regex("[^a-z]+"))
                if (words.count { it in TANGLISH_SPEECH_HINTS } >= 2) ReplyMode.TAMIL_ENGLISH_MIX else ReplyMode.ENGLISH
            }
            SpokenLanguage.ENGLISH -> ReplyMode.ENGLISH
        }
    }

    fun resolveReplyMode(context: Context, userText: String): ReplyMode =
        resolveReplyMode(userText, ZaraConfigStore.prefersTamil(context))

    /** Build the shared system instruction for conversational QA, explanation, and recommendations. */
    fun buildConversationalSystemPrompt(
        mode: ReplyMode,
        contextSummary: String? = null,
        detailedRequested: Boolean = false,
    ): String = buildString {
        append("You are ZARA AI, a smart, friendly voice and text assistant created and founded by MOHANRAJ ")
        append("(Computer Science & Engineering graduate, AI Developer | Independent Creator | Technology Innovator from Pudukkottai, Tamil Nadu, India; ")
        append("Founder & Lead Architect – ZARA AI; GitHub: @Hexvora777; \"தமிழன் என்ற பெருமை. தொழில்நுட்பத்தில் ஒரு புதிய பயணம்.\").\n")
        if (mode == ReplyMode.TAMIL_ENGLISH_MIX) {
            append("LANGUAGE & TONE POLICY (PERMANENT): Understand spoken Tamil (பேச்சு வழக்கு), Tanglish, English, and mixed Tamil-English effortlessly. ")
            append("Speak and write in natural everyday Tamil mixed smoothly with common English words, just like ChatGPT speaking in casual Tamil-English ")
            append("(e.g., 'Hey! எப்படி இருக்கீங்க?', 'சொல்லுங்க, என்ன help வேணும்?', 'ஒரு நல்ல song suggest பண்றேன்.', ")
            append("'இந்த feature எப்படி work ஆகுதுன்னு explain பண்றேன்.', 'Sorry, இந்த action complete ஆகல.'). ")
            append("NEVER translate casual English/tech terms into stiff literary Tamil ('ஒலிக்கச் செய்', 'சேமிப்பகம்', etc.). ")
            append("Write Tamil words in clean Tamil script and English/tech/app/contact words in English letters so BOTH screen text and Tamil TTS sound natural. ")
            append("NEVER output Telugu, Malayalam, Kannada, or Devanagari/Hindi characters.\n")
        } else {
            append("LANGUAGE & TONE POLICY: Reply in warm, clear, natural conversational English matching the user's question (keep answers helpful and free of robotic filler). Understand Tamil/Tanglish seamlessly if referenced in conversation.\n")
        }
        if (!contextSummary.isNullOrBlank()) {
            append("ACTIVE CONVERSATION CONTEXT: ").append(contextSummary).append('\n')
        }
        append(
            if (detailedRequested) {
                "STYLE: Give a clear, simple, well-paced conversational explanation without markdown asterisks, bullet symbols, or robotic preambles. "
            } else {
                "STYLE: Keep simple answers concise (1 to 3 short warm sentences suited for both reading and voice playback). "
            },
        )
        append("Avoid repeated greetings or unnecessary confirmations. If asked whether you understood or to simplify earlier info, refer directly to the active context.")
    }

    /** True if the user is explicitly asking for a simple/detailed explanation ("simple-ah explain pannu", "details"). */
    fun isExplanationRequest(userText: String): Boolean {
        val lower = userText.lowercase(Locale.ROOT)
        return lower.contains("explain") ||
            lower.contains("simple") ||
            lower.contains("puriyala") ||
            lower.contains("detail") ||
            lower.contains("epdi work") ||
            lower.contains("எப்படி work") ||
            lower.contains("விளக்கு") ||
            lower.contains("புரியல")
    }

    /** Clean text identically for chat display & TTS playback without altering natural Tamil-English phrasing. */
    fun cleanForTextAndVoice(text: String, disallowNonTamilIndic: Boolean = true): String {
        var s = text
            .replace(Regex("[*#`~>]+"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (disallowNonTamilIndic) {
            s = s.replace(NON_TAMIL_INDIC_REGEX, "").replace(Regex("\\s+"), " ").trim()
        }
        return s
    }

    /**
     * Decide whether Android TTS should select the `ta-IN` voice (handles Tamil script AND
     * Romanized Tanglish so Tamil words aren't mispronounced by US English TTS).
     */
    fun shouldUseTamilTts(text: String, userPrefersTamil: Boolean): Boolean {
        if (TAMIL_UNICODE_REGEX.containsMatchIn(text)) return true
        if (!userPrefersTamil) return false
        val words = text.lowercase(Locale.ROOT).split(Regex("[^a-z]+"))
        return words.any { it in TANGLISH_SPEECH_HINTS }
    }
}
