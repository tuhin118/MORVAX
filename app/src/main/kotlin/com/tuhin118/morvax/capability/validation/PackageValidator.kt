package com.tuhin118.morvax.capability.validation

import android.os.Build
import android.util.JsonReader
import android.util.JsonToken
import com.tuhin118.morvax.capability.model.CapabilityBounds
import com.tuhin118.morvax.capability.model.CapabilityManifest
import com.tuhin118.morvax.capability.model.CapabilityType
import com.tuhin118.morvax.capability.model.ManifestScalarValue
import com.tuhin118.morvax.capability.model.ParameterSpec
import com.tuhin118.morvax.capability.model.ParameterType
import com.tuhin118.morvax.capability.model.PermissionRequirement
import com.tuhin118.morvax.capability.model.PermissionSensitivity
import com.tuhin118.morvax.capability.model.SkillManifest
import com.tuhin118.morvax.capability.model.ValidationFailureCode
import com.tuhin118.morvax.capability.model.VerifyRuleType
import com.tuhin118.morvax.capability.model.VerifySpec
import com.tuhin118.morvax.capability.model.WorkflowManifest
import com.tuhin118.morvax.capability.model.WorkflowStep
import com.tuhin118.morvax.capability.security.ImmutableSecurityKernel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

sealed interface PackageValidationResult {
    data class Valid(
        val manifest: CapabilityManifest,
        val canonicalJson: String,
        val canonicalSha256: String,
        val isCompatibleWithDeviceSdk: Boolean
    ) : PackageValidationResult

    data class Invalid(
        val failureCode: ValidationFailureCode,
        val userMessage: String
    ) : PackageValidationResult
}

data class ToolMetadataForValidation(
    val toolId: String,
    val allowedInputKeys: Set<String>,
    val requiredInputKeys: Set<String>,
    val declaredOutputKeys: Set<String>
)

