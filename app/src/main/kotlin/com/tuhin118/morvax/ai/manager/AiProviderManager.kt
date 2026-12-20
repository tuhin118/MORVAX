package com.tuhin118.morvax.ai.manager

import com.tuhin118.morvax.ai.fallback.ThreeKeyFallbackEngine
import com.tuhin118.morvax.ai.model.AdapterImplementationStatus
import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.ai.model.AiError
import com.tuhin118.morvax.ai.model.AiErrorType
import com.tuhin118.morvax.ai.model.AiProviderConfig
import com.tuhin118.morvax.ai.model.AiProviderId
import com.tuhin118.morvax.ai.model.AiRequest
import com.tuhin118.morvax.ai.model.AiResult
import com.tuhin118.morvax.ai.model.AiRole
import com.tuhin118.morvax.ai.model.ApiKeySlot
import com.tuhin118.morvax.ai.model.ProviderDescriptor
import com.tuhin118.morvax.ai.model.ProviderStatusSnapshot
import com.tuhin118.morvax.ai.registry.DynamicProviderRegistry
import com.tuhin118.morvax.core.security.ApiKeyVault
import com.tuhin118.morvax.core.security.VaultKeyStatus
import com.tuhin118.morvax.logs.manager.SystemLogManager
import com.tuhin118.morvax.logs.model.LogMetadataKey
import com.tuhin118.morvax.logs.model.LogScalar
import com.tuhin118.morvax.logs.model.SystemLogEventCode
import com.tuhin118.morvax.logs.model.SystemLogSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow

