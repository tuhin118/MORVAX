package com.tuhin118.morvax.core.state

import androidx.compose.runtime.Immutable
import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.ai.model.AiErrorType
import com.tuhin118.morvax.ai.model.AiProviderId
import com.tuhin118.morvax.ai.model.ApiKeySlot
import com.tuhin118.morvax.ai.model.ProviderDescriptor
import com.tuhin118.morvax.ai.model.ProviderStatusSnapshot
import com.tuhin118.morvax.ai.model.ProviderVaultHealth
import com.tuhin118.morvax.capability.model.ApprovalScope
import com.tuhin118.morvax.capability.model.CapabilitySummary
import com.tuhin118.morvax.capability.model.CloudConsentGrant
import com.tuhin118.morvax.capability.model.CloudTransferDisclosure
import com.tuhin118.morvax.capability.model.PermissionRequirement
import com.tuhin118.morvax.capability.model.WorkflowRunRecord
import com.tuhin118.morvax.capability.model.WorkflowSuggestion
import com.tuhin118.morvax.core.security.VaultKeyStatus
import com.tuhin118.morvax.data.model.ChatMessage
import com.tuhin118.morvax.data.model.MemoryEntry
import com.tuhin118.morvax.data.model.UserPreferences
import com.tuhin118.morvax.intent.model.IntentType
import com.tuhin118.morvax.workflow.runtime.WorkflowRunUiSnapshot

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

    // Phase 2 & Phase B Three-Key, Dynamic Provider & Error Control Events
    data class SaveApiKey(val rawApiKey: String) : MorvaxControlEvent
    data object ClearApiKey : MorvaxControlEvent
    data class SaveProviderApiKey(
        val providerIdKey: String,
        val slot: ApiKeySlot,
        val rawApiKey: String
    ) : MorvaxControlEvent
    data class ClearProviderApiKey(
        val providerIdKey: String,
        val slot: ApiKeySlot
    ) : MorvaxControlEvent
    data class SelectActiveProvider(val providerIdKey: String) : MorvaxControlEvent
    data class UpdateModelId(val modelId: String) : MorvaxControlEvent
    data class UpdateTimeouts(val connectTimeoutMs: Int, val readTimeoutMs: Int) : MorvaxControlEvent
    data class UpdateMaxOutputTokens(val maxOutputTokens: Int) : MorvaxControlEvent
    data object RefreshAiStatus : MorvaxControlEvent
    data object DismissAiError : MorvaxControlEvent
    data object ClearClarificationState : MorvaxControlEvent
    data object DismissProviderFeedback : MorvaxControlEvent

    // Phase C Extensible Core, Capability Management & Workflow Events
    class ImportCapabilityBytes(val rawBytes: ByteArray) : MorvaxControlEvent
    data class ReportCapabilityImportReadError(val message: String) : MorvaxControlEvent
    data object ConfirmPendingUpgrade : MorvaxControlEvent
    data object CancelPendingUpgrade : MorvaxControlEvent
    data class ActivateCapability(val capabilityId: String) : MorvaxControlEvent
    data class DisableCapability(val capabilityId: String) : MorvaxControlEvent
    data class RemoveCapability(val capabilityId: String) : MorvaxControlEvent
    data class RequestRunCapability(
        val capabilityId: String,
        val rawInputs: Map<String, String> = emptyMap()
    ) : MorvaxControlEvent
    data class ConfirmPendingWorkflowRun(
        val approvalScope: ApprovalScope,
        val cloudConsentGranted: Boolean
    ) : MorvaxControlEvent
    data object CancelPendingWorkflowRun : MorvaxControlEvent
    data class ApprovePendingCloudConsent(val grant: CloudConsentGrant) : MorvaxControlEvent
    data class DeclinePendingCloudConsent(val runId: String, val stepId: String) : MorvaxControlEvent
    data object CancelActiveWorkflow : MorvaxControlEvent
    data object DismissCapabilityFeedback : MorvaxControlEvent
    data object DismissChatSuggestion : MorvaxControlEvent
}

@Immutable
data class SlotFeedbackUi(
    val message: String,
    val isError: Boolean
)

