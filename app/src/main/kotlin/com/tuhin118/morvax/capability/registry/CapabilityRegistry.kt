package com.tuhin118.morvax.capability.registry

import android.os.Build
import com.tuhin118.morvax.capability.audit.CapabilityAuditLogger
import com.tuhin118.morvax.capability.model.CapabilityBounds
import com.tuhin118.morvax.capability.model.CapabilityManifest
import com.tuhin118.morvax.capability.model.CapabilitySource
import com.tuhin118.morvax.capability.model.CapabilityStatus
import com.tuhin118.morvax.capability.model.CapabilitySummary
import com.tuhin118.morvax.capability.model.ManifestScalarValue
import com.tuhin118.morvax.capability.model.SkillManifest
import com.tuhin118.morvax.capability.model.ValidationFailureCode
import com.tuhin118.morvax.capability.model.VerifyRuleType
import com.tuhin118.morvax.capability.model.VerifySpec
import com.tuhin118.morvax.capability.model.WorkflowFailureCode
import com.tuhin118.morvax.capability.model.WorkflowManifest
import com.tuhin118.morvax.capability.model.WorkflowRunRecord
import com.tuhin118.morvax.capability.model.WorkflowStep
import com.tuhin118.morvax.capability.repository.CapabilityRepository
import com.tuhin118.morvax.capability.repository.PackageStoreResult
import com.tuhin118.morvax.capability.tools.BuiltInToolRegistry
import com.tuhin118.morvax.capability.tools.ConnectivityStatusReadTool
import com.tuhin118.morvax.capability.tools.DeviceDiagnosticsReadTool
import com.tuhin118.morvax.capability.tools.TextTemplateFormatTool
import com.tuhin118.morvax.capability.validation.JsonCanonicalizer
import com.tuhin118.morvax.capability.validation.PackageValidationResult
import com.tuhin118.morvax.capability.validation.PackageValidator
import com.tuhin118.morvax.capability.validation.SemVer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface CapabilityImportOutcome {
    data class Imported(val summary: CapabilitySummary) : CapabilityImportOutcome
    data class UpgradeConfirmationRequired(
        val capabilityId: String,
        val currentVersion: String,
        val newVersion: String,
        val rawBytes: ByteArray
    ) : CapabilityImportOutcome
    data class Rejected(
        val failureCode: ValidationFailureCode?,
        val userMessage: String
    ) : CapabilityImportOutcome
}

sealed interface CapabilityMutationOutcome {
    data class Success(val message: String) : CapabilityMutationOutcome
    data class Failure(val userMessage: String) : CapabilityMutationOutcome
}

sealed interface CapabilityVerifyOutcome {
    data class ActiveAndMatching(val summary: CapabilitySummary) : CapabilityVerifyOutcome
    data class Rejected(val code: WorkflowFailureCode, val message: String) : CapabilityVerifyOutcome
}

