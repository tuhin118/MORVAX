package com.tuhin118.morvax.workflow.planner

import com.tuhin118.morvax.ai.manager.AiProviderManager
import com.tuhin118.morvax.capability.model.CapabilityBounds
import com.tuhin118.morvax.capability.model.CapabilityStatus
import com.tuhin118.morvax.capability.model.CapabilitySummary
import com.tuhin118.morvax.capability.model.CloudTransferDisclosure
import com.tuhin118.morvax.capability.model.ManifestScalarValue
import com.tuhin118.morvax.capability.model.ParameterSpec
import com.tuhin118.morvax.capability.model.ParameterType
import com.tuhin118.morvax.capability.model.SkillManifest
import com.tuhin118.morvax.capability.model.VerifySpec
import com.tuhin118.morvax.capability.model.WorkflowFailureCode
import com.tuhin118.morvax.capability.model.WorkflowManifest
import com.tuhin118.morvax.capability.model.WorkflowSuggestion
import com.tuhin118.morvax.capability.registry.CapabilityRegistry
import com.tuhin118.morvax.capability.security.ImmutableSecurityKernel
import com.tuhin118.morvax.capability.tools.AiReasonTool
import com.tuhin118.morvax.capability.tools.BuiltInToolRegistry
import java.util.Locale
import java.util.UUID

data class PlannedStep(
    val stepId: String,
    val toolId: String,
    val dependsOn: List<String>,
    val timeoutMs: Int,
    val arguments: Map<String, ManifestScalarValue>,
    val verify: VerifySpec
)

data class WorkflowExecutionPlan(
    val runId: String,
    val capability: CapabilitySummary,
    val resolvedInputs: Map<String, ManifestScalarValue>,
    val orderedSteps: List<PlannedStep>,
    val totalTimeoutMs: Long,
    val requiresUserConfirmation: Boolean,
    val cloudDisclosure: CloudTransferDisclosure?
)

sealed interface WorkflowPlanResult {
    data class Ready(val plan: WorkflowExecutionPlan) : WorkflowPlanResult
    data class Rejected(
        val failureCode: WorkflowFailureCode,
        val userMessage: String
    ) : WorkflowPlanResult
}

