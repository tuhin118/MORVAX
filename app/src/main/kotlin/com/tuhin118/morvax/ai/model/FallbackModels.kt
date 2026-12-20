package com.tuhin118.morvax.ai.model

import androidx.compose.runtime.Immutable
import com.tuhin118.morvax.core.security.VaultKeyStatus
import com.tuhin118.morvax.core.state.ConnectionMode

enum class ApiKeySlot(
    val slotNumber: Int,
    val displayLabel: String,
    val keySuffix: String
) {
    PRIMARY(slotNumber = 1, displayLabel = "Primary", keySuffix = "primary"),
    BACKUP_1(slotNumber = 2, displayLabel = "Backup 1", keySuffix = "backup1"),
    BACKUP_2(slotNumber = 3, displayLabel = "Backup 2", keySuffix = "backup2")
}

enum class KeySlotOutcome {
    UNTESTED,
    SUCCESS,
    MISSING,
    RATE_LIMITED,
    QUOTA_EXHAUSTED,
    RATE_LIMIT_OR_QUOTA,
    AUTH_FAILED_401,
    INVALID_KEY_400,
    RESTRICTED_403,
    PROJECT_PERMISSION_403,
    PERMISSION_DENIED_403,
    NON_FALLBACK_ERROR,
    VAULT_CORRUPTED,
    VAULT_UNRECOVERABLE,
    VAULT_TEMP_UNAVAILABLE
}

@Immutable
data class KeySlotStatusSnapshot(
    val slot: ApiKeySlot,
    val vaultStatus: VaultKeyStatus = VaultKeyStatus.MISSING,
    val lastOutcome: KeySlotOutcome = KeySlotOutcome.UNTESTED,
    val lastErrorType: AiErrorType? = null,
    val lastUpdatedSeq: Long = 0L,
    val lastUpdatedMs: Long? = null
)

enum class AdapterImplementationStatus {
    IMPLEMENTED_COMPATIBLE,
    INCOMPATIBLE_ADAPTER,
    NOT_IMPLEMENTED
}

enum class ProviderVaultHealth {
    HAS_PRESENT_KEY,
    ALL_SLOTS_MISSING,
    MASTER_KEY_UNRECOVERABLE,
    ALL_CONFIGURED_CORRUPTED,
    TEMPORARY_UNAVAILABLE
}

enum class OverallProviderAvailability {
    READY,
    UNAVAILABLE_NOT_IMPLEMENTED,
    UNAVAILABLE_INCOMPATIBLE_ADAPTER,
    UNAVAILABLE_NO_KEYS,
    UNAVAILABLE_VAULT_ERROR,
    UNAVAILABLE_OFFLINE_OR_DEGRADED
}

@Immutable
data class ProviderAvailabilityBreakdown(
    val adapterStatus: AdapterImplementationStatus,
    val vaultHealth: ProviderVaultHealth,
    val connectivityStatus: ConnectionMode,
    val overallAvailability: OverallProviderAvailability
)

@Immutable
data class ProviderDescriptor(
    val providerId: String,
    val displayName: String,
    val defaultModelId: String,
    val supportsCustomEndpoint: Boolean,
    val protocolVersion: Int,
    val capabilities: AiProviderCapabilities?,
    val isImplemented: Boolean
)

enum class ProviderRequestOutcome {
    SUCCESS,
    MISSING_ALL_KEYS,
    ALL_KEYS_EXHAUSTED_OR_FAILED,
    NON_FALLBACK_ERROR,
    VAULT_MASTER_KEY_UNRECOVERABLE,
    VAULT_TEMPORARY_UNAVAILABLE,
    OFFLINE_OR_DEGRADED,
    NOT_IMPLEMENTED
}

@Immutable
data class FallbackExecutionSummary(
    val requestSeq: Long,
    val requestId: String,
    val slotsInspected: Int,
    val networkAttempts: Int,
    val fallbackAttemptCount: Int,
    val usedSlot: ApiKeySlot?
)

