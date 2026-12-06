package com.tuhin118.morvax.data.model

import androidx.compose.runtime.Immutable
import com.tuhin118.morvax.core.state.PerformanceProfile
import com.tuhin118.morvax.core.state.ReducedMotionSetting

enum class MessageRole {
    USER,
    SYSTEM_LOCAL,
    ASSISTANT_AI
}

enum class LocalCommandType(val commandText: String) {
    STATUS("/status"),
    DIAGNOSTICS("/diagnostics");

    companion object {
        fun match(rawInput: String): LocalCommandType? {
            val normalized = rawInput.trim()
            return entries.firstOrNull { it.commandText.equals(normalized, ignoreCase = true) }
        }
    }
}

@Immutable
data class ConversationThread(
    val id: Long,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long
)

@Immutable
data class ChatMessage(
    val id: Long,
    val threadId: Long,
    val role: MessageRole,
    val content: String,
    val activityTag: String,
    val connectionTag: String,
    val createdAt: Long
)

enum class MemoryCategory(val storageKey: String, val displayLabel: String) {
    PREFERENCE("PREFERENCE", "Preference"),
    PROJECT("PROJECT", "Project"),
    USER_NOTE("USER_NOTE", "User Note");

    companion object {
        fun fromKey(key: String): MemoryCategory {
            return entries.firstOrNull { it.storageKey == key } ?: USER_NOTE
        }
    }
}

@Immutable
data class MemoryEntry(
    val id: Long,
    val category: MemoryCategory,
    val title: String,
    val content: String,
    val userConsented: Boolean,
    val createdAt: Long,
    val updatedAt: Long
)

@Immutable
data class UserPreferences(
    val performanceProfile: PerformanceProfile = PerformanceProfile.LOW,
    val reducedMotionSetting: ReducedMotionSetting = ReducedMotionSetting.AUTO,
    val activeThreadId: Long = 1L
)