package com.tuhin118.morvax.intent.engine

import com.tuhin118.morvax.ai.manager.AiProviderManager
import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.ai.model.AiError
import com.tuhin118.morvax.ai.model.AiErrorType
import com.tuhin118.morvax.ai.model.AiMessage
import com.tuhin118.morvax.ai.model.AiRequest
import com.tuhin118.morvax.ai.model.AiResult
import com.tuhin118.morvax.ai.model.AiRole
import com.tuhin118.morvax.intent.model.IntentEngineResult
import com.tuhin118.morvax.intent.validator.IntentResponseValidator
import com.tuhin118.morvax.intent.validator.ValidationOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class IntentUnderstandingEngine(
    private val aiProviderManager: AiProviderManager,
    private val responseValidator: IntentResponseValidator
) {

    suspend fun analyze(
        userInput: String,
        conversationHistory: List<AiMessage> = emptyList()
    ): IntentEngineResult {
        currentCoroutineContext().ensureActive()

        // Validate original raw input length BEFORE trimming.
        if (userInput.length > AiBounds.MAX_USER_INPUT_CHARS) {
            return IntentEngineResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_REQUEST,
                    userMessage = "User input exceeds the ${AiBounds.MAX_USER_INPUT_CHARS} character limit."
                )
            )
        }

        val trimmedInput = userInput.trim()
        if (trimmedInput.isEmpty()) {
            return IntentEngineResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_REQUEST,
                    userMessage = "Input message cannot be empty."
                )
            )
        }

        val messagesForRequest = buildList(conversationHistory.size + 1) {
            for (msg in conversationHistory) {
                if (msg.content.isNotBlank()) {
                    add(msg)
                }
            }
            add(AiMessage(role = AiRole.USER, content = trimmedInput))
        }

        val currentTokensLimit = aiProviderManager.config.value.maxOutputTokens.coerceIn(
            AiBounds.MIN_OUTPUT_TOKENS,
            AiBounds.MAX_OUTPUT_TOKENS
        )

        val request = AiRequest(
            systemInstruction = SYSTEM_INSTRUCTION,
            messages = messagesForRequest,
            responseMimeType = JSON_MIME_TYPE,
            responseSchemaJson = STRUCTURED_RESPONSE_SCHEMA_JSON,
            temperature = INTENT_TEMPERATURE,
            maxOutputTokens = currentTokensLimit
        )

        // Single-request pipeline: exactly one AI API call per user message; no automatic retries.
        return when (val aiResult = aiProviderManager.generate(request)) {
            is AiResult.Failure -> {
                IntentEngineResult.Failure(aiResult.error)
            }
            is AiResult.Success -> {
                withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    val response = aiResult.response
                    when (
                        val validation = responseValidator.validate(
                            rawJsonText = response.rawText,
                            originalInput = trimmedInput,
                            providerId = response.providerId,
                            modelId = response.modelId
                        )
                    ) {
                        is ValidationOutcome.Valid -> {
                            IntentEngineResult.Success(validation.result)
                        }
                        is ValidationOutcome.Invalid -> {
                            IntentEngineResult.Failure(
                                AiError(
                                    type = AiErrorType.INVALID_RESPONSE,
                                    httpStatusCode = 200,
                                    userMessage = validation.reason
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val JSON_MIME_TYPE = "application/json"
        private const val INTENT_TEMPERATURE = 0.1f

        private const val SYSTEM_INSTRUCTION =
            "You are MORVAX, a calm, intelligent, confident, and helpful Android AI assistant. " +
                "Analyze the user's latest message in context (English or Bengali) and respond strictly as a single JSON object matching the provided schema. " +
                "Classify intentType using ONLY one of: " +
                "QUESTION (user asks a question or requests an explanation), " +
                "INFORMATION_REQUEST (user asks for facts, research, or a summary), " +
                "ACTION_REQUEST (user asks to perform a phone, app, setting, file, or system action), " +
                "CONVERSATION (greeting, casual chat, acknowledgment, or conversational follow-up), " +
                "UNKNOWN (intent is unclear, incomplete, or unintelligible). " +
                "Rules: " +
                "1) Preserve the exact meaning of the user's request in interpretedGoal (concise, max 500 characters) without inventing extra goals. " +
                "2) Set confidence to an approximate heuristic score from 0.0 to 1.0. " +
                "3) If the request is ambiguous or lacks essential details, set requiresClarification=true and provide a brief clarificationPrompt in the user's language, with assistantReply=null. " +
                "4) For ACTION_REQUEST: NEVER execute or claim to execute any phone control, Shizuku, ADB, shell, or hardware action. Always set assistantReply=null. If details are missing, set requiresClarification=true and ask via clarificationPrompt; otherwise set requiresClarification=false and clarificationPrompt=null. " +
                "5) For QUESTION, INFORMATION_REQUEST, or CONVERSATION when requiresClarification=false: set clarificationPrompt=null and provide a clear, accurate, concise assistantReply in the user's language."

        private const val STRUCTURED_RESPONSE_SCHEMA_JSON = """
            {
              "type": "OBJECT",
              "required": [
                "intentType",
                "confidence",
                "interpretedGoal",
                "requiresClarification",
                "clarificationPrompt",
                "assistantReply"
              ],
              "properties": {
                "intentType": {
                  "type": "STRING",
                  "enum": [
                    "QUESTION",
                    "INFORMATION_REQUEST",
                    "ACTION_REQUEST",
                    "CONVERSATION",
                    "UNKNOWN"
                  ]
                },
                "confidence": {
                  "type": "NUMBER"
                },
                "interpretedGoal": {
                  "type": "STRING"
                },
                "requiresClarification": {
                  "type": "BOOLEAN"
                },
                "clarificationPrompt": {
                  "type": "STRING",
                  "nullable": true
                },
                "assistantReply": {
                  "type": "STRING",
                  "nullable": true
                }
              }
            }
        """
    }
}