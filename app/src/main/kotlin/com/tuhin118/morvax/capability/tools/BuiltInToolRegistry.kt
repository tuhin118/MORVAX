package com.tuhin118.morvax.capability.tools

import com.tuhin118.morvax.capability.model.CapabilityBounds
import com.tuhin118.morvax.capability.model.ManifestScalarValue
import com.tuhin118.morvax.capability.model.ParameterType
import com.tuhin118.morvax.capability.model.WorkflowFailureCode
import com.tuhin118.morvax.capability.validation.ToolMetadataForValidation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class BuiltInToolRegistry(
    tools: List<BuiltInTool>
) {

    private val toolsById: Map<String, BuiltInTool> = tools.associateBy { it.toolId }

    fun getTool(toolId: String): BuiltInTool? = toolsById[toolId]

    fun getValidationMetadata(toolId: String): ToolMetadataForValidation? {
        return toolsById[toolId]?.metadataForValidation()
    }

    fun getAllToolIds(): List<String> = toolsById.keys.sorted()

    suspend fun executeToolSafely(
        toolId: String,
        arguments: Map<String, ManifestScalarValue>,
        context: ToolExecutionContext
    ): BuiltInToolResult {
        currentCoroutineContext().ensureActive()

        val tool = toolsById[toolId]
            ?: return BuiltInToolResult.Failure(
                failureCode = WorkflowFailureCode.TOOL_UNAVAILABLE,
                userMessage = "Built-in tool '$toolId' is not registered."
            )

        // Enforce strict input schema: reject unknown keys, missing required keys, and type/bound violations.
        val specByName = tool.inputSchema.associateBy { it.name }
        for (argKey in arguments.keys) {
            if (!specByName.containsKey(argKey)) {
                return BuiltInToolResult.Failure(
                    failureCode = WorkflowFailureCode.INPUT_VALIDATION_FAILED,
                    userMessage = "Unknown input '$argKey' for tool '$toolId'."
                )
            }
        }

        val normalizedArgs = linkedMapOf<String, ManifestScalarValue>()
        for (spec in tool.inputSchema) {
            val provided = arguments[spec.name] ?: spec.defaultValue
            if (provided == null) {
                if (spec.required) {
                    return BuiltInToolResult.Failure(
                        failureCode = WorkflowFailureCode.INPUT_VALIDATION_FAILED,
                        userMessage = "Missing required input '${spec.name}' for tool '$toolId'."
                    )
                }
                continue
            }

            when (spec.type) {
                ParameterType.STRING -> {
                    val str = (provided as? ManifestScalarValue.Str)?.value
                        ?: return BuiltInToolResult.Failure(
                            failureCode = WorkflowFailureCode.INPUT_VALIDATION_FAILED,
                            userMessage = "Input '${spec.name}' must be a string."
                        )
                    val maxLen = spec.maxLength ?: CapabilityBounds.MAX_TASK_INSTRUCTION_CHARS
                    if (str.length > maxLen) {
                        return BuiltInToolResult.Failure(
                            failureCode = WorkflowFailureCode.INPUT_VALIDATION_FAILED,
                            userMessage = "Input '${spec.name}' exceeds $maxLen characters."
                        )
                    }
                }
                ParameterType.INT -> {
                    if (provided !is ManifestScalarValue.IntVal) {
                        return BuiltInToolResult.Failure(
                            failureCode = WorkflowFailureCode.INPUT_VALIDATION_FAILED,
                            userMessage = "Input '${spec.name}' must be an integer."
                        )
                    }
                }
                ParameterType.BOOLEAN -> {
                    if (provided !is ManifestScalarValue.BoolVal) {
                        return BuiltInToolResult.Failure(
                            failureCode = WorkflowFailureCode.INPUT_VALIDATION_FAILED,
                            userMessage = "Input '${spec.name}' must be a boolean."
                        )
                    }
                }
            }
            normalizedArgs[spec.name] = provided
        }

        val result = tool.execute(normalizedArgs, context)
        currentCoroutineContext().ensureActive()

        if (result !is BuiltInToolResult.Success) {
            return result
        }

        // Enforce strict declared output schema & total output size cap.
        var totalOutputBytes = 0
        for ((outKey, outVal) in result.outputs) {
            if (outKey !in tool.outputKeys) {
                return BuiltInToolResult.Failure(
                    failureCode = WorkflowFailureCode.VERIFICATION_FAILED,
                    userMessage = "Tool '$toolId' emitted undeclared output key '$outKey'."
                )
            }
            val valueSize = when (outVal) {
                is ManifestScalarValue.Str -> outVal.value.toByteArray(Charsets.UTF_8).size
                is ManifestScalarValue.IntVal -> 16
                is ManifestScalarValue.BoolVal -> 8
            }
            totalOutputBytes += outKey.length + valueSize
            if (totalOutputBytes > tool.maxOutputBytes) {
                return BuiltInToolResult.Failure(
                    failureCode = WorkflowFailureCode.VERIFICATION_FAILED,
                    userMessage = "Tool '$toolId' output exceeded its maximum allowed size."
                )
            }
        }

        return result
    }
}
