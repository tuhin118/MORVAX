package com.tuhin118.morvax.ai.providers

import com.tuhin118.morvax.ai.contract.AiProvider
import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.ai.model.AiError
import com.tuhin118.morvax.ai.model.AiErrorType
import com.tuhin118.morvax.ai.model.AiMessage
import com.tuhin118.morvax.ai.model.AiProviderCapabilities
import com.tuhin118.morvax.ai.model.AiProviderConfig
import com.tuhin118.morvax.ai.model.AiProviderId
import com.tuhin118.morvax.ai.model.AiRequest
import com.tuhin118.morvax.ai.model.AiResult
import com.tuhin118.morvax.ai.model.AiRole
import com.tuhin118.morvax.ai.model.AiTokenUsage
import com.tuhin118.morvax.ai.model.AiUnifiedResponse
import com.tuhin118.morvax.ai.network.AiHttpClient
import com.tuhin118.morvax.ai.network.HttpPostOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.Locale

class GeminiProviderAdapter(
    private val httpClient: AiHttpClient
) : AiProvider {

    override val id: AiProviderId = AiProviderId.GEMINI

    override val capabilities: AiProviderCapabilities = AiProviderCapabilities(
        supportsJsonSchema = true,
        supportsSystemInstruction = true,
        maxContextMessages = AiBounds.MAX_CONTEXT_MESSAGES,
        maxOutputTokensLimit = AiBounds.MAX_OUTPUT_TOKENS
    )

    override fun isValidModelId(modelId: String): Boolean {
        val trimmed = modelId.trim()
        return AiBounds.MODEL_ID_REGEX.matches(trimmed)
    }

    override suspend fun generate(
        request: AiRequest,
        config: AiProviderConfig,
        apiKey: String
    ): AiResult {
        val normalizedModel = config.modelId.trim()
        if (!isValidModelId(normalizedModel)) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_MODEL_FORMAT,
                    userMessage = "Invalid Gemini model ID format.",
                    networkRequestDispatched = false
                )
            )
        }

        if (request.messages.isEmpty()) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_REQUEST,
                    userMessage = "Cannot send an empty message list to Gemini.",
                    networkRequestDispatched = false
                )
            )
        }

        val latestUserMessage = request.messages.lastOrNull { it.role == AiRole.USER }
        if (latestUserMessage == null || latestUserMessage.content.isBlank()) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_REQUEST,
                    userMessage = "A non-empty user message is required.",
                    networkRequestDispatched = false
                )
            )
        }

        if (latestUserMessage.content.length > AiBounds.MAX_USER_INPUT_CHARS) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_REQUEST,
                    userMessage = "User message exceeds the ${AiBounds.MAX_USER_INPUT_CHARS} character limit.",
                    networkRequestDispatched = false
                )
            )
        }

        val requestPayloadJson = withContext(Dispatchers.IO) {
            try {
                buildRequestBody(request)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: JSONException) {
                null
            }
        } ?: return AiResult.Failure(
            AiError(
                type = AiErrorType.INVALID_REQUEST,
                userMessage = "Failed to build structured Gemini request payload.",
                networkRequestDispatched = false
            )
        )

        val endpointUrl = "$BASE_URL/models/$normalizedModel:generateContent"
        val headers = mapOf(API_KEY_HEADER to apiKey)

        return when (
            val outcome = httpClient.postJson(
                endpointUrl = endpointUrl,
                headers = headers,
                jsonBody = requestPayloadJson,
                connectTimeoutMs = config.connectTimeoutMs,
                readTimeoutMs = config.readTimeoutMs,
                maxResponseBytes = AiBounds.MAX_RESPONSE_BYTES
            )
        ) {
            is HttpPostOutcome.Success -> {
                withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    parseSuccessBody(outcome.body, normalizedModel)
                }
            }
            is HttpPostOutcome.HttpError -> {
                withContext(Dispatchers.IO) {
                    currentCoroutineContext().ensureActive()
                    AiResult.Failure(classifyHttpError(outcome.statusCode, outcome.body))
                }
            }
            is HttpPostOutcome.TransportFailure -> {
                AiResult.Failure(
                    AiError(
                        type = outcome.errorType,
                        userMessage = outcome.userMessage,
                        networkRequestDispatched = outcome.networkRequestDispatched
                    )
                )
            }
        }
    }

    private fun buildRequestBody(request: AiRequest): String {
        val root = JSONObject()

        if (request.systemInstruction.isNotBlank()) {
            val sysParts = JSONArray().put(JSONObject().put("text", request.systemInstruction))
            root.put("system_instruction", JSONObject().put("parts", sysParts))
        }

        val boundedMessages = enforceContextBounds(request.messages)
        val contentsArray = JSONArray()
        for (msg in boundedMessages) {
            val roleName = when (msg.role) {
                AiRole.USER -> "user"
                AiRole.MODEL -> "model"
            }
            val partsArray = JSONArray().put(JSONObject().put("text", msg.content))
            contentsArray.put(
                JSONObject()
                    .put("role", roleName)
                    .put("parts", partsArray)
            )
        }
        root.put("contents", contentsArray)

        val clampedTokens = request.maxOutputTokens.coerceIn(
            AiBounds.MIN_OUTPUT_TOKENS,
            AiBounds.MAX_OUTPUT_TOKENS
        )
        val generationConfig = JSONObject()
            .put("temperature", request.temperature.coerceIn(0.0f, 1.0f).toDouble())
            .put("maxOutputTokens", clampedTokens)

        if (!request.responseMimeType.isNullOrBlank()) {
            generationConfig.put("responseMimeType", request.responseMimeType)
        }
        if (!request.responseSchemaJson.isNullOrBlank()) {
            generationConfig.put("responseSchema", JSONObject(request.responseSchemaJson))
        }
        root.put("generationConfig", generationConfig)

        return root.toString()
    }

    private fun enforceContextBounds(messages: List<AiMessage>): List<AiMessage> {
        val recent = messages.takeLast(AiBounds.MAX_CONTEXT_MESSAGES)
        val selected = mutableListOf<AiMessage>()
        var charBudget = AiBounds.MAX_CONTEXT_TOTAL_CHARS

        for (i in recent.indices.reversed()) {
            val msg = recent[i]
            val content = msg.content
            if (content.isBlank()) continue
            if (content.length > charBudget) {
                break
            }
            selected.add(msg)
            charBudget -= content.length
            if (charBudget <= 0) break
        }
        return selected.reversed()
    }

    private fun parseSuccessBody(body: String, modelId: String): AiResult {
        val root = try {
            JSONObject(body)
        } catch (_: JSONException) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_RESPONSE,
                    httpStatusCode = 200,
                    userMessage = "Gemini returned invalid JSON response."
                )
            )
        }

        val promptFeedback = root.optJSONObject("promptFeedback")
        val blockReason = promptFeedback?.optString("blockReason", "")?.trim().orEmpty()
        if (blockReason.isNotEmpty()) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.CONTENT_BLOCKED,
                    httpStatusCode = 200,
                    userMessage = "Request was blocked by Gemini content policy."
                )
            )
        }

        val candidates = root.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_RESPONSE,
                    httpStatusCode = 200,
                    userMessage = "Gemini returned no response candidates."
                )
            )
        }

        val firstCandidate = candidates.optJSONObject(0)
            ?: return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_RESPONSE,
                    httpStatusCode = 200,
                    userMessage = "Gemini candidate payload is invalid."
                )
            )

        val finishReason = firstCandidate.optString("finishReason", "").trim().ifEmpty { null }
        val finishUpper = finishReason?.uppercase(Locale.US)
        if (finishUpper != null && finishUpper in BLOCKED_FINISH_REASONS) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.CONTENT_BLOCKED,
                    httpStatusCode = 200,
                    userMessage = "Response was blocked by Gemini safety or content filters."
                )
            )
        }

        if (finishUpper == FINISH_REASON_MAX_TOKENS) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_RESPONSE,
                    httpStatusCode = 200,
                    userMessage = "Gemini response was truncated by the output token limit before completion."
                )
            )
        }

        val contentObj = firstCandidate.optJSONObject("content")
        val partsArray = contentObj?.optJSONArray("parts")
        if (partsArray == null || partsArray.length() == 0) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_RESPONSE,
                    httpStatusCode = 200,
                    userMessage = "Gemini candidate contained no content parts."
                )
            )
        }

        val textBuilder = StringBuilder()
        for (i in 0 until partsArray.length()) {
            val part = partsArray.optJSONObject(i) ?: continue
            val textChunk = part.optString("text", "")
            if (textChunk.isNotEmpty()) {
                textBuilder.append(textChunk)
            }
        }

        val combinedText = textBuilder.toString()
        if (combinedText.isBlank()) {
            return AiResult.Failure(
                AiError(
                    type = AiErrorType.INVALID_RESPONSE,
                    httpStatusCode = 200,
                    userMessage = "Gemini returned an empty text payload."
                )
            )
        }

        val usageObj = root.optJSONObject("usageMetadata")
        val usage = if (usageObj != null) {
            AiTokenUsage(
                promptTokens = if (usageObj.has("promptTokenCount")) usageObj.optInt("promptTokenCount") else null,
                outputTokens = if (usageObj.has("candidatesTokenCount")) usageObj.optInt("candidatesTokenCount") else null,
                totalTokens = if (usageObj.has("totalTokenCount")) usageObj.optInt("totalTokenCount") else null
            )
        } else {
            null
        }

        return AiResult.Success(
            AiUnifiedResponse(
                providerId = id,
                modelId = modelId,
                rawText = combinedText,
                finishReason = finishReason,
                usage = usage
            )
        )
    }

    private fun classifyHttpError(statusCode: Int, rawErrorBody: String): AiError {
        val parsed = extractSafeGoogleErrorInfo(rawErrorBody)
        val reasons = parsed.reasons
        val msgUpper = parsed.messageUpper

        return when (statusCode) {
            400 -> {
                when {
                    "API_KEY_INVALID" in reasons || "API_KEY_INVALID" in msgUpper || "API KEY NOT VALID" in msgUpper -> {
                        AiError(
                            type = AiErrorType.INVALID_API_KEY,
                            httpStatusCode = statusCode,
                            userMessage = "Gemini rejected the API key as invalid (400)."
                        )
                    }
                    "MODEL" in msgUpper && ("NOT FOUND" in msgUpper || "NOT SUPPORTED" in msgUpper || "INVALID" in msgUpper) -> {
                        AiError(
                            type = AiErrorType.UNSUPPORTED_MODEL,
                            httpStatusCode = statusCode,
                            userMessage = "Selected Gemini model is invalid or unsupported (400)."
                        )
                    }
                    else -> {
                        AiError(
                            type = AiErrorType.INVALID_REQUEST,
                            httpStatusCode = statusCode,
                            userMessage = "Gemini rejected the request parameters (400)."
                        )
                    }
                }
            }
            401 -> {
                AiError(
                    type = AiErrorType.UNAUTHENTICATED,
                    httpStatusCode = statusCode,
                    userMessage = "Authentication failed (401): Missing or unauthenticated credentials."
                )
            }
            403 -> {
                when {
                    reasons.any { it in KEY_RESTRICTION_REASONS } ||
                        "API_KEY_ANDROID_APP_BLOCKED" in msgUpper ||
                        "API_KEY_HTTP_REFERRER_BLOCKED" in msgUpper ||
                        "API_KEY_IP_ADDRESS_BLOCKED" in msgUpper ||
                        "API_KEY_SERVICE_BLOCKED" in msgUpper ||
                        "RESTRICT" in msgUpper -> {
                        AiError(
                            type = AiErrorType.API_KEY_RESTRICTED,
                            httpStatusCode = statusCode,
                            userMessage = "API key restriction (403): Key is restricted for this app or API."
                        )
                    }
                    "SERVICE_DISABLED" in reasons ||
                        "SERVICE_DISABLED" in msgUpper ||
                        "HAS NOT BEEN USED" in msgUpper ||
                        "IS DISABLED" in msgUpper -> {
                        AiError(
                            type = AiErrorType.PROJECT_PERMISSION_DENIED,
                            httpStatusCode = statusCode,
                            userMessage = "Project permission error (403): Gemini API is not enabled on this key's project."
                        )
                    }
                    "API_KEY_INVALID" in reasons -> {
                        AiError(
                            type = AiErrorType.INVALID_API_KEY,
                            httpStatusCode = statusCode,
                            userMessage = "Gemini rejected the API key (403)."
                        )
                    }
                    else -> {
                        AiError(
                            type = AiErrorType.PERMISSION_DENIED,
                            httpStatusCode = statusCode,
                            userMessage = "Access denied by Gemini API (403): Check project permissions or region availability."
                        )
                    }
                }
            }
            404 -> {
                AiError(
                    type = AiErrorType.UNSUPPORTED_MODEL,
                    httpStatusCode = statusCode,
                    userMessage = "Selected Gemini model was not found or is unavailable (404)."
                )
            }
            429 -> {
                classify429Error(statusCode, reasons, msgUpper)
            }
            500, 502, 503, 504 -> {
                AiError(
                    type = AiErrorType.SERVER_UNAVAILABLE,
                    httpStatusCode = statusCode,
                    userMessage = "Gemini service is temporarily unavailable (HTTP $statusCode)."
                )
            }
            else -> {
                AiError(
                    type = AiErrorType.UNKNOWN,
                    httpStatusCode = statusCode,
                    userMessage = "Gemini API returned unexpected error (HTTP $statusCode)."
                )
            }
        }
    }

    private fun classify429Error(
        statusCode: Int,
        reasons: Set<String>,
        msgUpper: String
    ): AiError {
        val rateLimitConfirmed =
            reasons.any { it in RATE_LIMIT_REASONS } ||
                "RATE_LIMIT_EXCEEDED" in msgUpper ||
                "RATE LIMIT" in msgUpper ||
                "PER MINUTE" in msgUpper ||
                "RPM" in msgUpper ||
                "TPM" in msgUpper ||
                "TOO MANY REQUESTS" in msgUpper

        val quotaConfirmed =
            reasons.any { it in QUOTA_EXHAUSTED_REASONS } ||
                "QUOTA_EXCEEDED" in msgUpper ||
                "QUOTA" in msgUpper ||
                "FREE TIER" in msgUpper ||
                "DAILY" in msgUpper ||
                "BILLING" in msgUpper

        return when {
            rateLimitConfirmed && !quotaConfirmed -> {
                AiError(
                    type = AiErrorType.RATE_LIMIT,
                    httpStatusCode = statusCode,
                    userMessage = "Gemini rate limit reached (429). Please wait before sending a new request."
                )
            }
            quotaConfirmed && !rateLimitConfirmed -> {
                AiError(
                    type = AiErrorType.QUOTA_EXHAUSTED,
                    httpStatusCode = statusCode,
                    userMessage = "Gemini API quota has been exhausted (429). Your message remains saved locally."
                )
            }
            else -> {
                AiError(
                    type = AiErrorType.RATE_LIMIT_OR_QUOTA,
                    httpStatusCode = statusCode,
                    userMessage = "Gemini rate limit or API quota exceeded (429)."
                )
            }
        }
    }

    private fun extractSafeGoogleErrorInfo(rawBody: String): ParsedGoogleError {
        if (rawBody.isBlank()) {
            return ParsedGoogleError(reasons = emptySet(), messageUpper = "")
        }
        return try {
            val root = JSONObject(rawBody)
            val errObj = root.optJSONObject("error") ?: root
            val messageUpper = errObj.optString("message", "").uppercase(Locale.US)
            val reasons = mutableSetOf<String>()

            val details = errObj.optJSONArray("details")
            if (details != null) {
                for (i in 0 until details.length()) {
                    val item = details.optJSONObject(i) ?: continue
                    val reason = item.optString("reason", "").trim().uppercase(Locale.US)
                    if (reason.isNotEmpty()) {
                        reasons.add(reason)
                    }
                }
            }
            ParsedGoogleError(
                reasons = reasons,
                messageUpper = messageUpper
            )
        } catch (_: JSONException) {
            ParsedGoogleError(reasons = emptySet(), messageUpper = "")
        }
    }

    private data class ParsedGoogleError(
        val reasons: Set<String>,
        val messageUpper: String
    )

    companion object {
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        private const val API_KEY_HEADER = "x-goog-api-key"
        private const val FINISH_REASON_MAX_TOKENS = "MAX_TOKENS"

        private val BLOCKED_FINISH_REASONS = setOf(
            "SAFETY",
            "RECITATION",
            "BLOCKLIST",
            "PROHIBITED_CONTENT",
            "SPII",
            "IMAGE_SAFETY"
        )

        private val KEY_RESTRICTION_REASONS = setOf(
            "API_KEY_ANDROID_APP_BLOCKED",
            "API_KEY_SERVICE_BLOCKED",
            "API_KEY_HTTP_REFERRER_BLOCKED",
            "API_KEY_IP_ADDRESS_BLOCKED"
        )

        private val RATE_LIMIT_REASONS = setOf(
            "RATE_LIMIT_EXCEEDED",
            "USER_RATE_LIMIT_EXCEEDED"
        )

        private val QUOTA_EXHAUSTED_REASONS = setOf(
            "QUOTA_EXCEEDED",
            "DAILY_LIMIT_EXCEEDED"
        )
    }
}
