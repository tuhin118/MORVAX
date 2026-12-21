package com.tuhin118.morvax.capability.audit

import com.tuhin118.morvax.capability.model.ValidationFailureCode
import com.tuhin118.morvax.capability.model.WorkflowFailureCode
import com.tuhin118.morvax.capability.model.WorkflowRunState
import com.tuhin118.morvax.logs.manager.SystemLogManager
import com.tuhin118.morvax.logs.model.LogMetadataKey
import com.tuhin118.morvax.logs.model.LogScalar
import com.tuhin118.morvax.logs.model.SystemLogEventCode
import com.tuhin118.morvax.logs.model.SystemLogSource

class CapabilityAuditLogger(
    private val systemLogManager: SystemLogManager
) {

    fun logCapabilityImported(capabilityId: String, version: String) {
        systemLogManager.log(
            eventCode = SystemLogEventCode.CAPABILITY_IMPORTED,
            source = SystemLogSource.CAPABILITY_REGISTRY,
            metadata = mapOf(
                LogMetadataKey.CAPABILITY_ID to LogScalar.Text(capabilityId.take(MAX_SCALAR)),
                LogMetadataKey.PACKAGE_VERSION to LogScalar.Text(version.take(MAX_SCALAR))
            )
        )
    }

    fun logCapabilityRejected(failureCode: ValidationFailureCode?) {
        val codeText = failureCode?.name ?: "STORAGE_ERROR"
        systemLogManager.log(
            eventCode = SystemLogEventCode.CAPABILITY_REJECTED,
            source = SystemLogSource.PACKAGE_VALIDATOR,
            metadata = mapOf(
                LogMetadataKey.FAILURE_CODE to LogScalar.Text(codeText.take(MAX_SCALAR))
            )
        )
    }

    fun logCapabilityActivated(capabilityId: String, version: String) {
        systemLogManager.log(
            eventCode = SystemLogEventCode.CAPABILITY_ACTIVATED,
            source = SystemLogSource.CAPABILITY_REGISTRY,
            metadata = mapOf(
                LogMetadataKey.CAPABILITY_ID to LogScalar.Text(capabilityId.take(MAX_SCALAR)),
                LogMetadataKey.PACKAGE_VERSION to LogScalar.Text(version.take(MAX_SCALAR))
            )
        )
    }

    fun logCapabilityRemoved(capabilityId: String) {
        systemLogManager.log(
            eventCode = SystemLogEventCode.CAPABILITY_REMOVED,
            source = SystemLogSource.CAPABILITY_REGISTRY,
            metadata = mapOf(
                LogMetadataKey.CAPABILITY_ID to LogScalar.Text(capabilityId.take(MAX_SCALAR))
            )
        )
    }

    fun logCapabilityQuarantined(capabilityId: String) {
        systemLogManager.log(
            eventCode = SystemLogEventCode.CAPABILITY_QUARANTINED,
            source = SystemLogSource.CAPABILITY_REGISTRY,
            metadata = mapOf(
                LogMetadataKey.CAPABILITY_ID to LogScalar.Text(capabilityId.take(MAX_SCALAR))
            )
        )
    }

    fun logWorkflowStarted(runId: String, capabilityId: String, version: String, stepCount: Int) {
        systemLogManager.log(
            eventCode = SystemLogEventCode.WORKFLOW_STARTED,
            source = SystemLogSource.WORKFLOW_RUNTIME,
            metadata = mapOf(
                LogMetadataKey.RUN_ID to LogScalar.Text(runId.take(MAX_SCALAR)),
                LogMetadataKey.CAPABILITY_ID to LogScalar.Text(capabilityId.take(MAX_SCALAR)),
                LogMetadataKey.PACKAGE_VERSION to LogScalar.Text(version.take(MAX_SCALAR)),
                LogMetadataKey.STEP_COUNT to LogScalar.IntVal(stepCount)
            )
        )
    }

    fun logWorkflowCompleted(runId: String, capabilityId: String, stepCount: Int, durationMs: Long) {
        systemLogManager.log(
            eventCode = SystemLogEventCode.WORKFLOW_COMPLETED,
            source = SystemLogSource.WORKFLOW_RUNTIME,
            metadata = mapOf(
                LogMetadataKey.RUN_ID to LogScalar.Text(runId.take(MAX_SCALAR)),
                LogMetadataKey.CAPABILITY_ID to LogScalar.Text(capabilityId.take(MAX_SCALAR)),
                LogMetadataKey.STEP_COUNT to LogScalar.IntVal(stepCount),
                LogMetadataKey.DURATION_MS to LogScalar.LongVal(durationMs)
            )
        )
    }

    fun logWorkflowFailed(
        runId: String,
        capabilityId: String,
        state: WorkflowRunState,
        failureCode: WorkflowFailureCode,
        durationMs: Long
    ) {
        val eventCode = if (state == WorkflowRunState.VERIFICATION_FAILED) {
            SystemLogEventCode.WORKFLOW_VERIFICATION_FAILED
        } else {
            SystemLogEventCode.WORKFLOW_FAILED
        }
        systemLogManager.log(
            eventCode = eventCode,
            source = SystemLogSource.WORKFLOW_RUNTIME,
            metadata = mapOf(
                LogMetadataKey.RUN_ID to LogScalar.Text(runId.take(MAX_SCALAR)),
                LogMetadataKey.CAPABILITY_ID to LogScalar.Text(capabilityId.take(MAX_SCALAR)),
                LogMetadataKey.WORKFLOW_STATE to LogScalar.Text(state.name),
                LogMetadataKey.FAILURE_CODE to LogScalar.Text(failureCode.name),
                LogMetadataKey.DURATION_MS to LogScalar.LongVal(durationMs)
            )
        )
    }

    companion object {
        private const val MAX_SCALAR = 64
    }
}
