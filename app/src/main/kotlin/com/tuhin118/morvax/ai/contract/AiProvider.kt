package com.tuhin118.morvax.ai.contract

import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.ai.model.AiProviderCapabilities
import com.tuhin118.morvax.ai.model.AiProviderConfig
import com.tuhin118.morvax.ai.model.AiProviderId
import com.tuhin118.morvax.ai.model.AiRequest
import com.tuhin118.morvax.ai.model.AiResult

interface AiProvider {
    val id: AiProviderId
    val capabilities: AiProviderCapabilities

    val providerKey: String
        get() = id.name

    val protocolVersion: Int
        get() = AiBounds.SUPPORTED_PROTOCOL_VERSION

    fun isValidModelId(modelId: String): Boolean

    /**
     * Executes a single non-retrying AI request using the ephemerally retrieved [apiKey].
     * Implementations must NEVER persist or log [apiKey] or sensitive request headers.
     */
    suspend fun generate(
        request: AiRequest,
        config: AiProviderConfig,
        apiKey: String
    ): AiResult
}
