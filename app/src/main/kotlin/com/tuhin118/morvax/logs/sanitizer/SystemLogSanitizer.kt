package com.tuhin118.morvax.logs.sanitizer

import com.tuhin118.morvax.logs.model.LogMetadataKey
import com.tuhin118.morvax.logs.model.LogScalar
import com.tuhin118.morvax.logs.model.PendingSystemLog
import com.tuhin118.morvax.logs.model.SystemLogEventCode
import com.tuhin118.morvax.logs.model.SystemLogSeverity
import com.tuhin118.morvax.logs.model.SystemLogSource
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID

sealed interface LogSanitizeResult {
    data class Accepted(val entry: PendingSystemLog) : LogSanitizeResult
    data class Rejected(val reason: String) : LogSanitizeResult
}

class SystemLogSanitizer {

    fun sanitize(
        eventCode: SystemLogEventCode,
        source: SystemLogSource,
        metadata: Map<LogMetadataKey, LogScalar>,
        severityOverride: SystemLogSeverity? = null,
        timestampMs: Long = System.currentTimeMillis(),
        clearEpoch: Long = 0L
    ): LogSanitizeResult {
        if (source.moduleId !in ALLOWED_SOURCES) {
            return LogSanitizeResult.Rejected("Unlisted event source.")
        }
        if (source.moduleId.length > MAX_SOURCE_CHARS) {
            return LogSanitizeResult.Rejected("Event source exceeds length bound.")
        }

        val description = eventCode.staticDescription.trim()
        if (description.isEmpty() || description.length > MAX_DESCRIPTION_CHARS) {
            return LogSanitizeResult.Rejected("Static description violates bounds.")
        }
        if (containsSensitivePattern(description)) {
            return LogSanitizeResult.Rejected("Description matched prohibited pattern.")
        }

        if (metadata.size > MAX_METADATA_PAIRS) {
            return LogSanitizeResult.Rejected("Metadata pair count exceeded maximum of $MAX_METADATA_PAIRS.")
        }

        val serializedJson = if (metadata.isEmpty()) {
            null
        } else {
            val jsonObj = JSONObject()
            for ((key, scalar) in metadata) {
                if (!KEY_FORMAT_REGEX.matches(key.keyName)) {
                    return LogSanitizeResult.Rejected("Invalid metadata key format.")
                }
                when (scalar) {
                    is LogScalar.Text -> {
                        val cleaned = stripControlChars(scalar.value).trim()
                        if (cleaned.isEmpty() || cleaned.length > MAX_SCALAR_TEXT_CHARS) {
                            return LogSanitizeResult.Rejected("Scalar text metadata out of bounds.")
                        }
                        if (containsSensitivePattern(cleaned)) {
                            return LogSanitizeResult.Rejected("Scalar metadata matched sensitive pattern.")
                        }
                        try {
                            jsonObj.put(key.keyName, cleaned)
                        } catch (_: JSONException) {
                            return LogSanitizeResult.Rejected("Failed to serialize metadata text.")
                        }
                    }
                    is LogScalar.IntVal -> jsonObj.putSafe(key.keyName, scalar.value)
                        ?: return LogSanitizeResult.Rejected("Failed to serialize int metadata.")
                    is LogScalar.LongVal -> jsonObj.putSafe(key.keyName, scalar.value)
                        ?: return LogSanitizeResult.Rejected("Failed to serialize long metadata.")
                    is LogScalar.DoubleVal -> {
                        if (scalar.value.isNaN() || scalar.value.isInfinite()) {
                            return LogSanitizeResult.Rejected("Non-finite double metadata rejected.")
                        }
                        jsonObj.putSafe(key.keyName, scalar.value)
                            ?: return LogSanitizeResult.Rejected("Failed to serialize double metadata.")
                    }
                    is LogScalar.BoolVal -> jsonObj.putSafe(key.keyName, scalar.value)
                        ?: return LogSanitizeResult.Rejected("Failed to serialize boolean metadata.")
                }
            }

            val serialized = jsonObj.toString()
            if (serialized.length > MAX_METADATA_JSON_CHARS) {
                return LogSanitizeResult.Rejected("Serialized metadata exceeds $MAX_METADATA_JSON_CHARS characters.")
            }
            serialized
        }

        val resolvedSeverity = severityOverride ?: eventCode.defaultSeverity

        return LogSanitizeResult.Accepted(
            PendingSystemLog(
                eventUuid = UUID.randomUUID().toString(),
                timestampMs = timestampMs,
                category = eventCode.category,
                severity = resolvedSeverity,
                eventSource = source.moduleId,
                eventCode = eventCode.code,
                shortDescription = description,
                safeMetadataJson = serializedJson,
                clearEpoch = clearEpoch
            )
        )
    }

    private fun JSONObject.putSafe(key: String, value: Any): JSONObject? {
        return try {
            put(key, value)
        } catch (_: JSONException) {
            null
        }
    }

    private fun stripControlChars(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            if (ch == '\r' || ch == '\n' || ch == '\t' || ch < '\u0020' || ch == '\u007F') {
                sb.append(' ')
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun containsSensitivePattern(text: String): Boolean {
        for (pattern in SENSITIVE_PATTERNS) {
            if (pattern.containsMatchIn(text)) {
                return true
            }
        }
        return false
    }

    companion object {
        const val MAX_METADATA_PAIRS = 8
        const val MAX_METADATA_JSON_CHARS = 512
        private const val MAX_SCALAR_TEXT_CHARS = 64
        private const val MAX_SOURCE_CHARS = 64
        private const val MAX_DESCRIPTION_CHARS = 240

        private val KEY_FORMAT_REGEX = Regex("^[a-z0-9_]{2,32}$")
        private val ALLOWED_SOURCES = SystemLogSource.entries.map { it.moduleId }.toSet()

        // Defensive redaction/rejection layer in addition to strict allowlisting.
        private val SENSITIVE_PATTERNS = listOf(
            Regex("AIza[0-9A-Za-z_-]{10,}"),
            Regex("sk-[0-9A-Za-z_-]{10,}"),
            Regex("Bearer\\s+[0-9A-Za-z._-]{8,}", RegexOption.IGNORE_CASE),
            Regex("x-goog-api-key", RegexOption.IGNORE_CASE),
            Regex("-----BEGIN\\s+[A-Z ]+KEY-----"),
            Regex("(password|secret|token|authorization)\\s*[:=]", RegexOption.IGNORE_CASE)
        )
    }
}