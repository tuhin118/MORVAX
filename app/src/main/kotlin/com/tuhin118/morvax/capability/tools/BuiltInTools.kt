package com.tuhin118.morvax.capability.tools

import com.tuhin118.morvax.ai.manager.AiProviderManager
import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.ai.model.AiErrorType
import com.tuhin118.morvax.ai.model.AiMessage
import com.tuhin118.morvax.ai.model.AiRequest
import com.tuhin118.morvax.ai.model.AiResult
import com.tuhin118.morvax.ai.model.AiRole
import com.tuhin118.morvax.capability.model.CapabilityBounds
import com.tuhin118.morvax.capability.model.ManifestScalarValue
import com.tuhin118.morvax.capability.model.ParameterSpec
import com.tuhin118.morvax.capability.model.ParameterType
import com.tuhin118.morvax.capability.model.WorkflowFailureCode
import com.tuhin118.morvax.capability.security.ImmutableSecurityKernel
import com.tuhin118.morvax.capability.validation.JsonCanonicalizer
import com.tuhin118.morvax.core.system.ConnectivityMonitor
import com.tuhin118.morvax.core.system.DeviceDiagnostics
import com.tuhin118.morvax.data.model.MemoryCategory
import com.tuhin118.morvax.data.repository.MemoryRepository
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Reads strictly minimized local device metrics (`availableRamMb`, `totalRamMb`,
 * `isPowerSaveMode`, `isSystemReducedMotion`, `sdkInt`).
 * Excludes deviceModel, manufacturer, packageName, and appVersion.
 */
class DeviceDiagnosticsReadTool(
    private val deviceDiagnostics: DeviceDiagnostics
) : BuiltInTool {

    override val toolId: String = TOOL_ID
    override val requiresCloudAi: Boolean = false
    override val inputSchema: List<ParameterSpec> = emptyList()
    override val outputKeys: Set<String> = setOf(
        "availableRamMb",
        "totalRamMb",
        "isPowerSaveMode",
        "isSystemReducedMotion",
        "sdkInt"
    )
    override val maxOutputBytes: Int = 1024

    override suspend fun execute(
        arguments: Map<String, ManifestScalarValue>,
        context: ToolExecutionContext
    ): BuiltInToolResult {
        currentCoroutineContext().ensureActive()
        val snap = deviceDiagnostics.capture()
        val availMb = snap.availableRamMb.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        val totalMb = snap.totalRamMb.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

        return BuiltInToolResult.Success(
            mapOf(
                "availableRamMb" to ManifestScalarValue.IntVal(availMb),
                "totalRamMb" to ManifestScalarValue.IntVal(totalMb),
                "isPowerSaveMode" to ManifestScalarValue.BoolVal(snap.isPowerSaveMode),
                "isSystemReducedMotion" to ManifestScalarValue.BoolVal(snap.isSystemReducedMotion),
                "sdkInt" to ManifestScalarValue.IntVal(snap.sdkInt)
            )
        )
    }

    companion object {
        const val TOOL_ID = "device.diagnostics.read"
    }
}

class ConnectivityStatusReadTool(
    private val connectivityMonitor: ConnectivityMonitor
) : BuiltInTool {

    override val toolId: String = TOOL_ID
    override val requiresCloudAi: Boolean = false
    override val inputSchema: List<ParameterSpec> = emptyList()
    override val outputKeys: Set<String> = setOf("connectionMode", "isInternetValidated")
    override val maxOutputBytes: Int = 256

    override suspend fun execute(
        arguments: Map<String, ManifestScalarValue>,
        context: ToolExecutionContext
    ): BuiltInToolResult {
        currentCoroutineContext().ensureActive()
        connectivityMonitor.refresh()
        val mode = connectivityMonitor.connectionMode.value
        return BuiltInToolResult.Success(
            mapOf(
                "connectionMode" to ManifestScalarValue.Str(mode.name),
                "isInternetValidated" to ManifestScalarValue.BoolVal(mode.name == "ONLINE")
            )
        )
    }

    companion object {
        const val TOOL_ID = "connectivity.status.read"
    }
}

/**
 * Exposes ONLY aggregate consented memory counts (`consentedCount`, `categoryBreakdown`).
 * NEVER reads or emits memory titles or personal memory content.
 */