class AiProviderManager(
    private val configRepository: AiProviderConfigRepository,
    private val providerRegistry: DynamicProviderRegistry,
    private val fallbackEngine: ThreeKeyFallbackEngine,
    private val apiKeyVault: ApiKeyVault,
    private val systemLogManager: SystemLogManager
) {

    val config: StateFlow<AiProviderConfig> = configRepository.config
    val providerStatuses: StateFlow<Map<String, ProviderStatusSnapshot>> =
        fallbackEngine.providerStatuses

    fun getAllProviderDescriptors(): List<ProviderDescriptor> {
        return providerRegistry.getAllDescriptors()
    }

    fun getActiveProviderDescriptor(): ProviderDescriptor? {
        return providerRegistry.getDescriptor(configRepository.config.value.providerIdKey)
    }

    fun isProviderImplemented(providerId: AiProviderId): Boolean {
        return isProviderImplemented(providerId.name)
    }

    fun isProviderImplemented(providerIdKey: String): Boolean {
        return providerRegistry.getImplementationStatus(providerIdKey) ==
            AdapterImplementationStatus.IMPLEMENTED_COMPATIBLE
    }

    fun getImplementedProviderIds(): List<AiProviderId> {
        return AiProviderId.entries.filter { isProviderImplemented(it.name) }
    }

    fun getModelIdForProvider(providerId: AiProviderId): String {
        return configRepository.getModelIdForProvider(providerId)
    }

    fun getModelIdForProvider(providerIdKey: String): String {
        return configRepository.getModelIdForProvider(providerIdKey)
    }

    suspend fun getActiveKeyStatus(): VaultKeyStatus {
        val providerKey = configRepository.config.value.providerIdKey
        val statuses = apiKeyVault.getAllProviderKeyStatuses(providerKey)
        return resolveBestSummaryVaultStatus(statuses)
    }

    suspend fun getProviderSlotStatuses(providerIdKey: String): Map<ApiKeySlot, VaultKeyStatus> {
        val normalized = DynamicProviderRegistry.normalizeProviderId(providerIdKey)
            ?: return ApiKeySlot.entries.associateWith { VaultKeyStatus.MISSING }
        return apiKeyVault.getAllProviderKeyStatuses(normalized)
    }

    suspend fun refreshActiveProviderStatus(): ProviderStatusSnapshot? {
        return fallbackEngine.refreshProviderSnapshot(configRepository.config.value.providerIdKey)
    }

    suspend fun refreshProviderStatus(providerIdKey: String): ProviderStatusSnapshot? {
        return fallbackEngine.refreshProviderSnapshot(providerIdKey)
    }

    suspend fun selectActiveProvider(rawProviderId: String): ConfigUpdateResult {
        val normalized = DynamicProviderRegistry.normalizeProviderId(rawProviderId)
            ?: return ConfigUpdateResult.Failure(
                errorType = AiErrorType.INVALID_REQUEST,
                userMessage = "Invalid AI provider identifier format."
            )

        val implStatus = providerRegistry.getImplementationStatus(normalized)
        if (implStatus != AdapterImplementationStatus.IMPLEMENTED_COMPATIBLE) {
            systemLogManager.log(
                eventCode = SystemLogEventCode.AI_PROVIDER_UNAVAILABLE,
                source = SystemLogSource.AI_PROVIDER_MANAGER,
                metadata = mapOf(
                    LogMetadataKey.PROVIDER_ID to LogScalar.Text(normalized),
                    LogMetadataKey.ADAPTER_STATUS to LogScalar.Text(implStatus.name)
                )
            )
            val displayName = providerRegistry.getDescriptor(normalized)?.displayName ?: normalized
            return ConfigUpdateResult.Failure(
                errorType = AiErrorType.PROVIDER_NOT_IMPLEMENTED,
                userMessage = if (implStatus == AdapterImplementationStatus.INCOMPATIBLE_ADAPTER) {
                    "$displayName adapter failed compatibility verification."
                } else {
                    "$displayName adapter is not implemented yet."
                }
            )
        }

        val updateResult = configRepository.setActiveProviderId(normalized)
        if (updateResult is ConfigUpdateResult.Success) {
            systemLogManager.log(
                eventCode = SystemLogEventCode.AI_PROVIDER_SELECTED,
                source = SystemLogSource.AI_PROVIDER_MANAGER,
                metadata = mapOf(
                    LogMetadataKey.PROVIDER_ID to LogScalar.Text(normalized),
                    LogMetadataKey.MODEL_ID to LogScalar.Text(configRepository.config.value.modelId)
                )
            )
            fallbackEngine.refreshProviderSnapshot(normalized)
        }
        return updateResult
    }

    suspend fun generate(request: AiRequest): AiResult {
        currentCoroutineContext().ensureActive()

        // Capture a request-local immutable configuration snapshot so concurrent updates
        // cannot mutate this in-flight request's provider/model/timeout configuration.
        val requestConfig = configRepository.config.value

        if (request.messages.isEmpty()) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_REQUEST,
                    userMessage = "Cannot send an empty request.",
                    networkRequestDispatched = false
                )
            )
        }

        val latestUserMessage = request.messages.lastOrNull { it.role == AiRole.USER }
        if (latestUserMessage == null || latestUserMessage.content.isBlank()) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_REQUEST,
                    userMessage = "A non-empty user message is required.",
                    networkRequestDispatched = false
                )
            )
        }

        if (latestUserMessage.content.length > AiBounds.MAX_USER_INPUT_CHARS) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_REQUEST,
                    userMessage = "User message exceeds the ${AiBounds.MAX_USER_INPUT_CHARS} character limit.",
                    networkRequestDispatched = false
                )
            )
        }

        val implStatus = providerRegistry.getImplementationStatus(requestConfig.providerIdKey)
        if (implStatus != AdapterImplementationStatus.IMPLEMENTED_COMPATIBLE) {
            systemLogManager.log(
                eventCode = SystemLogEventCode.AI_PROVIDER_UNAVAILABLE,
                source = SystemLogSource.AI_PROVIDER_MANAGER,
                metadata = mapOf(
                    LogMetadataKey.PROVIDER_ID to LogScalar.Text(requestConfig.providerIdKey),
                    LogMetadataKey.ADAPTER_STATUS to LogScalar.Text(implStatus.name)
                )
            )
        }

        // All requests execute exclusively through ThreeKeyFallbackEngine (Primary -> Backup 1 -> Backup 2).
        return fallbackEngine.execute(
            request = request,
            config = requestConfig
        )
    }

    private fun resolveBestSummaryVaultStatus(
        statuses: Map<ApiKeySlot, VaultKeyStatus>
    ): VaultKeyStatus {
        val values = ApiKeySlot.entries.map { statuses[it] ?: VaultKeyStatus.MISSING }
        return when {
            values.any { it == VaultKeyStatus.PRESENT } -> VaultKeyStatus.PRESENT
            values.all { it == VaultKeyStatus.MISSING } -> VaultKeyStatus.MISSING
            values.any { it == VaultKeyStatus.UNRECOVERABLE } -> VaultKeyStatus.UNRECOVERABLE
            values.any { it == VaultKeyStatus.TEMPORARY_UNAVAILABLE || it == VaultKeyStatus.STORAGE_UNCERTAIN } ->
                VaultKeyStatus.TEMPORARY_UNAVAILABLE
            else -> VaultKeyStatus.CORRUPTED
        }
    }
}