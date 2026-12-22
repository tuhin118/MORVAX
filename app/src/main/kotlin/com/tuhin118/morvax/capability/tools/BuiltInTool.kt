package com.tuhin118.morvax.capability.tools

import com.tuhin118.morvax.capability.model.CloudConsentGrant
import com.tuhin118.morvax.capability.model.ManifestScalarValue
import com.tuhin118.morvax.capability.model.ParameterSpec
import com.tuhin118.morvax.capability.model.WorkflowFailureCode
import com.tuhin118.morvax.capability.validation.ToolMetadataForValidation

data class ToolExecutionContext(
    val runId: String,
    val stepId: String = "",
    val capabilityId: String,
    val capabilityVersion: String = "",
    val capabilitySha256: String = "",
    val cloudTransferConsented: Boolean,
    val memoryCloudConsentGranted: Boolean,
    val cloudConsentGrant: CloudConsentGrant? = null
)

sealed interface BuiltInToolResult {
    data class Success(val outputs: Map<String, ManifestScalarValue>) : BuiltInToolResult
    data class Failure(
        val failureCode: WorkflowFailureCode,
        val userMessage: String
    ) : BuiltInToolResult
}

interface BuiltInTool {
    val toolId: String
    val requiresCloudAi: Boolean
    val inputSchema: List<ParameterSpec>
    val outputKeys: Set<String>
    val maxOutputBytes: Int

    fun metadataForValidation(): ToolMetadataForValidation {
        return ToolMetadataForValidation(
            toolId = toolId,
            allowedInputKeys = inputSchema.map { it.name }.toSet(),
            requiredInputKeys = inputSchema.filter { it.required }.map { it.name }.toSet(),
            declaredOutputKeys = outputKeys
        )
    }

    suspend fun execute(
        arguments: Map<String, ManifestScalarValue>,
        context: ToolExecutionContext
    ): BuiltInToolResult
}