class CapabilityRegistry(
    private val repository: CapabilityRepository,
    private val packageValidator: PackageValidator,
    private val toolRegistry: BuiltInToolRegistry,
    private val auditLogger: CapabilityAuditLogger,
    private val isCapabilityActivelyRunning: (String) -> Boolean = { false }
) {

    private val registryMutex = Mutex()
    private val loadedSummariesById = linkedMapOf<String, CapabilitySummary>()

    private val _capabilities = MutableStateFlow<List<CapabilitySummary>>(emptyList())
    val capabilities: StateFlow<List<CapabilitySummary>> = _capabilities.asStateFlow()

    private val _recentRuns = MutableStateFlow<List<WorkflowRunRecord>>(emptyList())
    val recentRuns: StateFlow<List<WorkflowRunRecord>> = _recentRuns.asStateFlow()

    suspend fun initialize() {
        registryMutex.withLock {
            val recovery = repository.initializeAndRecover(packageValidator)
            for (quarantinedId in recovery.quarantinedIds) {
                auditLogger.logCapabilityQuarantined(quarantinedId)
            }

            loadedSummariesById.clear()

            val builtInDiag = createBuiltInDiagnosticsSummary()
            loadedSummariesById[builtInDiag.id] = builtInDiag

            for (record in recovery.records) {
                if (record.source == CapabilitySource.BUILT_IN) continue
                val manifest = recovery.loadedManifests[record.id]
                val summary = CapabilitySummary(
                    id = record.id,
                    name = manifest?.name ?: record.id,
                    description = manifest?.description
                        ?: "Quarantined or unavailable package (${record.status.name}).",
                    version = record.version,
                    source = record.source,
                    packageType = record.packageType,
                    status = record.status,
                    sha256Digest = record.sha256Digest,
                    minCoreVersion = record.minCoreVersion,
                    minAndroidSdk = record.minAndroidSdk,
                    isCompatibleWithDeviceSdk = record.minAndroidSdk <= Build.VERSION.SDK_INT &&
                        record.minCoreVersion <= CapabilityBounds.CURRENT_CORE_VERSION,
                    requiresCloudAi = checkUsesCloudAi(manifest),
                    stepCount = when (manifest) {
                        is WorkflowManifest -> manifest.steps.size
                        is SkillManifest -> 1
                        null -> 0
                    },
                    requiredPermissions = manifest?.requiredPermissions ?: emptyList(),
                    manifest = manifest
                )
                loadedSummariesById[summary.id] = summary
            }

            publishLocked()
            _recentRuns.value = repository.queryRecentWorkflowRuns()
        }
    }

    /**
     * Reads strictly from the immutable StateFlow snapshot for thread-safe visibility.
     */
    fun getCapability(capabilityId: String): CapabilitySummary? {
        return _capabilities.value.firstOrNull { it.id == capabilityId }
    }

    fun getActiveCapabilities(): List<CapabilitySummary> {
        return _capabilities.value.filter { it.status == CapabilityStatus.ACTIVE }
    }

    fun verifyActiveAndUnchanged(
        capabilityId: String,
        expectedVersion: String,
        expectedSha256: String
    ): CapabilityVerifyOutcome {
        val current = getCapability(capabilityId)
            ?: return CapabilityVerifyOutcome.Rejected(
                WorkflowFailureCode.CAPABILITY_NOT_FOUND,
                "Capability '$capabilityId' is no longer registered."
            )
        if (current.status == CapabilityStatus.QUARANTINED_CORRUPTED) {
            return CapabilityVerifyOutcome.Rejected(
                WorkflowFailureCode.CAPABILITY_QUARANTINED,
                "Capability '${current.name}' is quarantined due to integrity mismatch."
            )
        }
        if (current.status != CapabilityStatus.ACTIVE) {
            return CapabilityVerifyOutcome.Rejected(
                WorkflowFailureCode.CAPABILITY_NOT_ACTIVE,
                "Capability '${current.name}' is ${current.status.name}; execution blocked."
            )
        }
        if (!current.isCompatibleWithDeviceSdk) {
            return CapabilityVerifyOutcome.Rejected(
                WorkflowFailureCode.CAPABILITY_INCOMPATIBLE,
                "Capability '${current.name}' is incompatible with this device."
            )
        }
        if (current.version != expectedVersion || current.sha256Digest != expectedSha256) {
            return CapabilityVerifyOutcome.Rejected(
                WorkflowFailureCode.CAPABILITY_MODIFIED_CONCURRENTLY,
                "Capability '${current.name}' changed since workflow plan was created; re-confirm and run again."
            )
        }
        return CapabilityVerifyOutcome.ActiveAndMatching(current)
    }

    suspend fun refreshRunHistory() {
        _recentRuns.value = repository.queryRecentWorkflowRuns()
    }

    suspend fun importFromBytes(
        rawBytes: ByteArray,
        upgradeConfirmed: Boolean = false
    ): CapabilityImportOutcome {
        val validation = packageValidator.validateRawBytes(rawBytes)
        if (validation is PackageValidationResult.Invalid) {
            auditLogger.logCapabilityRejected(validation.failureCode)
            return CapabilityImportOutcome.Rejected(
                failureCode = validation.failureCode,
                userMessage = validation.userMessage
            )
        }
        val valid = validation as PackageValidationResult.Valid

        return registryMutex.withLock {
            val existing = loadedSummariesById[valid.manifest.id]
            if (existing != null) {
                if (existing.source == CapabilitySource.BUILT_IN) {
                    auditLogger.logCapabilityRejected(ValidationFailureCode.SECURITY_POLICY_VIOLATION)
                    return@withLock CapabilityImportOutcome.Rejected(
                        failureCode = ValidationFailureCode.SECURITY_POLICY_VIOLATION,
                        userMessage = "Built-in capabilities cannot be replaced."
                    )
                }

                if (isCapabilityActivelyRunning(existing.id)) {
                    return@withLock CapabilityImportOutcome.Rejected(
                        failureCode = ValidationFailureCode.UPGRADE_CONFIRMATION_REQUIRED,
                        userMessage = "Cannot upgrade '${existing.name}' while it is actively running. Cancel the workflow first."
                    )
                }

                val newSemVer = SemVer.parse(valid.manifest.version)
                val oldSemVer = SemVer.parse(existing.version)
                if (newSemVer == null || oldSemVer == null) {
                    auditLogger.logCapabilityRejected(ValidationFailureCode.INVALID_ID_OR_SEMVER)
                    return@withLock CapabilityImportOutcome.Rejected(
                        failureCode = ValidationFailureCode.INVALID_ID_OR_SEMVER,
                        userMessage = "Invalid semantic version format."
                    )
                }

                val cmp = newSemVer.compareTo(oldSemVer)
                if (cmp == 0) {
                    auditLogger.logCapabilityRejected(ValidationFailureCode.ALREADY_INSTALLED)
                    return@withLock CapabilityImportOutcome.Rejected(
                        failureCode = ValidationFailureCode.ALREADY_INSTALLED,
                        userMessage = "Capability '${existing.id}' v${valid.manifest.version} is already installed."
                    )
                }
                if (cmp < 0) {
                    auditLogger.logCapabilityRejected(ValidationFailureCode.DOWNGRADE_REJECTED)
                    return@withLock CapabilityImportOutcome.Rejected(
                        failureCode = ValidationFailureCode.DOWNGRADE_REJECTED,
                        userMessage = "Downgrade rejected: v${valid.manifest.version} is lower than installed v${existing.version}."
                    )
                }
                if (!upgradeConfirmed) {
                    return@withLock CapabilityImportOutcome.UpgradeConfirmationRequired(
                        capabilityId = valid.manifest.id,
                        currentVersion = existing.version,
                        newVersion = valid.manifest.version,
                        rawBytes = rawBytes
                    )
                }
            }

            when (val storeResult = repository.importOrUpgradePackage(valid, upgradeConfirmed)) {
                is PackageStoreResult.Failure -> {
                    auditLogger.logCapabilityRejected(storeResult.failureCode)
                    CapabilityImportOutcome.Rejected(
                        failureCode = storeResult.failureCode,
                        userMessage = storeResult.userMessage
                    )
                }
                is PackageStoreResult.Success -> {
                    val rec = storeResult.record
                    val summary = CapabilitySummary(
                        id = rec.id,
                        name = valid.manifest.name,
                        description = valid.manifest.description,
                        version = rec.version,
                        source = rec.source,
                        packageType = rec.packageType,
                        status = rec.status,
                        sha256Digest = rec.sha256Digest,
                        minCoreVersion = rec.minCoreVersion,
                        minAndroidSdk = rec.minAndroidSdk,
                        isCompatibleWithDeviceSdk = valid.isCompatibleWithDeviceSdk,
                        requiresCloudAi = checkUsesCloudAi(valid.manifest),
                        stepCount = when (val m = valid.manifest) {
                            is WorkflowManifest -> m.steps.size
                            is SkillManifest -> 1
                        },
                        requiredPermissions = valid.manifest.requiredPermissions,
                        manifest = valid.manifest
                    )
                    loadedSummariesById[summary.id] = summary
                    publishLocked()
                    auditLogger.logCapabilityImported(summary.id, summary.version)
                    CapabilityImportOutcome.Imported(summary)
                }
            }
        }
    }

    suspend fun activateCapability(capabilityId: String): CapabilityMutationOutcome {
        return registryMutex.withLock {
            val current = loadedSummariesById[capabilityId]
                ?: return@withLock CapabilityMutationOutcome.Failure("Capability not found.")
            if (current.source == CapabilitySource.BUILT_IN) {
                return@withLock CapabilityMutationOutcome.Failure("Built-in capabilities are always active.")
            }
            if (!current.isCompatibleWithDeviceSdk || current.status == CapabilityStatus.INCOMPATIBLE) {
                return@withLock CapabilityMutationOutcome.Failure(
                    "Capability requires Android SDK ${current.minAndroidSdk} or newer (current: ${Build.VERSION.SDK_INT})."
                )
            }
            if (current.status == CapabilityStatus.QUARANTINED_CORRUPTED || current.manifest == null) {
                return@withLock CapabilityMutationOutcome.Failure(
                    "Quarantined package failed integrity verification and cannot be activated. Remove and re-import it."
                )
            }
            val updatedRecord = repository.updateCapabilityStatus(capabilityId, CapabilityStatus.ACTIVE)
                ?: return@withLock CapabilityMutationOutcome.Failure("Failed to update capability status.")

            loadedSummariesById[capabilityId] = current.copy(status = updatedRecord.status)
            publishLocked()
            auditLogger.logCapabilityActivated(current.id, current.version)
            CapabilityMutationOutcome.Success("${current.name} activated.")
        }
    }

    suspend fun disableCapability(capabilityId: String): CapabilityMutationOutcome {
        return registryMutex.withLock {
            val current = loadedSummariesById[capabilityId]
                ?: return@withLock CapabilityMutationOutcome.Failure("Capability not found.")
            if (current.source == CapabilitySource.BUILT_IN) {
                return@withLock CapabilityMutationOutcome.Failure("Built-in capability cannot be disabled.")
            }
            if (isCapabilityActivelyRunning(capabilityId)) {
                return@withLock CapabilityMutationOutcome.Failure(
                    "Cannot disable '${current.name}' while a workflow run is active; cancel the run first."
                )
            }
            if (current.status == CapabilityStatus.QUARANTINED_CORRUPTED ||
                current.status == CapabilityStatus.INCOMPATIBLE
            ) {
                return@withLock CapabilityMutationOutcome.Failure("Capability cannot be disabled from ${current.status.name} state.")
            }
            val updatedRecord = repository.updateCapabilityStatus(capabilityId, CapabilityStatus.DISABLED)
                ?: return@withLock CapabilityMutationOutcome.Failure("Failed to disable capability.")

            loadedSummariesById[capabilityId] = current.copy(status = updatedRecord.status)
            publishLocked()
            CapabilityMutationOutcome.Success("${current.name} disabled.")
        }
    }

    suspend fun removeCapability(capabilityId: String): CapabilityMutationOutcome {
        return registryMutex.withLock {
            val current = loadedSummariesById[capabilityId]
                ?: return@withLock CapabilityMutationOutcome.Failure("Capability not found.")
            if (current.source == CapabilitySource.BUILT_IN) {
                return@withLock CapabilityMutationOutcome.Failure("Built-in capabilities cannot be removed.")
            }
            if (isCapabilityActivelyRunning(capabilityId)) {
                return@withLock CapabilityMutationOutcome.Failure(
                    "Cannot remove '${current.name}' while a workflow run is active; cancel the run first."
                )
            }
            val removed = repository.removeImportedCapability(capabilityId)
            if (!removed) {
                return@withLock CapabilityMutationOutcome.Failure("Failed to remove capability package.")
            }
            loadedSummariesById.remove(capabilityId)
            publishLocked()
            auditLogger.logCapabilityRemoved(capabilityId)
            CapabilityMutationOutcome.Success("${current.name} removed.")
        }
    }

    private fun publishLocked() {
        _capabilities.value = loadedSummariesById.values.sortedWith(
            compareBy<CapabilitySummary> { it.source != CapabilitySource.BUILT_IN }.thenBy { it.name }
        )
    }

    private fun checkUsesCloudAi(manifest: CapabilityManifest?): Boolean {
        return when (manifest) {
            is SkillManifest -> toolRegistry.getTool(manifest.primaryToolId)?.requiresCloudAi == true
            is WorkflowManifest -> manifest.steps.any { step ->
                toolRegistry.getTool(step.toolId)?.requiresCloudAi == true
            }
            null -> false
        }
    }

    private fun createBuiltInDiagnosticsSummary(): CapabilitySummary {
        val manifest = WorkflowManifest(
            manifestVersion = 1,
            id = BUILTIN_LOCAL_DIAGNOSTICS_WORKFLOW_ID,
            version = "1.0.0",
            minCoreVersion = 1,
            minAndroidSdk = 26,
            name = "Local Device Diagnostics Report",
            description = "Read-only local workflow checking RAM, power-saver state, and network connectivity without Cloud AI or external packages.",
            triggerHints = listOf("local diagnostics", "device health report"),
            requiredPermissions = emptyList(),
            inputs = emptyList(),
            totalTimeoutMs = 10_000,
            requiresUserConfirmationBeforeRun = true,
            steps = listOf(
                WorkflowStep(
                    stepId = "step_diag",
                    toolId = DeviceDiagnosticsReadTool.TOOL_ID,
                    dependsOn = emptyList(),
                    timeoutMs = 3_000,
                    arguments = emptyMap(),
                    verify = VerifySpec(
                        type = VerifyRuleType.REQUIRED_KEYS,
                        requiredKeys = listOf("availableRamMb", "totalRamMb", "isPowerSaveMode")
                    )
                ),
                WorkflowStep(
                    stepId = "step_net",
                    toolId = ConnectivityStatusReadTool.TOOL_ID,
                    dependsOn = emptyList(),
                    timeoutMs = 2_000,
                    arguments = emptyMap(),
                    verify = VerifySpec(
                        type = VerifyRuleType.REQUIRED_KEYS,
                        requiredKeys = listOf("connectionMode", "isInternetValidated")
                    )
                ),
                WorkflowStep(
                    stepId = "step_report",
                    toolId = TextTemplateFormatTool.TOOL_ID,
                    dependsOn = listOf("step_diag", "step_net"),
                    timeoutMs = 2_000,
                    arguments = mapOf(
                        "template" to ManifestScalarValue.Str(
                            "MORVAX Diagnostics | Free RAM: {{steps.step_diag.outputs.availableRamMb}} MB / {{steps.step_diag.outputs.totalRamMb}} MB | PowerSave: {{steps.step_diag.outputs.isPowerSaveMode}} | Network: {{steps.step_net.outputs.connectionMode}}"
                        )
                    ),
                    verify = VerifySpec(
                        type = VerifyRuleType.NON_EMPTY_TEXT,
                        minLength = 15,
                        maxLength = 1024
                    )
                )
            )
        )
        val builtInDigest = JsonCanonicalizer.computeSha256Hex(
            "${manifest.id}:${manifest.version}:builtin"
        )
        return CapabilitySummary(
            id = manifest.id,
            name = manifest.name,
            description = manifest.description,
            version = manifest.version,
            source = CapabilitySource.BUILT_IN,
            packageType = manifest.packageType,
            status = CapabilityStatus.ACTIVE,
            sha256Digest = builtInDigest,
            minCoreVersion = manifest.minCoreVersion,
            minAndroidSdk = manifest.minAndroidSdk,
            isCompatibleWithDeviceSdk = true,
            requiresCloudAi = false,
            stepCount = manifest.steps.size,
            requiredPermissions = manifest.requiredPermissions,
            manifest = manifest
        )
    }

    companion object {
        const val BUILTIN_LOCAL_DIAGNOSTICS_WORKFLOW_ID = "builtin.workflow.local_diagnostics_report"
    }
}
