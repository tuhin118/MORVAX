package com.tuhin118.morvax.ai.manager

import com.tuhin118.morvax.ai.contract.AiProvider
import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.ai.model.AiError
import com.tuhin118.morvax.ai.model.AiErrorType
import com.tuhin118.morvax.ai.model.AiProviderConfig
import com.tuhin118.morvax.ai.model.AiProviderId
import com.tuhin118.morvax.ai.model.AiRequest
import com.tuhin118.morvax.ai.model.AiResult
import com.tuhin118.morvax.ai.model.AiRole
import com.tuhin118.morvax.core.security.ApiKeyVault
import com.tuhin118.morvax.core.security.VaultError
import com.tuhin118.morvax.core.security.VaultKeyStatus
import com.tuhin118.morvax.core.security.VaultRetrieveResult
import com.tuhin118.morvax.core.state.ConnectionMode
import com.tuhin118.morvax.core.system.ConnectivityMonitor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow

class AiProviderManager(
    private val configRepository: AiProviderConfigRepository,
    private val apiKeyVault: ApiKeyVault,
    private val connectivityMonitor: ConnectivityMonitor,
    registeredProviders: List<AiProvider>
) {

    private val providersById: Map<AiProviderId, AiProvider> =
        registeredProviders.associateBy { it.id }

    val config: StateFlow<AiProviderConfig> = configRepository.config

    fun isProviderImplemented(providerId: AiProviderId): Boolean {
        return providersById.containsKey(providerId)
    }

    fun getImplementedProviderIds(): List<AiProviderId> {
        return providersById.keys.toList()
    }

    fun getModelIdForProvider(providerId: AiProviderId): String {
        return configRepository.getModelIdForProvider(providerId)
    }

    suspend fun getActiveKeyStatus(): VaultKeyStatus {
        val providerId = configRepository.config.value.activeProviderId
        return apiKeyVault.getKeyStatus(providerId.vaultSlotKey)
    }

    suspend fun generate(request: AiRequest): AiResult {
        currentCoroutineContext().ensureActive()

        if (request.messages.isEmpty()) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_REQUEST,
                    userMessage = "Cannot send an empty request."
                )
            )
        }

        val latestUserMessage = request.messages.lastOrNull { it.role == AiRole.USER }
        if (latestUserMessage == null || latestUserMessage.content.isBlank()) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_REQUEST,
                    userMessage = "A non-empty user message is required."
                )
            )
        }

        if (latestUserMessage.content.length > AiBounds.MAX_USER_INPUT_CHARS) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_REQUEST,
                    userMessage = "User message exceeds the ${AiBounds.MAX_USER_INPUT_CHARS} character limit."
                )
            )
        }

        val activeConfig = configRepository.config.value
        val provider = providersById[activeConfig.activeProviderId]
            ?: return AiResult.Failure(
                AiError(
                    type = AiErrorType.PROVIDER_NOT_IMPLEMENTED,
                    userMessage = "${activeConfig.activeProviderId.displayName} adapter is not available in this build."
                )
            )

        connectivityMonitor.refresh()
        val connectionMode = connectivityMonitor.connectionMode.value
        if (connectionMode != ConnectionMode.ONLINE) {
            val detail = if (connectionMode == ConnectionMode.OFFLINE) {
                "Device is offline. Cloud AI is unavailable."
            } else {
                "Internet connection is unvalidated or degraded. Cloud AI cannot run reliably."
            }
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.OFFLINE_OR_DEGRADED,
                    userMessage = detail
                )
            )
        }

        if (!provider.isValidModelId(activeConfig.modelId)) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_MODEL_FORMAT,
                    userMessage = "Configured model ID format is invalid."
                )
            )
        }

        currentCoroutineContext().ensureActive()

        return when (val keyResult = apiKeyVault.retrieveApiKey(provider.id.vaultSlotKey)) {
            is VaultRetrieveResult.Success -> {
                currentCoroutineContext().ensureActive()
                provider.generate(
                    request = request,
                    config = activeConfig,
                    apiKey = keyResult.apiKey
                )
            }
            VaultRetrieveResult.Missing -> {
                AiResult.Failure(
                    AiError(
                        type = AiErrorType.MISSING_API_KEY,
                        userMessage = "No API key saved for ${provider.id.displayName}. Please add your key in Settings."
                    )
                )
            }
            is VaultRetrieveResult.Failure -> {
                val mappedError = when (keyResult.error) {
                    VaultError.VAULT_KEY_CORRUPTED -> AiErrorType.VAULT_KEY_CORRUPTED
                    VaultError.VAULT_KEY_UNRECOVERABLE -> AiErrorType.VAULT_KEY_UNRECOVERABLE
                    else -> AiErrorType.VAULT_TEMPORARY_UNAVAILABLE
                }
                AiResult.Failure(
                    AiError(
                        type = mappedError,
                        userMessage = keyResult.userMessage
                    )
                )
            }
        }
    }
}