class MemoryReadConsentedSummaryTool(
    private val memoryRepository: MemoryRepository
) : BuiltInTool {

    override val toolId: String = TOOL_ID
    override val requiresCloudAi: Boolean = false
    override val inputSchema: List<ParameterSpec> = listOf(
        ParameterSpec(
            name = "category",
            type = ParameterType.STRING,
            required = false,
            maxLength = 32
        )
    )
    override val outputKeys: Set<String> = setOf("consentedCount", "categoryBreakdown")
    override val maxOutputBytes: Int = 512

    override suspend fun execute(
        arguments: Map<String, ManifestScalarValue>,
        context: ToolExecutionContext
    ): BuiltInToolResult {
        currentCoroutineContext().ensureActive()
        val filterCategoryRaw = (arguments["category"] as? ManifestScalarValue.Str)?.value?.trim()
        val items = memoryRepository.memoryItems.value

        val filtered = if (!filterCategoryRaw.isNullOrEmpty()) {
            val matchedCategory = MemoryCategory.entries.firstOrNull {
                it.storageKey.equals(filterCategoryRaw, ignoreCase = true)
            } ?: return BuiltInToolResult.Failure(
                failureCode = WorkflowFailureCode.INPUT_VALIDATION_FAILED,
                userMessage = "Unknown memory category filter."
            )
            items.filter { it.category == matchedCategory && it.userConsented }
        } else {
            items.filter { it.userConsented }
        }

        val breakdown = MemoryCategory.entries.joinToString(",") { cat ->
            val count = filtered.count { it.category == cat }
            "${cat.storageKey}:$count"
        }

        return BuiltInToolResult.Success(
            mapOf(
                "consentedCount" to ManifestScalarValue.IntVal(filtered.size),
                "categoryBreakdown" to ManifestScalarValue.Str(breakdown)
            )
        )
    }

    companion object {
        const val TOOL_ID = "memory.read_consented_summary"
    }
}

class TextTemplateFormatTool : BuiltInTool {

    override val toolId: String = TOOL_ID
    override val requiresCloudAi: Boolean = false
    override val inputSchema: List<ParameterSpec> = listOf(
        ParameterSpec(
            name = "template",
            type = ParameterType.STRING,
            required = true,
            maxLength = CapabilityBounds.MAX_TASK_INSTRUCTION_CHARS
        )
    )
    override val outputKeys: Set<String> = setOf("formattedText")
    override val maxOutputBytes: Int = 2048

    override suspend fun execute(
        arguments: Map<String, ManifestScalarValue>,
        context: ToolExecutionContext
    ): BuiltInToolResult {
        currentCoroutineContext().ensureActive()
        val raw = (arguments["template"] as? ManifestScalarValue.Str)?.value?.trim().orEmpty()
        if (raw.isEmpty()) {
            return BuiltInToolResult.Failure(
                failureCode = WorkflowFailureCode.INPUT_VALIDATION_FAILED,
                userMessage = "Formatted template text cannot be empty."
            )
        }
        return BuiltInToolResult.Success(
            mapOf("formattedText" to ManifestScalarValue.Str(raw))
        )
    }

    companion object {
        const val TOOL_ID = "text.template_format"
    }
}

/**
 * Sandboxed Cloud AI reasoning tool routing strictly through [AiProviderManager.generate]
 * and the existing Phase B ThreeKeyFallbackEngine. Requires explicit runtime Cloud transfer
 * consent bound to runId, stepId, capabilityId, version, digest, providerIdKey, modelId,
 * and exact final user payload SHA-256.
 */
