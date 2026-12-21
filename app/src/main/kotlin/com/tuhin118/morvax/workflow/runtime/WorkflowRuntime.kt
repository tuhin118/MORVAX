package com.tuhin118.morvax.workflow.runtime

import androidx.compose.runtime.Immutable
import com.tuhin118.morvax.capability.audit.CapabilityAuditLogger
import com.tuhin118.morvax.capability.model.ManifestScalarValue
import com.tuhin118.morvax.capability.model.WorkflowFailureCode
import com.tuhin118.morvax.capability.model.WorkflowRunRecord
import com.tuhin118.morvax.capability.model.WorkflowRunState
import com.tuhin118.morvax.capability.permission.CapabilityPermissionEvaluator
import com.tuhin118.morvax.capability.permission.PermissionEvaluationResult
import com.tuhin118.morvax.capability.registry.CapabilityRegistry
import com.tuhin118.morvax.capability.repository.CapabilityRepository
import com.tuhin118.morvax.capability.security.ImmutableSecurityKernel
import com.tuhin118.morvax.capability.tools.BuiltInToolRegistry
import com.tuhin118.morvax.capability.tools.BuiltInToolResult
import com.tuhin118.morvax.capability.tools.ToolExecutionContext
import com.tuhin118.morvax.workflow.planner.PlannedStep
import com.tuhin118.morvax.workflow.planner.WorkflowExecutionPlan
import com.tuhin118.morvax.workflow.verifier.ExecutionVerifier
import com.tuhin118.morvax.workflow.verifier.VerificationOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean

@Immutable
data class WorkflowRunUiSnapshot(
    val runId: String? = null,
    val capabilityId: String? = null,
    val capabilityName: String? = null,
    val state: WorkflowRunState = WorkflowRunState.CREATED,
    val currentStepIndex: Int = 0,
    val totalSteps: Int = 0,
    val currentStepId: String? = null,
    val outputSummary: String? = null,
    val failureCode: WorkflowFailureCode? = null,
    val failureMessage: String? = null
) {
    val isActive: Boolean
        get() = state == WorkflowRunState.CREATED ||
            state == WorkflowRunState.VALIDATING ||
            state == WorkflowRunState.AWAITING_APPROVAL ||
            state == WorkflowRunState.RUNNING ||
            state == WorkflowRunState.VERIFYING
}