@Immutable
data class ActiveAiProviderUiState(
    val providerId: AiProviderId = AiProviderId.GEMINI,
    val providerIdKey: String = AiProviderId.GEMINI.name,
    val providerDisplayName: String = AiProviderId.GEMINI.displayName,
    val modelId: String = AiProviderId.GEMINI.defaultModelId,
    val keyStatus: VaultKeyStatus = VaultKeyStatus.MISSING,
    val connectTimeoutMs: Int = AiBounds.DEFAULT_CONNECT_TIMEOUT_MS,
    val readTimeoutMs: Int = AiBounds.DEFAULT_READ_TIMEOUT_MS,
    val maxOutputTokens: Int = AiBounds.DEFAULT_MAX_OUTPUT_TOKENS,
    val providerDescriptors: List<ProviderDescriptor> = emptyList(),
    val activeProviderSnapshot: ProviderStatusSnapshot? = null,
    val slotSaveSuccessCounters: Map<ApiKeySlot, Long> = emptyMap(),
    val slotFeedbackMessages: Map<ApiKeySlot, SlotFeedbackUi> = emptyMap(),
    val activeSlotOperation: ApiKeySlot? = null,
    val isKeyOperationInProgress: Boolean = false,
    val isConfigOperationInProgress: Boolean = false,
    val apiKeySaveSuccessCounter: Long = 0L,
    val vaultFeedbackMessage: String? = null,
    val vaultFeedbackIsError: Boolean = false,
    val configFeedbackMessage: String? = null,
    val configFeedbackIsError: Boolean = false
) {
    val hasUsableKey: Boolean
        get() = activeProviderSnapshot?.availability?.vaultHealth == ProviderVaultHealth.HAS_PRESENT_KEY ||
            keyStatus == VaultKeyStatus.PRESENT

    val keyStatusLabel: String
        get() = when (keyStatus) {
            VaultKeyStatus.PRESENT -> "Saved"
            VaultKeyStatus.MISSING -> "Missing"
            VaultKeyStatus.CORRUPTED,
            VaultKeyStatus.UNRECOVERABLE,
            VaultKeyStatus.TEMPORARY_UNAVAILABLE,
            VaultKeyStatus.STORAGE_UNCERTAIN -> "Unavailable"
        }

    val keyStatusDetail: String
        get() = when (keyStatus) {
            VaultKeyStatus.PRESENT -> "At least one encrypted key slot is ready"
            VaultKeyStatus.MISSING -> "No API key stored across Primary or Backup slots"
            VaultKeyStatus.CORRUPTED -> "Corrupted slot entry preserved; clear in Settings"
            VaultKeyStatus.UNRECOVERABLE -> "Master key unrecoverable; clear affected entries"
            VaultKeyStatus.TEMPORARY_UNAVAILABLE -> "Keystore temporarily unavailable"
            VaultKeyStatus.STORAGE_UNCERTAIN -> "Storage state uncertain"
        }
}

@Immutable
data class PendingPackageUpgradeUi(
    val capabilityId: String,
    val currentVersion: String,
    val newVersion: String
)

@Immutable
data class PendingWorkflowRunConfirmationUi(
    val runId: String,
    val capabilityId: String,
    val capabilityName: String,
    val packageVersion: String,
    val totalSteps: Int,
    val totalTimeoutMs: Long,
    val missingOsPermissions: List<PermissionRequirement>,
    val pendingApprovals: List<PermissionRequirement>,
    val lifecycleUncertainWarning: Boolean,
    val cloudDisclosure: CloudTransferDisclosure?
)

@Immutable
data class CapabilityUiState(
    val capabilities: List<CapabilitySummary> = emptyList(),
    val recentRuns: List<WorkflowRunRecord> = emptyList(),
    val activeRun: WorkflowRunUiSnapshot = WorkflowRunUiSnapshot(),
    val pendingUpgrade: PendingPackageUpgradeUi? = null,
    val pendingRunConfirmation: PendingWorkflowRunConfirmationUi? = null,
    val pendingChatSuggestion: WorkflowSuggestion? = null,
    val isImporting: Boolean = false,
    val feedbackMessage: String? = null,
    val feedbackIsError: Boolean = false
)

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
    val aiErrorState: AiErrorUiState? = null,
    val capabilityState: CapabilityUiState = CapabilityUiState()
)
