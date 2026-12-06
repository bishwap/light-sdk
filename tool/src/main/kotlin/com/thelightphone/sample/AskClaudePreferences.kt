package com.thelightphone.sample

import androidx.datastore.preferences.core.stringPreferencesKey

internal object AskClaudePreferences {
    val ANTHROPIC_API_KEY = stringPreferencesKey("anthropic_api_key")
    val CLAUDE_MODEL = stringPreferencesKey("claude_model")
}

enum class ClaudeModel(
    val id: String,
    val label: String,
    val description: String,
) {
    HAIKU(
        id = "claude-haiku-5-5",
        label = "Haiku 5.5",
        description = "Fast",
    ),
    SONNET(
        id = "claude-sonnet-5-5",
        label = "Sonnet 5.5",
        description = "Balanced",
    ),
    OPUS(
        id = "claude-opus-5-5",
        label = "Opus 5.5",
        description = "Most capable",
    ),
    ;

    companion object {
        val DEFAULT = HAIKU

        fun fromId(id: String?): ClaudeModel =
            entries.firstOrNull { it.id == id?.trim() } ?: DEFAULT
    }
}
