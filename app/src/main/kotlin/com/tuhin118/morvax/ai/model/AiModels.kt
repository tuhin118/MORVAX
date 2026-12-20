package com.tuhin118.morvax.ai.model

import com.tuhin118.morvax.core.security.ApiKeyVault

object AiBounds {
    const val SUPPORTED_PROTOCOL_VERSION = 1

    const val MAX_USER_INPUT_CHARS = 4_000
    const val MAX_CONTEXT_MESSAGES = 12
    const val MAX_CONTEXT_TOTAL_CHARS = 12_000
    const val MAX_RESPONSE_BYTES = 512 * 1024
    const val MAX_ERROR_BODY_BYTES = 64 * 1024

    const val MIN_CONNECT_TIMEOUT_MS = 5_000
    const val MAX_CONNECT_TIMEOUT_MS = 30_000
    const val DEFAULT_CONNECT_TIMEOUT_MS = 15_000

    const val MIN_READ_TIMEOUT_MS = 10_000
    const val MAX_READ_TIMEOUT_MS = 60_000
    const val DEFAULT_READ_TIMEOUT_MS = 30_000

    const val MIN_OUTPUT_TOKENS = 256
    const val MAX_OUTPUT_TOKENS = 2048
    const val DEFAULT_MAX_OUTPUT_TOKENS = 1024

    val MODEL_ID_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{1,63}$")
    val PROVIDER_ID_REGEX = Regex("^[A-Z0-9_]{2,32}$")
}

enum class AiProviderId(
    val displayName: String,
    val vaultSlotKey: String,
    val defaultModelId: String
) {
    GEMINI(
        displayName = "Google Gemini",
        vaultSlotKey = ApiKeyVault.SLOT_GEMINI,
        defaultModelId = "gemini-3.5-flash-lite"
    ),
    OPENAI(
        displayName = "OpenAI",
        vaultSlotKey = "provider_key_openai_primary",
        defaultModelId = "gpt-4o-mini"
    ),
    CLAUDE(
        displayName = "Anthropic Claude",
        vaultSlotKey = "provider_key_claude_primary",
        defaultModelId = "claude-3-5-haiku-latest"
    ),
    DEEPSEEK(
        displayName = "DeepSeek",
        vaultSlotKey = "provider_key_deepseek_primary",
        defaultModelId = "deepseek-chat"
    ),
    GROQ(
        displayName = "Groq",
        vaultSlotKey = "provider_key_groq_primary",
        defaultModelId = "llama-3.1-8b-instant"
    ),
    MISTRAL(
        displayName = "Mistral",
        vaultSlotKey = "provider_key_mistral_primary",
        defaultModelId = "mistral-small-latest"
    ),
    CUSTOM_OPENAI(
        displayName = "Custom OpenAI-Compatible",
        vaultSlotKey = "provider_key_custom_openai_primary",
        defaultModelId = "custom-model"
    )
}

data class AiProviderCapabilities(
    val supportsJsonSchema: Boolean,
    val supportsSystemInstruction: Boolean,
    val maxContextMessages: Int,
    val maxOutputTokensLimit: Int
)

enum class AiRole {
    USER,
    MODEL
}

data class AiMessage(
    val role: AiRole,
    val content: String
)

data class AiRequest(
    val systemInstruction: String,
    val messages: List<AiMessage>,
    val responseMimeType: String? = null,
    val responseSchemaJson: String? = null,
    val temperature: Float = 0.2f,
    val maxOutputTokens: Int = AiBounds.DEFAULT_MAX_OUTPUT_TOKENS
)

data class AiProviderConfig(
    val activeProviderId: AiProviderId = AiProviderId.GEMINI,
    val modelId: String = AiProviderId.GEMINI.defaultModelId,
    val connectTimeoutMs: Int = AiBounds.DEFAULT_CONNECT_TIMEOUT_MS,
    val readTimeoutMs: Int = AiBounds.DEFAULT_READ_TIMEOUT_MS,
    val maxOutputTokens: Int = AiBounds.DEFAULT_MAX_OUTPUT_TOKENS,
    val providerIdKey: String = activeProviderId.name,
    val customEndpointUrl: String? = null
)

data class AiTokenUsage(
    val promptTokens: Int?,
    val outputTokens: Int?,
    val totalTokens: Int?
)

data class AiUnifiedResponse(
    val providerId: AiProviderId,
    val modelId: String,
    val rawText: String,
    val finishReason: String?,
    val usage: AiTokenUsage? = null,
    val usedSlot: ApiKeySlot? = null,
    val fallbackSummary: FallbackExecutionSummary? = null
)

enum class AiErrorType {
    OFFLINE_OR_DEGRADED,
    PROVIDER_NOT_IMPLEMENTED,
    MISSING_API_KEY,
    VAULT_KEY_CORRUPTED,
    VAULT_KEY_UNRECOVERABLE,
    VAULT_TEMPORARY_UNAVAILABLE,
    INVALID_MODEL_FORMAT,
    INVALID_REQUEST,
    INVALID_API_KEY,
    UNAUTHENTICATED,
    API_KEY_RESTRICTED,
    PROJECT_PERMISSION_DENIED,
    PERMISSION_DENIED,
    UNSUPPORTED_MODEL,
    RATE_LIMIT,
    QUOTA_EXHAUSTED,
    RATE_LIMIT_OR_QUOTA,
    SERVER_UNAVAILABLE,
    NETWORK_TIMEOUT,
    NETWORK_UNAVAILABLE,
    RESPONSE_TOO_LARGE,
    CONTENT_BLOCKED,
    INVALID_RESPONSE,
    CANCELLED,
    UNKNOWN
}

data class AiError(
    val type: AiErrorType,
    val httpStatusCode: Int? = null,
    val userMessage: String,
    val fallbackSummary: FallbackExecutionSummary? = null,
    val networkRequestDispatched: Boolean = true
)

sealed interface AiResult {
    data class Success(val response: AiUnifiedResponse) : AiResult
    data class Failure(val error: AiError) : AiResult
}
