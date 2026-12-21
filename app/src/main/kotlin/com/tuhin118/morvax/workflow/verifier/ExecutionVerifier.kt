package com.tuhin118.morvax.workflow.verifier

import com.tuhin118.morvax.capability.model.ManifestScalarValue
import com.tuhin118.morvax.capability.model.VerifyRuleType
import com.tuhin118.morvax.capability.model.VerifySpec

sealed interface VerificationOutcome {
    data object Verified : VerificationOutcome
    data class Failed(val reason: String) : VerificationOutcome
}

class ExecutionVerifier {

    fun verifyStepOutput(
        rule: VerifySpec,
        outputs: Map<String, ManifestScalarValue>
    ): VerificationOutcome {
        return when (rule.type) {
            VerifyRuleType.REQUIRED_KEYS -> {
                if (rule.requiredKeys.isEmpty()) {
                    return VerificationOutcome.Failed("Verification rule had no requiredKeys.")
                }
                for (key in rule.requiredKeys) {
                    val value = outputs[key]
                        ?: return VerificationOutcome.Failed("Missing required output key '$key'.")
                    if (value is ManifestScalarValue.Str && value.value.isBlank()) {
                        return VerificationOutcome.Failed("Required output key '$key' was blank.")
                    }
                }
                VerificationOutcome.Verified
            }
            VerifyRuleType.NON_EMPTY_TEXT -> {
                val primaryText = (outputs["formattedText"] as? ManifestScalarValue.Str)?.value
                    ?: (outputs["replyText"] as? ManifestScalarValue.Str)?.value
                    ?: outputs.values.filterIsInstance<ManifestScalarValue.Str>().firstOrNull()?.value
                    ?: return VerificationOutcome.Failed("No text output returned for NON_EMPTY_TEXT verification.")

                val trimmed = primaryText.trim()
                val minLen = rule.minLength ?: 1
                val maxLen = rule.maxLength ?: Int.MAX_VALUE
                if (trimmed.length < minLen) {
                    VerificationOutcome.Failed("Output text shorter than minimum length $minLen.")
                } else if (trimmed.length > maxLen) {
                    VerificationOutcome.Failed("Output text exceeded maximum length $maxLen.")
                } else {
                    VerificationOutcome.Verified
                }
            }
        }
    }

    fun extractFinalSummaryText(outputs: Map<String, ManifestScalarValue>): String? {
        val text = (outputs["formattedText"] as? ManifestScalarValue.Str)?.value
            ?: (outputs["replyText"] as? ManifestScalarValue.Str)?.value
            ?: outputs.values.filterIsInstance<ManifestScalarValue.Str>().firstOrNull()?.value
            ?: outputs.entries.joinToString(" | ") { (k, v) ->
                val vText = when (v) {
                    is ManifestScalarValue.Str -> v.value
                    is ManifestScalarValue.IntVal -> v.value.toString()
                    is ManifestScalarValue.BoolVal -> v.value.toString()
                }
                "$k=$vText"
            }
        return text.trim().ifEmpty { null }
    }
}
