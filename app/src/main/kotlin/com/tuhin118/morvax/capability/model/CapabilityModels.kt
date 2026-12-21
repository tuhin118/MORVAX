package com.tuhin118.morvax.capability.model

import androidx.compose.runtime.Immutable

object CapabilityBounds {
    const val CURRENT_CORE_VERSION = 1
    const val SUPPORTED_MANIFEST_VERSION = 1

    const val MAX_PACKAGE_BYTES = 65_536
    const val MAX_JSON_DEPTH = 8
    const val MAX_TRIGGER_HINTS = 10
    const val MAX_PERMISSIONS = 12
    const val MAX_PARAMETERS = 8
    const val MAX_STATIC_ARGS = 8
    const val MAX_WORKFLOW_STEPS = 8
    const val MAX_VERIFY_KEYS = 8

    const val MIN_STEP_TIMEOUT_MS = 500
    const val MAX_STEP_TIMEOUT_MS = 30_000
    const val MIN_TOTAL_TIMEOUT_MS = 1_000
    const val MAX_TOTAL_TIMEOUT_MS = 60_000

    const val MAX_ID_LENGTH = 64
    const val MAX_VERSION_LENGTH = 48
    const val MAX_NAME_LENGTH = 60
    const val MAX_DESCRIPTION_LENGTH = 240
    const val MAX_REASON_LENGTH = 160
    const val MAX_HINT_LENGTH = 48
    const val MAX_TASK_INSTRUCTION_CHARS = 1_500
    const val MAX_PARAM_TEXT_VALUE_CHARS = 512
    const val MAX_STEP_OUTPUT_BYTES = 32 * 1024

    const val SESSION_APPROVAL_TTL_MS = 15L * 60L * 1000L
    const val MAX_WORKFLOW_RUN_HISTORY = 100

    val CAPABILITY_ID_REGEX = Regex("^[a-z][a-z0-9._-]{2,63}$")
    val IDENTIFIER_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_-]{0,39}$")
    val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")
}

enum class CapabilityType {
    BUILT_IN_TOOL,
    SKILL,
    WORKFLOW
}

enum class CapabilitySource {
    BUILT_IN,
    IMPORTED_SKILL,
    IMPORTED_WORKFLOW
}

enum class CapabilityStatus {
    PENDING_APPROVAL,
    ACTIVE,
    DISABLED,
    INCOMPATIBLE,
    QUARANTINED_CORRUPTED
}

enum class PermissionSensitivity {
    NORMAL,
    MODERATE,
    SENSITIVE
}

enum class ApprovalScope {
    SESSION,
    PERSISTENT
}

enum class ParameterType {
    STRING,
    INT,
    BOOLEAN
}

enum class VerifyRuleType {
    REQUIRED_KEYS,
    NON_EMPTY_TEXT
}

enum class WorkflowRunState {
    CREATED,
    VALIDATING,
    AWAITING_APPROVAL,
    RUNNING,
    VERIFYING,
    COMPLETED,
    VERIFICATION_FAILED,
    FAILED,
    CANCELLED,
    TIMED_OUT,
    INTERRUPTED_ON_CRASH
}

enum class ValidationFailureCode {
    EMPTY_OR_OVERSIZED_PACKAGE,
    BINARY_OR_EXECUTABLE_REJECTED,
    INVALID_UTF8,
    MALFORMED_JSON,
    JSON_DEPTH_EXCEEDED,
    DUPLICATE_JSON_KEY,
    UNKNOWN_MANIFEST_FIELD,
    INVALID_FIELD_TYPE,
    INVALID_INTEGER_FORMAT,
    MISSING_REQUIRED_FIELD,
    INVALID_ID_OR_SEMVER,
    UNSUPPORTED_MANIFEST_VERSION,
    UNSUPPORTED_CORE_VERSION,
    UNKNOWN_TOOL_ID,
    DUPLICATE_STEP_ID,
    UNKNOWN_STEP_DEPENDENCY,
    SELF_DEPENDENCY_FORBIDDEN,
    WORKFLOW_CYCLE_DETECTED,
    INVALID_TEMPLATE_REFERENCE,
    INVALID_OUTPUT_VERIFY_RULE,
    SECURITY_POLICY_VIOLATION,
    DIGEST_MISMATCH,
    ALREADY_INSTALLED,
    DOWNGRADE_REJECTED,
    UPGRADE_CONFIRMATION_REQUIRED
}

enum class WorkflowFailureCode {
    CAPABILITY_NOT_FOUND,
    CAPABILITY_NOT_ACTIVE,
    CAPABILITY_INCOMPATIBLE,
    CAPABILITY_QUARANTINED,
    CAPABILITY_MODIFIED_CONCURRENTLY,
    CONCURRENT_WORKFLOW_ACTIVE,
    INPUT_VALIDATION_FAILED,
    PERMISSION_REQUIRED,
    PERMISSION_REVOKED,
    CLOUD_CONSENT_REQUIRED,
    CLOUD_CONSENT_STALE,
    USER_DECLINED,
    TOOL_UNAVAILABLE,
    TOOL_EXECUTION_FAILED,
    VERIFICATION_FAILED,
    STEP_TIMED_OUT,
    WORKFLOW_TIMED_OUT,
    CANCELLED_BY_USER,
    STORAGE_ERROR,
    PROCESS_INTERRUPTED
}

sealed interface ManifestScalarValue {
    data class Str(val value: String) : ManifestScalarValue
    data class IntVal(val value: Int) : ManifestScalarValue
    data class BoolVal(val value: Boolean) : ManifestScalarValue
}

@Immutable
data class PermissionRequirement(
    val permissionId: String,
    val osPermission: String?,
    val sensitivity: PermissionSensitivity,
    val reason: String
)

