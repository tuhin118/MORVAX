package com.tuhin118.morvax.core.state

import androidx.compose.runtime.Immutable
import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.ai.model.AiErrorType
import com.tuhin118.morvax.ai.model.AiProviderId
import com.tuhin118.morvax.core.security.VaultKeyStatus
import com.tuhin118.morvax.data.model.ChatMessage
import com.tuhin118.morvax.data.model.MemoryEntry
import com.tuhin118.morvax.data.model.UserPreferences
import com.tuhin118.morvax.intent.model.IntentType

enum class MorvaxActivityState {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING,
    EXECUTING,
    SUCCESS,
    ERROR,
    PAUSED
}

enum class ConnectionMode {
    ONLINE,
    DEGRADED,
    OFFLINE
}

enum class AiProcessingPhase {
    IDLE,
    ANALYZING_INTENT_AND_REPLY,
    AWAITING_CLARIFICATION,
    COMPLETED,
    FAILED
}

enum class PerformanceProfile(val label: String, val description: String) {
    STATIC(
        label = "STATIC",
        description = "Zero animations. Highest stability and battery savings."
    ),
    LOW(
        label = "LOW (Default)",
        description = "Recommended for Redmi 14C. Minimal transitions, no ambient loops."
    ),
    MEDIUM(
        label = "MEDIUM (Optional)",
        description = "Subtle core pulse and smooth card transitions without video/blur."
    ),
    HIGH(
        label = "HIGH (Experimental)",
        description = "Richer orbital visuals. Unbenchmarked; video/blur reserved for future phases."
    )
}

enum class ReducedMotionSetting(val label: String) {
    AUTO("System Auto"),
    ON("Always On"),
    OFF("Off")
}

sealed interface MorvaxControlEvent {
    data class UpdateDraftInput(val text: String) : MorvaxControlEvent
    data object SubmitInput : MorvaxControlEvent
    data object CancelActiveOperation : MorvaxControlEvent
    data object StopSession : MorvaxControlEvent
    data class DeleteMessage(val messageId: Long) : MorvaxControlEvent
    data object ClearActiveThread : MorvaxControlEvent
    data class SelectPerformanceProfile(val profile: PerformanceProfile) : MorvaxControlEvent
    data class SelectReducedMotion(val setting: ReducedMotionSetting) : MorvaxControlEvent
    data class CreateMemoryWithConsent(
        val category: String,
        val title: String,
        val content: String,
        val userConsented: Boolean
    ) : MorvaxControlEvent
    data class UpdateMemoryWithConsent(
        val id: Long,
        val category: String,
        val title: String,
        val content: String,
        val userConsented: Boolean
    ) : MorvaxControlEvent
    data class DeleteMemory(val memoryId: Long) : MorvaxControlEvent
    data object ClearAllMemory : MorvaxControlEvent
    data object RefreshSystemInfo : MorvaxControlEvent
    data object DismissNotice : MorvaxControlEvent
}

/**
 * AI configuration and error-control events prepared for Step 5 ViewModel & Settings UI wiring.
 * Kept separate from [MorvaxControlEvent] in Step 4 so the untouched Phase 1 ViewModel remains
 * exhaustively compilable.
 */
sealed interface MorvaxAiControlEvent {
    data class SaveApiKey(val rawApiKey: String) : MorvaxAiControlEvent
    data object ClearApiKey : MorvaxAiControlEvent
    data class UpdateModelId(val modelId: String) : MorvaxAiControlEvent
    data class UpdateTimeouts(val connectTimeoutMs: Int, val readTimeoutMs: Int) : MorvaxAiControlEvent
    data class UpdateMaxOutputTokens(val maxOutputTokens: Int) : MorvaxAiControlEvent
    data object RefreshAiStatus : MorvaxAiControlEvent
    data object DismissAiError : MorvaxAiControlEvent
    data object ClearClarificationState : MorvaxAiControlEvent
}

@Immutable
data class ActiveAiProviderUiState(
    val providerId: AiProviderId = AiProviderId.GEMINI,
    val providerDisplayName: String = AiProviderId.GEMINI.displayName,
    val modelId: String = AiProviderId.GEMINI.defaultModelId,
    val keyStatus: VaultKeyStatus = VaultKeyStatus.MISSING,
    val connectTimeoutMs: Int = AiBounds.DEFAULT_CONNECT_TIMEOUT_MS,
    val readTimeoutMs: Int = AiBounds.DEFAULT_READ_TIMEOUT_MS,
    val maxOutputTokens: Int = AiBounds.DEFAULT_MAX_OUTPUT_TOKENS
) {
    val hasUsableKey: Boolean
        get() = keyStatus == VaultKeyStatus.PRESENT
}

@Immutable
data class IntentUiSnapshot(
    val intentType: IntentType,
    val confidence: Float,
    val interpretedGoal: String,
    val requiresClarification: Boolean,
    val clarificationPrompt: String?,
    val isAdvisoryConfidenceOnly: Boolean = true
)

@Immutable
data class AiErrorUiState(
    val errorType: AiErrorType,
    val httpStatusCode: Int? = null,
    val userMessage: String
)

@Immutable
data class DeviceDiagnosticSnapshot(
    val deviceModel: String = "",
    val manufacturer: String = "",
    val androidVersion: String = "",
    val sdkInt: Int = 0,
    val packageName: String = "",
    val appVersion: String = "",
    val totalRamMb: Long = 0L,
    val availableRamMb: Long = 0L,
    val isPowerSaveMode: Boolean = false,
    val isSystemReducedMotion: Boolean = false
)

@Immutable
data class MorvaxWorkspaceUiState(
    val activityState: MorvaxActivityState = MorvaxActivityState.IDLE,
    val connectionMode: ConnectionMode = ConnectionMode.OFFLINE,
    val statusDetail: String = "Local Foundation Ready",
    val isOperationActive: Boolean = false,
    val draftInput: String = "",
    val messages: List<ChatMessage> = emptyList(),
    val memoryItems: List<MemoryEntry> = emptyList(),
    val preferences: UserPreferences = UserPreferences(),
    val diagnostics: DeviceDiagnosticSnapshot = DeviceDiagnosticSnapshot(),
    val transientNotice: String? = null,
    val aiProcessingPhase: AiProcessingPhase = AiProcessingPhase.IDLE,
    val activeAiProvider: ActiveAiProviderUiState = ActiveAiProviderUiState(),
    val lastIntentSnapshot: IntentUiSnapshot? = null,
    val activeClarificationPrompt: String? = null,
    val aiErrorState: AiErrorUiState? = null
)