class WorkflowPlanner(
    private val capabilityRegistry: CapabilityRegistry,
    private val toolRegistry: BuiltInToolRegistry,
    private val aiProviderManager: AiProviderManager
) {

    /**
     * Suggests a matching ACTIVE capability purely as a non-executing suggestion card.
     * User confirmation is ALWAYS required before any workflow can be planned or executed.
     */
    fun suggestForChatInput(rawInput: String): WorkflowSuggestion? {
        val normalized = rawInput.trim().lowercase(Locale.US)
        if (normalized.length < 4) return null

        val active = capabilityRegistry.getActiveCapabilities()
        for (cap in active) {
            val manifest = cap.manifest ?: continue
            val matchedHint = manifest.triggerHints.firstOrNull { hint ->
                normalized.contains(hint.lowercase(Locale.US))
            }
            if (matchedHint != null) {
                return WorkflowSuggestion(
                    capabilityId = cap.id,
                    capabilityName = cap.name,
                    reason = "Matched active capability hint '$matchedHint'. Explicit confirmation required to run."
                )
            }
        }
        return null
    }

    fun buildExecutionPlan(
        capabilityId: String,
        rawInputs: Map<String, String> = emptyMap()
    ): WorkflowPlanResult {
        val summary = capabilityRegistry.getCapability(capabilityId)
            ?: return WorkflowPlanResult.Rejected(
                failureCode = WorkflowFailureCode.CAPABILITY_NOT_FOUND,
                userMessage = "Capability '$capabilityId' was not found."
            )

        when (summary.status) {
            CapabilityStatus.QUARANTINED_CORRUPTED -> {
                return WorkflowPlanResult.Rejected(
                    failureCode = WorkflowFailureCode.CAPABILITY_QUARANTINED,
                    userMessage = "Capability '${summary.name}' is quarantined due to integrity mismatch."
                )
            }
            CapabilityStatus.INCOMPATIBLE -> {
                return WorkflowPlanResult.Rejected(
                    failureCode = WorkflowFailureCode.CAPABILITY_INCOMPATIBLE,
                    userMessage = "Capability '${summary.name}' is incompatible with this device."
                )
            }
            CapabilityStatus.PENDING_APPROVAL,
            CapabilityStatus.DISABLED -> {
                return WorkflowPlanResult.Rejected(
                    failureCode = WorkflowFailureCode.CAPABILITY_NOT_ACTIVE,
                    userMessage = "Capability '${summary.name}' is ${summary.status.name}; activate it before running."
                )
            }
            CapabilityStatus.ACTIVE -> Unit
        }

        if (!summary.isCompatibleWithDeviceSdk) {
            return WorkflowPlanResult.Rejected(
                failureCode = WorkflowFailureCode.CAPABILITY_INCOMPATIBLE,
                userMessage = "Capability '${summary.name}' requires a newer Android SDK."
            )
        }

        val manifest = summary.manifest
            ?: return WorkflowPlanResult.Rejected(
                failureCode = WorkflowFailureCode.CAPABILITY_NOT_FOUND,
                userMessage = "Manifest unavailable for '${summary.name}'."
            )

        val runId = UUID.randomUUID().toString()
        val parameterSpecs: List<ParameterSpec>
        val plannedSteps: List<PlannedStep>
        val totalTimeoutMs: Long
        val requiresConfirm: Boolean

        when (manifest) {
            is SkillManifest -> {
                parameterSpecs = manifest.inputSchema
                val args = linkedMapOf<String, ManifestScalarValue>()
                args.putAll(manifest.staticArguments)
                if (manifest.primaryToolId == AiReasonTool.TOOL_ID &&
                    manifest.taskInstructionTemplate.isNotEmpty()
                ) {
                    args["untrustedInstruction"] = ManifestScalarValue.Str(manifest.taskInstructionTemplate)
                }
                plannedSteps = listOf(
                    PlannedStep(
                        stepId = "step_skill",
                        toolId = manifest.primaryToolId,
                        dependsOn = emptyList(),
                        timeoutMs = manifest.timeoutMs.coerceIn(
                            CapabilityBounds.MIN_STEP_TIMEOUT_MS,
                            CapabilityBounds.MAX_STEP_TIMEOUT_MS
                        ),
                        arguments = args,
                        verify = manifest.verificationRule
                    )
                )
                totalTimeoutMs = manifest.timeoutMs.toLong()
                    .coerceIn(CapabilityBounds.MIN_TOTAL_TIMEOUT_MS.toLong(), CapabilityBounds.MAX_TOTAL_TIMEOUT_MS.toLong())
                requiresConfirm = true
            }
            is WorkflowManifest -> {
                if (manifest.steps.isEmpty() || manifest.steps.size > CapabilityBounds.MAX_WORKFLOW_STEPS) {
                    return WorkflowPlanResult.Rejected(
                        failureCode = WorkflowFailureCode.INPUT_VALIDATION_FAILED,
                        userMessage = "Workflow step count is outside valid bounds."
                    )
                }
                parameterSpecs = manifest.inputs
                plannedSteps = manifest.steps.map { step ->
                    PlannedStep(
                        stepId = step.stepId,
                        toolId = step.toolId,
                        dependsOn = step.dependsOn,
                        timeoutMs = step.timeoutMs.coerceIn(
                            CapabilityBounds.MIN_STEP_TIMEOUT_MS,
                            CapabilityBounds.MAX_STEP_TIMEOUT_MS
                        ),
                        arguments = step.arguments,
                        verify = step.verify
                    )
                }
                totalTimeoutMs = manifest.totalTimeoutMs.toLong()
                    .coerceIn(CapabilityBounds.MIN_TOTAL_TIMEOUT_MS.toLong(), CapabilityBounds.MAX_TOTAL_TIMEOUT_MS.toLong())
                requiresConfirm = true
            }
        }

        val resolvedInputs = resolveAndValidateInputs(parameterSpecs, rawInputs)
            ?: return WorkflowPlanResult.Rejected(
                failureCode = WorkflowFailureCode.INPUT_VALIDATION_FAILED,
                userMessage = "Required workflow inputs are missing or invalid."
            )

        for (step in plannedSteps) {
            if (toolRegistry.getTool(step.toolId) == null) {
                return WorkflowPlanResult.Rejected(
                    failureCode = WorkflowFailureCode.TOOL_UNAVAILABLE,
                    userMessage = "Required tool '${step.toolId}' is unavailable."
                )
            }
        }

        val cloudDisclosure = buildCloudDisclosureIfNeeded(summary, plannedSteps, resolvedInputs)

        return WorkflowPlanResult.Ready(
            WorkflowExecutionPlan(
                runId = runId,
                capability = summary,
                resolvedInputs = resolvedInputs,
                orderedSteps = plannedSteps,
                totalTimeoutMs = totalTimeoutMs,
                requiresUserConfirmation = requiresConfirm,
                cloudDisclosure = cloudDisclosure
            )
        )
    }

    private fun resolveAndValidateInputs(
        specs: List<ParameterSpec>,
        rawInputs: Map<String, String>
    ): Map<String, ManifestScalarValue>? {
        val allowedNames = specs.map { it.name }.toSet()
        for (providedKey in rawInputs.keys) {
            if (providedKey !in allowedNames) return null
        }

        val resolved = linkedMapOf<String, ManifestScalarValue>()
        for (spec in specs) {
            val raw = rawInputs[spec.name]
            if (raw == null) {
                val defaultVal = spec.defaultValue
                if (defaultVal != null) {
                    resolved[spec.name] = defaultVal
                } else if (spec.required) {
                    return null
                }
                continue
            }

            val parsed: ManifestScalarValue = when (spec.type) {
                ParameterType.STRING -> {
                    val trimmed = raw.trim()
                    val maxLen = spec.maxLength ?: CapabilityBounds.MAX_PARAM_TEXT_VALUE_CHARS
                    if (spec.required && trimmed.isEmpty()) return null
                    if (trimmed.length > maxLen) return null
                    ManifestScalarValue.Str(trimmed)
                }
                ParameterType.INT -> {
                    val intVal = raw.trim().toIntOrNull() ?: return null
                    ManifestScalarValue.IntVal(intVal)
                }
                ParameterType.BOOLEAN -> {
                    when (raw.trim().lowercase(Locale.US)) {
                        "true" -> ManifestScalarValue.BoolVal(true)
                        "false" -> ManifestScalarValue.BoolVal(false)
                        else -> return null
                    }
                }
            }
            resolved[spec.name] = parsed
        }
        return resolved
    }

    private fun buildCloudDisclosureIfNeeded(
        summary: CapabilitySummary,
        steps: List<PlannedStep>,
        resolvedInputs: Map<String, ManifestScalarValue>
    ): CloudTransferDisclosure? {
        val cloudSteps = steps.filter { toolRegistry.getTool(it.toolId)?.requiresCloudAi == true }
        if (cloudSteps.isEmpty()) return null

        val config = aiProviderManager.config.value
        val providerName = aiProviderManager.getActiveProviderDescriptor()?.displayName
            ?: config.activeProviderId.displayName

        val fieldsIncluded = linkedSetOf<String>()
        val promptPreviewBuilder = StringBuilder()

        for (step in cloudSteps) {
            val rawPrompt = (step.arguments["taskPrompt"] as? ManifestScalarValue.Str)?.value
                ?: (step.arguments["untrustedInstruction"] as? ManifestScalarValue.Str)?.value
                ?: ""

            if (rawPrompt.isNotEmpty()) {
                when (val refs = ImmutableSecurityKernel.extractAndValidateTemplateReferences(rawPrompt)) {
                    is ImmutableSecurityKernel.TemplateParseResult.Valid -> {
                        for (ref in refs.references) {
                            when (ref) {
                                is ImmutableSecurityKernel.TemplateRef.InputRef -> {
                                    fieldsIncluded.add("input:${ref.name}")
                                }
                                is ImmutableSecurityKernel.TemplateRef.StepOutputRef -> {
                                    if (ref.outputKey !in ImmutableSecurityKernel.CLOUD_PROHIBITED_CONTEXT_KEYS) {
                                        fieldsIncluded.add("${ref.stepId}.${ref.outputKey}")
                                    }
                                }
                            }
                        }
                    }
                    is ImmutableSecurityKernel.TemplateParseResult.Invalid -> Unit
                }
                if (promptPreviewBuilder.isNotEmpty()) promptPreviewBuilder.append(" | ")
                promptPreviewBuilder.append(rawPrompt.take(280))
            }
        }

        if (fieldsIncluded.isEmpty() && resolvedInputs.isNotEmpty()) {
            resolvedInputs.keys.forEach { fieldsIncluded.add("input:$it") }
        }

        return CloudTransferDisclosure(
            providerDisplayName = providerName,
            modelId = config.modelId,
            capabilityId = summary.id,
            stepIdsUsingCloud = cloudSteps.map { it.stepId },
            dataFieldsIncluded = fieldsIncluded.toList(),
            finalPromptPreview = promptPreviewBuilder.toString().ifBlank { "(Static task prompt)" },
            transferPurpose = "Execute AI reasoning step for '${summary.name}' (excludes API keys, logs, chat history, personal memory content, device model, and package name).",
            isSingleRunConsentOnly = true,
            includesPersonalMemory = false
        )
    }
}