class PackageValidator(
    private val toolMetadataProvider: (String) -> ToolMetadataForValidation?,
    private val signatureVerifier: PackageSignatureVerifier = PhaseCIntegrityOnlySignatureHook()
) {

    suspend fun validateRawBytes(rawBytes: ByteArray): PackageValidationResult =
        withContext(Dispatchers.IO) {
            if (rawBytes.isEmpty() || rawBytes.size > CapabilityBounds.MAX_PACKAGE_BYTES) {
                return@withContext PackageValidationResult.Invalid(
                    failureCode = ValidationFailureCode.EMPTY_OR_OVERSIZED_PACKAGE,
                    userMessage = "Package is empty or exceeds the 64 KB limit."
                )
            }

            if (looksLikeBinaryOrExecutable(rawBytes)) {
                return@withContext PackageValidationResult.Invalid(
                    failureCode = ValidationFailureCode.BINARY_OR_EXECUTABLE_REJECTED,
                    userMessage = "Binary, ZIP, DEX, or executable files are prohibited."
                )
            }

            val utf8Text = try {
                val decoder = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                decoder.decode(ByteBuffer.wrap(rawBytes)).toString()
            } catch (_: CharacterCodingException) {
                return@withContext PackageValidationResult.Invalid(
                    failureCode = ValidationFailureCode.INVALID_UTF8,
                    userMessage = "File contains invalid UTF-8 characters."
                )
            }

            validateJsonString(utf8Text)
        }

    suspend fun validateJsonString(jsonText: String): PackageValidationResult =
        withContext(Dispatchers.IO) {
            val byteSize = jsonText.toByteArray(Charsets.UTF_8).size
            if (byteSize == 0 || byteSize > CapabilityBounds.MAX_PACKAGE_BYTES) {
                return@withContext PackageValidationResult.Invalid(
                    failureCode = ValidationFailureCode.EMPTY_OR_OVERSIZED_PACKAGE,
                    userMessage = "Package is empty or exceeds 64 KB."
                )
            }

            val rootAst = try {
                parseStrictJsonAst(jsonText)
            } catch (e: ValidationRejectException) {
                return@withContext PackageValidationResult.Invalid(e.code, e.safeMessage)
            }

            try {
                validateAst(rootAst)
            } catch (e: ValidationRejectException) {
                PackageValidationResult.Invalid(e.code, e.safeMessage)
            }
        }

    private fun parseStrictJsonAst(jsonText: String): CanonicalJsonValue.Obj {
        val reader = JsonReader(StringReader(jsonText))
        reader.isLenient = false
        return try {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                throw ValidationRejectException(
                    ValidationFailureCode.MALFORMED_JSON,
                    "Manifest root must be a JSON object."
                )
            }
            val root = readJsonValue(reader, depth = 1) as CanonicalJsonValue.Obj
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw ValidationRejectException(
                    ValidationFailureCode.MALFORMED_JSON,
                    "Trailing data after JSON root object is prohibited."
                )
            }
            root
        } catch (e: ValidationRejectException) {
            throw e
        } catch (_: IOException) {
            throw ValidationRejectException(
                ValidationFailureCode.MALFORMED_JSON,
                "Malformed JSON syntax."
            )
        } catch (_: IllegalStateException) {
            throw ValidationRejectException(
                ValidationFailureCode.MALFORMED_JSON,
                "Invalid JSON token structure."
            )
        } catch (_: NumberFormatException) {
            throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Invalid JSON numeric value."
            )
        } finally {
            try {
                reader.close()
            } catch (_: IOException) {
                // Ignore close failure.
            }
        }
    }

    private fun readJsonValue(reader: JsonReader, depth: Int): CanonicalJsonValue {
        if (depth > CapabilityBounds.MAX_JSON_DEPTH) {
            throw ValidationRejectException(
                ValidationFailureCode.JSON_DEPTH_EXCEEDED,
                "JSON nesting depth exceeds maximum of ${CapabilityBounds.MAX_JSON_DEPTH}."
            )
        }
        return when (reader.peek()) {
            JsonToken.BEGIN_OBJECT -> {
                reader.beginObject()
                val entries = linkedMapOf<String, CanonicalJsonValue>()
                val seenKeys = HashSet<String>()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    if (!seenKeys.add(key)) {
                        throw ValidationRejectException(
                            ValidationFailureCode.DUPLICATE_JSON_KEY,
                            "Duplicate JSON key rejected: $key."
                        )
                    }
                    entries[key] = readJsonValue(reader, depth + 1)
                }
                reader.endObject()
                CanonicalJsonValue.Obj(entries)
            }
            JsonToken.BEGIN_ARRAY -> {
                reader.beginArray()
                val items = mutableListOf<CanonicalJsonValue>()
                while (reader.hasNext()) {
                    items.add(readJsonValue(reader, depth + 1))
                }
                reader.endArray()
                CanonicalJsonValue.Arr(items)
            }
            JsonToken.STRING -> CanonicalJsonValue.Str(reader.nextString())
            JsonToken.BOOLEAN -> CanonicalJsonValue.Bool(reader.nextBoolean())
            JsonToken.NULL -> {
                reader.nextNull()
                CanonicalJsonValue.NullVal
            }
            JsonToken.NUMBER -> {
                val rawNum = reader.nextString()
                if (!JSON_NUMBER_REGEX.matches(rawNum)) {
                    throw ValidationRejectException(
                        ValidationFailureCode.INVALID_FIELD_TYPE,
                        "Non-standard JSON number rejected."
                    )
                }
                CanonicalJsonValue.Num(normalizeCanonicalNumber(rawNum))
            }
            else -> throw ValidationRejectException(
                ValidationFailureCode.MALFORMED_JSON,
                "Unsupported JSON token encountered."
            )
        }
    }

    private fun validateAst(root: CanonicalJsonValue.Obj): PackageValidationResult.Valid {
        val packageTypeStr = requireString(root, "packageType", 1, 16)
        val packageType = when (packageTypeStr) {
            "SKILL" -> CapabilityType.SKILL
            "WORKFLOW" -> CapabilityType.WORKFLOW
            else -> throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "packageType must be SKILL or WORKFLOW."
            )
        }

        val allowedRootKeys = if (packageType == CapabilityType.SKILL) {
            SKILL_ROOT_KEYS
        } else {
            WORKFLOW_ROOT_KEYS
        }
        rejectUnknownFields(root, allowedRootKeys, "root")

        val manifestVersion = requireInt(root, "manifestVersion")
        if (manifestVersion != CapabilityBounds.SUPPORTED_MANIFEST_VERSION) {
            throw ValidationRejectException(
                ValidationFailureCode.UNSUPPORTED_MANIFEST_VERSION,
                "Unsupported manifestVersion: $manifestVersion."
            )
        }

        val id = requireStringExact(root, "id", 3, CapabilityBounds.MAX_ID_LENGTH)
        if (!CapabilityBounds.CAPABILITY_ID_REGEX.matches(id)) {
            throw ValidationRejectException(
                ValidationFailureCode.INVALID_ID_OR_SEMVER,
                "Invalid capability ID format."
            )
        }
        if (id.startsWith("builtin.")) {
            throw ValidationRejectException(
                ValidationFailureCode.SECURITY_POLICY_VIOLATION,
                "Imported capabilities cannot use reserved builtin.* IDs."
            )
        }

        val version = requireStringExact(root, "version", 5, CapabilityBounds.MAX_VERSION_LENGTH)
        if (SemVer.parse(version) == null) {
            throw ValidationRejectException(
                ValidationFailureCode.INVALID_ID_OR_SEMVER,
                "Version must follow strict SemVer 2.0.0 format without whitespace (e.g. 1.0.0 or 1.0.0-alpha.1)."
            )
        }

        val minCoreVersion = requireInt(root, "minCoreVersion")
        if (minCoreVersion < 1 || minCoreVersion > CapabilityBounds.CURRENT_CORE_VERSION) {
            throw ValidationRejectException(
                ValidationFailureCode.UNSUPPORTED_CORE_VERSION,
                "Package requires core version $minCoreVersion (current: ${CapabilityBounds.CURRENT_CORE_VERSION})."
            )
        }

        val minAndroidSdk = requireInt(root, "minAndroidSdk")
        if (minAndroidSdk < 26 || minAndroidSdk > 100) {
            throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "minAndroidSdk must be at least 26."
            )
        }

        val name = requireString(root, "name", 1, CapabilityBounds.MAX_NAME_LENGTH)
        val description = requireString(root, "description", 1, CapabilityBounds.MAX_DESCRIPTION_LENGTH)
        val triggerHints = parseTriggerHints(root)
        val requiredPermissions = parsePermissions(root)

        val optionalProvidedDigest = if (root.entries.containsKey(JsonCanonicalizer.INTEGRITY_FIELD_NAME)) {
            val digest = requireStringExact(root, JsonCanonicalizer.INTEGRITY_FIELD_NAME, 64, 64)
            if (!CapabilityBounds.SHA256_HEX_REGEX.matches(digest)) {
                throw ValidationRejectException(
                    ValidationFailureCode.DIGEST_MISMATCH,
                    "integritySha256 must be 64 lowercase hex characters."
                )
            }
            digest
        } else {
            null
        }

        val manifest: CapabilityManifest = if (packageType == CapabilityType.SKILL) {
            buildAndValidateSkill(
                root = root,
                manifestVersion = manifestVersion,
                id = id,
                version = version,
                minCoreVersion = minCoreVersion,
                minAndroidSdk = minAndroidSdk,
                name = name,
                description = description,
                triggerHints = triggerHints,
                requiredPermissions = requiredPermissions
            )
        } else {
            buildAndValidateWorkflow(
                root = root,
                manifestVersion = manifestVersion,
                id = id,
                version = version,
                minCoreVersion = minCoreVersion,
                minAndroidSdk = minAndroidSdk,
                name = name,
                description = description,
                triggerHints = triggerHints,
                requiredPermissions = requiredPermissions
            )
        }

        val canonicalJson = JsonCanonicalizer.canonicalizeWithoutIntegrityField(root)
        val computedSha256 = JsonCanonicalizer.computeSha256Hex(canonicalJson)

        if (optionalProvidedDigest != null &&
            !JsonCanonicalizer.digestsMatchConstantTime(optionalProvidedDigest, computedSha256)
        ) {
            throw ValidationRejectException(
                ValidationFailureCode.DIGEST_MISMATCH,
                "Manifest SHA-256 digest mismatch."
            )
        }

        if (signatureVerifier.verifyPackageOrigin(manifest, computedSha256) is SignatureVerificationResult.Rejected) {
            throw ValidationRejectException(
                ValidationFailureCode.SECURITY_POLICY_VIOLATION,
                "Package signature verification failed."
            )
        }

        return PackageValidationResult.Valid(
            manifest = manifest,
            canonicalJson = canonicalJson,
            canonicalSha256 = computedSha256,
            isCompatibleWithDeviceSdk = minAndroidSdk <= Build.VERSION.SDK_INT
        )
    }

    private fun buildAndValidateSkill(
        root: CanonicalJsonValue.Obj,
        manifestVersion: Int,
        id: String,
        version: String,
        minCoreVersion: Int,
        minAndroidSdk: Int,
        name: String,
        description: String,
        triggerHints: List<String>,
        requiredPermissions: List<PermissionRequirement>
    ): SkillManifest {
        val primaryToolId = requireString(root, "primaryToolId", 2, 64)
        val toolMeta = toolMetadataProvider(primaryToolId)
            ?: throw ValidationRejectException(
                ValidationFailureCode.UNKNOWN_TOOL_ID,
                "Unknown primaryToolId: $primaryToolId."
            )

        val inputSchema = parseParameterSpecs(root, "inputSchema")
        val inputMap = inputSchema.associateBy { it.name }

        val taskInstruction = requireStringAllowEmpty(
            root,
            "taskInstructionTemplate",
            CapabilityBounds.MAX_TASK_INSTRUCTION_CHARS
        )
        if (ImmutableSecurityKernel.containsProhibitedExecutableMarker(taskInstruction)) {
            throw ValidationRejectException(
                ValidationFailureCode.SECURITY_POLICY_VIOLATION,
                "Skill instruction violates security policy."
            )
        }
        validateTemplateAgainstContext(taskInstruction, inputMap, emptyMap())

        val staticArgs = parseArgumentsObject(root, "staticArguments")
        validateToolArguments(
            toolMeta = toolMeta,
            arguments = staticArgs,
            inputSchema = inputMap,
            availableStepOutputs = emptyMap()
        )

        val timeoutMs = requireInt(root, "timeoutMs")
        if (timeoutMs !in CapabilityBounds.MIN_STEP_TIMEOUT_MS..CapabilityBounds.MAX_STEP_TIMEOUT_MS) {
            throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Skill timeoutMs must be between ${CapabilityBounds.MIN_STEP_TIMEOUT_MS} and ${CapabilityBounds.MAX_STEP_TIMEOUT_MS}."
            )
        }

        val verifySpec = parseVerifySpec(root, "verificationRule", toolMeta)

        return SkillManifest(
            manifestVersion = manifestVersion,
            id = id,
            version = version,
            minCoreVersion = minCoreVersion,
            minAndroidSdk = minAndroidSdk,
            name = name,
            description = description,
            triggerHints = triggerHints,
            primaryToolId = primaryToolId,
            requiredPermissions = requiredPermissions,
            inputSchema = inputSchema,
            taskInstructionTemplate = taskInstruction,
            staticArguments = staticArgs,
            timeoutMs = timeoutMs,
            verificationRule = verifySpec
        )
    }

    private fun buildAndValidateWorkflow(
        root: CanonicalJsonValue.Obj,
        manifestVersion: Int,
        id: String,
        version: String,
        minCoreVersion: Int,
        minAndroidSdk: Int,
        name: String,
        description: String,
        triggerHints: List<String>,
        requiredPermissions: List<PermissionRequirement>
    ): WorkflowManifest {
        val inputs = parseParameterSpecs(root, "inputs")
        val inputMap = inputs.associateBy { it.name }

        val totalTimeoutMs = requireInt(root, "totalTimeoutMs")
        if (totalTimeoutMs !in CapabilityBounds.MIN_TOTAL_TIMEOUT_MS..CapabilityBounds.MAX_TOTAL_TIMEOUT_MS) {
            throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "totalTimeoutMs must be between ${CapabilityBounds.MIN_TOTAL_TIMEOUT_MS} and ${CapabilityBounds.MAX_TOTAL_TIMEOUT_MS}."
            )
        }

        val requiresConfirm = requireBoolean(root, "requiresUserConfirmationBeforeRun")

        val stepsArr = requireArray(root, "steps")
        if (stepsArr.items.isEmpty() || stepsArr.items.size > CapabilityBounds.MAX_WORKFLOW_STEPS) {
            throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Workflow steps must contain between 1 and ${CapabilityBounds.MAX_WORKFLOW_STEPS} steps."
            )
        }

        val steps = mutableListOf<WorkflowStep>()
        val stepIds = HashSet<String>()
        val stepOutputKeysById = mutableMapOf<String, Set<String>>()

        for (item in stepsArr.items) {
            val stepObj = item as? CanonicalJsonValue.Obj
                ?: throw ValidationRejectException(
                    ValidationFailureCode.INVALID_FIELD_TYPE,
                    "Each workflow step must be a JSON object."
                )
            rejectUnknownFields(stepObj, WORKFLOW_STEP_KEYS, "step")

            val stepId = requireStringExact(stepObj, "stepId", 1, 40)
            if (!CapabilityBounds.IDENTIFIER_REGEX.matches(stepId)) {
                throw ValidationRejectException(
                    ValidationFailureCode.INVALID_ID_OR_SEMVER,
                    "Invalid stepId format: $stepId."
                )
            }
            if (!stepIds.add(stepId)) {
                throw ValidationRejectException(
                    ValidationFailureCode.DUPLICATE_STEP_ID,
                    "Duplicate stepId rejected: $stepId."
                )
            }

            val toolId = requireString(stepObj, "toolId", 2, 64)
            val toolMeta = toolMetadataProvider(toolId)
                ?: throw ValidationRejectException(
                    ValidationFailureCode.UNKNOWN_TOOL_ID,
                    "Unknown toolId in step $stepId: $toolId."
                )

            val depsArr = requireArray(stepObj, "dependsOn")
            val deps = mutableListOf<String>()
            val seenDeps = HashSet<String>()
            for (depItem in depsArr.items) {
                val depStr = (depItem as? CanonicalJsonValue.Str)?.value
                    ?: throw ValidationRejectException(
                        ValidationFailureCode.INVALID_FIELD_TYPE,
                        "dependsOn items must be strings."
                    )
                if (depStr == stepId) {
                    throw ValidationRejectException(
                        ValidationFailureCode.SELF_DEPENDENCY_FORBIDDEN,
                        "Step $stepId cannot depend on itself."
                    )
                }
                if (seenDeps.add(depStr)) {
                    deps.add(depStr)
                }
            }

            val stepTimeout = requireInt(stepObj, "timeoutMs")
            if (stepTimeout !in CapabilityBounds.MIN_STEP_TIMEOUT_MS..CapabilityBounds.MAX_STEP_TIMEOUT_MS) {
                throw ValidationRejectException(
                    ValidationFailureCode.INVALID_FIELD_TYPE,
                    "Step $stepId timeoutMs must be between ${CapabilityBounds.MIN_STEP_TIMEOUT_MS} and ${CapabilityBounds.MAX_STEP_TIMEOUT_MS}."
                )
            }

            val args = parseArgumentsObject(stepObj, "arguments")
            val verify = parseVerifySpec(stepObj, "verify", toolMeta)

            stepOutputKeysById[stepId] = toolMeta.declaredOutputKeys
            steps.add(
                WorkflowStep(
                    stepId = stepId,
                    toolId = toolId,
                    dependsOn = deps,
                    timeoutMs = stepTimeout,
                    arguments = args,
                    verify = verify
                )
            )
        }

        for (step in steps) {
            for (dep in step.dependsOn) {
                if (dep !in stepIds) {
                    throw ValidationRejectException(
                        ValidationFailureCode.UNKNOWN_STEP_DEPENDENCY,
                        "Step ${step.stepId} references unknown dependency: $dep."
                    )
                }
            }
        }
        val topoOrder = computeTopologicalOrderOrThrow(steps)
        val ancestorsByStep = computeTransitiveAncestors(steps)

        for (step in steps) {
            val toolMeta = toolMetadataProvider(step.toolId)!!
            val allowedOutputsForStep = mutableMapOf<String, Set<String>>()
            for (ancestorId in ancestorsByStep[step.stepId].orEmpty()) {
                allowedOutputsForStep[ancestorId] = stepOutputKeysById[ancestorId].orEmpty()
            }
            validateToolArguments(
                toolMeta = toolMeta,
                arguments = step.arguments,
                inputSchema = inputMap,
                availableStepOutputs = allowedOutputsForStep
            )
        }

        val stepsById = steps.associateBy { it.stepId }
        val orderedSteps = topoOrder.map { stepsById[it]!! }

        return WorkflowManifest(
            manifestVersion = manifestVersion,
            id = id,
            version = version,
            minCoreVersion = minCoreVersion,
            minAndroidSdk = minAndroidSdk,
            name = name,
            description = description,
            triggerHints = triggerHints,
            requiredPermissions = requiredPermissions,
            inputs = inputs,
            totalTimeoutMs = totalTimeoutMs,
            requiresUserConfirmationBeforeRun = requiresConfirm,
            steps = orderedSteps
        )
    }

    private fun computeTopologicalOrderOrThrow(steps: List<WorkflowStep>): List<String> {
        val inDegree = mutableMapOf<String, Int>()
        val dependents = mutableMapOf<String, MutableList<String>>()
        for (step in steps) {
            inDegree[step.stepId] = step.dependsOn.size
            dependents.putIfAbsent(step.stepId, mutableListOf())
            for (dep in step.dependsOn) {
                dependents.getOrPut(dep) { mutableListOf() }.add(step.stepId)
            }
        }

        val queue = ArrayDeque<String>()
        for (step in steps) {
            if ((inDegree[step.stepId] ?: 0) == 0) {
                queue.addLast(step.stepId)
            }
        }

        val ordered = mutableListOf<String>()
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            ordered.add(current)
            for (next in dependents[current].orEmpty()) {
                val updated = (inDegree[next] ?: 0) - 1
                inDegree[next] = updated
                if (updated == 0) {
                    queue.addLast(next)
                }
            }
        }

        if (ordered.size != steps.size) {
            throw ValidationRejectException(
                ValidationFailureCode.WORKFLOW_CYCLE_DETECTED,
                "Workflow contains a cyclic dependency graph."
            )
        }
        return ordered
    }

    private fun computeTransitiveAncestors(steps: List<WorkflowStep>): Map<String, Set<String>> {
        val stepMap = steps.associateBy { it.stepId }
        val memo = mutableMapOf<String, Set<String>>()
        fun dfs(id: String): Set<String> {
            memo[id]?.let { return it }
            val result = linkedSetOf<String>()
            val step = stepMap[id] ?: return emptySet()
            for (dep in step.dependsOn) {
                result.add(dep)
                result.addAll(dfs(dep))
            }
            memo[id] = result
            return result
        }
        for (step in steps) {
            dfs(step.stepId)
        }
        return memo
    }

    private fun validateToolArguments(
        toolMeta: ToolMetadataForValidation,
        arguments: Map<String, ManifestScalarValue>,
        inputSchema: Map<String, ParameterSpec>,
        availableStepOutputs: Map<String, Set<String>>
    ) {
        for (req in toolMeta.requiredInputKeys) {
            if (!arguments.containsKey(req)) {
                throw ValidationRejectException(
                    ValidationFailureCode.MISSING_REQUIRED_FIELD,
                    "Tool ${toolMeta.toolId} missing required argument: $req."
                )
            }
        }
        for ((argName, argVal) in arguments) {
            if (argName !in toolMeta.allowedInputKeys) {
                throw ValidationRejectException(
                    ValidationFailureCode.UNKNOWN_MANIFEST_FIELD,
                    "Unknown argument '$argName' for tool ${toolMeta.toolId}."
                )
            }
            if (argVal is ManifestScalarValue.Str) {
                if (ImmutableSecurityKernel.containsProhibitedExecutableMarker(argVal.value)) {
                    throw ValidationRejectException(
                        ValidationFailureCode.SECURITY_POLICY_VIOLATION,
                        "Argument '$argName' violates security policy."
                    )
                }
                validateTemplateAgainstContext(argVal.value, inputSchema, availableStepOutputs)
            }
        }
    }

    private fun validateTemplateAgainstContext(
        text: String,
        inputSchema: Map<String, ParameterSpec>,
        availableStepOutputs: Map<String, Set<String>>
    ) {
        when (val parsed = ImmutableSecurityKernel.extractAndValidateTemplateReferences(text)) {
            is ImmutableSecurityKernel.TemplateParseResult.Invalid -> {
                throw ValidationRejectException(
                    ValidationFailureCode.INVALID_TEMPLATE_REFERENCE,
                    parsed.reason
                )
            }
            is ImmutableSecurityKernel.TemplateParseResult.Valid -> {
                for (ref in parsed.references) {
                    when (ref) {
                        is ImmutableSecurityKernel.TemplateRef.InputRef -> {
                            if (!inputSchema.containsKey(ref.name)) {
                                throw ValidationRejectException(
                                    ValidationFailureCode.INVALID_TEMPLATE_REFERENCE,
                                    "Template references undefined input: ${ref.name}."
                                )
                            }
                        }
                        is ImmutableSecurityKernel.TemplateRef.StepOutputRef -> {
                            val keys = availableStepOutputs[ref.stepId]
                                ?: throw ValidationRejectException(
                                    ValidationFailureCode.INVALID_TEMPLATE_REFERENCE,
                                    "Template references step '${ref.stepId}' which is not an upstream dependency."
                                )
                            if (ref.outputKey !in keys) {
                                throw ValidationRejectException(
                                    ValidationFailureCode.INVALID_OUTPUT_VERIFY_RULE,
                                    "Template references undeclared output '${ref.outputKey}' of step '${ref.stepId}'."
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun parseTriggerHints(root: CanonicalJsonValue.Obj): List<String> {
        val arr = requireArray(root, "triggerHints")
        if (arr.items.size > CapabilityBounds.MAX_TRIGGER_HINTS) {
            throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "triggerHints exceeds max ${CapabilityBounds.MAX_TRIGGER_HINTS} entries."
            )
        }
        return arr.items.map { item ->
            val str = (item as? CanonicalJsonValue.Str)?.value?.trim()
                ?: throw ValidationRejectException(
                    ValidationFailureCode.INVALID_FIELD_TYPE,
                    "triggerHints items must be strings."
                )
            if (str.isEmpty() || str.length > CapabilityBounds.MAX_HINT_LENGTH) {
                throw ValidationRejectException(
                    ValidationFailureCode.INVALID_FIELD_TYPE,
                    "triggerHint length must be 1..${CapabilityBounds.MAX_HINT_LENGTH}."
                )
            }
            str
        }
    }

    private fun parsePermissions(root: CanonicalJsonValue.Obj): List<PermissionRequirement> {
        val arr = requireArray(root, "requiredPermissions")
        if (arr.items.size > CapabilityBounds.MAX_PERMISSIONS) {
            throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "requiredPermissions exceeds max ${CapabilityBounds.MAX_PERMISSIONS}."
            )
        }
        return arr.items.map { item ->
            val obj = item as? CanonicalJsonValue.Obj
                ?: throw ValidationRejectException(
                    ValidationFailureCode.INVALID_FIELD_TYPE,
                    "Permission entry must be a JSON object."
                )
            rejectUnknownFields(obj, PERMISSION_KEYS, "permission")
            val permId = requireString(obj, "permissionId", 3, 80)
            val osPerm = requireNullableString(obj, "osPermission", 1, 80)
            val sensStr = requireString(obj, "sensitivity", 4, 16)
            val sensitivity = when (sensStr) {
                "NORMAL" -> PermissionSensitivity.NORMAL
                "MODERATE" -> PermissionSensitivity.MODERATE
                "SENSITIVE" -> PermissionSensitivity.SENSITIVE
                else -> throw ValidationRejectException(
                    ValidationFailureCode.INVALID_FIELD_TYPE,
                    "sensitivity must be NORMAL, MODERATE, or SENSITIVE."
                )
            }
            val reason = requireString(obj, "reason", 1, CapabilityBounds.MAX_REASON_LENGTH)
            PermissionRequirement(
                permissionId = permId,
                osPermission = osPerm,
                sensitivity = sensitivity,
                reason = reason
            )
        }
    }

    private fun parseParameterSpecs(
        root: CanonicalJsonValue.Obj,
        fieldName: String
    ): List<ParameterSpec> {
        val arr = requireArray(root, fieldName)
        if (arr.items.size > CapabilityBounds.MAX_PARAMETERS) {
            throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "$fieldName exceeds max ${CapabilityBounds.MAX_PARAMETERS} parameters."
            )
        }
        val seenNames = HashSet<String>()
        return arr.items.map { item ->
            val obj = item as? CanonicalJsonValue.Obj
                ?: throw ValidationRejectException(
                    ValidationFailureCode.INVALID_FIELD_TYPE,
                    "Parameter spec must be a JSON object."
                )
            rejectUnknownFields(obj, PARAMETER_SPEC_KEYS, fieldName)
            val paramName = requireStringExact(obj, "name", 1, 40)
            if (!CapabilityBounds.IDENTIFIER_REGEX.matches(paramName)) {
                throw ValidationRejectException(
                    ValidationFailureCode.INVALID_ID_OR_SEMVER,
                    "Invalid parameter name: $paramName."
                )
            }
            if (!seenNames.add(paramName)) {
                throw ValidationRejectException(
                    ValidationFailureCode.DUPLICATE_JSON_KEY,
                    "Duplicate parameter name: $paramName."
                )
            }
            val typeStr = requireString(obj, "type", 3, 12)
            val paramType = when (typeStr) {
                "STRING" -> ParameterType.STRING
                "INT" -> ParameterType.INT
                "BOOLEAN" -> ParameterType.BOOLEAN
                else -> throw ValidationRejectException(
                    ValidationFailureCode.INVALID_FIELD_TYPE,
                    "Parameter type must be STRING, INT, or BOOLEAN."
                )
            }
            val required = requireBoolean(obj, "required")
            val maxLen = if (obj.entries.containsKey("maxLength") && obj.entries["maxLength"] !is CanonicalJsonValue.NullVal) {
                val len = requireInt(obj, "maxLength")
                if (len !in 1..CapabilityBounds.MAX_PARAM_TEXT_VALUE_CHARS) {
                    throw ValidationRejectException(
                        ValidationFailureCode.INVALID_FIELD_TYPE,
                        "maxLength must be 1..${CapabilityBounds.MAX_PARAM_TEXT_VALUE_CHARS}."
                    )
                }
                len
            } else {
                null
            }
            val defaultVal = if (obj.entries.containsKey("defaultValue") && obj.entries["defaultValue"] !is CanonicalJsonValue.NullVal) {
                parseTypedScalar(obj.entries["defaultValue"]!!, paramType, "defaultValue")
            } else {
                null
            }
            ParameterSpec(
                name = paramName,
                type = paramType,
                required = required,
                maxLength = maxLen,
                defaultValue = defaultVal
            )
        }
    }

    private fun parseArgumentsObject(
        parent: CanonicalJsonValue.Obj,
        fieldName: String
    ): Map<String, ManifestScalarValue> {
        val obj = requireObject(parent, fieldName)
        if (obj.entries.size > CapabilityBounds.MAX_STATIC_ARGS) {
            throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "$fieldName exceeds max ${CapabilityBounds.MAX_STATIC_ARGS} entries."
            )
        }
        val map = linkedMapOf<String, ManifestScalarValue>()
        for ((k, v) in obj.entries) {
            map[k] = when (v) {
                is CanonicalJsonValue.Str -> {
                    if (v.value.length > CapabilityBounds.MAX_TASK_INSTRUCTION_CHARS) {
                        throw ValidationRejectException(
                            ValidationFailureCode.INVALID_FIELD_TYPE,
                            "Argument '$k' string exceeds length limit."
                        )
                    }
                    ManifestScalarValue.Str(v.value)
                }
                is CanonicalJsonValue.Bool -> ManifestScalarValue.BoolVal(v.value)
                is CanonicalJsonValue.Num -> {
                    val intVal = parseStrictIntText(v.canonicalText)
                        ?: throw ValidationRejectException(
                            ValidationFailureCode.INVALID_INTEGER_FORMAT,
                            "Numeric argument '$k' must be an integer."
                        )
                    ManifestScalarValue.IntVal(intVal)
                }
                else -> throw ValidationRejectException(
                    ValidationFailureCode.INVALID_FIELD_TYPE,
                    "Argument '$k' must be a scalar string, integer, or boolean."
                )
            }
        }
        return map
    }

    private fun parseVerifySpec(
        parent: CanonicalJsonValue.Obj,
        fieldName: String,
        toolMeta: ToolMetadataForValidation
    ): VerifySpec {
        val obj = requireObject(parent, fieldName)
        rejectUnknownFields(obj, VERIFY_KEYS, fieldName)
        val typeStr = requireString(obj, "type", 4, 32)
        return when (typeStr) {
            "REQUIRED_KEYS" -> {
                val keysArr = requireArray(obj, "requiredKeys")
                if (keysArr.items.isEmpty() || keysArr.items.size > CapabilityBounds.MAX_VERIFY_KEYS) {
                    throw ValidationRejectException(
                        ValidationFailureCode.INVALID_OUTPUT_VERIFY_RULE,
                        "requiredKeys must have 1..${CapabilityBounds.MAX_VERIFY_KEYS} items."
                    )
                }
                val keys = keysArr.items.map { item ->
                    val k = (item as? CanonicalJsonValue.Str)?.value
                        ?: throw ValidationRejectException(
                            ValidationFailureCode.INVALID_FIELD_TYPE,
                            "requiredKeys entries must be strings."
                        )
                    if (k !in toolMeta.declaredOutputKeys) {
                        throw ValidationRejectException(
                            ValidationFailureCode.INVALID_OUTPUT_VERIFY_RULE,
                            "Verify key '$k' is not declared in output schema of ${toolMeta.toolId}."
                        )
                    }
                    k
                }
                VerifySpec(type = VerifyRuleType.REQUIRED_KEYS, requiredKeys = keys)
            }
            "NON_EMPTY_TEXT" -> {
                val minLen = if (obj.entries.containsKey("minLength") && obj.entries["minLength"] !is CanonicalJsonValue.NullVal) {
                    requireInt(obj, "minLength")
                } else {
                    1
                }
                val maxLen = if (obj.entries.containsKey("maxLength") && obj.entries["maxLength"] !is CanonicalJsonValue.NullVal) {
                    requireInt(obj, "maxLength")
                } else {
                    8192
                }
                if (minLen < 1 || maxLen < minLen || maxLen > CapabilityBounds.MAX_STEP_OUTPUT_BYTES) {
                    throw ValidationRejectException(
                        ValidationFailureCode.INVALID_OUTPUT_VERIFY_RULE,
                        "Invalid NON_EMPTY_TEXT bounds."
                    )
                }
                VerifySpec(
                    type = VerifyRuleType.NON_EMPTY_TEXT,
                    minLength = minLen,
                    maxLength = maxLen
                )
            }
            else -> throw ValidationRejectException(
                ValidationFailureCode.INVALID_OUTPUT_VERIFY_RULE,
                "Unsupported verification rule type: $typeStr."
            )
        }
    }

    private fun parseTypedScalar(
        value: CanonicalJsonValue,
        expectedType: ParameterType,
        fieldLabel: String
    ): ManifestScalarValue {
        return when (expectedType) {
            ParameterType.STRING -> {
                val s = (value as? CanonicalJsonValue.Str)?.value
                    ?: throw ValidationRejectException(
                        ValidationFailureCode.INVALID_FIELD_TYPE,
                        "$fieldLabel must be a JSON string."
                    )
                ManifestScalarValue.Str(s)
            }
            ParameterType.BOOLEAN -> {
                val b = (value as? CanonicalJsonValue.Bool)?.value
                    ?: throw ValidationRejectException(
                        ValidationFailureCode.INVALID_FIELD_TYPE,
                        "$fieldLabel must be a JSON boolean."
                    )
                ManifestScalarValue.BoolVal(b)
            }
            ParameterType.INT -> {
                val n = (value as? CanonicalJsonValue.Num)?.canonicalText
                    ?: throw ValidationRejectException(
                        ValidationFailureCode.INVALID_FIELD_TYPE,
                        "$fieldLabel must be a JSON integer."
                    )
                val intVal = parseStrictIntText(n)
                    ?: throw ValidationRejectException(
                        ValidationFailureCode.INVALID_INTEGER_FORMAT,
                        "$fieldLabel must be an integer without fractional part."
                    )
                ManifestScalarValue.IntVal(intVal)
            }
        }
    }

    private fun rejectUnknownFields(
        obj: CanonicalJsonValue.Obj,
        allowed: Set<String>,
        contextName: String
    ) {
        for (key in obj.entries.keys) {
            if (key !in allowed) {
                throw ValidationRejectException(
                    ValidationFailureCode.UNKNOWN_MANIFEST_FIELD,
                    "Unknown field '$key' in $contextName."
                )
            }
        }
    }

    private fun requireString(
        obj: CanonicalJsonValue.Obj,
        key: String,
        minLen: Int,
        maxLen: Int
    ): String {
        val raw = obj.entries[key]
            ?: throw ValidationRejectException(
                ValidationFailureCode.MISSING_REQUIRED_FIELD,
                "Missing required field: $key."
            )
        val str = (raw as? CanonicalJsonValue.Str)?.value
            ?: throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Field '$key' must be a JSON string."
            )
        val trimmed = str.trim()
        if (trimmed.length < minLen || trimmed.length > maxLen) {
            throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Field '$key' length must be between $minLen and $maxLen."
            )
        }
        return trimmed
    }

    private fun requireStringExact(
        obj: CanonicalJsonValue.Obj,
        key: String,
        minLen: Int,
        maxLen: Int
    ): String {
        val raw = obj.entries[key]
            ?: throw ValidationRejectException(
                ValidationFailureCode.MISSING_REQUIRED_FIELD,
                "Missing required field: $key."
            )
        val str = (raw as? CanonicalJsonValue.Str)?.value
            ?: throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Field '$key' must be a JSON string."
            )
        if (str.length < minLen || str.length > maxLen) {
            throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Field '$key' length must be between $minLen and $maxLen."
            )
        }
        return str
    }

    private fun requireStringAllowEmpty(
        obj: CanonicalJsonValue.Obj,
        key: String,
        maxLen: Int
    ): String {
        val raw = obj.entries[key]
            ?: throw ValidationRejectException(
                ValidationFailureCode.MISSING_REQUIRED_FIELD,
                "Missing required field: $key."
            )
        val str = (raw as? CanonicalJsonValue.Str)?.value
            ?: throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Field '$key' must be a JSON string."
            )
        if (str.length > maxLen) {
            throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Field '$key' exceeds $maxLen characters."
            )
        }
        return str.trim()
    }

    private fun requireNullableString(
        obj: CanonicalJsonValue.Obj,
        key: String,
        minLen: Int,
        maxLen: Int
    ): String? {
        val raw = obj.entries[key]
            ?: throw ValidationRejectException(
                ValidationFailureCode.MISSING_REQUIRED_FIELD,
                "Missing required field: $key."
            )
        if (raw is CanonicalJsonValue.NullVal) return null
        val str = (raw as? CanonicalJsonValue.Str)?.value
            ?: throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Field '$key' must be a JSON string or null."
            )
        val trimmed = str.trim()
        if (trimmed.length < minLen || trimmed.length > maxLen) {
            throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Field '$key' length must be between $minLen and $maxLen."
            )
        }
        return trimmed
    }

    private fun requireBoolean(obj: CanonicalJsonValue.Obj, key: String): Boolean {
        val raw = obj.entries[key]
            ?: throw ValidationRejectException(
                ValidationFailureCode.MISSING_REQUIRED_FIELD,
                "Missing required field: $key."
            )
        return (raw as? CanonicalJsonValue.Bool)?.value
            ?: throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Field '$key' must be a strict JSON boolean."
            )
    }

    private fun requireInt(obj: CanonicalJsonValue.Obj, key: String): Int {
        val raw = obj.entries[key]
            ?: throw ValidationRejectException(
                ValidationFailureCode.MISSING_REQUIRED_FIELD,
                "Missing required field: $key."
            )
        val numText = (raw as? CanonicalJsonValue.Num)?.canonicalText
            ?: throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Field '$key' must be a JSON integer."
            )
        return parseStrictIntText(numText)
            ?: throw ValidationRejectException(
                ValidationFailureCode.INVALID_INTEGER_FORMAT,
                "Field '$key' must be a whole integer without fractional part."
            )
    }

    private fun requireArray(obj: CanonicalJsonValue.Obj, key: String): CanonicalJsonValue.Arr {
        val raw = obj.entries[key]
            ?: throw ValidationRejectException(
                ValidationFailureCode.MISSING_REQUIRED_FIELD,
                "Missing required field: $key."
            )
        return raw as? CanonicalJsonValue.Arr
            ?: throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Field '$key' must be a JSON array."
            )
    }

    private fun requireObject(obj: CanonicalJsonValue.Obj, key: String): CanonicalJsonValue.Obj {
        val raw = obj.entries[key]
            ?: throw ValidationRejectException(
                ValidationFailureCode.MISSING_REQUIRED_FIELD,
                "Missing required field: $key."
            )
        return raw as? CanonicalJsonValue.Obj
            ?: throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Field '$key' must be a JSON object."
            )
    }

    private fun parseStrictIntText(raw: String): Int? {
        if (!STRICT_INT_REGEX.matches(raw)) return null
        return raw.toIntOrNull()
    }

    private fun normalizeCanonicalNumber(raw: String): String {
        if (STRICT_INT_REGEX.matches(raw)) {
            return raw.toLongOrNull()?.toString() ?: raw
        }
        val d = raw.toDoubleOrNull()
            ?: throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Invalid numeric literal."
            )
        if (d.isNaN() || d.isInfinite()) {
            throw ValidationRejectException(
                ValidationFailureCode.INVALID_FIELD_TYPE,
                "Non-finite numeric literal rejected."
            )
        }
        return raw
    }

    private fun looksLikeBinaryOrExecutable(bytes: ByteArray): Boolean {
        for (b in bytes) {
            if (b == 0.toByte()) return true
        }
        if (bytes.size >= 2 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) {
            return true
        }
        if (bytes.size >= 4 &&
            bytes[0] == 'd'.code.toByte() &&
            bytes[1] == 'e'.code.toByte() &&
            bytes[2] == 'x'.code.toByte() &&
            bytes[3] == '\n'.code.toByte()
        ) {
            return true
        }
        if (bytes.size >= 4 &&
            bytes[0] == 0x7F.toByte() &&
            bytes[1] == 'E'.code.toByte() &&
            bytes[2] == 'L'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()
        ) {
            return true
        }
        return false
    }

    private class ValidationRejectException(
        val code: ValidationFailureCode,
        val safeMessage: String
    ) : RuntimeException(safeMessage)

    companion object {
        private val STRICT_INT_REGEX = Regex("^-?(0|[1-9][0-9]*)$")
        private val JSON_NUMBER_REGEX = Regex("^-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?$")

        private val SKILL_ROOT_KEYS = setOf(
            "manifestVersion",
            "packageType",
            "id",
            "version",
            "minCoreVersion",
            "minAndroidSdk",
            "name",
            "description",
            "triggerHints",
            "primaryToolId",
            "requiredPermissions",
            "inputSchema",
            "taskInstructionTemplate",
            "staticArguments",
            "timeoutMs",
            "verificationRule",
            JsonCanonicalizer.INTEGRITY_FIELD_NAME
        )

        private val WORKFLOW_ROOT_KEYS = setOf(
            "manifestVersion",
            "packageType",
            "id",
            "version",
            "minCoreVersion",
            "minAndroidSdk",
            "name",
            "description",
            "triggerHints",
            "requiredPermissions",
            "inputs",
            "totalTimeoutMs",
            "requiresUserConfirmationBeforeRun",
            "steps",
            JsonCanonicalizer.INTEGRITY_FIELD_NAME
        )

        private val PERMISSION_KEYS = setOf(
            "permissionId",
            "osPermission",
            "sensitivity",
            "reason"
        )

        private val PARAMETER_SPEC_KEYS = setOf(
            "name",
            "type",
            "required",
            "maxLength",
            "defaultValue"
        )

        private val WORKFLOW_STEP_KEYS = setOf(
            "stepId",
            "toolId",
            "dependsOn",
            "timeoutMs",
            "arguments",
            "verify"
        )

        private val VERIFY_KEYS = setOf(
            "type",
            "requiredKeys",
            "minLength",
            "maxLength"
        )
    }
}
