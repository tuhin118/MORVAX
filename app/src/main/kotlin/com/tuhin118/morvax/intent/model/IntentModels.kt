package com.tuhin118.morvax.intent.model

import com.tuhin118.morvax.ai.model.AiError
import com.tuhin118.morvax.ai.model.AiProviderId

object IntentBounds {
    const val MAX_INTERPRETED_GOAL_CHARS = 500
    const val MIN_CONFIDENCE = 0.0f
    const val MAX_CONFIDENCE = 1.0f
    const val DEFAULT_CLARIFICATION_PROMPT =
        "Your request is unclear. Could you provide a few more details?"
    const val DEFAULT_ACTION_CLARIFICATION_PROMPT =
        "I detected an action request, but some details are unclear. Could you clarify what you want me to target?"
}

enum class IntentType {
    QUESTION,
    INFORMATION_REQUEST,
    ACTION_REQUEST,
    CONVERSATION,
    UNKNOWN
}

/**
 * Validated structured output from the single-request intent & response pipeline.
 *
 * Note: [confidence] is an approximate model-reported score clamped to [0.0, 1.0].
 * It is NOT a calibrated probability and must NEVER be used as the sole authorization
 * basis for future system actions.
 */
data class IntentAnalysisResult(
    val intentType: IntentType,
    val confidence: Float,
    val originalInput: String,
    val interpretedGoal: String,
    val requiresClarification: Boolean,
    val clarificationPrompt: String?,
    val assistantReply: String?,
    val providerId: AiProviderId,
    val modelId: String,
    val isAdvisoryConfidenceOnly: Boolean = true
)

sealed interface IntentEngineResult {
    data class Success(val analysis: IntentAnalysisResult) : IntentEngineResult
    data class Failure(val error: AiError) : IntentEngineResult
}