@Immutable
data class ParameterSpec(
    val name: String,
    val type: ParameterType,
    val required: Boolean,
    val maxLength: Int? = null,
    val defaultValue: ManifestScalarValue? = null
)

@Immutable
data class VerifySpec(
    val type: VerifyRuleType,
    val requiredKeys: List<String> = emptyList(),
    val minLength: Int? = null,
    val maxLength: Int? = null
)

sealed interface CapabilityManifest {
    val manifestVersion: Int
    val packageType: CapabilityType
    val id: String
    val version: String
    val minCoreVersion: Int
    val minAndroidSdk: Int
    val name: String
    val description: String
    val triggerHints: List<String>
    val requiredPermissions: List<PermissionRequirement>
}

@Immutable
data class SkillManifest(
    override val manifestVersion: Int,
    override val id: String,
    override val version: String,
    override val minCoreVersion: Int,
    override val minAndroidSdk: Int,
    override val name: String,
    override val description: String,
    override val triggerHints: List<String>,
    val primaryToolId: String,
    override val requiredPermissions: List<PermissionRequirement>,
    val inputSchema: List<ParameterSpec>,
    val taskInstructionTemplate: String,
    val staticArguments: Map<String, ManifestScalarValue>,
    val timeoutMs: Int,
    val verificationRule: VerifySpec
) : CapabilityManifest {
    override val packageType: CapabilityType = CapabilityType.SKILL
}

@Immutable
data class WorkflowStep(
    val stepId: String,
    val toolId: String,
    val dependsOn: List<String>,
    val timeoutMs: Int,
    val arguments: Map<String, ManifestScalarValue>,
    val verify: VerifySpec
)

@Immutable
data class WorkflowManifest(
    override val manifestVersion: Int,
    override val id: String,
    override val version: String,
    override val minCoreVersion: Int,
    override val minAndroidSdk: Int,
    override val name: String,
    override val description: String,
    override val triggerHints: List<String>,
    override val requiredPermissions: List<PermissionRequirement>,
    val inputs: List<ParameterSpec>,
    val totalTimeoutMs: Int,
    val requiresUserConfirmationBeforeRun: Boolean,
    val steps: List<WorkflowStep>
) : CapabilityManifest {
    override val packageType: CapabilityType = CapabilityType.WORKFLOW
}

@Immutable
data class InstalledCapabilityRecord(
    val id: String,
    val source: CapabilitySource,
    val packageType: CapabilityType,
    val version: String,
    val status: CapabilityStatus,
    val sha256Digest: String,
    val manifestRelPath: String,
    val minCoreVersion: Int,
    val minAndroidSdk: Int,
    val installedAtMs: Long,
    val updatedAtMs: Long
)

@Immutable
data class CapabilityApprovalRecord(
    val capabilityId: String,
    val packageVersion: String,
    val sha256Digest: String,
    val permissionId: String,
    val approvalScope: ApprovalScope,
    val grantedAtMs: Long,
    val expiresAtMs: Long?
)

@Immutable
data class WorkflowRunRecord(
    val runId: String,
    val capabilityId: String,
    val packageVersion: String,
    val state: WorkflowRunState,
    val currentStepIndex: Int,
    val totalSteps: Int,
    val failureCode: WorkflowFailureCode?,
    val startedAtMs: Long,
    val updatedAtMs: Long
)

@Immutable
data class CapabilitySummary(
    val id: String,
    val name: String,
    val description: String,
    val version: String,
    val source: CapabilitySource,
    val packageType: CapabilityType,
    val status: CapabilityStatus,
    val sha256Digest: String,
    val minCoreVersion: Int,
    val minAndroidSdk: Int,
    val isCompatibleWithDeviceSdk: Boolean,
    val requiresCloudAi: Boolean,
    val stepCount: Int,
    val requiredPermissions: List<PermissionRequirement>,
    val manifest: CapabilityManifest?
)

@Immutable
data class CloudTransferDisclosure(
    val runId: String,
    val capabilityId: String,
    val capabilityVersion: String,
    val capabilitySha256: String,
    val providerIdKey: String,
    val providerDisplayName: String,
    val modelId: String,
    val stepIdsUsingCloud: List<String>,
    val dataFieldsIncluded: List<String>,
    val transferPurpose: String,
    val isSingleRunConsentOnly: Boolean = true,
    val includesPersonalMemory: Boolean = false
)

/**
 * Exact pre-dispatch Cloud AI consent payload presented to the user right before
 * executing `ai.reason`, showing the complete untruncated payload bound to
 * provider, model, capability, version, digest, run ID, and payload SHA-256.
 */
@Immutable
data class PendingCloudConsentRequest(
    val runId: String,
    val stepId: String,
    val capabilityId: String,
    val capabilityName: String,
    val capabilityVersion: String,
    val capabilitySha256: String,
    val providerIdKey: String,
    val providerDisplayName: String,
    val modelId: String,
    val dataFieldsIncluded: List<String>,
    val exactSystemInstructionSummary: String,
    val exactFullUserPayload: String,
    val payloadSha256: String,
    val payloadBytes: Int,
    val transferPurpose: String,
    val includesPersonalMemory: Boolean = false,
    val isSingleRunConsentOnly: Boolean = true
)

@Immutable
data class CloudConsentGrant(
    val runId: String,
    val stepId: String,
    val capabilityId: String,
    val capabilityVersion: String,
    val capabilitySha256: String,
    val providerIdKey: String,
    val modelId: String,
    val payloadSha256: String,
    val memoryContentConsented: Boolean
)

@Immutable
data class WorkflowSuggestion(
    val capabilityId: String,
    val capabilityName: String,
    val reason: String
)
