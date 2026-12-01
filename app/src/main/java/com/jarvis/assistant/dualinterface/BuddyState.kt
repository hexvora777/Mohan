package com.jarvis.assistant.dualinterface

import com.jarvis.assistant.data.model.ConversationState

/**
 * Character states and emotional expressions for Living Buddy and synchronized interfaces.
 */
enum class BuddyState(val displayName: String) {
    IDLE("Idle"),
    LISTENING("Listening"),
    THINKING("Thinking"),
    SPEAKING("Speaking"),
    HAPPY("Happy"),
    CURIOUS("Curious"),
    ERROR("Error"),
    TASK_PROGRESS("Task Progress"),
    SLEEPING("Sleeping");

    companion object {
        fun fromConversationState(state: ConversationState): BuddyState {
            return when (state) {
                ConversationState.IDLE -> IDLE
                ConversationState.LISTENING -> LISTENING
                ConversationState.THINKING -> THINKING
                ConversationState.SPEAKING -> SPEAKING
            }
        }
    }
}

/**
 * Original Mascot Character definitions for Living Buddy.
 * All characters are 100% original designs inspired by modern floating companions.
 */
enum class BuddyCharacter(
    val id: String,
    val displayName: String,
    val description: String,
    val primaryColor: Int,
    val secondaryColor: Int,
    val accentColor: Int
) {
    AETHERIA(
        id = "Aetheria",
        displayName = "Aetheria",
        description = "Ethereal Cyan Spirit with glowing aura wings and halo",
        primaryColor = 0xFF00E5FF.toInt(),   // Electric Cyan
        secondaryColor = 0xFF18FFFF.toInt(), // Pale Aqua
        accentColor = 0xFF7C4DFF.toInt()    // Deep Violet
    ),
    NOVA(
        id = "Nova",
        displayName = "Nova",
        description = "Cosmic Starlight Kitten with glowing celestial ears",
        primaryColor = 0xFFFF4081.toInt(),   // Starlight Pink
        secondaryColor = 0xFFFF80AB.toInt(), // Soft Rose
        accentColor = 0xFFFFD700.toInt()    // Celestial Gold
    ),
    COSMO(
        id = "Cosmo",
        displayName = "Cosmo",
        description = "Futuristic Cyber-Bot with gloss visor and magnetic core",
        primaryColor = 0xFF651FFF.toInt(),   // Cyber Indigo
        secondaryColor = 0xFF7C4DFF.toInt(), // Deep Purple
        accentColor = 0xFF00E676.toInt()    // Neon Emerald
    ),
    LUMI(
        id = "Lumi",
        displayName = "Lumi",
        description = "Bioluminescent Cloud Jelly with floating ambient droplets",
        primaryColor = 0xFF00B0FF.toInt(),   // Azure Mist
        secondaryColor = 0xFF80D8FF.toInt(), // Pastel Sky
        accentColor = 0xFFFF8A80.toInt()    // Coral Blush
    ),
    SPARK(
        id = "Spark",
        displayName = "Spark",
        description = "Energetic Ember Sprite with dynamic lightning antenna",
        primaryColor = 0xFFFF6D00.toInt(),   // Vibrant Amber
        secondaryColor = 0xFFFFAB40.toInt(), // Golden Glow
        accentColor = 0xFFFF1744.toInt()    // Fiery Crimson
    );

    companion object {
        fun fromId(id: String): BuddyCharacter {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AETHERIA
        }
    }
}
