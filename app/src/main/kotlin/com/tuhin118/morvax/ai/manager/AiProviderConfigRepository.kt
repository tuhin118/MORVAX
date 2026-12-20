package com.tuhin118.morvax.ai.manager

import android.content.Context
import android.content.SharedPreferences
import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.ai.model.AiErrorType
import com.tuhin118.morvax.ai.model.AiProviderConfig
import com.tuhin118.morvax.ai.model.AiProviderId
import com.tuhin118.morvax.ai.model.BuiltInProviderCatalog
import com.tuhin118.morvax.ai.registry.DynamicProviderRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.URISyntaxException
import java.util.Locale

sealed interface ConfigUpdateResult {
    data object Success : ConfigUpdateResult
    data class Failure(val errorType: AiErrorType, val userMessage: String) : ConfigUpdateResult
}

class AiProviderConfigRepository(
    context: Context,
    private val providerRegistry: DynamicProviderRegistry? = null
) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(CONFIG_PREFS_NAME, Context.MODE_PRIVATE)
    private val configMutex = Mutex()

    private val _config = MutableStateFlow(readConfigSafely())
    val config: StateFlow<AiProviderConfig> = _config.asStateFlow()

    fun isValidModelId(rawModelId: String): Boolean {
        return AiBounds.MODEL_ID_REGEX.matches(rawModelId.trim())
    }

    fun getModelIdForProvider(providerId: AiProviderId): String {
        return getModelIdForProvider(providerId.name)
    }

    fun getModelIdForProvider(providerIdKey: String): String {
        val normalized = DynamicProviderRegistry.normalizeProviderId(providerIdKey)
            ?: AiProviderId.GEMINI.name
        return readModelIdForProvider(normalized)
    }

    fun getCustomEndpointForProvider(providerIdKey: String): String? {
        val normalized = DynamicProviderRegistry.normalizeProviderId(providerIdKey) ?: return null
        return readEndpointForProvider(normalized)
    }

    suspend fun setActiveProvider(providerId: AiProviderId): ConfigUpdateResult {
        return setActiveProviderId(providerId.name)
    }

    suspend fun setActiveProviderId(rawProviderId: String): ConfigUpdateResult {
        val normalized = DynamicProviderRegistry.normalizeProviderId(rawProviderId)
            ?: return ConfigUpdateResult.Failure(
                errorType = AiErrorType.INVALID_REQUEST,
                userMessage = "Invalid AI provider identifier format."
            )
        return updatePrefs {
            putString(KEY_ACTIVE_PROVIDER, normalized)
        }
    }

    suspend fun setModelId(rawModelId: String): ConfigUpdateResult {
        val normalized = rawModelId.trim()
        if (!isValidModelId(normalized)) {
            return ConfigUpdateResult.Failure(
                errorType = AiErrorType.INVALID_MODEL_FORMAT,
                userMessage = "Invalid model ID format. Use 2-64 alphanumeric, dot, underscore, or hyphen characters."
            )
        }
        return updatePrefs {
            val activeProviderKey = readActiveProviderKeySafely()
            putString(modelKeyFor(activeProviderKey), normalized)
        }
    }

    suspend fun setModelIdForProvider(
        providerId: AiProviderId,
        rawModelId: String
    ): ConfigUpdateResult {
        return setModelIdForProvider(providerId.name, rawModelId)
    }

    suspend fun setModelIdForProvider(
        providerIdKey: String,
        rawModelId: String
    ): ConfigUpdateResult {
        val normalizedProvider = DynamicProviderRegistry.normalizeProviderId(providerIdKey)
            ?: return ConfigUpdateResult.Failure(
                errorType = AiErrorType.INVALID_REQUEST,
                userMessage = "Invalid AI provider identifier format."
            )
        val normalizedModel = rawModelId.trim()
        if (!isValidModelId(normalizedModel)) {
            return ConfigUpdateResult.Failure(
                errorType = AiErrorType.INVALID_MODEL_FORMAT,
                userMessage = "Invalid model ID format. Use 2-64 alphanumeric, dot, underscore, or hyphen characters."
            )
        }
        return updatePrefs {
            putString(modelKeyFor(normalizedProvider), normalizedModel)
        }
    }

    suspend fun setCustomEndpointForProvider(
        providerIdKey: String,
        rawEndpointUrl: String?
    ): ConfigUpdateResult {
        val normalizedProvider = DynamicProviderRegistry.normalizeProviderId(providerIdKey)
            ?: return ConfigUpdateResult.Failure(
                errorType = AiErrorType.INVALID_REQUEST,
                userMessage = "Invalid AI provider identifier format."
            )
        val descriptor = providerRegistry?.getDescriptor(normalizedProvider)
        if (descriptor != null && !descriptor.supportsCustomEndpoint && !rawEndpointUrl.isNullOrBlank()) {
            return ConfigUpdateResult.Failure(
                errorType = AiErrorType.INVALID_REQUEST,
                userMessage = "${descriptor.displayName} does not support custom endpoints."
            )
        }

        val cleaned = rawEndpointUrl?.trim().orEmpty()
        if (cleaned.isEmpty()) {
            return updatePrefs {
                remove(endpointKeyFor(normalizedProvider))
            }
        }

        if (!isValidHttpsEndpointFormat(cleaned)) {
            return ConfigUpdateResult.Failure(
                errorType = AiErrorType.INVALID_REQUEST,
                userMessage = "Custom endpoint must be a valid public HTTPS URL without userinfo or local/private literal hosts."
            )
        }

        return updatePrefs {
            putString(endpointKeyFor(normalizedProvider), cleaned)
        }
    }

    suspend fun setTimeouts(connectTimeoutMs: Int, readTimeoutMs: Int): ConfigUpdateResult {
        val clampedConnect = connectTimeoutMs.coerceIn(
            AiBounds.MIN_CONNECT_TIMEOUT_MS,
            AiBounds.MAX_CONNECT_TIMEOUT_MS
        )
        val clampedRead = readTimeoutMs.coerceIn(
            AiBounds.MIN_READ_TIMEOUT_MS,
            AiBounds.MAX_READ_TIMEOUT_MS
        )
        return updatePrefs {
            putInt(KEY_CONNECT_TIMEOUT_MS, clampedConnect)
            putInt(KEY_READ_TIMEOUT_MS, clampedRead)
        }
    }

    suspend fun setMaxOutputTokens(maxOutputTokens: Int): ConfigUpdateResult {
        val clampedTokens = maxOutputTokens.coerceIn(
            AiBounds.MIN_OUTPUT_TOKENS,
            AiBounds.MAX_OUTPUT_TOKENS
        )
        return updatePrefs {
            putInt(KEY_MAX_OUTPUT_TOKENS, clampedTokens)
        }
    }

    private suspend fun updatePrefs(
        editBlock: SharedPreferences.Editor.() -> Unit
    ): ConfigUpdateResult = withContext(Dispatchers.IO) {
        configMutex.withLock {
            val committed = try {
                val editor = prefs.edit()
                editor.editBlock()
                editor.commit()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: SecurityException) {
                false
            } catch (_: IllegalStateException) {
                false
            } catch (_: RuntimeException) {
                false
            }

            if (committed) {
                _config.value = readConfigSafely()
                ConfigUpdateResult.Success
            } else {
                ConfigUpdateResult.Failure(
                    errorType = AiErrorType.UNKNOWN,
                    userMessage = "Failed to save AI provider configuration to storage."
                )
            }
        }
    }

    private fun readConfigSafely(): AiProviderConfig {
        return try {
            val providerKey = readActiveProviderKeySafely()
            val mappedEnum = mapToBuiltInEnum(providerKey)
            val modelId = readModelIdForProvider(providerKey)
            val customEndpoint = readEndpointForProvider(providerKey)

            val connectMs = prefs.getInt(KEY_CONNECT_TIMEOUT_MS, AiBounds.DEFAULT_CONNECT_TIMEOUT_MS)
                .coerceIn(AiBounds.MIN_CONNECT_TIMEOUT_MS, AiBounds.MAX_CONNECT_TIMEOUT_MS)

            val readMs = prefs.getInt(KEY_READ_TIMEOUT_MS, AiBounds.DEFAULT_READ_TIMEOUT_MS)
                .coerceIn(AiBounds.MIN_READ_TIMEOUT_MS, AiBounds.MAX_READ_TIMEOUT_MS)

            val maxTokens = prefs.getInt(KEY_MAX_OUTPUT_TOKENS, AiBounds.DEFAULT_MAX_OUTPUT_TOKENS)
                .coerceIn(AiBounds.MIN_OUTPUT_TOKENS, AiBounds.MAX_OUTPUT_TOKENS)

            AiProviderConfig(
                activeProviderId = mappedEnum,
                modelId = modelId,
                connectTimeoutMs = connectMs,
                readTimeoutMs = readMs,
                maxOutputTokens = maxTokens,
                providerIdKey = providerKey,
                customEndpointUrl = customEndpoint
            )
        } catch (_: ClassCastException) {
            AiProviderConfig()
        } catch (_: SecurityException) {
            AiProviderConfig()
        } catch (_: RuntimeException) {
            AiProviderConfig()
        }
    }

    private fun readActiveProviderKeySafely(): String {
        val raw = try {
            prefs.getString(KEY_ACTIVE_PROVIDER, AiProviderId.GEMINI.name)
        } catch (_: ClassCastException) {
            AiProviderId.GEMINI.name
        } catch (_: SecurityException) {
            AiProviderId.GEMINI.name
        } catch (_: RuntimeException) {
            AiProviderId.GEMINI.name
        }
        return DynamicProviderRegistry.normalizeProviderId(raw ?: AiProviderId.GEMINI.name)
            ?: AiProviderId.GEMINI.name
    }

    private fun readModelIdForProvider(providerIdKey: String): String {
        val fallbackDefault = defaultModelFor(providerIdKey)
        return try {
            val providerSpecific = prefs.getString(modelKeyFor(providerIdKey), null)
                ?.trim()
                .orEmpty()
            if (isValidModelId(providerSpecific)) {
                return providerSpecific
            }

            // Preserve backward compatibility with legacy single `model_id` preference ONLY for GEMINI.
            if (providerIdKey == AiProviderId.GEMINI.name) {
                val legacyModel = prefs.getString(LEGACY_KEY_MODEL_ID, null)
                    ?.trim()
                    .orEmpty()
                if (isValidModelId(legacyModel)) {
                    return legacyModel
                }
            }

            fallbackDefault
        } catch (_: ClassCastException) {
            fallbackDefault
        } catch (_: SecurityException) {
            fallbackDefault
        } catch (_: RuntimeException) {
            fallbackDefault
        }
    }

    private fun readEndpointForProvider(providerIdKey: String): String? {
        val descriptor = providerRegistry?.getDescriptor(providerIdKey)
        if (descriptor != null && !descriptor.supportsCustomEndpoint) {
            return null
        }
        return try {
            val saved = prefs.getString(endpointKeyFor(providerIdKey), null)?.trim().orEmpty()
            if (saved.isNotEmpty() && isValidHttpsEndpointFormat(saved)) saved else null
        } catch (_: ClassCastException) {
            null
        } catch (_: SecurityException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun defaultModelFor(providerIdKey: String): String {
        val fromRegistry = providerRegistry?.getDescriptor(providerIdKey)?.defaultModelId
        if (!fromRegistry.isNullOrBlank()) return fromRegistry

        val fromCatalog = BuiltInProviderCatalog.defaultDescriptors
            .firstOrNull { it.providerId == providerIdKey }
            ?.defaultModelId
        if (!fromCatalog.isNullOrBlank()) return fromCatalog

        return AiProviderId.GEMINI.defaultModelId
    }

    private fun mapToBuiltInEnum(providerIdKey: String): AiProviderId {
        return AiProviderId.entries.firstOrNull { it.name == providerIdKey }
            ?: AiProviderId.CUSTOM_OPENAI
    }

    private fun modelKeyFor(providerIdKey: String): String {
        return "$KEY_MODEL_ID_PREFIX$providerIdKey"
    }

    private fun endpointKeyFor(providerIdKey: String): String {
        return "$KEY_ENDPOINT_PREFIX$providerIdKey"
    }

    /**
     * Pre-validates HTTPS URL syntax and rejects obvious loopback/private literal hosts at config time.
     * Note: Full SSRF defense (resolved IP validation + pinned SocketFactory + redirect blocking)
     * must also be enforced at transport time by any future custom endpoint adapter.
     */
    private fun isValidHttpsEndpointFormat(url: String): Boolean {
        if (url.length > MAX_ENDPOINT_URL_CHARS) return false
        for (ch in url) {
            if (ch <= '\u0020' || ch == '\u007F') return false
        }
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return false
        }
        if (!"https".equals(uri.scheme, ignoreCase = true)) return false
        if (!uri.rawUserInfo.isNullOrEmpty()) return false
        val host = uri.host?.trim()?.lowercase(Locale.US).orEmpty()
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "::1" || host == "0.0.0.0" ||
            host.endsWith(".local") || host.endsWith(".internal")
        ) {
            return false
        }
        if (isPrivateOrLoopbackIpv4Literal(host)) return false
        return true
    }

    private fun isPrivateOrLoopbackIpv4Literal(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        return a == 10 ||
            a == 127 ||
            a == 0 ||
            (a == 169 && b == 254) ||
            (a == 192 && b == 168) ||
            (a == 172 && b in 16..31)
    }

    companion object {
        private const val CONFIG_PREFS_NAME = "morvax_ai_config"
        private const val KEY_ACTIVE_PROVIDER = "active_provider_id"
        private const val LEGACY_KEY_MODEL_ID = "model_id"
        private const val KEY_MODEL_ID_PREFIX = "model_id_"
        private const val KEY_ENDPOINT_PREFIX = "endpoint_url_"
        private const val KEY_CONNECT_TIMEOUT_MS = "connect_timeout_ms"
        private const val KEY_READ_TIMEOUT_MS = "read_timeout_ms"
        private const val KEY_MAX_OUTPUT_TOKENS = "max_output_tokens"
        private const val MAX_ENDPOINT_URL_CHARS = 256
    }
}