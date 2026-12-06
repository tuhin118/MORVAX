package com.tuhin118.morvax.intent.validator

import com.tuhin118.morvax.ai.model.AiProviderId
import com.tuhin118.morvax.intent.model.IntentAnalysisResult
import com.tuhin118.morvax.intent.model.IntentBounds
import com.tuhin118.morvax.intent.model.IntentType
import org.json.JSONException
import org.json.JSONObject
import java.util.Locale

sealed interface ValidationOutcome {
    data class Valid(val result: IntentAnalysisResult) : ValidationOutcome
    data class Invalid(val reason: String) : ValidationOutcome
}

class IntentResponseValidator {

    fun validate(
        rawJsonText: String,
        originalInput: String,
        providerId: AiProviderId,
        modelId: String
    ): ValidationOutcome {
        val cleanedJson = stripOptionalMarkdownFence(rawJsonText.trim())
        if (!cleanedJson.startsWith("{") || !cleanedJson.endsWith("}")) {
            return ValidationOutcome.Invalid("AI response is not a valid JSON object.")
        }

        val root = try {
            JSONObject(cleanedJson)
        } catch (_: JSONException) {
            return ValidationOutcome.Invalid("AI response contained malformed JSON.")
        }

        // A. Required fields check: all 6 schema keys must exist in the JSON object.
        for (field in REQUIRED_SCHEMA_FIELDS) {
            if (!root.has(field)) {
                return ValidationOutcome.Invalid("Missing required schema field: $field.")
            }
        }

        // B. Strict type validation for each of the 6 fields.
        val rawIntentObj = root.opt(FIELD_INTENT_TYPE)
        if (rawIntentObj !is String) {
            return ValidationOutcome.Invalid("Field intentType must be a JSON string.")
        }
        val intentToken = rawIntentObj.trim()
        if (intentToken.isEmpty()) {
            return ValidationOutcome.Invalid("Field intentType must not be blank.")
        }

        val rawConfidenceObj = root.opt(FIELD_CONFIDENCE)
        if (rawConfidenceObj !is Number) {
            return ValidationOutcome.Invalid("Field confidence must be a JSON number.")
        }
        val confidenceDouble = rawConfidenceObj.toDouble()
        if (confidenceDouble.isNaN() || confidenceDouble.isInfinite()) {
            return ValidationOutcome.Invalid("Field confidence must be a finite number.")
        }
        val clampedConfidence = confidenceDouble.toFloat().coerceIn(
            IntentBounds.MIN_CONFIDENCE,
            IntentBounds.MAX_CONFIDENCE
        )

        val rawGoalObj = root.opt(FIELD_INTERPRETED_GOAL)
        if (rawGoalObj !is String) {
            return ValidationOutcome.Invalid("Field interpretedGoal must be a JSON string.")
        }
        val trimmedGoal = rawGoalObj.trim()
        if (trimmedGoal.isEmpty()) {
            return ValidationOutcome.Invalid("Field interpretedGoal must not be empty.")
        }
        if (trimmedGoal.length > IntentBounds.MAX_INTERPRETED_GOAL_CHARS) {
            return ValidationOutcome.Invalid(
                "Field interpretedGoal exceeds the ${IntentBounds.MAX_INTERPRETED_GOAL_CHARS} character limit."
            )
        }

        val rawRequiresClarification = root.opt(FIELD_REQUIRES_CLARIFICATION)
        if (rawRequiresClarification !is Boolean) {
            return ValidationOutcome.Invalid("Field requiresClarification must be a JSON boolean.")
        }

        val rawClarificationPrompt = root.opt(FIELD_CLARIFICATION_PROMPT)
        if (rawClarificationPrompt !== JSONObject.NULL && rawClarificationPrompt !is String) {
            return ValidationOutcome.Invalid("Field clarificationPrompt must be a string or null.")
        }
        val parsedClarificationPrompt = if (rawClarificationPrompt is String) {
            rawClarificationPrompt.trim().ifEmpty { null }
        } else {
            null
        }

        val rawAssistantReply = root.opt(FIELD_ASSISTANT_REPLY)
        if (rawAssistantReply !== JSONObject.NULL && rawAssistantReply !is String) {
            return ValidationOutcome.Invalid("Field assistantReply must be a string or null.")
        }
        val parsedAssistantReply = if (rawAssistantReply is String) {
            rawAssistantReply.trim().ifEmpty { null }
        } else {
            null
        }

        // D. Unknown intentType maps safely to UNKNOWN and requires clarification.
        val resolvedIntent = parseIntentTypeOrUnknown(intentToken)
        val isUnknownFallback = resolvedIntent == IntentType.UNKNOWN
        val effectiveRequiresClarification = rawRequiresClarification || isUnknownFallback

        // E & Action Restriction Enforcement:
        // - Phase 2 NEVER executes system actions; strip any assistantReply on ACTION_REQUEST
        //   so an unexecuted action is never presented as completed.
        // - If ACTION_REQUEST also needs clarification, preserve intentType = ACTION_REQUEST
        //   and ensure a valid clarificationPrompt is present.
        val finalClarificationPrompt: String?
        val finalAssistantReply: String?

        when {
            resolvedIntent == IntentType.ACTION_REQUEST -> {
                finalAssistantReply = null
                finalClarificationPrompt = if (effectiveRequiresClarification) {
                    parsedClarificationPrompt ?: IntentBounds.DEFAULT_ACTION_CLARIFICATION_PROMPT
                } else {
                    null
                }
            }
            effectiveRequiresClarification -> {
                finalClarificationPrompt =
                    parsedClarificationPrompt ?: IntentBounds.DEFAULT_CLARIFICATION_PROMPT
                finalAssistantReply = null
            }
            else -> {
                // C. Normal non-action response with no clarification must provide a non-empty reply.
                if (parsedAssistantReply == null) {
                    return ValidationOutcome.Invalid(
                        "Normal non-action response must contain a non-empty assistantReply."
                    )
                }
                finalClarificationPrompt = null
                finalAssistantReply = parsedAssistantReply
            }
        }

        return ValidationOutcome.Valid(
            IntentAnalysisResult(
                intentType = resolvedIntent,
                confidence = clampedConfidence,
                originalInput = originalInput,
                interpretedGoal = trimmedGoal,
                requiresClarification = effectiveRequiresClarification,
                clarificationPrompt = finalClarificationPrompt,
                assistantReply = finalAssistantReply,
                providerId = providerId,
                modelId = modelId,
                isAdvisoryConfidenceOnly = true
            )
        )
    }

