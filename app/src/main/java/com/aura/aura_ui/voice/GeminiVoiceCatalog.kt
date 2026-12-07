package com.aura.aura_ui.voice

/**
 * Canonical catalog of Gemini Live / Gemini Native Audio prebuilt voices
 * (`PrebuiltVoiceConfig.voice_name`), shared across Voice Settings, Companion Mode,
 * and ZARA AI Call Assistant so male/female voice identity remains consistent.
 */
object GeminiVoiceCatalog {

    data class VoiceOption(
        val name: String,
        val gender: String, // "Female" | "Male"
        val style: String? = null,
    )

    const val DEFAULT_VOICE = "Achird"

    val all: List<VoiceOption> = listOf(
        VoiceOption("Achird", "Female", "Casual & friendly"),
        VoiceOption("Aoede", "Female", "Bright & clear"),
        VoiceOption("Kore", "Female", "Firm & confident"),
        VoiceOption("Gacrux", "Female", "Mature & measured"),
        VoiceOption("Charon", "Male", "Deep & authoritative"),
        VoiceOption("Fenrir", "Male", "Expressive & animated"),
        VoiceOption("Puck", "Male", "Upbeat & bright"),
        VoiceOption("Orus", "Male", "Firm & steady"),
        VoiceOption("Zephyr", "Female", "Bright & breezy"),
        VoiceOption("Leda", "Female", "Youthful & warm"),
        VoiceOption("Zubenelgenubi", "Male", "Relaxed & casual"),
        VoiceOption("Schedar", "Male", "Even & composed"),
        VoiceOption("Pulcherrima", "Female", "Forward & expressive"),
        VoiceOption("Callirrhoe", "Female"),
        VoiceOption("Autonoe", "Female"),
        VoiceOption("Enceladus", "Male"),
        VoiceOption("Iapetus", "Male"),
        VoiceOption("Umbriel", "Male"),
        VoiceOption("Algieba", "Male"),
        VoiceOption("Despina", "Female"),
        VoiceOption("Erinome", "Female"),
        VoiceOption("Algenib", "Male"),
        VoiceOption("Rasalgethi", "Male"),
        VoiceOption("Laomedeia", "Female"),
        VoiceOption("Achernar", "Female"),
        VoiceOption("Alnilam", "Male"),
        VoiceOption("Vindemiatrix", "Female"),
        VoiceOption("Sadachbia", "Male"),
        VoiceOption("Sadaltager", "Male"),
        VoiceOption("Sulafat", "Female"),
    )

    fun byName(name: String?): VoiceOption {
        val q = name?.trim().orEmpty()
        return all.firstOrNull { it.name.equals(q, ignoreCase = true) } ?: all.first()
    }

    fun isSupported(name: String?): Boolean {
        val q = name?.trim().orEmpty()
        return q.isNotEmpty() && all.any { it.name.equals(q, ignoreCase = true) }
    }

    fun normalize(name: String?): String = byName(name).name

    fun labelFor(name: String?): String {
        val v = byName(name)
        return if (v.style != null) "${v.name} (${v.gender} · ${v.style})" else "${v.name} (${v.gender})"
    }
}
