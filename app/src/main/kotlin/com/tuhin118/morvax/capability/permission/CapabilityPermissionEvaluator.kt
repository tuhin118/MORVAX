package com.tuhin118.morvax.capability.permission

import android.content.Context
import android.content.pm.PackageManager
import com.tuhin118.morvax.capability.model.ApprovalScope
import com.tuhin118.morvax.capability.model.CapabilityApprovalRecord
import com.tuhin118.morvax.capability.model.CapabilityBounds
import com.tuhin118.morvax.capability.model.CapabilitySource
import com.tuhin118.morvax.capability.model.CapabilitySummary
import com.tuhin118.morvax.capability.model.PermissionRequirement
import com.tuhin118.morvax.capability.repository.CapabilityRepository

sealed interface PermissionEvaluationResult {
    data object Granted : PermissionEvaluationResult
    data class MissingOsPermissions(val missing: List<PermissionRequirement>) : PermissionEvaluationResult
    data class NeedsUserApproval(val unapproved: List<PermissionRequirement>) : PermissionEvaluationResult
    data object LifecycleUncertainFailClosed : PermissionEvaluationResult
}

class CapabilityPermissionEvaluator(
    context: Context,
    private val repository: CapabilityRepository,
    private val isConfirmedForegroundProvider: () -> Boolean
) {

    private val appContext = context.applicationContext

    suspend fun evaluateForExecution(
        capability: CapabilitySummary,
        nowMs: Long = System.currentTimeMillis()
    ): PermissionEvaluationResult {
        if (capability.source == CapabilitySource.BUILT_IN &&
            capability.requiredPermissions.isEmpty()
        ) {
            return PermissionEvaluationResult.Granted
        }

        // 1. Live OS Native permission check (never rely on cached grants).
        val missingOs = mutableListOf<PermissionRequirement>()
        for (req in capability.requiredPermissions) {
            val osPerm = req.osPermission
            if (!osPerm.isNullOrBlank()) {
                val granted = try {
                    appContext.checkSelfPermission(osPerm) == PackageManager.PERMISSION_GRANTED
                } catch (_: RuntimeException) {
                    false
                }
                if (!granted) {
                    missingOs.add(req)
                }
            }
        }
        if (missingOs.isNotEmpty()) {
            return PermissionEvaluationResult.MissingOsPermissions(missingOs)
        }

        // 2. Scope-isolated, version- and SHA-256-bound MORVAX approval check.
        val unapproved = mutableListOf<PermissionRequirement>()
        for (req in capability.requiredPermissions) {
            val persistentApproval = repository.getApproval(
                capabilityId = capability.id,
                packageVersion = capability.version,
                sha256Digest = capability.sha256Digest,
                permissionId = req.permissionId,
                approvalScope = ApprovalScope.PERSISTENT
            )
            if (persistentApproval != null) {
                continue
            }

            val sessionApproval = repository.getApproval(
                capabilityId = capability.id,
                packageVersion = capability.version,
                sha256Digest = capability.sha256Digest,
                permissionId = req.permissionId,
                approvalScope = ApprovalScope.SESSION
            )
            if (sessionApproval == null) {
                unapproved.add(req)
                continue
            }

            if (!isConfirmedForegroundProvider()) {
                repository.revokeSessionApprovals()
                return PermissionEvaluationResult.LifecycleUncertainFailClosed
            }

            val expiresAt = sessionApproval.expiresAtMs
            if (expiresAt == null || nowMs >= expiresAt) {
                unapproved.add(req)
            }
        }

        return if (unapproved.isEmpty()) {
            PermissionEvaluationResult.Granted
        } else {
            PermissionEvaluationResult.NeedsUserApproval(unapproved)
        }
    }

    suspend fun grantApprovalsForCapability(
        capability: CapabilitySummary,
        requirements: List<PermissionRequirement>,
        scope: ApprovalScope,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (scope == ApprovalScope.SESSION && !isConfirmedForegroundProvider()) {
            return false
        }
        val expiresAt = if (scope == ApprovalScope.SESSION) {
            nowMs + CapabilityBounds.SESSION_APPROVAL_TTL_MS
        } else {
            null
        }
        for (req in requirements) {
            repository.grantApproval(
                CapabilityApprovalRecord(
                    capabilityId = capability.id,
                    packageVersion = capability.version,
                    sha256Digest = capability.sha256Digest,
                    permissionId = req.permissionId,
                    approvalScope = scope,
                    grantedAtMs = nowMs,
                    expiresAtMs = expiresAt
                )
            )
        }
        return true
    }

    suspend fun onBackgroundOrLifecycleUncertain() {
        repository.revokeSessionApprovals()
    }

    suspend fun revokePersistentForCapability(capabilityId: String) {
        repository.revokePersistentApprovalsForCapability(capabilityId)
    }
}