    private fun parseIntentTypeOrUnknown(token: String): IntentType {
        return when (token.uppercase(Locale.US)) {
            "QUESTION" -> IntentType.QUESTION
            "INFORMATION_REQUEST" -> IntentType.INFORMATION_REQUEST
            "ACTION_REQUEST" -> IntentType.ACTION_REQUEST
            "CONVERSATION" -> IntentType.CONVERSATION
            "UNKNOWN" -> IntentType.UNKNOWN
            else -> IntentType.UNKNOWN
        }
    }

    private fun stripOptionalMarkdownFence(text: String): String {
        if (!text.startsWith("```")) return text
        val firstNewline = text.indexOf('\n')
        if (firstNewline == -1) return text
        val closingFence = text.lastIndexOf("```")
        if (closingFence <= firstNewline) return text
        return text.substring(firstNewline + 1, closingFence).trim()
    }

    companion object {
        private const val FIELD_INTENT_TYPE = "intentType"
        private const val FIELD_CONFIDENCE = "confidence"
        private const val FIELD_INTERPRETED_GOAL = "interpretedGoal"
        private const val FIELD_REQUIRES_CLARIFICATION = "requiresClarification"
        private const val FIELD_CLARIFICATION_PROMPT = "clarificationPrompt"
        private const val FIELD_ASSISTANT_REPLY = "assistantReply"

        private val REQUIRED_SCHEMA_FIELDS = arrayOf(
            FIELD_INTENT_TYPE,
            FIELD_CONFIDENCE,
            FIELD_INTERPRETED_GOAL,
            FIELD_REQUIRES_CLARIFICATION,
            FIELD_CLARIFICATION_PROMPT,
            FIELD_ASSISTANT_REPLY
        )
    }
}