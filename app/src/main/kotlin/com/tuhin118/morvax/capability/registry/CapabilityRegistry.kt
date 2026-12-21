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
import com.tuhin118.morvax.capability.model.WorkflowManifest
import com.tuhin118.morvax.capability.model.WorkflowRunRecord
import com.tuhin118.morvax.capability.model.WorkflowStep
import com.tuhin118.morvax.capability.repository.CapabilityRepository
import com.tuhin118.morvax.capability.repository.PackageStoreResult
import com.tuhin118.morvax.capability.tools.AiReasonTool
import com.tuhin118.morvax.capability.tools.BuiltInToolRegistry
import com.tuhin118.morvax.capability.tools.ConnectivityStatusReadTool
import com.tuhin118.morvax.capability.tools.DeviceDiagnosticsReadTool
import com.tuhin118.morvax.capability.tools.TextTemplateFormatTool
import com.tuhin118.morvax.capability.validation.JsonCanonicalizer
import com.tuhin118.morvax.capability.validation.PackageValidationResult
import com.tuhin118.morvax.capability.validation.PackageValidator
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

class CapabilityRegistry(
    private val repository: CapabilityRepository,
    private val packageValidator: PackageValidator,
    private val toolRegistry: BuiltInToolRegistry,
    private val auditLogger: CapabilityAuditLogger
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

            // Register mandatory immutable built-in read-only diagnostics workflow first.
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

    fun getCapability(capabilityId: String): CapabilitySummary? {
        return loadedSummariesById[capabilityId]
    }

    fun getActiveCapabilities(): List<CapabilitySummary> {
        return _capabilities.value.filter { it.status == CapabilityStatus.ACTIVE }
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
            if (existing != null &&
                existing.source != CapabilitySource.BUILT_IN &&
                existing.version != valid.manifest.version &&
                !upgradeConfirmed
            ) {
                return@withLock CapabilityImportOutcome.UpgradeConfirmationRequired(
                    capabilityId = valid.manifest.id,
                    currentVersion = existing.version,
                    newVersion = valid.manifest.version,
                    rawBytes = rawBytes
                )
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
