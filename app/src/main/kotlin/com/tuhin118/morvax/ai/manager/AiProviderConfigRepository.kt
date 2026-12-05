package com.tuhin118.morvax.ai.manager

import android.content.Context
import android.content.SharedPreferences
import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.ai.model.AiErrorType
import com.tuhin118.morvax.ai.model.AiProviderConfig
import com.tuhin118.morvax.ai.model.AiProviderId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface ConfigUpdateResult {
    data object Success : ConfigUpdateResult
    data class Failure(val errorType: AiErrorType, val userMessage: String) : ConfigUpdateResult
}

class AiProviderConfigRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(CONFIG_PREFS_NAME, Context.MODE_PRIVATE)
    private val configMutex = Mutex()

    private val _config = MutableStateFlow(readConfigSafely())
    val config: StateFlow<AiProviderConfig> = _config.asStateFlow()

    fun isValidModelId(rawModelId: String): Boolean {
        return AiBounds.MODEL_ID_REGEX.matches(rawModelId.trim())
    }

    fun getModelIdForProvider(providerId: AiProviderId): String {
        return readModelIdForProvider(providerId)
    }

    suspend fun setActiveProvider(providerId: AiProviderId): ConfigUpdateResult {
        return updatePrefs {
            putString(KEY_ACTIVE_PROVIDER, providerId.name)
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
            val activeProvider = readActiveProviderSafely()
            putString(modelKeyFor(activeProvider), normalized)
        }
    }

    suspend fun setModelIdForProvider(
        providerId: AiProviderId,
        rawModelId: String
    ): ConfigUpdateResult {
        val normalized = rawModelId.trim()
        if (!isValidModelId(normalized)) {
            return ConfigUpdateResult.Failure(
                errorType = AiErrorType.INVALID_MODEL_FORMAT,
                userMessage = "Invalid model ID format. Use 2-64 alphanumeric, dot, underscore, or hyphen characters."
            )
        }
        return updatePrefs {
            putString(modelKeyFor(providerId), normalized)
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
            val provider = readActiveProviderSafely()
            val modelId = readModelIdForProvider(provider)

            val connectMs = prefs.getInt(KEY_CONNECT_TIMEOUT_MS, AiBounds.DEFAULT_CONNECT_TIMEOUT_MS)
                .coerceIn(AiBounds.MIN_CONNECT_TIMEOUT_MS, AiBounds.MAX_CONNECT_TIMEOUT_MS)

            val readMs = prefs.getInt(KEY_READ_TIMEOUT_MS, AiBounds.DEFAULT_READ_TIMEOUT_MS)
                .coerceIn(AiBounds.MIN_READ_TIMEOUT_MS, AiBounds.MAX_READ_TIMEOUT_MS)

            val maxTokens = prefs.getInt(KEY_MAX_OUTPUT_TOKENS, AiBounds.DEFAULT_MAX_OUTPUT_TOKENS)
                .coerceIn(AiBounds.MIN_OUTPUT_TOKENS, AiBounds.MAX_OUTPUT_TOKENS)

            AiProviderConfig(
                activeProviderId = provider,
                modelId = modelId,
                connectTimeoutMs = connectMs,
                readTimeoutMs = readMs,
                maxOutputTokens = maxTokens
            )
        } catch (_: ClassCastException) {
            AiProviderConfig()
        } catch (_: SecurityException) {
            AiProviderConfig()
        } catch (_: RuntimeException) {
            AiProviderConfig()
        }
    }

    private fun readActiveProviderSafely(): AiProviderId {
        val providerName = try {
            prefs.getString(KEY_ACTIVE_PROVIDER, AiProviderId.GEMINI.name)
        } catch (_: ClassCastException) {
            AiProviderId.GEMINI.name
        } catch (_: SecurityException) {
            AiProviderId.GEMINI.name
        } catch (_: RuntimeException) {
            AiProviderId.GEMINI.name
        }
        return runCatching {
            AiProviderId.valueOf(providerName ?: AiProviderId.GEMINI.name)
        }.getOrDefault(AiProviderId.GEMINI)
    }

    private fun readModelIdForProvider(providerId: AiProviderId): String {
        return try {
            val providerSpecific = prefs.getString(modelKeyFor(providerId), null)
                ?.trim()
                .orEmpty()
            if (isValidModelId(providerSpecific)) {
                return providerSpecific
            }

            // Backward compatibility: fall back to legacy single `model_id` key ONLY for GEMINI.
            if (providerId == AiProviderId.GEMINI) {
                val legacyModel = prefs.getString(LEGACY_KEY_MODEL_ID, null)
                    ?.trim()
                    .orEmpty()
                if (isValidModelId(legacyModel)) {
                    return legacyModel
                }
            }

            providerId.defaultModelId
        } catch (_: ClassCastException) {
            providerId.defaultModelId
        } catch (_: SecurityException) {
            providerId.defaultModelId
        } catch (_: RuntimeException) {
            providerId.defaultModelId
        }
    }

    private fun modelKeyFor(providerId: AiProviderId): String {
        return "$KEY_MODEL_ID_PREFIX${providerId.name}"
    }

    companion object {
        private const val CONFIG_PREFS_NAME = "morvax_ai_config"
        private const val KEY_ACTIVE_PROVIDER = "active_provider_id"
        private const val LEGACY_KEY_MODEL_ID = "model_id"
        private const val KEY_MODEL_ID_PREFIX = "model_id_"
        private const val KEY_CONNECT_TIMEOUT_MS = "connect_timeout_ms"
        private const val KEY_READ_TIMEOUT_MS = "read_timeout_ms"
        private const val KEY_MAX_OUTPUT_TOKENS = "max_output_tokens"
    }
}