class WorkflowRuntime(
    private val repository: CapabilityRepository,
    private val capabilityRegistry: CapabilityRegistry,
    private val toolRegistry: BuiltInToolRegistry,
    private val permissionEvaluator: CapabilityPermissionEvaluator,
    private val executionVerifier: ExecutionVerifier,
    private val auditLogger: CapabilityAuditLogger
) {

    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val singleActiveWorkflowGate = AtomicBoolean(false)
    private var activeRunJob: Job? = null

    private val _activeSnapshot = MutableStateFlow(WorkflowRunUiSnapshot())
    val activeSnapshot: StateFlow<WorkflowRunUiSnapshot> = _activeSnapshot.asStateFlow()

    fun executeApprovedPlan(
        plan: WorkflowExecutionPlan,
        userConfirmedExecution: Boolean,
        cloudTransferConsented: Boolean,
        memoryCloudConsentGranted: Boolean = false
    ): Boolean {
        if (!userConfirmedExecution) {
            _activeSnapshot.value = WorkflowRunUiSnapshot(
                runId = plan.runId,
                capabilityId = plan.capability.id,
                capabilityName = plan.capability.name,
                state = WorkflowRunState.CANCELLED,
                totalSteps = plan.orderedSteps.size,
                failureCode = WorkflowFailureCode.USER_DECLINED,
                failureMessage = "Explicit user confirmation is required to execute this workflow."
            )
            return false
        }

        if (plan.cloudDisclosure != null && !cloudTransferConsented) {
            _activeSnapshot.value = WorkflowRunUiSnapshot(
                runId = plan.runId,
                capabilityId = plan.capability.id,
                capabilityName = plan.capability.name,
                state = WorkflowRunState.CANCELLED,
                totalSteps = plan.orderedSteps.size,
                failureCode = WorkflowFailureCode.CLOUD_CONSENT_REQUIRED,
                failureMessage = "Cloud AI data-transfer consent is required."
            )
            return false
        }

        if (!singleActiveWorkflowGate.compareAndSet(false, true)) {
            return false
        }

        val job = try {
            runtimeScope.launch {
                runWorkflowInternal(
                    plan = plan,
                    cloudTransferConsented = cloudTransferConsented,
                    memoryCloudConsentGranted = memoryCloudConsentGranted
                )
            }
        } catch (t: Throwable) {
            singleActiveWorkflowGate.set(false)
            throw t
        }
        activeRunJob = job
        job.invokeOnCompletion {
            activeRunJob = null
            singleActiveWorkflowGate.set(false)
        }
        return true
    }

    fun cancelActiveRun() {
        activeRunJob?.cancel()
    }

    private suspend fun runWorkflowInternal(
        plan: WorkflowExecutionPlan,
        cloudTransferConsented: Boolean,
        memoryCloudConsentGranted: Boolean
    ) {
        val startedAt = System.currentTimeMillis()
        val totalSteps = plan.orderedSteps.size

        _activeSnapshot.value = WorkflowRunUiSnapshot(
            runId = plan.runId,
            capabilityId = plan.capability.id,
            capabilityName = plan.capability.name,
            state = WorkflowRunState.CREATED,
            currentStepIndex = 0,
            totalSteps = totalSteps
        )
        persistState(plan, WorkflowRunState.CREATED, 0, null, startedAt)

        try {
            _activeSnapshot.update { it.copy(state = WorkflowRunState.VALIDATING) }
            persistState(plan, WorkflowRunState.VALIDATING, 0, null, startedAt)

            // Pre-flight permission evaluation before entering RUNNING.
            when (val permCheck = permissionEvaluator.evaluateForExecution(plan.capability)) {
                PermissionEvaluationResult.Granted -> Unit
                is PermissionEvaluationResult.MissingOsPermissions -> {
                    failRun(
                        plan = plan,
                        state = WorkflowRunState.FAILED,
                        stepIndex = 0,
                        failureCode = WorkflowFailureCode.PERMISSION_REQUIRED,
                        message = "Required Android OS permission is not granted.",
                        startedAt = startedAt
                    )
                    return
                }
                is PermissionEvaluationResult.NeedsUserApproval -> {
                    failRun(
                        plan = plan,
                        state = WorkflowRunState.FAILED,
                        stepIndex = 0,
                        failureCode = WorkflowFailureCode.PERMISSION_REQUIRED,
                        message = "Required capability permission approval is missing or expired.",
                        startedAt = startedAt
                    )
                    return
                }
                PermissionEvaluationResult.LifecycleUncertainFailClosed -> {
                    failRun(
                        plan = plan,
                        state = WorkflowRunState.FAILED,
                        stepIndex = 0,
                        failureCode = WorkflowFailureCode.PERMISSION_REVOKED,
                        message = "Session permission invalidated because foreground state could not be confirmed.",
                        startedAt = startedAt
                    )
                    return
                }
            }

            auditLogger.logWorkflowStarted(
                runId = plan.runId,
                capabilityId = plan.capability.id,
                version = plan.capability.version,
                stepCount = totalSteps
            )

            _activeSnapshot.update { it.copy(state = WorkflowRunState.RUNNING) }
            persistState(plan, WorkflowRunState.RUNNING, 0, null, startedAt)

            val stepOutputs = linkedMapOf<String, Map<String, ManifestScalarValue>>()
            var lastOutputs: Map<String, ManifestScalarValue> = emptyMap()

            withTimeout(plan.totalTimeoutMs) {
                for ((index, step) in plan.orderedSteps.withIndex()) {
                    currentCoroutineContext().ensureActive()

                    _activeSnapshot.update {
                        it.copy(
                            currentStepIndex = index + 1,
                            currentStepId = step.stepId
                        )
                    }
                    persistState(plan, WorkflowRunState.RUNNING, index + 1, null, startedAt)

                    // Re-check permissions before EVERY step.
                    if (permissionEvaluator.evaluateForExecution(plan.capability) !is PermissionEvaluationResult.Granted) {
                        throw WorkflowAbortException(
                            state = WorkflowRunState.FAILED,
                            code = WorkflowFailureCode.PERMISSION_REVOKED,
                            stepIndex = index + 1,
                            message = "Permission was revoked before step '${step.stepId}'."
                        )
                    }

                    val resolvedArgs = resolveStepArguments(step, plan.resolvedInputs, stepOutputs)
                        ?: throw WorkflowAbortException(
                            state = WorkflowRunState.FAILED,
                            code = WorkflowFailureCode.INPUT_VALIDATION_FAILED,
                            stepIndex = index + 1,
                            message = "Failed to bind template arguments for step '${step.stepId}'."
                        )

                    val execContext = ToolExecutionContext(
                        runId = plan.runId,
                        capabilityId = plan.capability.id,
                        cloudTransferConsented = cloudTransferConsented,
                        memoryCloudConsentGranted = memoryCloudConsentGranted
                    )

                    val toolResult = try {
                        withTimeout(step.timeoutMs.toLong()) {
                            toolRegistry.executeToolSafely(step.toolId, resolvedArgs, execContext)
                        }
                    } catch (stepTimeout: TimeoutCancellationException) {
                        currentCoroutineContext().ensureActive()
                        throw WorkflowAbortException(
                            state = WorkflowRunState.TIMED_OUT,
                            code = WorkflowFailureCode.STEP_TIMED_OUT,
                            stepIndex = index + 1,
                            message = "Step '${step.stepId}' timed out after ${step.timeoutMs} ms.",
                            cause = stepTimeout
                        )
                    }

                    when (toolResult) {
                        is BuiltInToolResult.Failure -> {
                            val targetState = if (toolResult.failureCode == WorkflowFailureCode.VERIFICATION_FAILED) {
                                WorkflowRunState.VERIFICATION_FAILED
                            } else if (toolResult.failureCode == WorkflowFailureCode.CANCELLED_BY_USER) {
                                WorkflowRunState.CANCELLED
                            } else {
                                WorkflowRunState.FAILED
                            }
                            throw WorkflowAbortException(
                                state = targetState,
                                code = toolResult.failureCode,
                                stepIndex = index + 1,
                                message = toolResult.userMessage
                            )
                        }
                        is BuiltInToolResult.Success -> {
                            when (val vOutcome = executionVerifier.verifyStepOutput(step.verify, toolResult.outputs)) {
                                is VerificationOutcome.Failed -> {
                                    throw WorkflowAbortException(
                                        state = WorkflowRunState.VERIFICATION_FAILED,
                                        code = WorkflowFailureCode.VERIFICATION_FAILED,
                                        stepIndex = index + 1,
                                        message = "Step '${step.stepId}' failed verification: ${vOutcome.reason}"
                                    )
                                }
                                VerificationOutcome.Verified -> {
                                    stepOutputs[step.stepId] = toolResult.outputs
                                    lastOutputs = toolResult.outputs
                                }
                            }
                        }
                    }
                }
            }

            currentCoroutineContext().ensureActive()
            _activeSnapshot.update { it.copy(state = WorkflowRunState.VERIFYING) }
            persistState(plan, WorkflowRunState.VERIFYING, totalSteps, null, startedAt)

            val finalText = executionVerifier.extractFinalSummaryText(lastOutputs)
            if (finalText.isNullOrBlank()) {
                failRun(
                    plan = plan,
                    state = WorkflowRunState.VERIFICATION_FAILED,
                    stepIndex = totalSteps,
                    failureCode = WorkflowFailureCode.VERIFICATION_FAILED,
                    message = "Workflow produced no verifiable output.",
                    startedAt = startedAt
                )
                return
            }

            val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
            persistState(plan, WorkflowRunState.COMPLETED, totalSteps, null, startedAt)
            auditLogger.logWorkflowCompleted(plan.runId, plan.capability.id, totalSteps, durationMs)
            capabilityRegistry.refreshRunHistory()

            _activeSnapshot.update {
                it.copy(
                    state = WorkflowRunState.COMPLETED,
                    outputSummary = finalText,
                    failureCode = null,
                    failureMessage = null
                )
            }
        } catch (abort: WorkflowAbortException) {
            failRun(
                plan = plan,
                state = abort.state,
                stepIndex = abort.stepIndex,
                failureCode = abort.code,
                message = abort.message,
                startedAt = startedAt
            )
        } catch (_: TimeoutCancellationException) {
            failRun(
                plan = plan,
                state = WorkflowRunState.TIMED_OUT,
                stepIndex = _activeSnapshot.value.currentStepIndex,
                failureCode = WorkflowFailureCode.WORKFLOW_TIMED_OUT,
                message = "Workflow exceeded total timeout (${plan.totalTimeoutMs} ms).",
                startedAt = startedAt
            )
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                failRun(
                    plan = plan,
                    state = WorkflowRunState.CANCELLED,
                    stepIndex = _activeSnapshot.value.currentStepIndex,
                    failureCode = WorkflowFailureCode.CANCELLED_BY_USER,
                    message = "Workflow cancelled.",
                    startedAt = startedAt
                )
            }
            throw ce
        } catch (_: Exception) {
            failRun(
                plan = plan,
                state = WorkflowRunState.FAILED,
                stepIndex = _activeSnapshot.value.currentStepIndex,
                failureCode = WorkflowFailureCode.TOOL_EXECUTION_FAILED,
                message = "Workflow execution failed due to an unexpected internal error.",
                startedAt = startedAt
            )
        }
    }

    private fun resolveStepArguments(
        step: PlannedStep,
        inputs: Map<String, ManifestScalarValue>,
        stepOutputs: Map<String, Map<String, ManifestScalarValue>>
    ): Map<String, ManifestScalarValue>? {
        val resolved = linkedMapOf<String, ManifestScalarValue>()
        for ((key, value) in step.arguments) {
            resolved[key] = when (value) {
                is ManifestScalarValue.Str -> {
                    val bound = ImmutableSecurityKernel.resolveTemplateSinglePass(
                        template = value.value,
                        inputs = inputs,
                        stepOutputs = stepOutputs
                    ) ?: return null
                    ManifestScalarValue.Str(bound)
                }
                is ManifestScalarValue.IntVal,
                is ManifestScalarValue.BoolVal -> value
            }
        }
        return resolved
    }

    private suspend fun failRun(
        plan: WorkflowExecutionPlan,
        state: WorkflowRunState,
        stepIndex: Int,
        failureCode: WorkflowFailureCode,
        message: String,
        startedAt: Long
    ) {
        val durationMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(0L)
        persistState(plan, state, stepIndex, failureCode, startedAt)
        auditLogger.logWorkflowFailed(plan.runId, plan.capability.id, state, failureCode, durationMs)
        capabilityRegistry.refreshRunHistory()
        _activeSnapshot.update {
            it.copy(
                state = state,
                currentStepIndex = stepIndex,
                failureCode = failureCode,
                failureMessage = message
            )
        }
    }

    private suspend fun persistState(
        plan: WorkflowExecutionPlan,
        state: WorkflowRunState,
        stepIndex: Int,
        failureCode: WorkflowFailureCode?,
        startedAt: Long
    ) {
        repository.recordWorkflowRun(
            WorkflowRunRecord(
                runId = plan.runId,
                capabilityId = plan.capability.id,
                packageVersion = plan.capability.version,
                state = state,
                currentStepIndex = stepIndex,
                totalSteps = plan.orderedSteps.size,
                failureCode = failureCode,
                startedAtMs = startedAt,
                updatedAtMs = System.currentTimeMillis()
            )
        )
    }

    private class WorkflowAbortException(
        val state: WorkflowRunState,
        val code: WorkflowFailureCode,
        val stepIndex: Int,
        override val message: String,
        cause: Throwable? = null
    ) : Exception(message, cause)
}