@Immutable
data class ProviderStatusSnapshot(
    val providerId: String,
    val displayName: String,
    val availability: ProviderAvailabilityBreakdown,
    val primaryStatus: KeySlotStatusSnapshot = KeySlotStatusSnapshot(ApiKeySlot.PRIMARY),
    val backup1Status: KeySlotStatusSnapshot = KeySlotStatusSnapshot(ApiKeySlot.BACKUP_1),
    val backup2Status: KeySlotStatusSnapshot = KeySlotStatusSnapshot(ApiKeySlot.BACKUP_2),
    val lastActiveSlot: ApiKeySlot? = null,
    val lastRequestOutcome: ProviderRequestOutcome? = null,
    val lastCompletedRequestSeq: Long = 0L,
    val lastUpdatedMs: Long? = null
)

object BuiltInProviderCatalog {
    val defaultDescriptors: List<ProviderDescriptor> = listOf(
        ProviderDescriptor(
            providerId = AiProviderId.GEMINI.name,
            displayName = AiProviderId.GEMINI.displayName,
            defaultModelId = AiProviderId.GEMINI.defaultModelId,
            supportsCustomEndpoint = false,
            protocolVersion = AiBounds.SUPPORTED_PROTOCOL_VERSION,
            capabilities = null,
            isImplemented = false
        ),
        ProviderDescriptor(
            providerId = AiProviderId.OPENAI.name,
            displayName = AiProviderId.OPENAI.displayName,
            defaultModelId = AiProviderId.OPENAI.defaultModelId,
            supportsCustomEndpoint = false,
            protocolVersion = AiBounds.SUPPORTED_PROTOCOL_VERSION,
            capabilities = null,
            isImplemented = false
        ),
        ProviderDescriptor(
            providerId = AiProviderId.CLAUDE.name,
            displayName = AiProviderId.CLAUDE.displayName,
            defaultModelId = AiProviderId.CLAUDE.defaultModelId,
            supportsCustomEndpoint = false,
            protocolVersion = AiBounds.SUPPORTED_PROTOCOL_VERSION,
            capabilities = null,
            isImplemented = false
        ),
        ProviderDescriptor(
            providerId = AiProviderId.DEEPSEEK.name,
            displayName = AiProviderId.DEEPSEEK.displayName,
            defaultModelId = AiProviderId.DEEPSEEK.defaultModelId,
            supportsCustomEndpoint = false,
            protocolVersion = AiBounds.SUPPORTED_PROTOCOL_VERSION,
            capabilities = null,
            isImplemented = false
        ),
        ProviderDescriptor(
            providerId = AiProviderId.GROQ.name,
            displayName = AiProviderId.GROQ.displayName,
            defaultModelId = AiProviderId.GROQ.defaultModelId,
            supportsCustomEndpoint = false,
            protocolVersion = AiBounds.SUPPORTED_PROTOCOL_VERSION,
            capabilities = null,
            isImplemented = false
        ),
        ProviderDescriptor(
            providerId = AiProviderId.MISTRAL.name,
            displayName = AiProviderId.MISTRAL.displayName,
            defaultModelId = AiProviderId.MISTRAL.defaultModelId,
            supportsCustomEndpoint = false,
            protocolVersion = AiBounds.SUPPORTED_PROTOCOL_VERSION,
            capabilities = null,
            isImplemented = false
        ),
        ProviderDescriptor(
            providerId = AiProviderId.CUSTOM_OPENAI.name,
            displayName = AiProviderId.CUSTOM_OPENAI.displayName,
            defaultModelId = AiProviderId.CUSTOM_OPENAI.defaultModelId,
            supportsCustomEndpoint = true,
            protocolVersion = AiBounds.SUPPORTED_PROTOCOL_VERSION,
            capabilities = null,
            isImplemented = false
        )
    )
}