class AiReasonTool(
    private val aiProviderManager: AiProviderManager
) : BuiltInTool {

    override val toolId: String = TOOL_ID
    override val requiresCloudAi: Boolean = true
    override val inputSchema: List<ParameterSpec> = listOf(
        ParameterSpec(
            name = "taskPrompt",
            type = ParameterType.STRING,
            required = true,
            maxLength = CapabilityBounds.MAX_TASK_INSTRUCTION_CHARS
        ),
        ParameterSpec(
            name = "untrustedInstruction",
            type = ParameterType.STRING,
            required = false,
            maxLength = CapabilityBounds.MAX_TASK_INSTRUCTION_CHARS
        ),
        ParameterSpec(
            name = "maxOutputTokens",
            type = ParameterType.INT,
            required = false
        )
    )
    override val outputKeys: Set<String> = setOf(
        "replyText",
        "providerId",
        "modelId",
        "usedSlot"
    )
    override val maxOutputBytes: Int = 8192

    override suspend fun execute(
        arguments: Map<String, ManifestScalarValue>,
        context: ToolExecutionContext
    ): BuiltInToolResult {
        currentCoroutineContext().ensureActive()

        val grant = context.cloudConsentGrant
        if (!context.cloudTransferConsented || grant == null) {
            return BuiltInToolResult.Failure(
                failureCode = WorkflowFailureCode.CLOUD_CONSENT_REQUIRED,
                userMessage = "Explicit Cloud AI exact-payload consent is required before dispatch."
            )
        }

        if (grant.runId != context.runId ||
            grant.stepId != context.stepId ||
            grant.capabilityId != context.capabilityId ||
            grant.capabilityVersion != context.capabilityVersion ||
            grant.capabilitySha256 != context.capabilitySha256
        ) {
            return BuiltInToolResult.Failure(
                failureCode = WorkflowFailureCode.CLOUD_CONSENT_STALE,
                userMessage = "Cloud AI consent binding no longer matches this workflow step."
            )
        }

        val taskPrompt = (arguments["taskPrompt"] as? ManifestScalarValue.Str)?.value?.trim().orEmpty()
        if (taskPrompt.isEmpty()) {
            return BuiltInToolResult.Failure(
                failureCode = WorkflowFailureCode.INPUT_VALIDATION_FAILED,
                userMessage = "taskPrompt must not be empty."
            )
        }

        val untrustedInstruction =
            (arguments["untrustedInstruction"] as? ManifestScalarValue.Str)?.value?.trim().orEmpty()
        val requestedTokens =
            (arguments["maxOutputTokens"] as? ManifestScalarValue.IntVal)?.value
                ?: AiBounds.DEFAULT_MAX_OUTPUT_TOKENS
        val boundedTokens = requestedTokens.coerceIn(
            AiBounds.MIN_OUTPUT_TOKENS,
            AiBounds.MAX_OUTPUT_TOKENS
        )

        val userEnvelope = buildUserEnvelope(
            capabilityId = context.capabilityId,
            taskPrompt = taskPrompt,
            untrustedInstruction = untrustedInstruction
        )
        val actualPayloadSha256 = JsonCanonicalizer.computeSha256Hex(userEnvelope)
        if (!JsonCanonicalizer.digestsMatchConstantTime(grant.payloadSha256, actualPayloadSha256)) {
            return BuiltInToolResult.Failure(
                failureCode = WorkflowFailureCode.CLOUD_CONSENT_STALE,
                userMessage = "Cloud AI payload changed after consent was granted; dispatch aborted."
            )
        }

        // Verify providerIdKey and modelId remain identical to consented grant.
        // Key slot fallback (Primary -> Backup 1 -> Backup 2) within the same provider/model is permitted.
        val currentConfig = aiProviderManager.config.value
        if (currentConfig.providerIdKey != grant.providerIdKey ||
            currentConfig.modelId != grant.modelId
        ) {
            return BuiltInToolResult.Failure(
                failureCode = WorkflowFailureCode.CLOUD_CONSENT_STALE,
                userMessage = "Active AI provider or model changed after consent was granted; re-confirmation required."
            )
        }

        val request = AiRequest(
            systemInstruction = ImmutableSecurityKernel.TRUSTED_WORKFLOW_SYSTEM_INSTRUCTION,
            messages = listOf(AiMessage(role = AiRole.USER, content = userEnvelope)),
            temperature = 0.2f,
            maxOutputTokens = boundedTokens
        )

        return when (val aiResult = aiProviderManager.generate(request)) {
            is AiResult.Success -> {
                val resp = aiResult.response
                val text = resp.rawText.trim()
                if (text.isEmpty()) {
                    BuiltInToolResult.Failure(
                        failureCode = WorkflowFailureCode.VERIFICATION_FAILED,
                        userMessage = "AI returned an empty workflow response."
                    )
                } else {
                    BuiltInToolResult.Success(
                        mapOf(
                            "replyText" to ManifestScalarValue.Str(text),
                            "providerId" to ManifestScalarValue.Str(resp.providerId.name),
                            "modelId" to ManifestScalarValue.Str(resp.modelId),
                            "usedSlot" to ManifestScalarValue.Str(resp.usedSlot?.name ?: "UNKNOWN")
                        )
                    )
                }
            }
            is AiResult.Failure -> {
                val code = if (aiResult.error.type == AiErrorType.CANCELLED) {
                    WorkflowFailureCode.CANCELLED_BY_USER
                } else {
                    WorkflowFailureCode.TOOL_EXECUTION_FAILED
                }
                BuiltInToolResult.Failure(
                    failureCode = code,
                    userMessage = aiResult.error.userMessage
                )
            }
        }
    }

    companion object {
        const val TOOL_ID = "ai.reason"

        fun buildUserEnvelope(
            capabilityId: String,
            taskPrompt: String,
            untrustedInstruction: String
        ): String {
            return ImmutableSecurityKernel.encodeUntrustedAiUserEnvelope(
                capabilityId = capabilityId,
                untrustedTaskInstruction = untrustedInstruction,
                minimizedContextFields = mapOf(
                    "taskPrompt" to ManifestScalarValue.Str(taskPrompt)
                )
            )
        }
    }
}
